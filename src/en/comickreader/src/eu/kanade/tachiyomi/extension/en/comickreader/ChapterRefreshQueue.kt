package eu.kanade.tachiyomi.extension.en.comickreader

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import java.io.IOException
import kotlin.random.Random

internal class ChapterListStall(message: String) : IOException(message)

// Queue library work before opening a browser. Some readers never call the
// native request interceptor, so spacing only requests inside it is insufficient.
internal class ChapterRefreshQueue(
    private val now: () -> Long = System::nanoTime,
    private val gapMs: () -> Long = { Random.nextLong(2500L, 5000L) },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val browsers = Semaphore(2)
    private val starts = Mutex()
    private var nextStart: Long? = null

    private suspend fun <T> attempt(url: HttpUrl, load: suspend (HttpUrl) -> T): T {
        starts.withLock {
            val wait = nextStart?.let { it - now() } ?: 0L
            if (wait > 0) pause((wait + 999_999L) / 1_000_000L)
            nextStart = now() + gapMs() * 1_000_000L
        }
        return load(url)
    }

    suspend fun <T> load(preferred: HttpUrl, fetch: suspend (HttpUrl) -> T): T = browsers.withPermit {
        try {
            attempt(preferred, fetch)
        } catch (stall: ChapterListStall) {
            val mirror = when (preferred.host) {
                "comix.li" -> "comix.ws"
                "comix.ws" -> "comix.li"
                else -> throw stall
            }
            // A new browser gets its own deadline and rechecks the saved page boundary.
            attempt(preferred.newBuilder().host(mirror).build(), fetch)
        }
    }
}
