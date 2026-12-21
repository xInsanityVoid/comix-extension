package eu.kanade.tachiyomi.extension.en.comix

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

class RefreshTest {
    private val manga = SManga("/0080d-the-unlimited-bacteriomancer")
    private fun stored(number: Float = 15f) = SChapter(number, buildJsonObject {
        put(CHAPTER_LIST_DEDUPLICATED_MEMO, false)
        put(CHAPTER_LIST_BLACKLIST_MEMO, "")
        put(CHAPTER_LIST_COMPLETE_MEMO, true)
        put(CHAPTER_LIST_FETCHED_AT_MEMO, System.currentTimeMillis() + 60_000L)
    }, date_upload = 1234L)

    private fun <T> runSuspend(block: suspend () -> T): T {
        var completion: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) { completion = result }
        })
        return checkNotNull(completion) { "The test host unexpectedly suspended" }.getOrThrow()
    }

    private fun restored(id: Int, title: String = "0080d-old-slug") =
        SChapter(id.toFloat(), JsonObject(emptyMap()), date_upload = 1234L, url = "title/$title/$id-chapter-$id")

    @Test fun `without memo only confirmed coverage merges saved chapters and keeps the original URLs`() {
        val overlap = restored(15)
        val older = restored(14, "0080d")
        val host = RefreshHarness().apply {
            nextChapterList = ChapterList(listOf(Chapter(16f), Chapter(15f, 9999L)), true, usedSaved = true)
        }
        val update = runSuspend { host.fetchMangaUpdate(manga, listOf(overlap, older), false, true) }
        assertTrue(host.verifiedCoverage)
        assertEquals(listOf(15, 14), host.requestedKnownIds)
        val unique = update.chapters.distinctBy { it.url }
        assertEquals(listOf(16, 15, 14), unique.map { it.id })
        assertEquals("title/0080d-old-slug/15-chapter-15", unique[1].url)
        assertEquals(1234L, unique[1].date_upload)
        assertSame(older, unique.last())
    }

    @Test fun `a complete live list without saved coverage removes stale entries`() {
        val host = RefreshHarness().apply {
            nextChapterList = ChapterList(listOf(Chapter(15f)), true, usedSaved = false)
        }
        val update = runSuspend { host.fetchMangaUpdate(manga, listOf(restored(15), restored(14)), false, true) }
        assertTrue(host.verifiedCoverage)
        assertEquals(listOf(15), update.chapters.map { it.id })
        assertEquals("title/0080d-old-slug/15-chapter-15", update.chapters.single().url)
    }

    @Test fun `an interrupted coverage check cannot return old chapters as a successful refresh`() {
        val old = restored(15)
        val originalMemo = old.memo
        val host = RefreshHarness().apply {
            nextChapterList = ChapterList(listOf(Chapter(16f)), false, "HTTP 502")
        }
        val failure = assertThrows(Exception::class.java) {
            runSuspend { host.fetchMangaUpdate(manga, listOf(old), false, true) }
        }
        assertTrue(host.verifiedCoverage)
        assertEquals("HTTP 502", failure.message)
        assertEquals(0, host.selectionCalls)
        assertSame(originalMemo, old.memo)
    }

    @Test fun `without memo filters and foreign titles require a fresh list`() {
        for (reason in listOf("disabled", "deduplication", "blacklist", "foreign")) {
            val saved = if (reason == "foreign") restored(15, "0080dx") else restored(15)
            val host = RefreshHarness().apply {
                preferences.faster = reason != "disabled"
                preferences.deduplicate = reason == "deduplication"
                if (reason == "blacklist") preferences.blacklist = setOf("hidden group")
                nextChapterList = ChapterList(listOf(Chapter(16f)), true)
            }
            val update = runSuspend { host.fetchMangaUpdate(manga, listOf(saved), false, true) }
            assertFalse(reason, host.verifiedCoverage)
            assertTrue(reason, host.requestedKnownIds.isEmpty())
            assertEquals(reason, listOf(16), update.chapters.map { it.id })
        }
    }

    @Test fun `discovery failure is an error for an existing library without mutating it`() {
        val chapter = stored()
        val originalMemo = chapter.memo
        val host = RefreshHarness().apply {
            preferences.faster = false
            nextChapterList = ChapterList(emptyList(), false, "Could not find site's chapter API", JsonObject(emptyMap()))
        }
        val error = assertThrows(Exception::class.java) {
            runSuspend { host.fetchMangaUpdate(manga, listOf(chapter), true, true) }
        }
        assertEquals("Could not find site's chapter API", error.message)
        assertSame(originalMemo, chapter.memo)
        assertEquals(1234L, chapter.date_upload)
        assertEquals(0, host.cachedQueryWrites)
        assertEquals(0, host.selectionCalls)
        assertEquals(0, host.detailParses)
    }

    @Test fun `partial refresh is an error even when some new chapters arrived`() {
        val chapter = stored()
        val originalMemo = chapter.memo
        val fresh = Chapter(16f)
        val host = RefreshHarness().apply {
            preferences.faster = false
            nextChapterList = ChapterList(listOf(fresh), false, "HTTP 503", JsonObject(emptyMap()))
        }
        val error = assertThrows(Exception::class.java) {
            runSuspend { host.fetchMangaUpdate(manga, listOf(chapter), false, true) }
        }
        assertEquals("HTTP 503", error.message)
        assertSame(originalMemo, chapter.memo)
        assertEquals(0, fresh.mappingCalls)
        assertEquals(0, host.cachedQueryWrites)
    }

    @Test fun `incomplete initial fetch still fails with a useful fallback`() {
        val host = RefreshHarness().apply { nextChapterList = ChapterList(emptyList(), false) }
        val error = assertThrows(Exception::class.java) {
            runSuspend { host.fetchMangaUpdate(manga, emptyList(), false, true) }
        }
        assertEquals("Chapter list is incomplete", error.message)
    }

    @Test fun `recent refresh metadata cannot hide a newly released chapter`() {
        val old = stored()
        val host = RefreshHarness().apply { nextChapterList = ChapterList(listOf(Chapter(16f)), true) }
        val update = runSuspend { host.fetchMangaUpdate(manga, listOf(old), false, true) }
        assertEquals(1, host.chapterRequests)
        assertEquals(listOf(15), host.requestedKnownIds)
        assertEquals(listOf(16f, 15f), update.chapters.map { it.chapter_number })
        assertSame(old, update.chapters.last())
        assertEquals(0, host.detailNavigations)
    }

    @Test fun `refresh keeps original upload dates and reuses details from the chapter page`() {
        val old = stored()
        val host = RefreshHarness().apply {
            nextChapterList = ChapterList(listOf(Chapter(16f, 7890L), Chapter(15f, 9999L)), true, queries = detailQueries)
        }
        val update = runSuspend { host.fetchMangaUpdate(manga, listOf(old), true, true) }
        assertEquals(1234L, update.chapters[1].date_upload)
        assertEquals(7890L, update.chapters[0].date_upload)
        assertSame(host.parsedManga, update.manga)
        assertEquals(1, host.cachedQueryWrites)
        assertEquals(0, host.detailNavigations)
    }

    @Test fun `details only update does not fetch or alter chapters`() {
        val old = listOf(stored())
        val host = RefreshHarness()
        val update = runSuspend { host.fetchMangaUpdate(manga, old, true, false) }
        assertSame(old, update.chapters)
        assertEquals(0, host.chapterRequests)
        assertEquals(1, host.detailNavigations)
    }

    @Test fun `remembers newest raw upload even when selection hides it`() {
        val kept = stored()
        val host = RefreshHarness().apply {
            nextChapterList = ChapterList(listOf(Chapter(14f, id = 900), Chapter(15f)), true)
            selectionResult = listOf(kept)
        }
        val first = runSuspend { host.fetchMangaUpdate(manga, listOf(kept), false, true) }
        assertEquals(900, first.chapters.single().memo[CHAPTER_LIST_LATEST_ID_MEMO]?.int)
        assertEquals(listOf(15), first.chapters.map { it.id })

        runSuspend { host.fetchMangaUpdate(manga, first.chapters, false, true) }
        assertEquals(listOf(15, 900), host.requestedKnownIds)
        assertEquals(2, host.chapterRequests)
    }

    @Test fun `latest raw upload checkpoint is ignored when full fetching is required`() {
        for (reason in listOf("disabled", "deduplication", "blacklist", "incomplete")) {
            val chapter = stored().apply {
                memo = buildJsonObject {
                    stored().memo.forEach { (key, value) -> put(key, value) }
                    put(CHAPTER_LIST_LATEST_ID_MEMO, 900)
                    if (reason == "incomplete") put(CHAPTER_LIST_COMPLETE_MEMO, false)
                }
            }
            val host = RefreshHarness().apply {
                preferences.faster = reason != "disabled"
                preferences.deduplicate = reason == "deduplication"
                if (reason == "blacklist") preferences.blacklist = setOf("hidden group")
                nextChapterList = ChapterList(listOf(Chapter(16f)), true)
            }
            runSuspend { host.fetchMangaUpdate(manga, listOf(chapter), false, true) }
            assertTrue(reason, host.requestedKnownIds.isEmpty())
        }
    }

    @Test fun `failed refresh cannot advance a saved raw upload checkpoint`() {
        val chapter = stored().apply {
            memo = buildJsonObject {
                stored().memo.forEach { (key, value) -> put(key, value) }
                put(CHAPTER_LIST_LATEST_ID_MEMO, 900)
            }
        }
        val originalMemo = chapter.memo
        val host = RefreshHarness().apply {
            nextChapterList = ChapterList(listOf(Chapter(16f, id = 1000)), false, "HTTP 503")
        }
        assertThrows(Exception::class.java) {
            runSuspend { host.fetchMangaUpdate(manga, listOf(chapter), false, true) }
        }
        assertSame(originalMemo, chapter.memo)
        assertEquals(900, chapter.memo[CHAPTER_LIST_LATEST_ID_MEMO]?.int)
    }
}
