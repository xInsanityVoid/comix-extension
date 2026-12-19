package eu.kanade.tachiyomi.extension.en.comix

import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.io.File

// Opt in with probeComicK. An optional directory of captured COMIX browse results also
// exercises the reader match without depending on a Tachimanga installation.
suspend fun main(args: Array<String>) {
    val directory = args.firstOrNull()?.takeIf(String::isNotBlank)?.let(::File)
    val json = Json { ignoreUnknownKeys = true }
    val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    var count = 0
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
        checkNotNull(directory)
        val file = directory.resolve("compare-comix.li-search-$q.json")
        val rows = json.parseToJsonElement(file.readText()).jsonObject.getValue("result").jsonObject.getValue("items")
        json.decodeFromJsonElement<List<Manga>>(rows)
    }, readChapters = { _, _ -> emptyList<SChapter>() })
    try {
        for (latest in listOf(false, true)) {
            val first = catalog.browse(1, latest = latest)
            val second = catalog.browse(2, latest = latest)
            check(first.hasNextPage && second.mangas.isNotEmpty())
            check(first.mangas.map { it.url } != second.mangas.map { it.url })
            println("latest=$latest first=${first.mangas.size} second=${second.mangas.size}")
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
                check(updated.manga.memo.getValue("comicKComixId").jsonPrimitive.content == expected)
                println("Matched $q to $expected with a working cover")
            }
        }
    } finally {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
