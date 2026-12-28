package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.MangasPage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

@Serializable
internal class ComicKUpdate(
    @SerialName("md_comics") val comic: ComicKTitle? = null,
    val lang: String? = null,
    @SerialName("last_at") private val lastAt: String? = null,
    @SerialName("created_at") private val createdAt: String? = null,
    private val chap: JsonPrimitive? = null,
    private val count: Int? = null,
) {
    // Reuploads have a creation time but no last_at, even for another version of
    // the highest chapter. A grouped release may display a lower number than its last chapter.
    val advancesSeries: Boolean
        get() {
            if (lastAt.isNullOrBlank() || lastAt != createdAt) return false
            val number = chap?.content?.toDoubleOrNull()
            val highest = comic?.latestNumber
            return (count ?: 1) > 1 || number == null || highest == null || number >= highest
        }
}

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
        val advancesOnly = order != "uploads" && order != "hot"
        val requireEnglish = advancesOnly || englishOnly
        val address = "https://api.comick.dev/chapter/".toHttpUrl().newBuilder().apply {
            addQueryParameter("media_type", "manga")
            allowed.forEach { addQueryParameter("content_rating", it) }
            addQueryParameter("order", if (order == "hot") "hot" else "new")
            if (requireEnglish) addQueryParameter("lang", "en")
            // Request ComicK's larger batch because most uploads may be older chapters.
            if (advancesOnly) addQueryParameter("device-memory", "8")
        }.build()

        // Always refresh page one. Only share the scroll position within the same feed.
        if (page > 1 && feed == address && page == lastPage) return@withLock lastResult
        val continuing = page > 1 && feed == address && page == lastPage + 1
        if (continuing && !lastResult.hasNextPage) return@withLock MangasPage(emptyList(), false)
        var batch = if (continuing) lastBatch else page - 1
        val titles = linkedMapOf<String, ComicKTitle>()
        val start = batch
        var exhausted = false
        val completed = withTimeoutOrNull(15_000L) {
            while (batch < MAX_BATCH) {
                val url = address.newBuilder().addQueryParameter("page", (batch + 1).toString()).build()
                val rows = try {
                    request(url)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A later batch is optional. Leave it for the next scroll if it fails.
                    if (titles.isEmpty()) throw error
                    break
                }
                if (rows.isEmpty()) {
                    exhausted = true
                    break
                }
                if (rows.none { it.comic != null }) throw IOException("ComicK returned updates without series information.")
                batch++
                // ComicK groups uploads by series. A batch can contain just one title, and a
                // large upload can spill onto the next batch. Keep the first occurrence in site order.
                rows.asSequence()
                    .filter { !requireEnglish || it.lang == "en" }
                    .filter { !advancesOnly || it.advancesSeries }
                    .mapNotNull { it.comic }
                    .filter { it.isMangaSummary && it.contentRating in allowed }
                    .filter { !continuing || it.hid !in seen }
                    .forEach { titles.putIfAbsent(it.hid, it) }
                // Fill a short first screen without fetching a history for every title.
                if (titles.isNotEmpty() && (!advancesOnly || titles.size >= MIN_TITLES || batch - start >= PREFETCH_LIMIT)) break
            }
        }
        if (completed == null && titles.isEmpty()) throw IOException("Timed out loading ComicK updates. Please refresh.")

        // Commit only after a successful request so a failed page can be retried.
        val result = MangasPage(titles.values.map { it.toManga(summary = true) }, !exhausted && batch < MAX_BATCH)
        if (!continuing) seen.clear()
        seen.addAll(titles.keys)
        feed = address
        lastPage = page
        lastBatch = batch
        lastResult = result
        result
    }

    private companion object {
        const val MAX_BATCH = 100
        const val MIN_TITLES = 12
        const val PREFETCH_LIMIT = 3
    }
}
