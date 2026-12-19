package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.utils.tryParseDate
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class MangaRead(private val get: suspend (String) -> Document?) : ChapterProvider {
    override val key = "mangaread"
    override val label = "MangaRead"

    override suspend fun chapters(title: ComicKTitle, saved: List<SChapter>): List<SChapter> {
        val aliases = title.searchNames.map { it.slug() }.filter(String::isNotBlank).toSet()
        val savedSlug = saved.firstOrNull()?.url?.split('/')?.getOrNull(1)
        val slugs = (listOfNotNull(savedSlug, title.slug.replace(prefix, "")) + aliases)
            .distinct().filter { validSlug.matches(it) }.take(2)
        for (slug in slugs) {
            val series = "$HOST/manga/$slug/"
            val document = get(series) ?: continue
            val canonical = document.selectFirst("link[rel=canonical]")?.attr("href")
            if (canonical != null && canonical != series) continue
            val heading = document.selectFirst(".post-title h1")?.text() ?: continue
            if (heading.slug() !in aliases) continue
            val year = document.selectFirst("a[href*=/release/]")?.text()?.toIntOrNull()
            if (year != null && title.year != null && year != title.year) continue
            val rows = document.select(".listing-chapters_wrap li.wp-manga-chapter")
            val result = rows.mapNotNull { row ->
                val link = row.selectFirst("a[href]") ?: return@mapNotNull null
                val href = link.attr("href").removePrefix(HOST)
                if (!href.startsWith("/manga/$slug/")) return@mapNotNull null
                val path = key + "/" + href.removePrefix("/manga/").trimEnd('/')
                if (!chapterPath.matches(path)) return@mapNotNull null
                val number = chapterNumber.find(link.text())?.groupValues?.get(1) ?: return@mapNotNull null
                SChapter.create().apply {
                    url = path
                    chapter_number = number.toFloat()
                    name = "Chapter $number"
                    scanlator = label
                    date_upload = dateFormat.tryParseDate(row.selectFirst(".chapter-release-date")?.text())
                }
            }.distinctBy { it.url }
            if (result.isNotEmpty()) return result
        }
        return emptyList()
    }

    override fun webUrl(chapter: SChapter): String {
        require(chapterPath.matches(chapter.url)) { "Invalid MangaRead chapter link." }
        return HOST + "/manga/" + chapter.url.substringAfter('/') + "/"
    }

    override suspend fun pages(chapter: SChapter): List<Page> {
        val url = webUrl(chapter)
        val doc = get(url) ?: return emptyList()
        val location = doc.location().toHttpUrlOrNull()
        check(location == null || location.toString().trimEnd('/') == url.trimEnd('/')) { "MangaRead redirected to another chapter." }
        return doc.select(".reading-content img.wp-manga-chapter-img").mapIndexed { index, image ->
            val src = image.attr("data-src").trim().ifEmpty { image.attr("src").trim() }
            val page = src.toHttpUrlOrNull()
            check(page != null && page.isHttps && (page.host == "mangaread.org" || page.host.endsWith(".mangaread.org"))) {
                "Invalid MangaRead image link."
            }
            Page(index, imageUrl = page.toString())
        }
    }

    private fun String.slug() = lowercase().replace(nonLetters, "-").trim('-')

    private companion object {
        const val HOST = "https://www.mangaread.org"
        val validSlug = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        val nonLetters = Regex("""[^\p{L}\p{N}]+""")
        val prefix = Regex("^0[0-9]+-")
        val chapterNumber = Regex("""^Chapter\s+(\d+(?:\.\d+)?)\b""", RegexOption.IGNORE_CASE)
        val chapterPath = Regex("""mangaread/[a-z0-9]+(?:-[a-z0-9]+)*/chapter-[0-9]+(?:[.-][a-z0-9]+)*""")
        val dateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.US)
    }
}
