package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class MangaDexTest {
    private val manga = "75a4de8c-094f-4a2f-ac69-00a0b850ec59"
    private val release = "eab7a37a-9fff-4179-913b-0f193e208fd7"
    private val other = "d65f4c46-9e71-482c-9959-3a3c469eac29"
    private val title = ComicKTitle(
        "hid", "01-martial-art-alone", "Martial Arts Alone",
        externalIds = mapOf("mangaupdates" to "96l83yc", "myanimelist" to "168366"),
        titles = listOf(ComicKTitle.Alias("Martial Arts Alone", "en"), ComicKTitle.Alias("Solo Martial Arts", "en")),
        country = "kr", year = 2023,
    )

    private fun saved(series: String = manga) = SChapter.create().apply { url = "mangadex/$series/$release" }
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    private fun candidate(id: String = manga, links: String = "{}", lang: String = "ko", year: Int = 2023) = """
        {"id":"$id","type":"manga","attributes":{"title":{"ko-ro":"Nahonja Mugong"},
         "altTitles":[{"en":"Martial Arts Alone"}],"originalLanguage":"$lang","year":$year,"links":$links}}
    """

    private fun feed(offset: Int, total: Int, vararg rows: String) = json(
        """{"result":"ok","data":[${rows.joinToString()}],"limit":500,"offset":$offset,"total":$total}""",
    )

    private fun chapter(
        id: String = release,
        number: String = "77",
        fields: String = "",
        lang: String = "en",
        pages: Int = 48,
        group: String? = "ManhwaFreak",
        series: String = manga,
    ): String {
        val team = group?.let { """,{"id":"group-id","type":"scanlation_group","attributes":{"name":"$it"}}""" }.orEmpty()
        return """
            {"id":"$id","type":"chapter","attributes":{"chapter":"$number","pages":$pages,"translatedLanguage":"$lang",
              "publishAt":"2024-06-27T00:28:30+00:00","volume":"1"$fields},
              "relationships":[{"type":"manga","id":"$series"}$team]}
        """
    }

    @Test fun `identifies a translated title and preserves distinct releases and scanlators`() = runBlocking {
        val queries = mutableListOf<String>()
        val dex = MangaDex { url ->
            assertEquals("api.mangadex.org", url.host)
            when (url.encodedPath) {
                "/manga" -> {
                    val query = checkNotNull(url.queryParameter("title"))
                    queries += query
                    val hit = candidate(links = """{"mu":"96l83yc","mal":"168366"}""")
                    val conflict = candidate(other, """{"mu":"96l83yc","mal":"1234"}""")
                    if (query == "Martial Arts Alone") json("""{"data":[$conflict]}""") else json("""{"data":[$hit,$conflict]}""")
                }
                "/manga/$manga/feed" -> {
                    assertEquals("en", url.queryParameter("translatedLanguage[]"))
                    assertEquals("scanlation_group", url.queryParameter("includes[]"))
                    assertEquals("desc", url.queryParameter("order[chapter]"))
                    when (url.queryParameter("offset")) {
                        "0" -> feed(0, 3, chapter(), chapter(other, group = "Other group"))
                        "2" -> feed(2, 3, chapter(release.dropLast(1) + "8", "76.5", ",\"title\":\"Interlude\"", group = null))
                        else -> error(url)
                    }
                }
                else -> error(url)
            }
        }
        val rows = dex.chapters(title, emptyList())
        assertEquals(listOf("Martial Arts Alone", "Solo Martial Arts"), queries)
        assertEquals(listOf(77f, 77f, 76.5f), rows.map { it.chapter_number })
        assertEquals(3, rows.distinctBy { it.url }.size)
        assertEquals("mangadex/$manga/$release", rows.first().url)
        assertEquals("https://mangadex.org/chapter/$release", dex.webUrl(rows.first()))
        assertEquals("Chapter 77", rows.first().name)
        assertEquals("ManhwaFreak", rows.first().scanlator)
        assertEquals("Other group", rows[1].scanlator)
        assertNull(rows.last().scanlator)
        assertEquals("Chapter 76.5 - Interlude", rows.last().name)
        assertEquals(Instant.parse("2024-06-27T00:28:30Z").toEpochMilli(), rows.first().date_upload)
    }

    @Test fun `without tracker links only a single exact alias with matching year and format is accepted`() = runBlocking {
        for (rows in listOf(candidate(lang = "ja"), candidate(year = 2022), candidate() + "," + candidate(other))) {
            val dex = MangaDex {
                assertEquals("/manga", it.encodedPath)
                json("""{"data":[$rows]}""")
            }
            assertTrue(dex.chapters(title, emptyList()).isEmpty())
        }
        val dex = MangaDex {
            if (it.encodedPath == "/manga") json("""{"data":[${candidate()}]}""") else feed(0, 1, chapter())
        }
        assertEquals("Chapter 77", dex.chapters(title, emptyList()).single().name)
    }

    @Test fun `library updates avoid another search and skip inaccessible external or non-English releases`() = runBlocking {
        val dex = MangaDex {
            assertEquals("/manga/$manga/feed", it.encodedPath)
            feed(
                0, 5,
                chapter(release.dropLast(1) + "1", fields = ",\"externalUrl\":\"https://publisher.example/77\""),
                chapter(release.dropLast(1) + "2", pages = 0),
                chapter(release.dropLast(1) + "3", fields = ""","isUnavailable":true"""),
                chapter(release.dropLast(1) + "4", lang = "fr"),
                chapter(),
            )
        }
        assertEquals(saved().url, dex.chapters(title, listOf(saved())).single().url)
    }

    @Test fun `rejects mixed series IDs and incomplete or repeated pagination`() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { MangaDex { throw AssertionError("Unexpected lookup") }.chapters(title, listOf(saved(), saved(other))) }
        }
        for (bad in listOf(feed(1, 2), feed(1, 2, chapter()), feed(0, 2, chapter()), feed(1, 2, chapter(other, series = other)))) {
            val dex = MangaDex { if (it.queryParameter("offset") == "0") feed(0, 2, chapter()) else bad }
            assertThrows(IllegalStateException::class.java) { runBlocking { dex.chapters(title, listOf(saved())) } }
        }
    }

    @Test fun `uses fresh at-home metadata and image order without using a saved arbitrary URL`() = runBlocking {
        val hosts = listOf("node.mangadex.network", "uploads.mangadex.org")
        var calls = 0
        val dex = MangaDex {
            assertEquals("/at-home/server/$release", it.encodedPath)
            assertEquals("true", it.queryParameter("forcePort443"))
            json(
                """{"result":"ok","baseUrl":"https://${hosts[calls++]}/prefix",
                  "chapter":{"hash":"ab12","data":["1.jpg","2.jpg"],"dataSaver":["small.jpg"]}}""",
            )
        }
        for (host in hosts) {
            val images = dex.pages(saved()).map { it.imageUrl }
            assertEquals(listOf(1, 2).map { "https://$host/prefix/data/ab12/$it.jpg" }, images)
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { dex.pages(saved("../outside")) } }
        assertEquals(2, calls)
    }
}
