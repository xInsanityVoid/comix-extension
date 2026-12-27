package eu.kanade.tachiyomi.extension.en.comickreader

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class ComicKPopularTest {
    private fun row(
        id: String,
        rating: String? = "safe",
        violence: String? = "none",
        media: String? = null,
        title: String = "Title $id",
    ) = ComicKTitle(
        id, "slug-$id", title, mediaType = media, contentRating = rating, violenceRating = violence,
    )

    @Test fun weeklyChartUsesTheRankedOrderAndPreservesOnlyThePublicIdentity() = runBlocking {
        val calls = mutableListOf<HttpUrl>()
        val popular = ComicKPopular(request = {
            calls.add(it)
            listOf(row("R6AB5tN_", title = "Zulu"), row("second", title = "Alpha"), row("third", media = "manga"))
        })
        val page = popular.page(1, "suggestive", publicChart = true)
        val url = calls.single()
        assertEquals("https", url.scheme)
        assertEquals("api.comick.dev", url.host)
        assertEquals("/top", url.encodedPath)
        assertEquals("7", url.queryParameter("day"))
        assertEquals("trending", url.queryParameter("type"))
        assertEquals("manga", url.queryParameter("media_type"))
        assertEquals(listOf("Zulu", "Alpha", "Title third"), page.mangas.map { it.title })
        assertEquals("/comic/R6AB5tN_", page.mangas.first().url)
        assertEquals(JsonPrimitive("slug-R6AB5tN_"), page.mangas.first().memo["comicKSlug"])
        assertTrue(page.mangas.none { "comicKMatchInfo" in it.memo })
        assertFalse(page.hasNextPage)
    }

    @Test fun publicChartExcludesGraphicAndNonSafeEntriesEvenWithPermissivePreferences() = runBlocking {
        val popular = ComicKPopular(request = {
            listOf(
                row("first"), row("graphic", violence = "graphic"), row("second", media = "manga"),
                row("suggestive", "suggestive"), row("adult", "erotica"), row("explicit", "pornographic"),
                row("unrated", rating = null), row("unknownViolence", violence = null), row("last"),
            )
        })
        val page = popular.page(1, "pornographic", publicChart = true)
        assertEquals(listOf("/comic/first", "/comic/second", "/comic/last"), page.mangas.map { it.url })
    }

    @Test fun changingPreferencesReappliesTheRatingLimitToTheCachedChart() = runBlocking {
        val calls = mutableListOf<HttpUrl>()
        val popular = ComicKPopular(request = {
            calls.add(it)
            listOf(
                row("s"), row("e", "erotica"), row("g", violence = "graphic"),
                row("unknown", rating = null), row("p", "pornographic"), row("t", "suggestive"),
            )
        })
        suspend fun ids(limit: String, public: Boolean = false) =
            popular.page(1, limit, public).mangas.map { it.url.removePrefix("/comic/") }

        assertEquals(listOf("s"), ids("suggestive", public = true))
        assertEquals(listOf("s", "g"), ids("safe"))
        assertEquals(listOf("s", "g", "t"), ids("suggestive"))
        assertEquals(1, calls.size)
        assertEquals(listOf("s", "e", "g", "t"), ids("erotica"))
        assertEquals(listOf("s", "e", "g", "p", "t"), ids("pornographic"))
        assertEquals(listOf("s"), ids("pornographic", public = true))
        assertEquals(listOf(null, "true", null), calls.map { it.queryParameter("accept_mature_content") })
    }

    @Test fun invalidAndDuplicateEntriesAreRemovedBeforeSlicingPages() = runBlocking {
        val raw = listOf(
            row("1", media = "anime"), row(" "), row("novel", media = "novel"),
            row("excluded", rating = "suggestive"), row("unknown", rating = null),
        ) + (1..27).map { row(it.toString()) } + listOf(row("25", title = "Changed"), row("1"))
        val popular = ComicKPopular(request = { raw })
        val first = popular.page(1, "safe", publicChart = true)
        val second = popular.page(2, "safe", publicChart = true)
        val third = popular.page(3, "safe", publicChart = true)
        assertEquals((1..25).map { "Title $it" }, first.mangas.map { it.title })
        assertEquals(listOf("/comic/26", "/comic/27"), second.mangas.map { it.url })
        assertTrue(first.hasNextPage)
        assertFalse(second.hasNextPage)
        assertTrue(third.mangas.isEmpty())
        assertFalse(third.hasNextPage)
    }

    @Test fun anExactlyFullFinalPageDoesNotAdvertiseAnotherPage() = runBlocking {
        val popular = ComicKPopular(request = { List(50) { row(it.toString()) } })
        assertTrue(popular.page(1, "safe", true).hasNextPage)
        val last = popular.page(2, "safe", true)
        assertEquals(25, last.mangas.size)
        assertFalse(last.hasNextPage)
    }

    @Test fun cachedPagesExpireFromFetchTimeEvenWhenReadAgain() = runBlocking {
        var minutes = 100L
        var requests = 0
        val popular = ComicKPopular(
            request = {
                requests++
                List(26) { row("$requests-$it") }
            },
            now = { TimeUnit.MINUTES.toNanos(minutes) },
        )
        assertEquals("/comic/1-0", popular.page(1, "safe", true).mangas.first().url)
        minutes += 9
        assertEquals("/comic/1-25", popular.page(2, "safe", true).mangas.single().url)
        assertEquals(1, requests)
        minutes += 2
        assertEquals("/comic/2-0", popular.page(1, "safe", true).mangas.first().url)
        assertEquals("/comic/2-25", popular.page(2, "safe", true).mangas.single().url)
        assertEquals(2, requests)
    }
}
