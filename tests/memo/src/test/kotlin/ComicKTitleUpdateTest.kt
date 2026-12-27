package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ComicKTitleUpdateTest {
    private val name = "Second Life: Maxing Out My Proficiency to Become the Strongest for My Daughter"
    private val alternate = "I'll Be the Strongest Dad in My Second Life by Mastering Every Skill"
    private val original = "2度目の人生、娘のために熟練度を極めて最強になる"
    private val title = ComicKTitle("VfTMjUy4", "idome-no-jinsei", "idome no Jinsei",
        country = "jp", mediaType = "manga", contentRating = "safe", year = 2026,
        titles = listOf(ComicKTitle.Alias(original, "ja"), ComicKTitle.Alias(name, "en"), ComicKTitle.Alias(alternate, "en")),
        demographic = 3, genres = listOf(244, 252, 23, 310))
    private val details = ComicKDetails(title, "Seinen", listOf(ComicKDetails.Credit("Xiaodaobaishuang")),
        listOf(ComicKDetails.Credit("Busy Crafter")))
    private val tags = "Manga, Seinen, Action, Fantasy, Reincarnation"
    private val reader = Manga("21n1d", name, listOf(alternate, original), type = "manhwa", hasChapters = true)
    private fun release() = SChapter.create().apply {
        url = "title/21n1d-second-life/12079745-chapter-17"
        chapter_number = 17f
        name = "Chapter 17"
        scanlator = "Thunderscans"
    }

    @Test fun newSeriesCanMatchDespiteMissingYearAndIncorrectOrigin() = runBlocking {
        val called = mutableListOf<String>()
        val source = ComicKCatalog("safe", { error("Unneeded") }, { query ->
            called.add(query)
            if (query == alternate) listOf(reader) else emptyList()
        }, { manga, _ -> assertEquals("/21n1d", manga.url); listOf(release()) }, requestDetails = { details })
        val update = source.update(title.toManga(), emptyList(), true, true)
        assertEquals(listOf(name, alternate), called)
        assertEquals(JsonPrimitive("21n1d"), update.manga.memo["comicKComixId"])
        assertEquals(tags, update.manga.genre)
        assertEquals("Xiaodaobaishuang", update.manga.author)
        assertEquals(17f, update.chapters.single().chapter_number, 0f)
        val repeat = source.update(update.manga, update.chapters, false, true)
        assertEquals(2, called.size)
        assertEquals(tags, repeat.manga.genre)
    }

    @Test fun formatMismatchNeedsDistinctOriginalAndEnglishNamesAndNoConflictingYear() {
        assertEquals(listOf(name, alternate, "idome no Jinsei"), title.comixQueries)
        assertEquals("21n1d", title.match(listOf(reader)))
        assertNull(title.match(listOf(
            Manga("a", name, listOf(alternate), type = "manhwa"),
            Manga("b", name, listOf(original), type = "manhwa", year = 2024),
            Manga("c", name, listOf(original), type = "manhwa", hasChapters = false),
            Manga("d", name, listOf(name.uppercase() + "!"), type = "manga"),
            Manga("e", "Another title", listOf(original), type = "manga"),
        )))
        assertEquals("same", title.match(listOf(Manga("same", name, listOf(alternate), type = "manga"))))
        assertThrows(Exception::class.java) {
            title.match(listOf(reader, Manga("dup", name, listOf(original), type = "manhwa")))
        }
    }

    @Test fun freshDetailsMustRespectTheCatalogTrackerIdOnTheFirstLookup() = runBlocking {
        val stored = ComicKTitle(title.hid, title.slug, name, "manga", "safe", externalIds = mapOf("anilist" to "123"))
        val conflict = Manga("wrong", name, listOf(original), type = "manhwa",
            links = mapOf("al" to "https://anilist.co/manga/456"))
        val source = ComicKCatalog("safe", { error("Unneeded") }, { listOf(conflict) },
            { _, _ -> error("Conflicting ID") }, requestDetails = { details })
        val result = source.update(stored.toManga(), emptyList(), true, true)
        assertEquals(tags, result.manga.genre)
        assertTrue(result.chapters.isEmpty())
        assertFalse("comicKComixId" in result.manga.memo)
    }

    @Test fun chapterRetryRepairsLegacyFormatOnlyAndKeepsTagsWhenUnmatched() = runBlocking {
        var found = false
        var lookups = 0
        val source = ComicKCatalog("safe", { error("Unneeded") }, { if (found) listOf(reader) else emptyList() },
            { _, _ -> listOf(release()) }, requestDetails = { lookups++; details })
        val legacy = title.toManga().apply { genre = "Manga" }
        val first = source.update(legacy, emptyList(), false, true)
        assertTrue(first.chapters.isEmpty())
        assertEquals(tags, first.manga.genre)
        assertEquals("Busy Crafter", first.manga.artist)
        assertTrue(first.manga.description!!.contains("Global Search"))
        val previous = first.manga.description
        val retry = source.update(first.manga, emptyList(), false, true)
        assertTrue(retry.chapters.isEmpty())
        assertEquals(previous, retry.manga.description)
        found = true
        val later = source.update(first.manga, emptyList(), false, true)
        assertEquals(1, lookups)
        assertEquals(tags, later.manga.genre)
        assertFalse(later.manga.description!!.contains("Global Search"))
        assertEquals(release().url, later.chapters.single().url)
    }

    @Test fun doNotReportOutagesOrExistingLibraryFailuresAsEmptySeries() {
        val offline = ComicKCatalog("safe", { error("Unneeded") }, { throw IOException("Offline") },
            { _, _ -> error("Unneeded") }, requestDetails = { details })
        assertThrows(IOException::class.java) {
            runBlocking { offline.update(title.toManga(), emptyList(), true, true) }
        }
        val empty = ComicKCatalog("safe", { error("Unneeded") }, { error("Mapped") },
            { _, _ -> emptyList() }, requestDetails = { details })
        assertThrows(IOException::class.java) {
            runBlocking { empty.update(title.toManga(), listOf(release()), true, true) }
        }
    }

    @Test fun partialCheckKeepsCreditsAndWarnsAboutMissingSites() = runBlocking {
        val source = ComicKCatalog("safe", { error("Unneeded") }, { throw IOException("Offline") },
            { _, _ -> error("Unneeded") }, providers = listOf(MangaRead { null }), requestDetails = { details })
        val update = source.update(title.toManga(), emptyList(), true, true)
        assertTrue(update.chapters.isEmpty())
        assertEquals(tags, update.manga.genre)
        assertEquals("Xiaodaobaishuang", update.manga.author)
        assertTrue(update.manga.description.orEmpty().contains("did not respond"))
        assertFalse("comicKComixId" in update.manga.memo)
    }

    @Test fun labelSearchCannotChangeTheInternalLookupOfASeriesNamedAfterATag() = runBlocking {
        val named = ComicKTitle("abc", "action", "Action", "manga", "safe", genres = listOf(252))
        val catalog = ComicKCatalog("safe", {
            assertEquals("Action", it.queryParameter("q"))
            assertNull(it.queryParameter("genres"))
            listOf(named)
        }, { error("Unneeded") }, { _, _ -> error("Unneeded") })
        val result = catalog.update(named.toManga(), emptyList(), true, false)
        assertEquals("Fantasy", result.manga.genre)
    }

    @Test fun everySecondLifeLabelFiltersTheCatalogWithPaginationAndNoTextQuery() = runBlocking {
        val requests = mutableListOf<HttpUrl>()
        val source = ComicKCatalog("safe", { requests += it; List(25) { title } },
            { error("Unneeded") }, { _, _ -> error("Unneeded") })
        val expected = listOf("country" to "jp", "demographic" to "3", "genres" to "action",
            "genres" to "fantasy", "genres" to "reincarnation")
        for ((i, label) in title.toManga().genre!!.split(", ").withIndex()) {
            val page = source.browse(2, label)
            assertTrue(page.hasNextPage)
            val url = requests.last()
            assertNull(url.queryParameter("q"))
            assertEquals("2", url.queryParameter("page"))
            assertEquals(listOf("safe"), url.queryParameterValues("content_rating"))
            assertEquals(expected[i].second, url.queryParameter(expected[i].first))
        }
        source.browse(1, "tag:Male Protagonist")
        assertEquals("male-protagonist", requests.last().queryParameter("tags"))
        source.browse(1, "title:Reincarnation")
        assertEquals("Reincarnation", requests.last().queryParameter("q"))
        source.browse(1, "Reincarnation of a Hero")
        assertEquals("Reincarnation of a Hero", requests.last().queryParameter("q"))
    }

    @Test fun chipAndFiltersMergeWithoutDuplicatesOrConflictingCriteria() {
        val filters = ComicKFilters.list()
        val group = filters.single { it.name == "Genre" } as Filter.Group<*>
        val action = group.state.filterIsInstance<Filter.TriState>().single { it.name == "Action" }
        action.state = Filter.TriState.STATE_INCLUDE
        val source = ComicKCatalog("safe", {
            assertEquals(listOf("action"), it.queryParameterValues("genres"))
            listOf(title)
        }, { error("Unneeded") }, { _, _ -> error("Unneeded") })
        runBlocking { source.browse(1, "Action", filters = filters) }
        action.state = Filter.TriState.STATE_EXCLUDE
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { source.browse(1, "Action", filters = filters) }
        }
    }
}
