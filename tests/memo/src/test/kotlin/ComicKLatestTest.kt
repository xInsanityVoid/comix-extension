package eu.kanade.tachiyomi.extension.en.comickreader

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ComicKLatestTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun row(id: String, lang: String = "en", rating: String = "safe", type: String? = null) =
        ComicKUpdate(ComicKTitle(id, "slug-$id", id, mediaType = type, contentRating = rating), lang)

    @Test fun uploadsUseTheNestedComicAndKeepOlderChapterReleasesInSiteOrder() = runBlocking {
        val raw = """[
            {"hid":"chapterA","lang":"en","chap":"88","count":4,"md_comics":{
                "hid":"comicA","slug":"light-of-arad","title":"Light of Arad: Forerunner",
                "country":"kr","content_rating":"safe","last_chapter":120,
                "genres":[244,252],"md_covers":[{"b2key":"aa.png"}]}},
            {"hid":"chapterB","lang":"en","chap":"176","count":1,"md_comics":{
                "hid":"comicB","slug":"under-ninja","title":"Under Ninja","content_rating":"suggestive"}},
            {"hid":"chapterC","lang":"pt-br","chap":"99","md_comics":{
                "hid":"comicA","slug":"light-of-arad","title":"Duplicate","content_rating":"safe"}}
        ]"""
        val updates = ComicKLatest { url ->
            assertEquals("https",url.scheme)
            assertEquals("api.comick.dev",url.host)
            assertEquals("/chapter/",url.encodedPath)
            assertEquals("manga",url.queryParameter("media_type"))
            assertEquals("new",url.queryParameter("order"))
            assertEquals("1",url.queryParameter("page"))
            assertEquals(listOf("safe","suggestive"),url.queryParameterValues("content_rating"))
            assertNull(url.queryParameter("sort"))
            assertNull(url.queryParameter("lang"))
            assertNull(url.queryParameter("has_images"))
            json.decodeFromString<List<ComicKUpdate>>(raw)
        }
        val page = updates.page(1, "suggestive", "new", false)
        assertTrue(page.hasNextPage)
        assertEquals(listOf("/comic/comicA","/comic/comicB"), page.mangas.map { it.url })
        val first = page.mangas.first()
        assertEquals("Light of Arad: Forerunner", first.title)
        assertEquals("Manhwa, Action, Fantasy", first.genre)
        assertEquals("https://meo.comick.pictures/aa.png", first.thumbnail_url)
        assertEquals("https://comick.dev/comic/light-of-arad", ComicKCatalog.webUrl(first))
        assertEquals(JsonPrimitive("light-of-arad"), first.memo["comicKSlug"])
        assertFalse("comicKMatchInfo" in first.memo)
    }

    @Test fun groupedPagesCanBeShortOverlappingOrEntirelyPreviouslySeen() = runBlocking {
        val calls = mutableListOf<Int>()
        val feed = ComicKLatest { url ->
            val n = url.queryParameter("page")!!.toInt()
            calls += n
            when (n) {
                1 -> listOf(row("a"))
                2 -> listOf(row("a"))
                3 -> listOf(row("b"), row("a"), row("c"))
                4 -> listOf(row("b"), row("d"))
                5 -> emptyList()
                else -> error("Request beyond end")
            }
        }
        suspend fun read(n: Int) = feed.page(n,"suggestive","new",false)
        assertTrue(read(1).hasNextPage)
        val second = read(2)
        assertEquals(listOf("b","c"),second.mangas.map {it.title})
        assertSame(second,read(2))
        assertEquals("d",read(3).mangas.single().title)
        assertFalse(read(4).hasNextPage)
        assertTrue(read(5).mangas.isEmpty())
        assertEquals(listOf(1,2,3,4,5),calls)
    }

    @Test fun firstPageRefreshResetsDeduplicationAndSettingsAreIsolated() = runBlocking {
        val calls = mutableListOf<HttpUrl>()
        val feed = ComicKLatest { url ->
            calls += url
            listOf(row("pt","pt-br"), row("en"), row("adult",rating="erotica"),
                row("anime",type="anime"), row("suggestive",rating="suggestive"), ComicKUpdate(null))
        }
        assertEquals(listOf("pt","en","suggestive"),feed.page(1,"suggestive","new",false).mangas.map {it.title})
        assertEquals(listOf("pt","en","suggestive"),feed.page(1,"suggestive","new",false).mangas.map {it.title})
        assertEquals(listOf("en"),feed.page(2,"safe","hot",true).mangas.map {it.title})
        assertEquals(listOf("safe"),calls.last().queryParameterValues("content_rating"))
        assertEquals("en",calls.last().queryParameter("lang"))
        assertEquals("hot",calls.last().queryParameter("order"))
        assertEquals("2",calls.last().queryParameter("page"))
        assertEquals(3,calls.size)
    }

    @Test fun errorsAreRetryableAndDoNotSwitchToSearch() = runBlocking {
        var failed = false
        val feed = ComicKLatest { url ->
            assertEquals("/chapter/",url.encodedPath)
            when(url.queryParameter("page")) {
                "1" -> listOf(row("first"))
                "2" -> if (!failed) { failed=true; throw IOException("Unavailable") } else listOf(row("first"),row("second"))
                else -> error("Unexpected batch")
            }
        }
        feed.page(1,"safe","new",false)
        assertThrows(IOException::class.java) { runBlocking { feed.page(2,"safe","new",false) } }
        val retry = feed.page(2,"safe","new",false)
        assertEquals(listOf("second"), retry.mangas.map { it.title })
    }

    @Test fun invalidPayloadIsNotAnEmptyFeed() {
        val feed = ComicKLatest { listOf(ComicKUpdate(null)) }
        assertThrows(IOException::class.java) { runBlocking { feed.page(1,"safe","new",false) } }
    }

    @Test fun lastDocumentedBatchStopsWithoutFetchingPage101() = runBlocking {
        val feed = ComicKLatest { url ->
            assertEquals("100",url.queryParameter("page"))
            listOf(row("last"))
        }
        val end = feed.page(100,"safe","new",false)
        assertEquals("last",end.mangas.single().title)
        assertFalse(end.hasNextPage)
        assertTrue(feed.page(101,"safe","new",false).mangas.isEmpty())
    }
}
