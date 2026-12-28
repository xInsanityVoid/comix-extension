package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.nodes.Document
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.io.File
import org.jsoup.Jsoup

// Opt in with probeComicK. An optional directory of captured COMIX browse results also
// exercises the reader match without depending on a Tachimanga installation.
suspend fun main(args: Array<String>) {
    val directory = args.firstOrNull()?.takeIf(String::isNotBlank)?.let(::File)
    val json = Json { ignoreUnknownKeys = true }
    val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    var count = 0
    val useComix = System.getenv("COMICK_SKIP_COMIX") != "1"
    fun req(url: HttpUrl) = Request.Builder().url(url).header("Referer", "https://" + url.host + "/")
    suspend fun document(url: String): Document? = withContext(Dispatchers.IO) {
        client.newCall(req(url.toHttpUrl()).build()).execute().use { response ->
            if (response.code == 404) null else {
                check(response.isSuccessful) { "$url returned HTTP " + response.code }
                Jsoup.parse(response.body.string(), response.request.url.toString())
            }
        }
    }
    suspend fun siteJson(url: HttpUrl): JsonObject = withContext(Dispatchers.IO) {
        client.newCall(req(url).header("Accept","application/json").build()).execute().use { response ->
            check(response.isSuccessful) { "$url returned HTTP " + response.code }
            json.parseToJsonElement(response.body.string()).jsonObject
        }
    }
    val koma = KomaScans(::document)
    val providers = listOf(koma, MangaRead(::document), Scanlator(::document), MangaDex(::siteJson), Webtoon(::document, ::siteJson))
    val samples = mutableSetOf<String>()
    val catalog = ComicKCatalog("suggestive", request = { url ->
        if (count++ > 0) Thread.sleep(650)
        val req = Request.Builder().url(url)
            .header("Accept", "application/json").header("Origin", "https://comick.dev")
            .header("Referer", "https://comick.dev/").build()
        client.newCall(req).execute().use { response ->
            check(response.isSuccessful) { "ComicK catalog returned HTTP " + response.code }
            json.decodeFromString<List<ComicKTitle>>(response.body.string())
        }
    }, searchReader = { q ->
        check(useComix)
        checkNotNull(directory)
        val file = directory.resolve("compare-comix.li-search-$q.json")
        val rows = json.parseToJsonElement(file.readText()).jsonObject.getValue("result").jsonObject.getValue("items")
        json.decodeFromJsonElement<List<Manga>>(rows)
    }, readChapters = { manga, _ ->
        val id = manga.url.removePrefix("/")
        val file = checkNotNull(directory).resolve("full-$id.json")
        if (file.exists()) {
            val list = json.decodeFromString<ChapterList>(file.readText())
            val releases = list.releases(id, emptyList(), false)
            check(releases.size == list.chapters.map { it.id }.distinct().size)
            check(releases.knownReleaseIds().size == releases.size)
            check(releases.map { it.url }.distinct().size == releases.size)
            releases
        } else {
            listOf(SChapter.create().apply { url = "title/$id-series/123-chapter-1" })
        }
    }, providers = providers, useComix = useComix, verifyLatest = { chapter ->
        val pages = koma.pages(chapter)
        val url = checkNotNull(pages.first().imageUrl)
        client.newCall(Request.Builder().url(url).head().build()).execute().use {
            println("KOMA newest " + chapter.name + " HTTP " + it.code)
            it.code != 404 && it.code != 410
        }
    })
    try {
        val first = catalog.browse(1)
        val second = catalog.browse(2)
        check(first.hasNextPage && second.mangas.isNotEmpty())
        check(first.mangas.map { it.url } != second.mangas.map { it.url })
        println("Catalog first=${first.mangas.size} second=${second.mangas.size}")
        if (directory != null && directory.resolve("latest-1.json").isFile) {
            val updates = ComicKLatest { url ->
                val batch = url.queryParameter("page")
                val data = directory.resolve("latest-$batch.json").readText()
                json.decodeFromString<List<ComicKUpdate>>(data)
            }
            val a = updates.page(1, "suggestive", "uploads", false)
            val b = updates.page(2, "suggestive", "uploads", false)
            check(a.mangas.isNotEmpty() && b.mangas.isNotEmpty())
            val combined = a.mangas + b.mangas
            check(combined.distinctBy { it.url }.size == combined.size)
            println("Latest first=${a.mangas.size} second=${b.mangas.size}")
        }
        val cases = json.parseToJsonElement(checkNotNull(object {}.javaClass.getResource("/comick-matches.json")).readText()).jsonArray
        for (case in cases) {
            val entry = case.jsonObject.getValue("catalog").jsonObject
            val q = entry.getValue("title").jsonPrimitive.content
            val row = catalog.browse(1, q).mangas.first()
            check(row.url == "/comic/" + entry.getValue("hid").jsonPrimitive.content)
            val request = Request.Builder().url(checkNotNull(row.thumbnail_url))
                .header("Origin", "https://comix.li").header("Referer", "https://comix.li/").build()
            client.newCall(request).execute().use {
                check(it.isSuccessful && it.body.contentType()?.type == "image" && it.body.bytes().size > 1000) { "Cover status " + it.code }
            }
            if (directory != null) {
                val updated = catalog.update(row, emptyList(), fetchDetails = true, fetchChapters = true)
                val expected = case.jsonObject.getValue("expectedHid").jsonPrimitive.content
                if (useComix) check(updated.manga.memo.getValue("comicKComixId").jsonPrimitive.content == expected)
                val rows = updated.chapters
                check(rows.isNotEmpty() && rows.map { it.url }.toSet().size == rows.size)
                check(useComix || rows.none { it.providerKey() == "title" })
                val bySource = rows.groupBy { it.providerKey() }
                val latest = rows.first().chapter_number
                println("$q " + bySource.mapValues { it.value.size } + " highest " + latest +
                    " choices " + rows.filter { it.chapter_number == latest }.map { it.name })
                for ((key, site) in bySource) {
                    if (key == "title") continue
                    val chapter = site.first()
                    val provider = checkNotNull(providers.forChapter(chapter))
                    check(provider.webUrl(chapter).startsWith("https://"))
                    check(site.all { it.name.endsWith(" · " + provider.label) })
                    if (!samples.add(key) && !(key == "mangaread" && expected == "eqyg")) continue
                    val pages = provider.pages(chapter)
                    check(pages.isNotEmpty()) { "Missing pages for " + provider.webUrl(chapter) }
                    val url = checkNotNull(pages.first().imageUrl)
                    val image = Request.Builder().url(url)
                    if (key == "webtoon") image.header("Referer", "https://www.webtoons.com/")
                    if (key == "mangaread") image.header("Referer", "https://www.mangaread.org/")
                    if (key == "mangadex") image.header("Referer", "https://mangadex.org/")
                    client.newCall(image.build()).execute().use {
                        check(it.isSuccessful && it.body.contentType()?.type == "image" && it.body.bytes().size > 1000) { "Image failed on $key " + it.code }
                        println("Opened " + chapter.name + " pages=" + pages.size + " first image HTTP " + it.code)
                    }
                }
            }
        }
        if (directory != null) check(samples == providers.map { it.key }.toSet()) { "Tested readers $samples" }
    } finally {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
