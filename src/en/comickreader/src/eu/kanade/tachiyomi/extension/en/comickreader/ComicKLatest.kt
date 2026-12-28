package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.MangasPage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException

@Serializable
internal class ComicKUpdate(
    @SerialName("md_comics") val comic: ComicKTitle? = null,
    val lang: String? = null,
)

internal class ComicKLatest(private val request: suspend (HttpUrl) -> List<ComicKUpdate>) {
    private val lock = Mutex()
    private val seen = mutableSetOf<String>()
    private var feed: HttpUrl? = null
    private var lastPage = 0
    private var lastBatch = 0
    private var lastResult = MangasPage(emptyList(), false)

    suspend fun page(page: Int, maxRating: String, order: String, englishOnly: Boolean): MangasPage = lock.withLock {
        if (page !in 1..MAX_BATCH) return@withLock MangasPage(emptyList(), false)
        val allowed = allowedRatings(maxRating)
        val address = "https://api.comick.dev/chapter/".toHttpUrl().newBuilder().apply {
            addQueryParameter("media_type", "manga")
            allowed.forEach { addQueryParameter("content_rating", it) }
            addQueryParameter("order", if (order == "hot") "hot" else "new")
            if (englishOnly) addQueryParameter("lang", "en")
        }.build()

        // Always refresh page one. Only share the scroll position within the same feed.
        if (page > 1 && feed == address && page == lastPage) return@withLock lastResult
        val continuing = page > 1 && feed == address && page == lastPage + 1
        if (continuing && !lastResult.hasNextPage) return@withLock MangasPage(emptyList(), false)
        var batch = if (continuing) lastBatch + 1 else page
        val titles = withTimeoutOrNull(15_000L) {
            while (batch <= MAX_BATCH) {
                val rows = request(address.newBuilder().addQueryParameter("page", batch.toString()).build())
                if (rows.isEmpty()) break
                if (rows.none { it.comic != null }) throw IOException("ComicK returned updates without series information.")
                // ComicK groups uploads by series. A batch can contain just one title, and a
                // large upload can spill onto the next batch. Keep the first occurrence in site order.
                val fresh = rows.asSequence()
                    .filter { !englishOnly || it.lang == "en" }
                    .mapNotNull { it.comic }
                    .filter { it.isMangaSummary && it.contentRating in allowed }
                    .distinctBy { it.hid }
                    .filter { !continuing || it.hid !in seen }
                    .toList()
                if (fresh.isNotEmpty()) return@withTimeoutOrNull fresh
                batch++
            }
            emptyList()
        } ?: throw IOException("Timed out loading ComicK updates. Please refresh.")

        // Commit only after a successful request so a failed page can be retried.
        val result = MangasPage(titles.map { it.toManga(summary = true) }, titles.isNotEmpty() && batch < MAX_BATCH)
        if (!continuing) seen.clear()
        titles.mapTo(seen) { it.hid }
        feed = address
        lastPage = page
        lastBatch = batch
        lastResult = result
        result
    }

    private companion object {
        const val MAX_BATCH = 100
    }
}
