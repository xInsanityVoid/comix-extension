package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.SChapter
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

class KomaScansTest {
    private val title = ComicKTitle(
        "R6AB5tN_", "01-max-level-player", "The Maxed-out Player",
        titles = listOf(ComicKTitle.Alias("The Maxed-out Player", "en"), ComicKTitle.Alias("Max Level Player", "en")),
        country = "kr",
    )
    private val series = "https://komascans.com/en/series/max-level-player"
    private val reader = "https://komascans.com/en/read/max-level-player/chapter-164"
    private val chapter = SChapter.create().apply { url = "koma/max-level-player/chapter-164" }

    private fun <T> runSuspend(block: suspend () -> T): T {
        var completion: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) { completion = result }
        })
        return checkNotNull(completion) { "The offline test unexpectedly suspended" }.getOrThrow()
    }

    private fun row(number: String, slug: String = "max-level-player", status: String = "") = """
        <a href="/en/read/$slug/chapter-${number.replace('.', '-')}" data-koma-chapter-navigation="document">
          <span class="sr-only">Max Level Player Chapter $number</span>
          <b><span>Chapter<!-- --> </span>$number</b>
          <span><time dateTime="2026-12-17T16:18:35.664Z">17 Dec 2026</time></span>
          <span>$status</span>
        </a>
    """

    private fun archive(
        contents: String,
        total: Int = 1,
        next: String? = null,
        heading: String = "Max Level Player",
        type: String = "Manhwa",
    ) = Jsoup.parse(
        """
        <title>$heading – Read $type Online | KOMA Scans</title>
        <h1 id="series-title">$heading</h1>
        <p>Ongoing · Webtoon · $total chapters</p>
        <a href="/en/read/max-level-player/chapter-0" data-koma-chapter-navigation="document">Read first</a>
        <h2 id="chapters-heading">$total chapters</h2>
        <div data-chapter-list="true">$contents</div>
        ${next?.let { """<a rel="next" href="$it">More</a>""" }.orEmpty()}
        <a href="/en/read/other/chapter-1" data-koma-chapter-navigation="document"><b>Ch. 1</b></a>
        """,
        series,
    )

    @Test fun `matches translated name and retains the provider, UTC timestamp and stable fractional chapter path`() = runSuspend {
        val provider = KomaScans {
            assertEquals(series, it)
            archive(row("164") + row("44.5") + row("0"), 3)
        }
        val rows = provider.chapters(title, emptyList())
        assertEquals(listOf(164f, 44.5f, 0f), rows.map { it.chapter_number })
        assertEquals("koma/max-level-player/chapter-44-5", rows[1].url)
        assertEquals(reader, provider.webUrl(rows.first()))
        assertEquals("KOMA Scans", rows.first().scanlator)
        assertEquals("Chapter 164 · KOMA Scans", rows.first().name)
        assertEquals(java.time.Instant.parse("2026-12-17T16:18:35.664Z").toEpochMilli(), rows.first().date_upload)
    }

    @Test fun `tries the English name on a slug miss and ignores unavailable releases`() = runSuspend {
        val urls = mutableListOf<String>()
        val other = ComicKTitle("id", "01-martial-art-alone", "Martial Arts Alone")
        val provider = KomaScans {
            urls += it
            if (it.endsWith("martial-art-alone")) null else archive(
                row("117", "martial-arts-alone", "Upcoming") + row("116", "martial-arts-alone", "Preview") +
                    row("115", "martial-arts-alone") + row("114", "martial-arts-alone", "Locked"),
                4,
                heading = "Martial Arts Alone",
            )
        }
        assertEquals("koma/martial-arts-alone/chapter-115", provider.chapters(other, emptyList()).single().url)
        assertEquals(listOf("martial-art-alone", "martial-arts-alone"), urls.map { it.substringAfterLast('/') })
    }

    @Test fun `rejects loose names and conflicting formats without swallowing network errors`() = runSuspend {
        assertTrue(KomaScans { archive(row("1"), heading = "Max Level Player Returns") }.chapters(title, emptyList()).isEmpty())
        assertTrue(KomaScans { archive(row("1"), type = "Manga") }.chapters(title, emptyList()).isEmpty())
        assertTrue(KomaScans { null }.chapters(title, emptyList()).isEmpty())
        assertThrows(IOException::class.java) {
            runSuspend { KomaScans { throw IOException() }.chapters(title, emptyList()) }
        }
        Unit
    }

    @Test fun `archive refresh reuses only a complete matching tail and still discovers new releases`() = runSuspend {
        val urls = mutableListOf<String>()
        var updated = false
        val provider = KomaScans {
            urls += it
            when (it) {
                series -> archive(
                    if (updated) row("165") + row("164") else row("164") + row("163"),
                    if (updated) 4 else 3,
                    "/en/series/max-level-player?chapters=2",
                )
                "$series?chapters=2" -> archive(
                    if (updated) row("163") + row("162") else row("162"),
                    if (updated) 4 else 3,
                    heading = "Max Level Player - Chapters Page 2",
                )
                else -> error(it)
            }
        }
        val saved = provider.chapters(title, emptyList())
        assertEquals(listOf(series, "$series?chapters=2"), urls)
        urls.clear()
        updated = true
        assertEquals(listOf(165f, 164f, 163f, 162f), provider.chapters(title, saved).map { it.chapter_number })
        assertEquals(listOf(series), urls)
        urls.clear()
        val partial = saved.dropLast(1) + SChapter.create().apply { url = "koma/other/chapter-162" }
        assertEquals(saved.last().url, provider.chapters(title, partial).last().url)
        assertEquals(listOf(series, "$series?chapters=2"), urls)
    }

    @Test fun `rejects missing repeated and cross-series archive pages`() {
        val first = archive(row("164"), 2, "/en/series/max-level-player?chapters=2")
        for (second in listOf(null, first, archive(row("163", "other")), archive(row("163"), heading = "Other"))) {
            val provider = KomaScans { if (it == series) first else second }
            assertThrows(IllegalStateException::class.java) { runSuspend { provider.chapters(title, emptyList()) } }
        }
        for (next in listOf(null, "/en/series/max-level-player?chapters=4", "https://elsewhere.test/?chapters=2")) {
            val provider = KomaScans {
                assertEquals(series, it)
                archive(row("164"), 2, next)
            }
            assertThrows(IllegalStateException::class.java) { runSuspend { provider.chapters(title, emptyList()) } }
        }
    }

    @Test fun `only the reader figures become pages and invalid chapter links never issue a request`() = runSuspend {
        val urls = listOf("a", "b").map { "https://media.komascans.com/chapters/id/$it/data-saver.webp" }
        val provider = KomaScans {
            assertEquals(reader, it)
            Jsoup.parse(
                """
                <link rel="canonical" href="$reader">
                <img src="https://media.komascans.com/chapters/other">
                <section data-reader-pages="true">
                    <figure data-reader-page-index="0"><picture><img src="${urls[0]}"></picture></figure>
                    <figure data-reader-page-index="1"><picture><img src="${urls[1]}"></picture></figure>
                </section>
                """,
            )
        }
        assertEquals(urls, provider.pages(chapter).map { it.imageUrl })
        for (url in listOf("koma/../chapter-1", "koma/name/chapter-2?x", "https://example.test/chapter-1")) {
            assertThrows(IllegalArgumentException::class.java) {
                runSuspend { provider.pages(SChapter.create().apply { this.url = url }) }
            }
        }
    }

    @Test fun `rejects redirected chapters and third-party page images`() {
        val other = Jsoup.parse("""<link rel="canonical" href="${reader}0">""")
        val bad = Jsoup.parse(
            """<section data-reader-pages><figure data-reader-page-index="0">
                <img src="https://media.komascans.com.example.test/chapters/img.webp"></figure></section>""",
        )
        for (doc in listOf(other, bad)) {
            assertThrows(IllegalStateException::class.java) { runSuspend { KomaScans { doc }.pages(chapter) } }
        }
    }
}
