package eu.kanade.tachiyomi.extension.en.comix

import eu.kanade.tachiyomi.extension.en.comickreader.ChapterListStall as ComicKStall
import eu.kanade.tachiyomi.extension.en.comickreader.ChapterRefreshQueue as ComicKQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ChapterRefreshQueueTest {
    private val preferred = "https://comix.li/title/1rnwd-updater?lang=en#chapters".toHttpUrl()
    private val mirror = preferred.newBuilder().host("comix.ws").build()

    private class Clock {
        var ms = 0L
        fun now() = ms * 1_000_000L
        suspend fun pause(wait: Long) {
            assertEquals(4_000L, wait)
            ms += wait
        }
        fun queue() = ChapterRefreshQueue(::now, { 4_000L }, ::pause)
    }

    @Test fun libraryBatchWaitsOutsideTheBrowserAndSpacesAllStarts() = runBlocking {
        val clock = Clock()
        val queue = clock.queue()
        val release = CompletableDeferred<Unit>()
        val starts = mutableListOf<Long>()
        var active = 0
        var peak = 0
        val jobs = List(24) { index ->
            async(start = CoroutineStart.UNDISPATCHED) {
                queue.load(preferred) {
                    starts += clock.ms
                    active++
                    peak = maxOf(active, peak)
                    try {
                        release.await()
                        yield()
                        index
                    } finally {
                        active--
                    }
                }
            }
        }
        yield()
        assertEquals(listOf(0L, 4_000L), starts)
        release.complete(Unit)
        assertEquals((0 until 24).toList(), withTimeout(5_000L) { jobs.awaitAll() })
        assertEquals(List(24) { it * 4_000L }, starts)
        assertEquals(92_000L, clock.ms)
        assertEquals(2, peak)
        assertEquals(0, active)
    }

    @Test fun cancellingQueuedAndActiveWorkReleasesSlotsWithoutRetrying() = runBlocking {
        val clock = Clock()
        val queue = clock.queue()
        val release = CompletableDeferred<Unit>()
        val hosts = mutableListOf<String>()
        val jobs = List(3) {
            async(start = CoroutineStart.UNDISPATCHED) {
                queue.load(preferred) { url ->
                    hosts += url.host
                    release.await()
                }
            }
        }
        jobs[2].cancelAndJoin()
        jobs[0].cancelAndJoin()
        withTimeout(5_000L) { queue.load(preferred) { hosts += it.host } }
        release.complete(Unit)
        jobs[1].await()
        assertTrue(jobs[0].isCancelled && jobs[2].isCancelled)
        assertEquals(List(3) { "comix.li" }, hosts)
        assertEquals(8_000L, clock.ms)
    }

    @Test fun onlyAStallRetriesAndTheMirrorPreservesTheFullPath() = runBlocking {
        val clock = Clock()
        val hosts = mutableListOf<String>()
        val result = clock.queue().load(preferred) { url ->
            hosts += url.host
            if (url == preferred) throw ChapterListStall("page 4")
            url
        }
        assertEquals(mirror, result)
        assertEquals(listOf("comix.li", "comix.ws"), hosts)
        assertEquals(4_000L, clock.ms)
    }

    @Test fun anotherStallOnTheMirrorPropagatesWithoutAThirdCall() {
        val clock = Clock()
        val hosts = mutableListOf<String>()
        val failed = ChapterListStall("second attempt")
        val actual = assertThrows(ChapterListStall::class.java) {
            runBlocking {
                clock.queue().load<Unit>(mirror) {
                    hosts += it.host
                    if (it == mirror) throw ChapterListStall("first attempt")
                    throw failed
                }
            }
        }
        assertSame(failed, actual)
        assertEquals(listOf("comix.ws", "comix.li"), hosts)
    }

    @Test fun explicitErrorsAndUnknownHostsNeverReroute() {
        val other = preferred.newBuilder().host("other.example").build()
        for ((url, error) in listOf(preferred to IOException("HTTP 403"), other to ChapterListStall("page 1"))) {
            val visited = mutableListOf<String>()
            val actual = assertThrows(IOException::class.java) {
                runBlocking {
                    Clock().queue().load<Unit>(url) {
                        visited += it.toString()
                        throw error
                    }
                }
            }
            assertSame(error, actual)
            assertEquals(listOf(url.toString()), visited)
        }
    }

    @Test fun comicKUsesTheSamePacedRetryOnItsOwnQueue() = runBlocking {
        val clock = Clock()
        val queue = ComicKQueue(clock::now, { 4_000L }, clock::pause)
        val visited = mutableListOf<String>()
        val result = queue.load(mirror) { url ->
            visited += url.host
            if (url == mirror) throw ComicKStall("opening title")
            url
        }
        assertEquals(preferred, result)
        assertEquals(listOf("comix.ws", "comix.li"), visited)
        assertEquals(4_000L, clock.ms)
    }
}
