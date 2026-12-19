package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.time.Instant

internal class MangaDex(private val get: suspend (HttpUrl) -> JsonObject) : ChapterProvider {
    override val key = "mangadex"
    override val label = "MangaDex"

    override suspend fun chapters(title: ComicKTitle, saved: List<SChapter>): List<SChapter> {
        val savedIds = saved.map { ids(it).first }.toSet()
        val linked = title.externalIds?.get(key)?.takeIf(uuid::matches)
        check(savedIds.size <= 1 && (linked == null || savedIds.isEmpty() || linked in savedIds)) {
            "Saved MangaDex chapters belong to a different series"
        }
        val manga = linked ?: savedIds.singleOrNull() ?: lookup(title) ?: return emptyList()
        val feed = "$API/manga/$manga/feed".toHttpUrl().newBuilder()
            .addQueryParameter("translatedLanguage[]", "en")
            .addQueryParameter("includes[]", "scanlation_group")
            .addQueryParameter("order[chapter]", "desc")
            .addQueryParameter("order[publishAt]", "desc")
            .addQueryParameter("limit", "500")
            .ratings(title)
        val chapters = mutableListOf<SChapter>()
        val seen = mutableSetOf<String>()
        do {
            val url = feed.setQueryParameter("offset", seen.size.toString()).build()
            val page = get(url).parseAs<Feed>()
            check(page.offset == seen.size && (page.data.isNotEmpty() || seen.size == page.total)) {
                "Incomplete MangaDex chapter list"
            }
            for (release in page.data) {
                check(uuid.matches(release.id) && seen.add(release.id)) { "Invalid or repeated MangaDex chapter" }
                release.chapter(manga)?.let(chapters::add)
            }
        } while (seen.size < page.total)
        return chapters
    }

    private suspend fun lookup(title: ComicKTitle): String? {
        val names = (title.searchNames + title.originalNames).map { it.normalized() }.filter(String::isNotEmpty).toSet()
        val slugName = title.slug.replace(prefix, "").replace('-', ' ')
        val terms = (title.searchNames + slugName).filter(String::isNotBlank).distinctBy { it.normalized() }
        val byName = mutableSetOf<String>()
        for (term in terms.take(2)) {
            val url = "$API/manga".toHttpUrl().newBuilder()
                .addQueryParameter("title", term)
                .addQueryParameter("limit", "20")
                .ratings(title)
                .build()
            val candidates = get(url).parseAs<Search>().data
            val strong = mutableSetOf<String>()
            for (candidate in candidates) {
                if (!uuid.matches(candidate.id)) continue
                val info = candidate.attributes
                val shared = trackers.mapNotNull { (remote, local) ->
                    val a = info.links?.get(remote)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    val b = title.externalIds?.get(local)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    a == b
                }
                if (shared.isNotEmpty()) {
                    if (shared.all { it }) strong += candidate.id
                    continue
                }
                if (title.year == null || title.year != info.year || title.format == null || title.format != info.format) continue
                val alternatives = info.title.values + info.altTitles.flatMap { it.values }
                if (alternatives.any { it.normalized() in names }) byName += candidate.id
            }
            if (strong.isNotEmpty()) return strong.singleOrNull()
        }
        return byName.singleOrNull()
    }

    private fun HttpUrl.Builder.ratings(title: ComicKTitle) = apply {
        // The API excludes explicit titles by default. Only request those for a matching catalog entry.
        if (title.contentRating == "pornographic") addQueryParameter("contentRating[]", "pornographic")
    }

    override fun webUrl(chapter: SChapter) = "https://mangadex.org/chapter/" + ids(chapter).second

    override suspend fun pages(chapter: SChapter): List<Page> {
        val id = ids(chapter).second
        val server = get("$API/at-home/server/$id?forcePort443=true".toHttpUrl()).parseAs<Server>()
        val base = server.baseUrl.toHttpUrl()
        check(base.isHttps && (base.host.endsWith(".mangadex.network") || base.host.endsWith(".mangadex.org"))) {
            "Unrecognized MangaDex image server"
        }
        val directory = base.newBuilder().addPathSegment("data").addPathSegment(server.chapter.hash).build()
        return server.chapter.data.mapIndexed { index, file ->
            Page(index, imageUrl = directory.newBuilder().addPathSegment(file).build().toString())
        }
    }

    private fun ids(chapter: SChapter): Pair<String, String> {
        val parts = chapter.url.split('/')
        require(parts.size == 3 && parts[0] == key && uuid.matches(parts[1]) && uuid.matches(parts[2])) {
            "Invalid MangaDex chapter link"
        }
        return parts[1] to parts[2]
    }

    private fun String.normalized() = lowercase().filter(Char::isLetterOrDigit)

    @Serializable
    private class Search(val data: List<Candidate>)

    @Serializable
    private class Candidate(val id: String, val attributes: Series)

    @Serializable
    private class Series(
        val title: Map<String, String>,
        val altTitles: List<Map<String, String>> = emptyList(),
        val links: Map<String, String?>? = null,
        val year: Int? = null,
        private val originalLanguage: String? = null,
    ) {
        val format: String?
            get() = when (originalLanguage) {
                "ko" -> "manhwa"
                "ja" -> "manga"
                "zh", "zh-hk" -> "manhua"
                else -> null
            }
    }

    @Serializable
    private class Feed(val data: List<Release>, val offset: Int, val total: Int)

    @Serializable
    private class Release(val id: String, private val attributes: Details, private val relationships: List<Relation>) {
        fun chapter(manga: String): SChapter? {
            val info = attributes
            if (info.translatedLanguage != "en" || info.isUnavailable || info.pages <= 0 || !info.externalUrl.isNullOrBlank()) return null
            check(relationships.none { it.type == "manga" && it.id != manga }) { "MangaDex returned a chapter from another series" }
            val groups = relationships.filter { it.type == "scanlation_group" }
                .mapNotNull { it.attributes?.name?.takeIf(String::isNotBlank) }.distinct()
            val number = info.chapter?.takeIf(String::isNotBlank)
            val subtitle = info.title?.takeIf(String::isNotBlank)
            return SChapter.create().apply {
                url = "mangadex/$manga/${this@Release.id}"
                name = listOfNotNull(number?.let { "Chapter $it" }, subtitle).joinToString(" - ").ifBlank { "Unnumbered chapter" }
                chapter_number = number?.toFloatOrNull() ?: -1f
                scanlator = groups.joinToString().ifBlank { null }
                date_upload = Instant.tryParse(info.publishAt)
            }
        }
    }

    @Serializable
    private class Details(
        val chapter: String? = null,
        val title: String? = null,
        val translatedLanguage: String,
        val isUnavailable: Boolean = false,
        val externalUrl: String? = null,
        val pages: Int,
        val publishAt: String? = null,
    )

    @Serializable
    private class Relation(val type: String, val id: String, val attributes: Group? = null)

    @Serializable
    private class Group(val name: String? = null)

    @Serializable
    private class Server(val baseUrl: String, val chapter: Images)

    @Serializable
    private class Images(val hash: String, val data: List<String>)

    private companion object {
        const val API = "https://api.mangadex.org"
        val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        val prefix = Regex("^0[0-9]+-")
        val trackers = mapOf("al" to "anilist", "mal" to "myanimelist", "mu" to "mangaupdates")
    }
}
