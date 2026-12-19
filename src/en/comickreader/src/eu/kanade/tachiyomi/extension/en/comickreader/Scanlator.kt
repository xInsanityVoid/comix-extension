package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class Scanlator(private val get: suspend (String) -> Document?) : ChapterProvider {
    override val key = "thunder"
    override val label = "Thunder Scans"

    override suspend fun chapters(title: ComicKTitle, saved: List<SChapter>): List<SChapter> {
        val names = title.searchNames.map { it.slug() }.filter(String::isNotEmpty).toSet()
        val savedSlug = saved.firstOrNull { release.matches(it.url) }?.url?.substringAfter('/')?.substringBeforeLast("-chapter-")
        val candidates = (listOfNotNull(savedSlug, title.displayTitle.slug(), title.slug.replace(prefix, "")) + names)
            .distinct().filter { validSlug.matches(it) }.take(2)
        for (slug in candidates) {
            val series = "$HOST/comics/$slug/"
            val doc = get(series) ?: continue
            if (doc.selectFirst("link[rel=canonical]")?.absUrl("href") != series) continue
            if (doc.selectFirst("h1.entry-title")?.text()?.slug() !in names) continue
            val year = doc.selectFirst(".tsinfo h1:matchesOwn(^Released$) + i")?.text()?.toIntOrNull()
            if (title.year != null && year != null && title.year != year) continue
            val type = doc.selectFirst(".tsinfo h1:matchesOwn(^Type$) + i")?.text()?.lowercase()
            if (type != null && type !in comicTypes) continue
            // Thunder sometimes labels a Korean comic as Manhua. Require an exact original title too.
            if (type != null && title.format != null && title.format != type) {
                val originals = doc.selectFirst(".alternative .desktop-titles")?.text()?.split('|').orEmpty().map { it.trim() }
                if (title.originalNames.none { it.isNotBlank() && it in originals }) continue
            }
            return doc.select("#chapterlist li[data-num]").mapNotNull { row ->
                val link = row.selectFirst("a[href]:not([data-coin]):not([data-bs-target])") ?: return@mapNotNull null
                val number = row.attr("data-num")
                if (!chapterNumber.matches(number)) return@mapNotNull null
                val path = "$slug-chapter-" + number.replace('.', '-')
                if (link.absUrl("href") != "$HOST/$path/") return@mapNotNull null
                SChapter.create().apply {
                    url = "$key/$path"
                    name = "Chapter $number"
                    chapter_number = number.toFloat()
                    scanlator = label
                    date_upload = dateFormat.tryParseDate(row.selectFirst(".chapterdate")?.text())
                }
            }.distinctBy { it.url }
        }
        return emptyList()
    }

    override fun webUrl(chapter: SChapter): String {
        require(release.matches(chapter.url)) { "Invalid Thunder Scans chapter link." }
        return HOST + "/" + chapter.url.substringAfter('/') + "/"
    }

    override suspend fun pages(chapter: SChapter): List<Page> {
        val url = webUrl(chapter)
        val doc = get(url) ?: return emptyList()
        check(doc.selectFirst("link[rel=canonical]")?.absUrl("href") == url) { "Thunder Scans returned another chapter." }
        val script = doc.selectFirst("script:containsData(ts_reader.run)")?.data() ?: return emptyList()
        val reader = script.substringAfter("ts_reader.run(").substringBeforeLast(");").parseAs<Reader>()
        if (reader.locked || reader.novel) return emptyList()
        val images = reader.sources.firstOrNull { it.images.isNotEmpty() }?.images ?: return emptyList()
        return images.mapIndexed { index, src ->
            val image = src.toHttpUrlOrNull()
            check(image != null && image.toString().startsWith("$HOST/wp-content/uploads/manga/")) {
                "Invalid Thunder Scans page " + (index + 1)
            }
            Page(index, imageUrl = image.toString())
        }
    }

    @Serializable
    private class Reader(
        val sources: List<Server>,
        @SerialName("protected") val locked: Boolean = false,
        @SerialName("is_novel") val novel: Boolean = false,
    )

    @Serializable
    private class Server(val images: List<String>)

    private fun String.slug() = lowercase().replace(punctuation, "-").trim('-')

    private companion object {
        const val HOST = "https://en-thunderscans.com"
        val prefix = Regex("^0[0-9]+-")
        val punctuation = Regex("""[^\p{L}\p{N}]+""")
        val validSlug = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        val chapterNumber = Regex("""[0-9]+(?:\.[0-9]+)?""")
        val release = Regex("thunder/${validSlug.pattern}-chapter-[0-9]+(?:-[0-9]+)?")
        val comicTypes = setOf("manga", "manhua", "manhwa")
        val dateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH)
    }
}
