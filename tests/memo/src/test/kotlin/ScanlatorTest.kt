package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

class ScanlatorTest {
    private val host = "https://en-thunderscans.com"
    private val slug = "the-shepherd-wizard"
    private val series = "$host/comics/$slug/"
    private val url = "$host/$slug-chapter-47/"
    private val chapter = SChapter.create().also { it.url = "thunder/$slug-chapter-47" }
    private val title = ComicKTitle(
        "hid", slug, "The Shepherd Wizard",
        titles = listOf(ComicKTitle.Alias("양치기 마법사", "ko")),
        country = "kr", year = 2026,
    )

    private fun row(number: String, link: String = "/$slug-chapter-${number.replace('.', '-')}/") = """
        <li data-num="$number"><a href="$link"><span class="chapternum">Chapter $number</span>
          <span class="chapterdate">December 6, 2026</span></a></li>
    """

    private fun archive(
        heading: String = "The Shepherd Wizard",
        type: String = "Manhwa",
        year: String = "2026",
        alternative: String = "",
        canonical: String = series,
        rows: String = row("47"),
    ) = Jsoup.parse(
        """
        <link rel="canonical" href="$canonical">
        <h1 class="entry-title">$heading</h1>
        <div class="alternative"><div class="desktop-titles">$alternative</div></div>
        <div class="tsinfo">
          <div><h1> Type </h1><i>$type</i></div>
          <div><h1> Released </h1><i>$year</i></div>
        </div>
        <div id="chapterlist"><ul>$rows</ul></div>
        <ul>${row("90")}</ul>
        """,
        series,
    )

    @Test fun `public links retain provider and date and exclude locked and unrelated chapters`() = runBlocking {
        val provider = Scanlator {
            assertEquals(series, it)
            archive(
                rows = """
                    <li data-num="49"><a data-bs-target="#lockedChapterModal" data-coin="50">Chapter 49</a></li>
                    <li data-num="48"><a href="/$slug-chapter-48/" data-coin="50">Chapter 48</a></li>
                """ + row("47") + row("47") + row("45.5") + row("42", "https://elsewhere.test/$slug-chapter-42/") +
                    row("41", "/other-chapter-41/") + row("1", "/$slug-chapter-2/") + row("0"),
            )
        }
        val chapters = provider.chapters(title, emptyList())
        assertEquals(listOf(47f, 45.5f, 0f), chapters.map { it.chapter_number })
        assertEquals("thunder/$slug-chapter-45-5", chapters[1].url)
        assertEquals("Thunder Scans", chapters.first().scanlator)
        assertEquals("Chapter 47", chapters.first().name)
        assertEquals(url, provider.webUrl(chapters.first()))
        assertEquals(LocalDate.of(2026, 12, 6).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(), chapters.first().date_upload)
    }

    @Test fun `tries English aliases and prefers the previous exact match on refresh`() = runBlocking {
        val alias = ComicKTitle(
            "id", "01-shepherd-mage", "Shepherd Mage",
            titles = listOf(ComicKTitle.Alias("Shepherd Mage", "en", true), ComicKTitle.Alias("The Shepherd Wizard", "en")),
        )
        val urls = mutableListOf<String>()
        val provider = Scanlator {
            urls += it
            if (it == series) archive() else null
        }
        val rows = provider.chapters(alias, emptyList())
        assertEquals(listOf("$host/comics/shepherd-mage/", series), urls)
        assertEquals(chapter.url, rows.single().url)
        urls.clear()
        provider.chapters(alias, rows)
        assertEquals(listOf(series), urls)
    }

    @Test fun `requires an exact title and rejects unrelated redirects novels and conflicting metadata`() = runBlocking {
        val rejected = listOf(
            archive(heading = "The Shepherd Wizard Returns"),
            archive(canonical = "$host/comics/other/"),
            archive(year = "2025"),
            archive(type = "Novel", alternative = "양치기 마법사"),
            archive(type = "Manhua", alternative = "Different"),
            archive(type = "Manga"),
        )
        for (doc in rejected) {
            assertTrue(Scanlator { doc }.chapters(title, emptyList()).isEmpty())
        }
        val mixed = archive(type = "Manhua", alternative = "Otro nombre | 양치기 마법사")
        assertEquals(chapter.url, Scanlator { mixed }.chapters(title, emptyList()).single().url)
    }

    private fun reader(images: String, canonical: String = url, locked: Boolean = false, novel: Boolean = false) = Jsoup.parse(
        """
        <link rel="canonical" href="$canonical">
        <img src="https://elsewhere.test/ad">
        <script>ts_reader.run({"post_id":42,"sources":[{"source":"Server 1","images":[$images]}],"protected":$locked,"is_novel":$novel});</script>
        """,
        url,
    )

    @Test fun `preserves the order of the embedded page list and ignores locked and novel entries`() = runBlocking {
        val urls = listOf("0007_x.jpg", "0001_y.webp").map { "$host/wp-content/uploads/manga/abc/$it" }
        val images = urls.joinToString { "\"$it\"" }.replace("/", "\\/")
        val pages = Scanlator {
            assertEquals(url, it)
            reader(images)
        }.pages(chapter)
        assertEquals(urls, pages.map { it.imageUrl })
        for (doc in listOf(reader(images, locked = true), reader(images, novel = true), reader(""))) {
            assertTrue(Scanlator { doc }.pages(chapter).isEmpty())
        }
    }

    @Test fun `invalid links are never requested and page redirects and external images fail closed`() {
        for (bad in listOf("thunder/../$slug-chapter-1", "thunder/$slug-chapter-1?x", "koma/$slug-chapter-47")) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { Scanlator { error("Unexpected request") }.pages(SChapter.create().also { it.url = bad }) }
            }
        }
        for (doc in listOf(reader("", canonical = "$host/other/"), reader("\"$host.example/wp-content/uploads/manga/evil.jpg\""))) {
            assertThrows(IllegalStateException::class.java) { runBlocking { Scanlator { doc }.pages(chapter) } }
        }
        assertThrows(IOException::class.java) { runBlocking { Scanlator { throw IOException() }.chapters(title, emptyList()) } }
    }
}
