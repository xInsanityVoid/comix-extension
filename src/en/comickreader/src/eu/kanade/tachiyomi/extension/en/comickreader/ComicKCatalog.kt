package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

private const val SLUG = "comicKSlug"
private const val MATCH_INFO = "comicKMatchInfo"
private const val FULL_DETAILS = "comicKFullDetails"
private const val READER = "comicKComixId"
private const val NO_RELEASES = "No readable English releases found yet. Refresh later or try Global Search.\n\n"
private const val PARTIAL_CHECK = "Some reading sites did not respond. Refresh to check for English releases.\n\n"
internal const val PAGE_SIZE = 25
private val readerId = Regex("[a-z0-9]+")
private val ratings = listOf("safe", "suggestive", "erotica", "pornographic")

internal fun allowedRatings(maxRating: String) = when (maxRating) {
    "", "pornographic" -> ratings
    else -> ratings.take((ratings.indexOf(maxRating) + 1).coerceAtLeast(1))
}

internal class ComicKCatalog(
    maxRating: String,
    private val request: suspend (HttpUrl) -> List<ComicKTitle>,
    private val searchReader: suspend (String) -> List<Manga>,
    private val readChapters: suspend (SManga, List<SChapter>) -> List<SChapter>,
    private val providers: List<ChapterProvider> = emptyList(),
    private val verifyLatest: suspend (SChapter) -> Boolean = { true },
    private val useComix: Boolean = true,
    private val requestDetails: suspend (HttpUrl) -> ComicKDetails? = { null },
) {
    private val allowed = allowedRatings(maxRating)

    private suspend fun search(
        query: String,
        page: Int = 1,
        latest: Boolean = false,
        filters: FilterList = FilterList(),
        label: Pair<String, List<String>>? = null,
    ): List<ComicKTitle> {
        val url = "https://api.comick.dev/v1.0/search".toHttpUrl().newBuilder().apply {
            addQueryParameter("media_type", "manga")
            addQueryParameter("limit", PAGE_SIZE.toString())
            addQueryParameter("page", page.toString())
            if (query.isNotEmpty()) {
                addQueryParameter("q", query)
            } else {
                addQueryParameter("sort", if (latest) "uploaded" else "user_follow_count")
            }
            allowed.forEach { addQueryParameter("content_rating", it) }
            ComicKFilters.apply(this, filters, allowed, label)
        }.build()
        return request(url)
    }

    suspend fun browse(page: Int, query: String = "", latest: Boolean = false, filters: FilterList = FilterList()): MangasPage {
        // Only user searches can be tag selections. Internal title lookups always use q.
        val label = ComicKFilters.label(query)
        val keyword = when {
            label != null -> ""
            query.startsWith("title:", ignoreCase = true) -> query.substringAfter(':').trim()
            else -> query
        }
        if (page > 50 || (keyword.isNotEmpty() && page > 1)) return MangasPage(emptyList(), false)
        val rows = search(keyword, page, latest, filters, label)
        val titles = rows.filter { it.isManga && it.contentRating in allowed }.distinctBy { it.hid }
        return MangasPage(titles.map { it.toManga() }, keyword.isEmpty() && page < 50 && rows.size >= PAGE_SIZE)
    }

    private suspend fun metadata(manga: SManga): ComicKDetails? {
        val hid = manga.url.removePrefix("/comic/")
        val slug = (manga.memo[SLUG] as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) ?: hid
        val url = "https://api.comick.dev/v1.0/comic".toHttpUrl().newBuilder()
            .addPathSegment(slug).addPathSegment("").build()
        val details = try {
            requestDetails(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return details?.takeIf { it.comic.hid == hid && it.comic.isManga && it.comic.contentRating in allowed }
    }

    suspend fun byUrl(url: HttpUrl): SManga? {
        if (url.host != "comick.dev" || url.pathSegments.firstOrNull() != "comic") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        return search(slug).singleOrNull { it.isManga && it.slug == slug && it.contentRating in allowed }?.toManga()
    }

    private suspend fun lookup(manga: SManga): ComicKTitle {
        val hid = manga.url.removePrefix("/comic/")
        val slug = (manga.memo[SLUG] as? JsonPrimitive)?.content
        for (term in listOfNotNull(manga.title, slug).distinct().filter(String::isNotBlank)) {
            search(term).firstOrNull { it.isManga && it.hid == hid && it.contentRating in allowed }?.let { return it }
        }
        throw Exception("ComicK could not find this title. Check the content rating setting or refresh the series.")
    }

    private suspend fun match(title: ComicKTitle): String? {
        for (name in title.comixQueries) {
            title.match(searchReader(name))?.let { return it }
        }
        return null
    }

    suspend fun update(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean): SMangaUpdate {
        val savedId = (manga.memo[READER] as? JsonPrimitive)?.content?.takeIf { readerId.matches(it) }
        // The app can replace the manga memo with a fresh search result. Existing chapters
        // still identify the reader, so library updates need no second title search.
        val chapterIds = chapters.mapNotNull {
            it.url.takeIf { path -> path.startsWith("title/") }?.substringAfter("title/")
                ?.substringBefore('/')?.substringBefore('-')?.takeIf(readerId::matches)
        }.toSet()
        if (useComix && (chapterIds.size > 1 || (savedId != null && chapterIds.isNotEmpty() && savedId !in chapterIds))) {
            throw Exception("Saved chapters belong to different COMIX titles. Check this series before refreshing.")
        }
        val existing = savedId ?: chapterIds.singleOrNull()
        val cached = manga.memo[MATCH_INFO]?.let { data ->
            runCatching { Json.decodeFromJsonElement<ComicKTitle>(data) }.getOrNull()
                ?.takeIf { manga.url == "/comic/" + it.hid && it.contentRating in allowed }
        }
        // A reader can retry an older, format-only listing with just the chapter flag.
        val sparse = fetchChapters && chapters.isEmpty() && manga.memo[FULL_DETAILS] != JsonPrimitive(true) &&
            (manga.genre.isNullOrBlank() || manga.genre?.lowercase() in setOf("manga", "manhwa", "manhua"))
        val metadata = if (fetchDetails || sparse) metadata(manga) else null
        val details = metadata?.comic ?: if (fetchDetails) {
            try {
                lookup(manga)
            } catch (error: IOException) {
                // A temporary catalog outage need not block known reader URLs.
                if (!fetchChapters || cached == null) throw error
                null
            }
        } else {
            null
        }
        val entry = when {
            details != null -> details.matchInfo(cached)
            !fetchChapters -> null
            cached != null -> cached
            existing == null || providers.isNotEmpty() -> lookup(manga)
            else -> null
        }
        val updated = details?.toManga(metadata, entry) ?: manga
        // A failed detail request can still return a valid search row without credits or community tags.
        if (details != null && metadata == null && manga.memo[FULL_DETAILS] == JsonPrimitive(true)) {
            updated.genre = manga.genre ?: updated.genre
            updated.author = manga.author
            updated.artist = manga.artist
            updated.memo = JsonObject(updated.memo + (FULL_DETAILS to JsonPrimitive(true)))
        }
        var id = existing
        val result = if (fetchChapters) {
            if (!useComix && providers.isEmpty()) throw Exception("Enable at least one reading site in ComicK settings.")
            val saved = chapters.groupBy { it.providerKey() }
            val savedComix = if (saved.keys.all { it == "title" }) chapters else saved["title"].orEmpty()
            // Each site can succeed on its own. A slow or missing COMIX title never
            // decides whether the other readers are queried.
            val results = coroutineScope {
                val jobs = providers.associateWith { provider ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        attempt {
                            val rows = withTimeoutOrNull(15_000L) {
                                provider.chapters(checkNotNull(entry), saved[provider.key].orEmpty())
                            } ?: throw IOException("Timed out waiting for " + provider.label)
                            check(rows.all { it.providerKey() == provider.key }) { "Invalid chapter URL from " + provider.label }
                            rows
                        }
                    }
                }
                val all = linkedMapOf<String, Result<List<SChapter>>>()
                if (useComix) {
                    all["title"] = attempt {
                        val matched = existing ?: withTimeoutOrNull(15_000L) { match(checkNotNull(entry)).orEmpty() }
                            ?: throw IOException("Timed out searching COMIX")
                        if (matched.isEmpty()) return@attempt emptyList()
                        val reader = SManga.create().apply { url = "/" + matched }
                        readChapters(reader, savedComix).also { if (it.isNotEmpty()) id = matched }
                    }
                }
                jobs.forEach { (provider, job) -> all[provider.key] = job.await() }
                all
            }
            // A KOMA listing may be published before its images exist. Retry it on
            // later refreshes without removing the same number from any other site.
            results["koma"]?.getOrNull()?.let { rows ->
                val latest = rows.maxByOrNull { it.chapter_number }
                val comixMax = (results["title"]?.getOrNull() ?: savedComix).maxOfOrNull { it.chapter_number } ?: -1f
                if (latest != null && latest.chapter_number > comixMax && saved["koma"].orEmpty().none { it.url == latest.url }) {
                    val checked = attempt {
                        if (verifyLatest(latest)) rows else rows.filterNot { it.url == latest.url }
                    }
                    if (checked.isSuccess) results["koma"] = checked
                }
            }
            if (results.values.all { it.getOrNull().isNullOrEmpty() }) {
                val failure = results.values.firstNotNullOfOrNull { it.exceptionOrNull() }
                if (results.size == 1 && failure != null) throw failure
                val checked = results.keys.joinToString { key ->
                    providers.firstOrNull { it.key == key }?.label ?: "COMIX"
                }
                if (results.values.all { it.isFailure }) {
                    throw IOException("Could not load chapters from $checked. Check your connection and retry.", failure)
                }
                // Tachimanga saves a combined update only after this method returns.
                // A first lookup with no releases must still deliver the title's tags and credits.
                val previous = updated.description.orEmpty()
                val retry = previous.startsWith(NO_RELEASES) || previous.startsWith(PARTIAL_CHECK)
                if ((details == null && !retry) || chapters.isNotEmpty() || existing != null) {
                    throw IOException("No readable English chapters found on $checked. Try Global Search.", failure)
                }
                val notice = if (failure == null) NO_RELEASES else PARTIAL_CHECK
                updated.description = notice + previous.removePrefix(NO_RELEASES).removePrefix(PARTIAL_CHECK)
            } else {
                updated.description = updated.description?.removePrefix(NO_RELEASES)?.removePrefix(PARTIAL_CHECK)
            }
            results.flatMap { (key, result) ->
                // Keep saved editions during outages. Filter overlap by stable URL only.
                val site = providers.firstOrNull { it.key == key }?.label ?: "COMIX"
                val releases = result.getOrNull()?.takeIf { it.isNotEmpty() } ?: saved[key].orEmpty()
                releases.onEach { it.labelRelease(site) }
            }.distinctBy { it.url }.sortedByDescending { it.chapter_number }
        } else {
            chapters
        }
        val readerId = id
        if (readerId != null || entry != null) {
            updated.memo = buildJsonObject {
                updated.memo.forEach { (key, value) -> put(key, value) }
                if (readerId != null) put(READER, readerId)
                if (entry != null && MATCH_INFO !in updated.memo) {
                    entry.toManga().memo.forEach { (key, value) -> put(key, value) }
                }
            }
        }
        return SMangaUpdate(updated, result)
    }

    private suspend fun attempt(fetch: suspend () -> List<SChapter>): Result<List<SChapter>> = try {
        Result.success(fetch())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    companion object {
        fun webUrl(manga: SManga): String {
            val slug = (manga.memo[SLUG] as? JsonPrimitive)?.content ?: manga.url.substringAfterLast('/')
            return "https://comick.dev/comic".toHttpUrl().newBuilder().addPathSegment(slug).build().toString()
        }
    }
}

@Serializable
internal class ComicKTitle(
    val hid: String,
    val slug: String,
    private val title: String,
    @SerialName("media_type") private val mediaType: String? = null,
    @SerialName("content_rating") val contentRating: String? = null,
    @SerialName("last_chapter") private val lastChapter: JsonPrimitive? = null,
    @SerialName("external_ids") val externalIds: Map<String, String?>? = null,
    @SerialName("md_titles") private val titles: List<Alias>? = null,
    @SerialName("md_covers") private val covers: List<Cover>? = null,
    private val desc: String? = null,
    private val country: String? = null,
    val year: Int? = null,
    private val status: Int? = null,
    private val genres: List<Int>? = null,
    private val demographic: Int? = null,
    @SerialName("violence_rating") val violenceRating: String? = null,
    @SerialName("md_comic_md_genres") private val genreLinks: List<ComicKGenreLink>? = null,
    @SerialName("mu_comic_categories") private val categories: List<ComicKCategory>? = null,
    private val links: JsonObject? = null,
) {
    @Serializable
    class Alias(val title: String, val lang: String? = null, @SerialName("is_default") val preferred: Boolean = false)

    @Serializable
    class Cover(val b2key: String? = null)

    val isManga get() = mediaType == "manga" && hid.isNotBlank() && title.isNotBlank()

    // The manga chart omits media_type, country, aliases and external IDs.
    val isChartTitle get() = (mediaType == null || mediaType == "manga") && hid.isNotBlank() && slug.isNotBlank() && title.isNotBlank()

    val trackerIds: Map<String, String?>
        get() = externalIds.orEmpty().filterValues { !it.isNullOrBlank() } + links?.let { source ->
            trackerKeys.mapNotNull { (short, full) ->
                (source[short] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content?.let { full to it }
            }.toMap()
        }.orEmpty()

    val displayTitle: String
        get() = titles?.firstOrNull { it.lang == "en" && it.preferred }?.title
            ?: titles?.firstOrNull { it.lang == "en" }?.title ?: title

    val originalNames: List<String>
        get() = titles.orEmpty().filter { it.lang in originalLanguages }.map { it.title }

    val searchNames: List<String>
        get() = (listOf(displayTitle, title) + titles.orEmpty().filter { it.lang == "en" }.map { it.title })
            .filter(String::isNotBlank).distinctBy { it.normalizedTitle() }

    val comixQueries: List<String>
        get() {
            val english = titles.orEmpty().filter { it.lang == "en" }.map { it.title }
            val preferred = (listOf(displayTitle) + english)
                .filter(String::isNotBlank).distinctBy { it.normalizedTitle() }.take(2)
            return (preferred + title).distinctBy { it.normalizedTitle() }
        }

    val format: String?
        get() = when (country) {
            "kr" -> "manhwa"
            "jp" -> "manga"
            "cn", "tw" -> "manhua"
            else -> null
        }

    // Search and the detail document sometimes carry different aliases or tracker links.
    // Use the same compact identity for the first lookup and subsequent chapter refreshes.
    fun matchInfo(cached: ComicKTitle? = null): ComicKTitle {
        val aliases = (titles.orEmpty() + cached?.titles.orEmpty())
            .filter { it.lang == "en" || it.lang in originalLanguages }
            .distinctBy { it.lang to it.title }
        return ComicKTitle(
            hid, slug, title, mediaType, contentRating,
            externalIds = cached?.trackerIds.orEmpty() + trackerIds,
            titles = aliases, country = country ?: cached?.country, year = year ?: cached?.year,
        )
    }

    fun toManga(
        metadata: ComicKDetails? = null,
        identity: ComicKTitle? = null,
        chart: Boolean = false,
    ) = SManga.create().apply {
        url = "/comic/" + hid
        title = displayTitle
        memo = buildJsonObject {
            put(SLUG, slug)
            if (metadata != null) put(FULL_DETAILS, true)
            if (chart || !isManga) return@buildJsonObject
            put(MATCH_INFO, Json.encodeToJsonElement(identity ?: matchInfo()))
        }
        thumbnail_url = covers?.firstOrNull()?.b2key?.takeIf { it.isNotBlank() }?.let {
            "https://meo.comick.pictures".toHttpUrl().newBuilder().addPathSegment(it).build().toString()
        }
        status = when (this@ComicKTitle.status) {
            1 -> SManga.ONGOING
            2 -> SManga.COMPLETED
            3 -> SManga.CANCELLED
            4 -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }
        genre = buildList {
            format?.let { add(it.replaceFirstChar(Char::uppercase)) }
            (metadata?.demographic?.takeIf(String::isNotBlank) ?: ComicKFilters.demographics[demographic])?.let(::add)
            val named = genreLinks.orEmpty().mapNotNull { it.mangaName() }
            addAll(named.ifEmpty { ComicKFilters.labels(genres.orEmpty()) })
            addAll(categories.orEmpty().mapNotNull { it.label() })
        }.map(String::trim).filter(String::isNotEmpty).distinctBy(String::lowercase)
            .joinToString(", ").ifEmpty { null }
        author = metadata?.authorNames
        artist = metadata?.artistNames
        description = buildString {
            lastChapter?.content?.takeIf { (it.toDoubleOrNull() ?: 0.0) > 0 }?.let {
                append("ComicK lists chapter ").append(it.removeSuffix(".0")).append(". ")
            }
            append("Each English release lists its reading site. Check ComicK settings to choose sites.")
            desc?.takeIf(String::isNotBlank)?.let { append("\n\n").append(it) }
        }
    }

    fun match(candidates: List<Manga>): String? {
        val strong = mutableSetOf<String>()
        val byName = mutableSetOf<String>()
        val names = searchNames.map { it.normalizedTitle() }.filter(String::isNotEmpty).toSet()
        val originals = originalNames.map { it.normalizedTitle() }.filter(String::isNotEmpty).toSet()
        val ids = trackerIds
        for (candidate in candidates) {
            if (!readerId.matches(candidate.hid) || candidate.hasChapters == false) continue
            val shared = candidate.links.orEmpty().mapNotNull { (key, link) ->
                val external = trackerKeys[key]?.let { ids[it] } ?: return@mapNotNull null
                val path = link?.toHttpUrlOrNull()?.pathSegments ?: return@mapNotNull null
                val actual = path.getOrNull(if (key == "mb") 0 else 1)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                external == actual
            }
            if (shared.isNotEmpty()) {
                if (shared.all { it }) strong.add(candidate.hid)
                continue
            }
            if (year != null && candidate.year != null && year != candidate.year) continue
            val aliases = (listOf(candidate.title) + candidate.altTitles).map { it.normalizedTitle() }.toSet()
            val common = aliases.intersect(names)
            if (common.isEmpty()) continue
            // COMIX can omit the year and mislabel the origin of new titles. Require
            // a second independent name, in the original language if formats disagree.
            val sameFormat = format != null && format == candidate.type
            val corroborated = aliases.any { original -> original in originals && common.any { it != original } }
            val sameYear = year != null && year == candidate.year
            if (corroborated || (sameFormat && (sameYear || common.size >= 2))) {
                byName.add(candidate.hid)
            }
        }
        if (strong.size > 1 || (strong.isEmpty() && byName.size > 1)) {
            throw Exception("Multiple COMIX series match " + displayTitle + ". Use Global Search to choose one.")
        }
        return strong.singleOrNull() ?: byName.singleOrNull()
    }

    companion object {
        private val originalLanguages = setOf("ko", "ja", "zh")
        private val trackerKeys = mapOf("al" to "anilist", "mal" to "myanimelist", "mu" to "mangaupdates", "mb" to "mangabaka")
        private fun String.normalizedTitle() = lowercase().filter(Char::isLetterOrDigit)
    }
}
