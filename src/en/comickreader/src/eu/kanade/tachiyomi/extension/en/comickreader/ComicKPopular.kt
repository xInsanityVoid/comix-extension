package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.MangasPage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.concurrent.TimeUnit

// ComicK returns one weekly chart without pagination. Keep one snapshot across page requests.
internal class ComicKPopular(
    private val request: suspend (HttpUrl) -> List<ComicKTitle>,
    private val now: () -> Long = System::nanoTime,
) {
    private val lock = Mutex()
    private var snapshot: List<ComicKTitle> = emptyList()
    private var fetchedAt = 0L
    private var lastUrl: HttpUrl? = null

    suspend fun page(page: Int, maxRating: String, publicChart: Boolean): MangasPage {
        val allowed = allowedRatings(maxRating)
        val address = "https://api.comick.dev/top".toHttpUrl().newBuilder()
            .addQueryParameter("day", "7")
            .addQueryParameter("type", "trending")
            .addQueryParameter("media_type", "manga")
            .apply {
                if (!publicChart && "erotica" in allowed) addQueryParameter("accept_mature_content", "true")
            }.build()
        val chart = lock.withLock {
            if (lastUrl != address || now() - fetchedAt >= TimeUnit.MINUTES.toNanos(10)) {
                val rows = request(address)
                if (rows.isEmpty()) throw IOException("ComicK returned an empty seven-day chart")
                snapshot = rows
                lastUrl = address
                fetchedAt = now()
            }
            snapshot
        }
        val titles = chart.filter {
            it.isMangaSummary && it.contentRating in allowed &&
                (!publicChart || (it.contentRating == "safe" && it.violenceRating == "none"))
        }.distinctBy { it.hid }
        val start = (page - 1) * PAGE_SIZE
        val rows = titles.drop(start).take(PAGE_SIZE).map { it.toManga(summary = true) }
        return MangasPage(rows, start + rows.size < titles.size)
    }
}
