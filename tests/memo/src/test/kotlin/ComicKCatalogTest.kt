package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

class ComicKCatalogTest {
    @Serializable
    private class Example(
        val catalog: ComicKTitle,
        val candidates: List<Manga>,
        val expectedHid: String,
        val reported: Int,
        val available: Int,
    )

    private val examples = Json { ignoreUnknownKeys = true }.decodeFromString<List<Example>>(
        checkNotNull(javaClass.getResource("/comick-matches.json")).readText(),
    )
    private fun sites(read: suspend (ComicKTitle, List<SChapter>) -> List<SChapter>) = listOf(object : ChapterProvider {
        override val key = "koma"
        override val label = "KOMA Scans"
        override suspend fun chapters(title: ComicKTitle, saved: List<SChapter>) = read(title, saved)
        override fun webUrl(chapter: SChapter) = error("Unexpected web URL")
        override suspend fun pages(chapter: SChapter) = error("Unexpected page load")
    })

    private val gallery = examples.single { it.expectedHid == "20m22" }

    private fun chapter(hid: String, number: Int) = SChapter(number.toFloat(), JsonObject(emptyMap())).apply {
        url = "title/$hid-series/${10000 + number}-chapter-$number"
    }

    private fun catalog(
        request: suspend (HttpUrl) -> List<ComicKTitle> = { error("Unexpected catalog lookup") },
        search: suspend (String) -> List<Manga> = { error("Unexpected reader search") },
        read: suspend (SManga, List<SChapter>) -> List<SChapter> = { _, _ -> error("Unexpected chapter fetch") },
    ) = ComicKCatalog("suggestive", request, search, read)

    private fun <T> runSuspend(block: suspend () -> T): T {
        var completion: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) { completion = result }
        })
        return checkNotNull(completion) { "The offline test unexpectedly suspended" }.getOrThrow()
    }

    @Test fun `shared tracker IDs match all five series regardless of order or translated title`() {
        assertEquals(5, examples.size)
        for ((index, example) in examples.withIndex()) {
            val title = example.catalog
            assertEquals(example.expectedHid, title.match(example.candidates.reversed()))
            val reader = example.candidates.single { it.hid == example.expectedHid }
            val translated = Manga(reader.hid, "Other title $index", links = reader.links)
            val weaker = Manga("other", title.displayTitle, type = reader.type, year = reader.year)
            assertEquals(reader.hid, title.match(listOf(weaker, translated)))
        }
    }

    @Test fun `a contradictory tracker ID rules out a namesake even with another shared ID`() {
        val conflict = Manga(
            "other", gallery.catalog.displayTitle, type = "manhwa", year = 2026,
            links = mapOf("al" to "https://anilist.co/manga/217098", "mu" to "https://www.mangaupdates.com/series/different"),
        )
        assertNull(gallery.catalog.match(listOf(conflict)))
    }

    @Test fun `title fallback requires a matching year and format and a readable valid ID`() {
        fun candidate(year: Int? = 2026, type: String = "manhwa", hid: String = "good", readable: Boolean = true) =
            Manga(hid, "Alternate", altTitles = listOf("I GOT A GALLERY IN THE WILD!"), year = year, type = type, hasChapters = readable)
        val rejected = listOf(
            candidate(year = null), candidate(year = 2025), candidate(type = "manga"),
            candidate(readable = false), candidate(hid = "../another"),
        )
        assertNull(gallery.catalog.match(rejected))
        assertEquals("good", gallery.catalog.match(rejected + candidate()))
    }

    @Test fun `ambiguous IDs or title matches cannot silently select the first result`() {
        val real = gallery.candidates.single { it.hid == gallery.expectedHid }
        val duplicate = Manga("dup", "Different name", links = real.links)
        val namesakes = listOf("first", "second").map { Manga(it, real.title, type = real.type, year = real.year) }
        for (rows in listOf(listOf(real, duplicate), namesakes)) {
            val error = assertThrows(Exception::class.java) { gallery.catalog.match(rows) }
            assertTrue(error.message.orEmpty().contains("Multiple"))
        }
        assertEquals(real.hid, gallery.catalog.match(listOf(real, real)))
    }

    @Test fun `search filters anime and excluded ratings and preserves the opaque ComicK ID`() {
        val requests = mutableListOf<HttpUrl>()
        val title = examples.single { it.expectedHid == "eqyg" }.catalog
        val source = catalog(request = {
            requests.add(it)
            listOf(
                ComicKTitle("show", "show", "Show", mediaType = "anime", contentRating = "safe"),
                ComicKTitle("adult", "adult", "Adult", mediaType = "manga", contentRating = "erotica"),
                title, title,
            )
        })
        val page = runSuspend { source.browse(1, title.displayTitle) }
        val result = page.mangas.single()
        assertEquals("/comic/R6AB5tN_", result.url)
        assertEquals("The Maxed-out Player", result.title)
        assertEquals("https://comick.dev/comic/01-max-level-player", ComicKCatalog.webUrl(result))
        assertFalse(page.hasNextPage)
        assertTrue(runSuspend { source.browse(2, title.displayTitle) }.mangas.isEmpty())
        val query = requests.single()
        assertEquals("api.comick.dev", query.host)
        assertEquals("/v1.0/search", query.encodedPath)
        assertEquals(title.displayTitle, query.queryParameter("q"))
        assertEquals("manga", query.queryParameter("media_type"))
        assertEquals(listOf("safe", "suggestive"), query.queryParameterValues("content_rating"))
    }

    @Test fun `uploaded remains a catalog filter and only full search pages continue`() {
        val calls = mutableListOf<HttpUrl>()
        val source = catalog(request = {
            calls.add(it)
            if (it.queryParameter("page") == "1") List(25) { gallery.catalog } else listOf(gallery.catalog)
        })
        assertTrue(runSuspend { source.browse(1) }.hasNextPage)
        val filters = ComicKFilters.list()
        val sort = filters.single { it.name == "Sort by" } as Filter.Select<*>
        sort.state = sort.values.indexOf("Latest chapter")
        assertFalse(runSuspend { source.browse(2, filters = filters) }.hasNextPage)
        assertEquals(listOf("user_follow_count", "uploaded"), calls.map { it.queryParameter("sort") })
        assertEquals(listOf("1", "2"), calls.map { it.queryParameter("page") })
    }

    @Test fun `ComicK web links resolve by exact slug and reject foreign hosts without a lookup`() {
        val entries = examples.map { it.catalog }
        val source = catalog(request = { entries })
        val url = ComicKCatalog.webUrl(gallery.catalog.toManga())
        assertEquals("/comic/xwjqdip5", runSuspend { source.byUrl(url.toHttpUrl()) }?.url)
        assertNull(runSuspend { source.byUrl((url + "-sequel").toHttpUrl()) })
        assertNull(runSuspend { catalog().byUrl(url.replace("comick.dev", "comick.dev.example").toHttpUrl()) })
    }

    @Test fun `a newer ComicK announcement is metadata only until COMIX has that release`() {
        val gap = examples.single { it.reported > it.available }
        assertEquals(164, gap.reported)
        assertEquals(163, gap.available)
        val original = gap.catalog.toManga()
        val available = listOf(chapter(gap.expectedHid, gap.available))
        val source = catalog(
            request = { examples.map { it.catalog } },
            search = { gap.candidates },
            read = { mapped, _ ->
                assertEquals("/eqyg", mapped.url)
                available
            },
        )
        val update = runSuspend { source.update(original, emptyList(), true, true) }
        assertEquals("/comic/R6AB5tN_", original.url)
        assertEquals(original.url, update.manga.url)
        assertEquals(ComicKCatalog.webUrl(original), ComicKCatalog.webUrl(update.manga))
        assertTrue(update.manga.description.orEmpty().contains("164"))
        assertEquals(listOf(163f), update.chapters.map { it.chapter_number })
        assertEquals(JsonPrimitive("eqyg"), update.manga.memo["comicKComixId"])
    }

    @Test fun `saved chapter paths recover mapping without either search and retain the original progress`() {
        val manga = gallery.catalog.toManga().apply { memo = JsonObject(emptyMap()) }
        val known = listOf(chapter("20m22", 17), chapter("20m22", 16))
        val source = catalog(read = { mapped, stored ->
            assertEquals("/20m22", mapped.url)
            assertSame(known, stored)
            listOf(chapter("20m22", 18)) + stored
        })
        val update = runSuspend { source.update(manga, known, false, true) }
        assertEquals("/comic/xwjqdip5", update.manga.url)
        assertEquals(JsonPrimitive("20m22"), update.manga.memo["comicKComixId"])
        assertEquals(listOf(18f, 17f, 16f), update.chapters.map { it.chapter_number })
        assertSame(known.first(), update.chapters[1])
        val savedOnly = catalog(read = { mapped, _ ->
            assertEquals("/20m22", mapped.url)
            known
        })
        runSuspend { savedOnly.update(update.manga, emptyList(), false, true) }
    }

    @Test fun `conflicting reader IDs are rejected before sending a request`() {
        val manga = gallery.catalog.toManga()
        val stored = listOf(chapter("20m22", 17), chapter("other", 16))
        val source = catalog()
        val mixed = assertThrows(Exception::class.java) { runSuspend { source.update(manga, stored, false, true) } }
        assertTrue(mixed.message.orEmpty().contains("different COMIX titles"))
        manga.memo = JsonObject(mapOf("comicKComixId" to JsonPrimitive("20m22")))
        val conflict = assertThrows(Exception::class.java) {
            runSuspend { source.update(manga, stored.takeLast(1), false, true) }
        }
        assertTrue(conflict.message.orEmpty().contains("different COMIX titles"))
    }

    @Test fun `details only refresh looks up the exact HID and keeps existing chapters`() {
        val manga = gallery.catalog.toManga()
        val chapters = listOf(chapter("20m22", 17))
        val other = ComicKTitle("other", "other", manga.title, mediaType = "manga", contentRating = "safe")
        val source = catalog(request = { listOf(other, gallery.catalog) })
        val update = runSuspend { source.update(manga, chapters, true, false) }
        assertEquals(manga.url, update.manga.url)
        assertSame(chapters, update.chapters)
        assertEquals(JsonPrimitive("20m22"), update.manga.memo["comicKComixId"])
    }

    @Test fun `lookup can try the slug and the reader can try a second English title`() {
        val terms = mutableListOf<String?>()
        val searches = mutableListOf<String>()
        val source = catalog(
            request = {
                terms.add(it.queryParameter("q"))
                if (terms.size == 1) emptyList() else listOf(gallery.catalog)
            },
            search = {
                searches.add(it)
                if (searches.size == 1) emptyList() else gallery.candidates
            },
            read = { _, _ -> listOf(chapter("20m22", 18)) },
        )
        val update = runSuspend { source.update(gallery.catalog.toManga(), emptyList(), true, true) }
        assertEquals(listOf(gallery.catalog.displayTitle, gallery.catalog.slug), terms)
        assertEquals(listOf("Got a Gallery in the Wild", "i got a gallery in the wild"), searches)
        assertEquals(18f, update.chapters.single().chapter_number, 0f)
    }

    @Test fun `missing catalog or reader matches give explicit errors instead of empty updates`() {
        val manga = gallery.catalog.toManga()
        val before = manga.memo
        val missing = catalog(request = { emptyList() })
        val unmatched = catalog(request = { listOf(gallery.catalog) }, search = { emptyList() })
        val lookupError = assertThrows(Exception::class.java) { runSuspend { missing.update(manga, emptyList(), true, true) } }
        assertTrue(lookupError.message.orEmpty().contains("ComicK"))
        val matchError = assertThrows(Exception::class.java) { runSuspend { unmatched.update(manga, emptyList(), false, true) } }
        assertTrue(matchError.message.orEmpty().contains("Global Search"))
        assertSame(before, manga.memo)
    }

    @Test fun `reader errors propagate without saving a new mapping or replacing the saved chapter list`() {
        val manga = gallery.catalog.toManga()
        val before = manga.memo
        val failure = Exception("Reader unavailable")
        val known = listOf(chapter("20m22", 17))
        val source = catalog(read = { _, _ -> throw failure })
        assertSame(failure, assertThrows(Exception::class.java) { runSuspend { source.update(manga, known, false, true) } })
        assertSame(before, manga.memo)
        assertEquals(17f, known.single().chapter_number, 0f)
    }

    @Test fun releasesStayDistinctEvenForSameGroupAndChapterNumber() {
        val one = Chapter(123, number = 17.5, group = Chapter.ScanlationGroup(10, "Group A"))
        val two = Chapter(124, number = 17.5, group = Chapter.ScanlationGroup(10, "Group A"))
        val three = Chapter(125, number = 17.5, group = Chapter.ScanlationGroup(12, "Group B"))
        val saved = ChapterList(listOf(one, two, one, three), true).releases("20m22", emptyList(), false)
        assertEquals(listOf(125, 124, 123), saved.knownReleaseIds())
        assertEquals(listOf("Group B", "Group A", "Group A"), saved.map { it.scanlator })
        assertEquals(3, saved.map { it.url }.distinct().size)
        assertEquals(3, saved.map { it.name }.distinct().size)
        assertTrue(saved.all { it.chapter_number == 17.5f && it.name.contains(it.scanlator!!) })
        assertTrue(saved.dropLast(1).knownReleaseIds().isEmpty())
        val newer = Chapter(128, number = 11.0, groupId = 27)
        val merged = ChapterList(listOf(newer, three), true, partial = true).releases("20m22", saved, true)
        assertEquals(listOf(125, 124, 123, 128), merged.knownReleaseIds())
        assertEquals("Group #27", merged.last().scanlator)
        assertTrue(merged.none { it.name.contains("Group A · Group A") })
        assertThrows(Exception::class.java) {
            ChapterList(listOf(newer), false, "failed").releases("20m22", merged, true)
        }
    }

    @Test fun combinedEditionsAndMissingImagesRetried() {
        val old = chapter("20m22", 18)
        val also = chapter("20m22", 18).apply { url = "koma/gallery/chapter-18" }
        val first = chapter("20m22", 19).apply { url = "koma/gallery/chapter-19" }
        var available = false
        var checks = 0
        val source = ComicKCatalog("suggestive", { error("Cached match should skip lookup") },
            { gallery.candidates }, { _, saved ->
                assertTrue(saved.none { it.url.startsWith("koma/") })
                listOf(old)
            }, sites { _, saved ->
                assertTrue(saved.none { it.url.startsWith("title/") })
                listOf(first, also)
            }, { checks++; available })
        val one = runSuspend { source.update(gallery.catalog.toManga(), emptyList(), false, true) }
        assertEquals(listOf(old, also), one.chapters)
        available = true
        val two = runSuspend { source.update(one.manga, one.chapters, false, true) }
        assertEquals(listOf(first, old, also), two.chapters)
        val three = runSuspend { source.update(two.manga, two.chapters, false, true) }
        assertEquals(two.chapters, three.chapters)
        assertEquals(2, checks)
    }

    @Test fun failedReaderKeepsOldReleasesWhileOtherReaderUpdates() {
        val saved = chapter("20m22", 17)
        val new = chapter("20m22", 18).apply { url = "koma/gallery/chapter-18" }
        val source = ComicKCatalog("suggestive", { error("Cached") }, { error("Mapped") },
            { _, _ -> throw java.io.IOException("Offline") }, sites { _, _ -> listOf(new) })
        val update = runSuspend { source.update(gallery.catalog.toManga(), listOf(saved), false, true) }
        assertEquals(listOf(new, saved), update.chapters)
        val failed = ComicKCatalog("suggestive", { error("Cached") }, { error("Mapped") },
            { _, _ -> throw java.io.IOException("Offline") }, sites { _, _ -> throw java.io.IOException("Offline") })
        assertThrows(java.io.IOException::class.java) {
            runSuspend { failed.update(update.manga, update.chapters, false, true) }
        }
    }

    @Test fun komaWorksWhenComixHasNoMatch() {
        val new = chapter("20m22", 18).apply { url = "koma/gallery/chapter-18" }
        val source = ComicKCatalog("suggestive", { error("Cached") }, { emptyList() },
            { _, _ -> error("Unmatched") }, sites { _, _ -> listOf(new) })
        val update = runSuspend { source.update(gallery.catalog.toManga(), emptyList(), false, true) }
        assertEquals(listOf(new), update.chapters)
        assertFalse("comicKComixId" in update.manga.memo)
    }
}
