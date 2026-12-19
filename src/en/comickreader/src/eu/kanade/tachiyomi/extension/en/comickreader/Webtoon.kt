package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.time.Instant
import java.time.ZoneOffset

internal class Webtoon(
    private val get: suspend (String) -> Document?,
    private val getJson: suspend (HttpUrl) -> JsonObject,
) : ChapterProvider {
    override val key = "webtoon"
    override val label = "WEBTOON"

    override suspend fun chapters(title: ComicKTitle, saved: List<SChapter>): List<SChapter> {
        val existing = saved.map { chapterLink(it) }
        val ids = existing.map { it.queryParameter("title_no") }.distinct()
        check(ids.size <= 1) { "Saved WEBTOON episodes belong to different series" }
        val id = ids.singleOrNull() ?: lookup(title) ?: return emptyList()
        val endpoint = "https://m.webtoons.com/api/v1/webtoon/$id/episodes?pageSize=99999".toHttpUrl()
        val response = getJson(endpoint).parseAs<Response>()
        check(response.success && response.result.nextCursor == 0) { "Incomplete WEBTOON episode list" }
        val now = System.currentTimeMillis()
        val episodes = response.result.episodeList.filter { it.available(now) }
        val first = episodes.minOfOrNull { it.exposureDateMillis } ?: return emptyList()
        // An English edition may appear years after the original, never years before it.
        if (title.year != null && Instant.ofEpochMilli(first).atZone(ZoneOffset.UTC).year + 1 < title.year) return emptyList()
        val stored = existing.associateBy { it.queryParameter("episode_no") }
        return episodes.distinctBy { it.episodeNo }.sortedByDescending { it.episodeNo }.map { episode ->
            val link = viewer(HOST + episode.viewerLink)
            val number = episode.episodeNo.toString()
            check(link.queryParameter("title_no") == id && link.queryParameter("episode_no") == number) {
                "WEBTOON returned a different series or episode"
            }
            SChapter.create().apply {
                url = key + (stored[number] ?: link).toString().removePrefix(HOST)
                name = Parser.unescapeEntities(episode.episodeTitle, false)
                chapter_number = episodeNumber.find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: episode.episodeNo.toFloat()
                scanlator = "Official"
                date_upload = episode.exposureDateMillis
            }
        }
    }

    private suspend fun lookup(title: ComicKTitle): String? {
        if (title.format != null && title.format != "manhwa") return null
        val terms = title.searchNames
        val names = terms.map { it.normalized() }.filter(String::isNotEmpty).toSet()
        for (term in terms.take(2)) {
            val search = "$HOST/en/search".toHttpUrl().newBuilder().addQueryParameter("keyword", term).build()
            val document = get(search.toString()) ?: continue
            val matches = document.select(".webtoon_list a[data-webtoon-type=WEBTOON]").mapNotNull { card ->
                val name = card.selectFirst(".title")?.text() ?: return@mapNotNull null
                if (name.normalized() !in names) return@mapNotNull null
                val id = card.attr("data-title-no").toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                val link = search.resolve(card.attr("href")) ?: return@mapNotNull null
                if (link.host != search.host || !link.encodedPath.startsWith("/en/") || link.queryParameter("title_no") != id.toString()) return@mapNotNull null
                id.toString()
            }.distinct()
            if (matches.isNotEmpty()) return matches.singleOrNull()
        }
        return null
    }

    override fun webUrl(chapter: SChapter) = chapterLink(chapter).toString()

    private fun chapterLink(chapter: SChapter): HttpUrl {
        require(chapter.url.startsWith("$key/en/")) { "Invalid WEBTOON chapter link" }
        return viewer(HOST + chapter.url.removePrefix(key))
    }

    private fun viewer(url: String): HttpUrl {
        val link = url.toHttpUrl()
        require(
            link.toString().startsWith("$HOST/en/") && link.encodedPath.endsWith("/viewer") &&
                listOf("title_no", "episode_no").all { (link.queryParameterValues(it).singleOrNull()?.toIntOrNull() ?: 0) > 0 },
        ) { "Invalid WEBTOON viewer link" }
        return link
    }

    override suspend fun pages(chapter: SChapter): List<Page> {
        val expected = chapterLink(chapter)
        val document = get(expected.toString()) ?: return emptyList()
        document.selectFirst("link[rel=canonical]")?.let {
            val actual = viewer(it.attr("href"))
            check(listOf("title_no", "episode_no").all { key -> actual.queryParameter(key) == expected.queryParameter(key) }) {
                "WEBTOON opened a different episode"
            }
        }
        return document.select("div#_imageList > img[data-url]").mapIndexed { index, image ->
            val url = image.attr("data-url").toHttpUrlOrNull()
            check(url != null && url.isHttps && url.host == "webtoon-phinf.pstatic.net") { "Invalid WEBTOON page image" }
            Page(index, imageUrl = url.toString())
        }
    }

    private fun String.normalized() = lowercase().filter(Char::isLetterOrDigit)

    @Serializable
    private class Response(val success: Boolean, val result: Result)

    @Serializable
    private class Result(val episodeList: List<Episode>, val nextCursor: Int)

    @Serializable
    private class Episode(
        val episodeNo: Int,
        val episodeTitle: String,
        val viewerLink: String? = null,
        val exposureDateMillis: Long,
        private val isPaid: Boolean = false,
        private val isLocked: Boolean = false,
    ) {
        fun available(now: Long) = !isPaid && !isLocked && !viewerLink.isNullOrBlank() && exposureDateMillis in 1..now
    }

    private companion object {
        const val HOST = "https://www.webtoons.com"
        val episodeNumber = Regex("""^(?:ep(?:isode)?|ch(?:apter)?)\.?\s*(\d+(?:\.\d+)?)\b""", RegexOption.IGNORE_CASE)
    }
}
