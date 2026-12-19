package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.utils.tryParse
import org.jsoup.nodes.Document
import kotlin.time.Instant

internal class KomaScans(private val get: suspend (String) -> Document?) : ChapterProvider {
    override val key = "koma"
    override val label = "KOMA Scans"

    override suspend fun chapters(title: ComicKTitle, saved: List<SChapter>): List<SChapter> {
        val candidates = setOf(title.slug.replace(comicKPrefix, ""), title.displayTitle.slug())
        val savedSlug = saved.firstOrNull()?.url?.substringAfter("koma/")?.substringBefore('/')
        val names = title.searchNames.map { it.slug() }.filter(String::isNotEmpty).toSet()
        for (slug in candidates.sortedByDescending { it == savedSlug }) {
            if (!validSlug.matches(slug)) continue
            val url = "$HOST/en/series/$slug"
            val first = get(url) ?: continue
            val canonical = first.selectFirst("link[rel=canonical]")?.attr("href")
            if (canonical != null && canonical != url) continue
            val heading = first.selectFirst("#series-title")?.text() ?: continue
            if (heading.slug() !in names) continue
            // KOMA's publication date tracks uploads. Only the series format can corroborate the title.
            val format = seriesType.find(first.title())?.groupValues?.get(1)?.lowercase()
            if (format != null && title.format != null && format != title.format) continue
            return archive(slug, heading, first, saved)
        }
        return emptyList()
    }

    private suspend fun archive(slug: String, heading: String, first: Document, saved: List<SChapter>): List<SChapter> {
        val summary = first.selectFirst("#chapters-heading")?.text().orEmpty()
        val total = chapterCount.find(summary)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()
        val chapters = mutableListOf<SChapter>()
        val seen = mutableSetOf<String>()
        var doc = first
        var page = 1
        while (true) {
            // Recommendations outside the list also contain chapter navigation links.
            val rows = doc.select("[data-chapter-list] a[data-koma-chapter-navigation]:has(b)")
            check(rows.isNotEmpty() || (page == 1 && total == 0)) { "Missing KOMA Scans chapter list" }
            for (row in rows) {
                val path = row.attr("href").removePrefix(HOST)
                val id = "koma/" + path.removePrefix("/en/read/")
                check(path.startsWith("/en/read/$slug/") && release.matches(id) && seen.add(id)) {
                    "Invalid or repeated KOMA Scans chapter"
                }
                val status = row.attr("data-status") + " " + row.select("span:not(.sr-only)").text()
                if (row.attr("aria-disabled") == "true" || unavailable.containsMatchIn(status)) continue
                val number = row.selectFirst("b")!!.text().removePrefix("Chapter").trim()
                chapters += SChapter.create().apply {
                    url = id
                    name = "Chapter $number · KOMA Scans"
                    chapter_number = number.toFloat()
                    scanlator = "KOMA Scans"
                    date_upload = Instant.tryParse(row.selectFirst("time[datetime]")?.attr("datetime"))
                }
            }
            val next = doc.selectFirst("a[rel=next]")?.attr("href")?.removePrefix(HOST) ?: break
            check(next == "/en/series/$slug?chapters=${page + 1}" && (total == null || seen.size < total)) {
                "Invalid KOMA Scans archive link"
            }
            // A matching boundary and complete count let library updates skip older pages.
            if (page == 1 && total != null && seen.size == chapters.size && saved.any { it.url == chapters.last().url }) {
                val older = saved.filter { it.url.startsWith("koma/$slug/") && release.matches(it.url) && it.url !in seen }
                    .distinctBy { it.url }
                if (chapters.size + older.size == total && older.all { it.chapter_number < chapters.last().chapter_number }) {
                    return chapters + older.sortedByDescending { it.chapter_number }
                }
            }
            page++
            doc = checkNotNull(get(HOST + next)) { "Missing KOMA Scans archive page" }
            check(doc.selectFirst("#series-title")?.text()?.removeSuffix(" - Chapters Page $page") == heading) {
                "KOMA Scans archive returned another series"
            }
        }
        check(total == null || seen.size == total) { "Incomplete KOMA Scans archive" }
        return chapters
    }

    override fun webUrl(chapter: SChapter): String {
        require(release.matches(chapter.url)) { "Invalid KOMA Scans chapter link" }
        return "$HOST/en/read/" + chapter.url.removePrefix("koma/")
    }

    override suspend fun pages(chapter: SChapter): List<Page> {
        val url = webUrl(chapter)
        val doc = get(url) ?: return emptyList()
        val canonical = doc.selectFirst("link[rel=canonical]")?.attr("href")
        check(canonical == null || canonical == url) { "KOMA Scans returned a different chapter" }
        return doc.select("[data-reader-pages] [data-reader-page-index]").mapIndexed { index, figure ->
            val src = figure.selectFirst("img[src]")?.attr("src").orEmpty()
            check(figure.attr("data-reader-page-index").toIntOrNull() == index && src.startsWith("https://media.komascans.com/chapters/")) {
                "Invalid KOMA Scans page ${index + 1}"
            }
            Page(index, imageUrl = src)
        }
    }

    private fun String.slug() = lowercase().replace(punctuation, "-").trim('-')

    private companion object {
        const val HOST = "https://komascans.com"
        val comicKPrefix = Regex("^0[0-9]+-")
        val punctuation = Regex("""[^\p{L}\p{N}]+""")
        val validSlug = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        val release = Regex("koma/${validSlug.pattern}/chapter-[0-9]+(?:-[0-9]+)*")
        val seriesType = Regex("Read (Manga|Manhwa|Manhua) Online", RegexOption.IGNORE_CASE)
        val chapterCount = Regex("""([0-9,]+) chapters?\b""")
        val unavailable = Regex("""\b(upcoming|preview|locked)\b""", RegexOption.IGNORE_CASE)
    }
}
