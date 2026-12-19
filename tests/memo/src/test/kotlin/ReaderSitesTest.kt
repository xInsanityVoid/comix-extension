package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ReaderSitesTest {
    private val title = ComicKTitle(
        "abc", "01-max-level-player", "The Maxed-out Player",
        mediaType = "manga", contentRating = "safe", country = "kr", year = 2023,
        titles = listOf(ComicKTitle.Alias("The Maxed-out Player", "en"), ComicKTitle.Alias("Max Level Player", "en")),
    )
    private val host = "https://www.mangaread.org"
    private val series = "$host/manga/max-level-player/"
    private val reader = series + "chapter-165/"
    private val archive = """
        <link rel="canonical" href="$series">
        <div class="post-title"><h1>Max Level Player</h1></div>
        <a href="/release/2023/">2023</a>
        <div class="listing-chapters_wrap"><ul>
        <li class="wp-manga-chapter"><a href="$reader">Chapter 165</a><span class="chapter-release-date">19.12.2026</span></li>
        <li class="wp-manga-chapter"><a href="$reader">Chapter 165</a></li>
        <li class="wp-manga-chapter"><a href="/manga/other/chapter-300/">Chapter 300</a></li>
        <li class="wp-manga-chapter"><a href="/manga/max-level-player/chapter-164-5/">Chapter 164.5</a></li>
        </ul></div>
    """.trimIndent()

    @Test fun mangaReadUsesExactSeriesAndOrderedImages() = runBlocking {
        val html = """
            <img class="wp-manga-chapter-img" src="$host/ignore.jpg">
            <div class="reading-content">
            <img class="wp-manga-chapter-img" src="  $host/first.jpg">
            <img class="wp-manga-chapter-img" data-src="$host/second.jpg" src="loading.gif">
            </div>
        """
        val site = MangaRead { url -> Jsoup.parse(if (url == series) archive else html, url) }
        val chapters = site.chapters(title, emptyList())
        assertEquals(listOf(165f, 164.5f), chapters.map { it.chapter_number })
        assertEquals(reader, site.webUrl(chapters.first()))
        assertTrue(chapters.first().date_upload > 0)
        assertEquals(listOf("$host/first.jpg", "$host/second.jpg"), site.pages(chapters.first()).map { it.imageUrl })
    }

    @Test fun mangaReadRejectsConflictsAndForeignChapterLinks() {
        for (html in listOf(archive.replace("2023", "1999"), archive.replace("Max Level Player", "Max Level Player II"))) {
            val site = MangaRead { url -> Jsoup.parse(html, url) }
            assertTrue(runBlocking { site.chapters(title, emptyList()).isEmpty() })
        }
        val bad = SChapter.create().apply { url = "mangaread/../../another/chapter-2" }
        assertThrows(IllegalArgumentException::class.java) { MangaRead { error("Network") }.webUrl(bad) }
    }

    private fun site(
        key: String,
        load: suspend (List<SChapter>) -> List<SChapter>,
    ): ChapterProvider = object : ChapterProvider {
        override val key = key
        override val label = key.uppercase()
        override suspend fun chapters(title: ComicKTitle, saved: List<SChapter>) = load(saved)
        override fun webUrl(chapter: SChapter) = "https://$key.example/" + chapter.url
        override suspend fun pages(chapter: SChapter) = listOf(Page(0, webUrl(chapter) + "/1"))
    }

    private fun upload(site: String, id: Int) = SChapter.create().apply {
        url = "$site/book/$id"
        name = "Chapter 18"
        chapter_number = 18f
        scanlator = "Group"
    }

    @Test fun readersRunInParallelWithNoComixOrCatalogDependency() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val a = site("first") { gate.await(); listOf(upload("first", 1), upload("first", 2)) }
        val b = site("second") { gate.complete(Unit); listOf(upload("second", 1)) }
        val sites = listOf(a, b, site("failed") { throw IOException("Down") })
        val catalog = ComicKCatalog("suggestive", { throw IOException("Offline") },
            { error("COMIX disabled") }, { _, _ -> error("COMIX disabled") }, sites, useComix = false)
        val result = withTimeout(2000) { catalog.update(title.toManga(), emptyList(), true, true) }
        assertEquals(3, result.chapters.size)
        assertEquals(3, result.chapters.map { it.url }.toSet().size)
        for (chapter in result.chapters) {
            val source = checkNotNull(sites.forChapter(chapter))
            assertTrue(chapter.name.endsWith(" · Group · " + source.label))
            assertTrue(source.pages(chapter).single().imageUrl!!.startsWith("https://" + source.key + ".example/"))
        }
        assertThrows(IllegalArgumentException::class.java) { sites.forChapter(upload("missing", 22)) }
        assertNull(sites.forChapter(upload("title", 4)))
    }

    @Test fun oneOutageDoesNotDiscardOtherVersionsOrDuplicateLabels() = runBlocking {
        val old = upload("a", 9).labelRelease("A")
        val a = site("a") { saved ->
            assertEquals(listOf(old), saved)
            throw IOException("Unavailable")
        }
        val b = site("b") { listOf(upload("b", 9), upload("b", 9)) }
        val wrong = site("c") { listOf(upload("b", 10)) }
        val catalog = ComicKCatalog("suggestive", { error("Cache") },
            { emptyList() }, { _, _ -> error("no match") }, listOf(a, b, wrong))
        val result = catalog.update(title.toManga(), listOf(old), false, true)
        assertEquals(listOf("a/book/9", "b/book/9"), result.chapters.map { it.url })
        assertEquals("Chapter 18 · Group · A", result.chapters.first().name)
    }

    @Test fun cancellationIsNeverTurnedIntoAnEmptyUpdate() {
        val provider = site("cancelled") { throw CancellationException("Cancelled by reader") }
        val catalog = ComicKCatalog("suggestive", { error("Cache") }, { emptyList() },
            { _, _ -> emptyList() }, listOf(provider), useComix = false)
        assertThrows(CancellationException::class.java) {
            runBlocking { catalog.update(title.toManga(), emptyList(), false, true) }
        }
    }
}
