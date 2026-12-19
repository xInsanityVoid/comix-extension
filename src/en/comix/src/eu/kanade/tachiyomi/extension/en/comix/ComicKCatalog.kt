package eu.kanade.tachiyomi.extension.en.comix

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val SLUG = "comicKSlug"
private const val READER = "comicKComixId"
private const val PAGE_SIZE = 25
private val readerId = Regex("[a-z0-9]+")
private val ratings = listOf("safe", "suggestive", "erotica", "pornographic")

internal class ComicKCatalog(
    maxRating: String,
    private val request: suspend (HttpUrl) -> List<ComicKTitle>,
    private val searchReader: suspend (String) -> List<Manga>,
    private val readChapters: suspend (SManga, List<SChapter>) -> List<SChapter>,
) {
    private val allowed = when (maxRating) {
        "", "pornographic" -> ratings
        else -> ratings.take((ratings.indexOf(maxRating) + 1).coerceAtLeast(1))
    }

    private suspend fun search(query: String, page: Int = 1, latest: Boolean = false): List<ComicKTitle> {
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
        }.build()
        return request(url)
    }

    suspend fun browse(page: Int, query: String = "", latest: Boolean = false): MangasPage {
        if (query.isNotEmpty() && page > 1) return MangasPage(emptyList(), false)
        val rows = search(query, page, latest)
        val titles = rows.filter { it.isManga && it.contentRating in allowed }.distinctBy { it.hid }
        return MangasPage(titles.map { it.toManga() }, query.isEmpty() && rows.size >= PAGE_SIZE)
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

    private suspend fun match(title: ComicKTitle): String {
        for (name in title.searchNames.take(2)) {
            title.match(searchReader(name))?.let { return it }
        }
        throw Exception("No matching COMIX chapters found for " + title.displayTitle + ". Try Global Search.")
    }

    suspend fun update(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean): SMangaUpdate {
        val savedId = (manga.memo[READER] as? JsonPrimitive)?.content?.takeIf { readerId.matches(it) }
        // The app can replace the manga memo with a fresh search result. Existing chapters
        // still identify the reader, so library updates need no second title search.
        val chapterIds = chapters.mapNotNull {
            it.url.takeIf { path -> path.startsWith("title/") }?.substringAfter("title/")
                ?.substringBefore('/')?.substringBefore('-')?.takeIf(readerId::matches)
        }.toSet()
        if (chapterIds.size > 1 || (savedId != null && chapterIds.isNotEmpty() && savedId !in chapterIds)) {
            throw Exception("Saved chapters belong to different COMIX titles. Check this series before refreshing.")
        }
        val existing = savedId ?: chapterIds.singleOrNull()
        val entry = if (fetchDetails || existing == null) lookup(manga) else null
        val id = existing ?: if (fetchChapters) match(checkNotNull(entry)) else null
        val result = if (fetchChapters) {
            val reader = SManga.create().apply { url = "/" + checkNotNull(id) }
            readChapters(reader, chapters)
        } else {
            chapters
        }
        val updated = if (fetchDetails) checkNotNull(entry).toManga() else manga
        if (id != null && (savedId != id || fetchDetails)) {
            updated.memo = buildJsonObject {
                updated.memo.forEach { (key, value) -> put(key, value) }
                put(READER, id)
            }
        }
        return SMangaUpdate(updated, result)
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
    @SerialName("external_ids") private val externalIds: Map<String, String?>? = null,
    @SerialName("md_titles") private val titles: List<Alias>? = null,
    @SerialName("md_covers") private val covers: List<Cover>? = null,
    private val desc: String? = null,
    private val country: String? = null,
    private val year: Int? = null,
    private val status: Int? = null,
) {
    @Serializable
    class Alias(val title: String, val lang: String? = null, @SerialName("is_default") val preferred: Boolean = false)

    @Serializable
    class Cover(val b2key: String? = null)

    val isManga get() = mediaType == "manga" && hid.isNotBlank() && title.isNotBlank()

    val displayTitle: String
        get() = titles?.firstOrNull { it.lang == "en" && it.preferred }?.title
            ?: titles?.firstOrNull { it.lang == "en" }?.title ?: title

    val searchNames: List<String>
        get() = (listOf(displayTitle, title) + titles.orEmpty().filter { it.lang == "en" }.map { it.title })
            .filter(String::isNotBlank).distinctBy { it.normalizedTitle() }

    private val format: String?
        get() = when (country) {
            "kr" -> "manhwa"
            "jp" -> "manga"
            "cn", "tw" -> "manhua"
            else -> null
        }

    fun toManga() = SManga.create().apply {
        url = "/comic/" + hid
        title = displayTitle
        memo = buildJsonObject { put(SLUG, slug) }
        thumbnail_url = covers?.firstOrNull()?.b2key?.takeIf { it.isNotBlank() }?.let {
            "https://meo.comick.pictures".toHttpUrl().newBuilder().addPathSegment(it).build().toString()
        }
        status = when (this@ComicKTitle.status) {
            1 -> SManga.ONGOING
            2 -> SManga.COMPLETED
            3 -> SManga.ON_HIATUS
            4 -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
        genre = format?.replaceFirstChar { it.uppercase() }
        description = buildString {
            lastChapter?.content?.takeIf { (it.toDoubleOrNull() ?: 0.0) > 0 }?.let {
                append("ComicK lists chapter ").append(it.removeSuffix(".0")).append(". ")
            }
            append("Readable chapters come from COMIX.")
            desc?.takeIf(String::isNotBlank)?.let { append("\n\n").append(it) }
        }
    }

    fun match(candidates: List<Manga>): String? {
        val strong = mutableSetOf<String>()
        val byName = mutableSetOf<String>()
        val names = searchNames.map { it.normalizedTitle() }.filter(String::isNotEmpty).toSet()
        for (candidate in candidates) {
            if (!readerId.matches(candidate.hid) || candidate.hasChapters == false) continue
            val shared = candidate.links.orEmpty().mapNotNull { (key, link) ->
                val external = trackerKeys[key]?.let { externalIds?.get(it) }?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val path = link?.toHttpUrlOrNull()?.pathSegments ?: return@mapNotNull null
                val actual = path.getOrNull(if (key == "mb") 0 else 1)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                external == actual
            }
            if (shared.isNotEmpty()) {
                if (shared.all { it }) strong.add(candidate.hid)
                continue
            }
            if (year == null || year != candidate.year || format != candidate.type) continue
            if ((listOf(candidate.title) + candidate.altTitles).any { it.normalizedTitle() in names }) {
                byName.add(candidate.hid)
            }
        }
        if (strong.size > 1 || (strong.isEmpty() && byName.size > 1)) {
            throw Exception("Multiple COMIX series match " + displayTitle + ". Use Global Search to choose one.")
        }
        return strong.singleOrNull() ?: byName.singleOrNull()
    }

    companion object {
        private val trackerKeys = mapOf("al" to "anilist", "mal" to "myanimelist", "mu" to "mangaupdates", "mb" to "mangabaka")
        private fun String.normalizedTitle() = lowercase().filter(Char::isLetterOrDigit)
    }
}
