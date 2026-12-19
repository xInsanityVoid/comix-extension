package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WebtoonTest {
    private val base = "https://www.webtoons.com"
    private val series = "/en/fantasy/the-shepherd-wizard"
    private val title = ComicKTitle(
        "test", "01-shepherd-mage", "Shepherd Mage",
        titles = listOf(ComicKTitle.Alias("The Shepherd Wizard", "en")),
        country = "kr", year = 2022,
    )

    private fun card(name: String, id: Int = 10039, type: String = "WEBTOON") = """
        <ul class="webtoon_list"><li>
          <a class="link _card_item" data-title-no="$id" data-webtoon-type="$type" href="$base$series/list?title_no=$id">
            <div class="info_text"><strong class="title">$name</strong></div>
          </a>
        </li></ul>
    """

    private fun link(no: Int, id: Int = 10039) = "$series/episode-$no/viewer?title_no=$id&episode_no=$no"

    private fun episode(no: Int, id: Int = 10039, extra: String = "", name: String = "Episode $no") = """
        {"episodeNo":$no,"episodeTitle":"$name","viewerLink":"${link(no, id)}",
         "exposureDateMillis":1660000000000,"displayUp":true,"hasBgm":false$extra}
    """

    private fun response(vararg rows: String, cursor: Int = 0) = Json.parseToJsonElement(
        """{"success":true,"result":{"episodeList":[${rows.joinToString()}],"nextCursor":$cursor}}""",
    ).jsonObject

    private fun saved(no: Int, id: Int = 10039) = SChapter.create().apply { url = "webtoon" + link(no, id) }

    @Test
    fun matchesExactEnglishOriginalAndReturnsOnlyPublicEpisodesNewestFirst() = runBlocking {
        val source = Webtoon({ url ->
            assertEquals("The Shepherd Wizard", url.toHttpUrl().queryParameter("keyword"))
            Jsoup.parse(card("The Shepherd Wizard Returns", 200) + card("The Shepherd Wizard", 300, "CANVAS") + card("The Shepherd Wizard"))
        }, { url ->
            assertEquals("https://m.webtoons.com/api/v1/webtoon/10039/episodes?pageSize=99999", url.toString())
            response(
                episode(1, name = "Episode 0: Sheep &amp; magic"), episode(2), episode(2),
                episode(3, extra = ""","isPaid":true"""), episode(4, extra = ""","isLocked":true"""),
                episode(5).replace("1660000000000", "4102444800000"),
                episode(6).replace("\"${link(6)}\"", "null"),
            )
        })
        val chapters = source.chapters(title, emptyList())
        assertEquals(listOf(2f, 0f), chapters.map { it.chapter_number })
        assertEquals("Episode 0: Sheep & magic", chapters.last().name)
        assertEquals("Official", chapters.first().scanlator)
        assertEquals("webtoon" + link(2), chapters.first().url)
        assertEquals(base + link(2), source.webUrl(chapters.first()))
        assertEquals(1660000000000L, chapters.first().date_upload)
    }

    @Test
    fun triesEnglishAliasAndAvoidsAmbiguousOrOlderUnrelatedSeries() = runBlocking {
        val source = Webtoon({ url ->
            val key = url.toHttpUrl().queryParameter("keyword")
            Jsoup.parse(if (key == "Shepherd Mage") card("Shepherd Mage") else card("Shepherd Mage II"))
        }, { response(episode(1)) })
        val earlier = ComicKTitle("test", "01-shepherd-mage", "Shepherd Mage",
            titles = listOf(ComicKTitle.Alias("The Shepherd Wizard", "en")), country = "kr", year = 2021)
        assertEquals(1, source.chapters(earlier, emptyList()).size)
        val unrelated = ComicKTitle("renamed", "shepherd-mage", "Shepherd Mage", country = "kr", year = 2025)
        assertTrue(source.chapters(unrelated, emptyList()).isEmpty())
        val ambiguous = Webtoon({ Jsoup.parse(card("Shepherd Mage") + card("Shepherd Mage", 300)) }, { error("Ambiguous match") })
        assertTrue(ambiguous.chapters(earlier, emptyList()).isEmpty())
    }

    @Test
    fun refreshUsesSavedSeriesAndRejectsCrossSeriesAndIncompleteResults() {
        val source = Webtoon({ error("No search on refresh") }, { response(episode(1).replace("episode-1/", "new-slug/")) })
        val old = saved(1)
        val earlier = ComicKTitle("test", "shepherd-mage", "Shepherd Mage", country = "kr")
        assertEquals(old.url, runBlocking { source.chapters(earlier, listOf(old)).single().url })
        assertThrows(IllegalStateException::class.java) {
            runBlocking { source.chapters(earlier, listOf(old, saved(2, 200))) }
        }
        val wrongSeries = Webtoon({ null }, { response(episode(1, 200)) })
        assertThrows(IllegalStateException::class.java) { runBlocking { wrongSeries.chapters(earlier, listOf(old)) } }
        val partial = Webtoon({ null }, { response(episode(1), cursor = 10) })
        assertThrows(IllegalStateException::class.java) { runBlocking { partial.chapters(earlier, listOf(old)) } }
    }

    @Test
    fun readsOnlyViewerImagesInOrderAndChecksRedirectsAndHosts() {
        val first = "https://webtoon-phinf.pstatic.net/first.jpg?type=q90"
        val second = "https://webtoon-phinf.pstatic.net/second.png"
        fun source(no: Int, image: String) = Webtoon({ url ->
            assertEquals(base + link(2), url)
            Jsoup.parse("""
                <link rel="canonical" href="$base${link(no)}">
                <img data-url="https://example.org/banner.jpg">
                <div id="_imageList"><img data-url="$image"><img data-url="$second"></div>
            """)
        }, { error("No chapter list request in reader") })
        val valid = source(2, first)
        val pages = runBlocking { valid.pages(saved(2)) }
        assertEquals(listOf(first, second), pages.map { it.imageUrl })
        assertEquals(listOf(0, 1), pages.map { it.index })
        assertThrows(IllegalStateException::class.java) { runBlocking { source(3, first).pages(saved(2)) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { source(2, "https://example.org/wrong.jpg").pages(saved(2)) } }
        assertThrows(IllegalArgumentException::class.java) { valid.webUrl(SChapter.create().apply { url = "webtoon//example.org" }) }
    }
}
