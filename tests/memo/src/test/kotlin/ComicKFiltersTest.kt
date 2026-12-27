package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ComicKFiltersTest {
    private val base = "https://api.comick.dev/v1.0/search?sort=user_follow_count&page=2&content_rating=safe&content_rating=suggestive".toHttpUrl()

    private fun query(customize: FilterList.() -> Unit = {}) = base.newBuilder().also {
        ComicKFilters.apply(it, ComicKFilters.list().apply(customize), listOf("safe", "suggestive"))
    }.build()

    private fun FilterList.named(name: String) = single { it.name == name }
    private fun FilterList.item(group: String, name: String) =
        (named(group) as Filter.Group<*>).state.filterIsInstance<Filter<*>>().single { it.name == name }

    private fun FilterList.choose(name: String, value: String) {
        val filter = named(name) as Filter.Select<*>
        filter.state = filter.values.indexOfFirst { it == value }
    }

    private fun FilterList.text(name: String, value: String) {
        (named(name) as Filter.Text).state = value
    }

    @Test fun defaultsPreserveTheExistingQueryAndEachListIsIndependent() {
        assertEquals(base, query())
        assertEquals("rating", query { choose("Sort by", "Weighted rating") }.queryParameter("sort"))
        assertEquals(base, query())
    }

    @Test fun filtersUseRepeatedSlugsAndPreserveExclusions() {
        val result = query {
            (item("Genre", "Action") as Filter.TriState).state = Filter.TriState.STATE_INCLUDE
            (item("Theme", "Martial Arts") as Filter.TriState).state = Filter.TriState.STATE_INCLUDE
            (item("Format", "Full Color") as Filter.TriState).state = Filter.TriState.STATE_INCLUDE
            (item("Content", "Sexual Violence") as Filter.TriState).state = Filter.TriState.STATE_EXCLUDE
            text("Tags", "Smart Male Lead, -weak-to-strong, Magic, magic, Wizard/s")
        }
        assertEquals(listOf("action", "martial-arts", "full-color"), result.queryParameterValues("genres"))
        assertEquals(listOf("sexual-violence"), result.queryParameterValues("excludes"))
        assertEquals(listOf("smart-male-lead", "magic", "wizard-s"), result.queryParameterValues("tags"))
        assertEquals(listOf("weak-to-strong"), result.queryParameterValues("excluded-tags"))
        assertEquals("2", result.queryParameter("page"))
    }

    @Test fun statusIsSeparateFromTranslationAndOriginIncludesBothManhuaRegions() {
        val result = query {
            (item("Origin", "Manhwa (Korea)") as Filter.CheckBox).state = true
            (item("Origin", "Manhua (China and Taiwan)") as Filter.CheckBox).state = true
            (item("Demographic", "Shounen") as Filter.CheckBox).state = true
            (item("Demographic", "Seinen") as Filter.CheckBox).state = true
            choose("Status", "Hiatus")
            (named("Completed translations only") as Filter.CheckBox).state = true
            choose("Violence", "Non-graphic")
        }
        assertEquals(listOf("kr", "cn", "tw"), result.queryParameterValues("country"))
        assertEquals(listOf("1", "3"), result.queryParameterValues("demographic"))
        assertEquals("4", result.queryParameter("status"))
        assertEquals("true", result.queryParameter("completed"))
        assertEquals("none", result.queryParameter("violence_rating"))
        assertEquals("3", query { choose("Status", "Cancelled") }.queryParameter("status"))
        assertNull(query { choose("Status", "Completed") }.queryParameter("completed"))
    }

    @Test fun selectionsCanNarrowButNeverExpandTheSavedContentRating() {
        val result = query {
            (item("Content rating", "Safe") as Filter.CheckBox).state = true
            (item("Content rating", "Erotica") as Filter.CheckBox).state = true
        }
        assertEquals(listOf("safe"), result.queryParameterValues("content_rating"))
        assertThrows(IllegalArgumentException::class.java) {
            query { (item("Content rating", "Erotica") as Filter.CheckBox).state = true }
        }
    }

    @Test fun chapterAndPublicationRangesAndDecimalRatingUseDocumentedParameters() {
        val result = query {
            text("Minimum chapters", " 25 ")
            text("Maximum chapters", "120")
            text("Minimum rating (0–10)", "8.5")
            text("Publication year from", "2022")
            text("Publication year to", "2026")
            text("Added in the last N days", "60")
        }
        assertEquals("25", result.queryParameter("minimum"))
        assertEquals("120", result.queryParameter("maximum"))
        assertEquals("8.5", result.queryParameter("minimum_rating"))
        assertEquals("2022", result.queryParameter("from"))
        assertEquals("2026", result.queryParameter("to"))
        assertEquals("60", result.queryParameter("time"))
    }

    @Test fun invalidRangesAndOversizedRequestsFailBeforeSending() {
        val invalid = listOf<FilterList.() -> Unit>(
            { text("Minimum chapters", "-2") },
            { text("Minimum chapters", "99"); text("Maximum chapters", "25") },
            { text("Publication year from", "2024"); text("Publication year to", "2022") },
            { text("Minimum rating (0–10)", "10.5") },
            { text("Tags", "magic, -magic") },
            { text("Tags", (1..11).joinToString(",")) },
            {
                (named("Genre") as Filter.Group<*>).state.filterIsInstance<Filter.TriState>()
                    .take(11).forEach { it.state = Filter.TriState.STATE_INCLUDE }
            },
        )
        invalid.forEach { setup -> assertThrows(IllegalArgumentException::class.java) { query(setup) } }
    }

    @Test fun labelsUseMangaTermsOnlyAndIgnoreDuplicatesAndUnknownIds() {
        val ids = listOf(7, 244, 245, 252, 272, 274, 279, 282, 303, 305, 314, 303, 5, 99999)
        assertEquals(
            listOf("Action", "Adventure", "Fantasy", "Supernatural", "Long Strip", "Adaptation", "Full Color", "Magic", "Monsters", "Survival"),
            ComicKFilters.labels(ids),
        )
        assertEquals(84, ComicKFilters.labels((1..330).toList()).size)
    }
}
