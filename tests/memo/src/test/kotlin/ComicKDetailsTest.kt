package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ComicKDetailsTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val search = ComicKTitle("xwjqdip5", "got-a-gallery-in-the-wild", "Got a Gallery in the Wild",
        country = "kr", contentRating = "safe", mediaType = "manga", status = 1, demographic = 1,
        genres = listOf(12, 244, 245, 252, 282, 314, 244, 9999),
        externalIds = mapOf("mangaupdates" to "exact"))
    private val payload = """
        {"comic":{"hid":"xwjqdip5","slug":"got-a-gallery-in-the-wild","title":"Got a Gallery in the Wild",
          "country":"kr","media_type":"manga","content_rating":"safe","status":1,
          "links":{"al":"217098","urls":{"other":[]}},
          "md_comic_md_genres":[{"md_genres":{"name":"Josei","group":"demographic"}},
              {"md_genres":{"name":"Action","group":"Genre"}},
              {"md_genres":{"name":"Full Color","group":"Format"}},
              {"md_genres":{"name":"Survival","group":"Theme"}}],
          "mu_comic_categories":[{"score":3,"mu_categories":{"title":"Male Protagonist"}},
              {"score":1,"mu_categories":{"title":"full color"}},
              {"score":-2,"mu_categories":{"title":"Incorrect"}}]},
          "demographic":"Shounen","authors":[{"name":"Dal-ah"},{"name":"DUBU"}],"artists":[{"name":"Artist"}]}
    """.trimIndent()

    @Test fun categoryIdsAndDemographicUseSeparateNamespaces() {
        val row = search.toManga()
        assertEquals("Manhwa, Shounen, Action, Adventure, Fantasy, Full Color, Survival", row.genre)
        assertEquals(SManga.ONGOING, row.status)
        assertEquals(SManga.CANCELLED, ComicKTitle("a","a","a",status=3).toManga().status)
        assertEquals(SManga.ON_HIATUS, ComicKTitle("b","b","b",status=4).toManga().status)
    }

    @Test fun detailTagsAndCreditsUseTheExactComicAndRetainTrackerIds() = runBlocking {
        val catalog = ComicKCatalog("suggestive", { error("No text search needed") }, { emptyList() }, { _, _ -> emptyList() },
            requestDetails = { url ->
                assertEquals("https://api.comick.dev/v1.0/comic/got-a-gallery-in-the-wild/",url.toString())
                json.decodeFromString<ComicKDetails>(payload)
            })
        val row = catalog.update(search.toManga(), emptyList(), true, false).manga
        assertEquals("Manhwa, Shounen, Action, Full Color, Survival, Male Protagonist",row.genre)
        assertEquals("Dal-ah, DUBU", row.author)
        assertEquals("Artist", row.artist)
        assertEquals(search.toManga().url, row.url)
        val cached = json.decodeFromJsonElement<ComicKTitle>(row.memo.getValue("comicKMatchInfo"))
        assertEquals(mapOf("anilist" to "217098", "mangaupdates" to "exact"), cached.externalIds)
    }

    @Test fun failedOrMismatchedDetailsUseExactCatalogMatch() = runBlocking {
        for (reason in listOf("wrong-id","outage","rating")) {
            val catalog = ComicKCatalog("suggestive", { listOf(search) }, { emptyList() }, { _, _ -> emptyList() },
                requestDetails = {
                    when(reason) {
                        "wrong-id" -> json.decodeFromString<ComicKDetails>(payload.replace("xwjqdip5","other"))
                        "rating" -> json.decodeFromString<ComicKDetails>(payload.replace("safe","erotica"))
                        else -> throw IOException("unavailable")
                    }
                })
            val row = catalog.update(search.toManga(), emptyList(), true, false).manga
            assertEquals(search.toManga().genre,row.genre)
            assertNull(row.author)
        }
    }

    @Test fun chartRowsAndChapterOnlyUpdatesKeepTheirOwnReaderIdentity() = runBlocking {
        var extra = 0
        val chapter = SChapter.create().apply { url = "title/20m22-series/1-chapter-1" }
        val catalog = ComicKCatalog("suggestive", { listOf(search) }, { emptyList() }, { _, _ -> listOf(chapter) },
            requestDetails = { extra++; json.decodeFromString<ComicKDetails>(payload) })
        val original = search.toManga(summary = true)
        val update = catalog.update(original, listOf(chapter), false, true)
        assertEquals(0, extra)
        assertEquals(JsonPrimitive("20m22"), update.manga.memo["comicKComixId"])
        val full = catalog.update(update.manga, update.chapters, true, false)
        assertEquals(1,extra)
        assertEquals(JsonPrimitive("20m22"), full.manga.memo["comicKComixId"])
        assertSame(update.chapters,full.chapters)
    }

    @Test fun searchFallbackDoesNotEraseKnownCreditsOrCommunityTags() = runBlocking {
        val detail = json.decodeFromString<ComicKDetails>(payload)
        val old = detail.comic.toManga(detail)
        val fallback = ComicKCatalog("suggestive", { listOf(search) }, { emptyList() }, { _, _ -> emptyList() })
        val row = fallback.update(old, emptyList(), true, false).manga
        assertEquals(old.genre, row.genre)
        assertEquals("Dal-ah, DUBU", row.author)
        assertEquals("Artist", row.artist)
    }
}
