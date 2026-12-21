package eu.kanade.tachiyomi.extension.en.comix

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LatestUpdatesTest {
    private fun url(page: Int, vararg types: String) =
        "https://comix.li/browse".toHttpUrl().newBuilder().apply {
            addQueryParameter("sort", "chapter_updated_at:desc")
            addQueryParameter("page", page.toString())
            addQueryParameter("content_rating", "safe,suggestive")
            types.forEach { addQueryParameter("types", it) }
            addQueryParameter("genres_ex", "3")
            addQueryParameter("genres_ex", "87264")
        }.build()

    private fun title(id: String, type: String = "manhwa") = Manga(id, "Title $id", type = type)

    private fun page(vararg rows: Manga, number: Int = 1, last: Int = 10) =
        SearchResponse.Items(rows.toList(), Meta(page = number, lastPage = last))

    private fun SearchResponse.Items.ids() = items.map { it.hid }

    @Test fun `fresh matching titles precede the entire filtered page without changing pagination`() = runBlocking {
        val filtered = url(1, "manhwa", "manhua")
        val requests = mutableListOf<HttpUrl>()
        val primary = List(28) { title("old$it") }
        val broader = page(
            title("new1"), title("excluded", "manga"), title("new2", "manhua"),
            title("old0"), title("behind"), title("old1"), last = 1,
        )
        val result = LatestUpdates().load(filtered) { request ->
            requests.add(request)
            if (request == filtered) page(*primary.toTypedArray()) else broader
        }
        assertEquals(2, requests.size)
        assertEquals(setOf(filtered, url(1)), requests.toSet())
        assertEquals(listOf("new1", "new2") + primary.map { it.hid }, result.ids())
        assertSame(primary.first(), result.items[2])
        assertSame(primary.last(), result.items.last())
        assertTrue(result.hasNextPage())
    }

    @Test fun `broader results cannot extend the final filtered page`() = runBlocking {
        val filtered = url(1, "manhwa")
        val result = LatestUpdates().load(filtered) { request ->
            if (request == filtered) page(title("a"), last = 1) else page(title("new"), title("a"))
        }
        assertEquals(listOf("new", "a"), result.ids())
        assertFalse(result.hasNextPage())
    }

    @Test fun `older disjoint and ambiguous results cannot reorder the filtered page`() = runBlocking {
        val filtered = url(1, "manhwa")
        val primary = page(title("a"), title("b"), title("c"))
        for (broader in listOf(
            page(title("a"), title("behind"), title("b")),
            page(title("unknown"), title("b"), title("c")),
            page(title("b"), title("a"), title("c")),
            page(title("unrelated")),
            page(),
        )) {
            val result = LatestUpdates().load(filtered) { if (it == filtered) primary else broader }
            assertEquals(primary.ids(), result.ids())
            assertTrue(result.hasNextPage())
        }
    }

    @Test fun `a failed broader request leaves the filtered results available`() = runBlocking {
        val filtered = url(1, "manhwa")
        val requests = mutableListOf<HttpUrl>()
        val result = LatestUpdates().load(filtered) { request ->
            requests.add(request)
            if (request != filtered) throw IOException("timeout")
            page(title("a"), title("b"))
        }
        assertEquals(2, requests.size)
        assertEquals(setOf(filtered, url(1)), requests.toSet())
        assertEquals(listOf("a", "b"), result.ids())
    }

    @Test fun `unrestricted or later pages each fetch exactly the requested URL`() = runBlocking {
        for (requested in listOf(url(1), url(2), url(2, "manhwa", "manga"))) {
            val requests = mutableListOf<HttpUrl>()
            val result = LatestUpdates().load(requested) { request ->
                requests.add(request)
                page(title("a"), number = requested.queryParameter("page")!!.toInt())
            }
            assertEquals(listOf(requested), requests)
            assertEquals(listOf("a"), result.ids())
        }
    }

    @Test fun `consecutive pages exclude overlapping IDs including supplemental titles and page one resets`() = runBlocking {
        val latest = LatestUpdates()
        val first = latest.load(url(1, "manhwa")) {
            if (it == url(1)) page(title("new"), title("a")) else page(title("a"), title("b"))
        }
        assertEquals(listOf("new", "a", "b"), first.ids())
        val second = latest.load(url(2, "manhwa")) {
            page(title("new"), Manga("b", "Renamed", type = "manhwa"), title("c"), number = 2)
        }
        assertEquals(listOf("c"), second.ids())
        assertTrue(second.hasNextPage())
        val third = latest.load(url(3, "manhwa")) {
            page(title("c"), title("d"), number = 3, last = 3)
        }
        assertEquals(listOf("d"), third.ids())
        assertFalse(third.hasNextPage())
        val refreshed = latest.load(url(1, "manhwa")) { page(title("d"), title("a")) }
        assertEquals(listOf("d", "a"), refreshed.ids())
        val next = latest.load(url(2, "manhwa")) { page(title("a"), title("b"), number = 2) }
        assertEquals(listOf("b"), next.ids())
    }

    @Test fun `a changed filter does not inherit previous page exclusions`() = runBlocking {
        val latest = LatestUpdates()
        latest.load(url(1, "manhwa")) { page(title("a")) }
        val changed = url(2, "manhwa").newBuilder().setQueryParameter("content_rating", "safe").build()
        val second = latest.load(changed) { page(title("a"), title("b"), number = 2) }
        assertEquals(listOf("a", "b"), second.ids())
    }

    @Test fun bothRequestsStartWhileTheFilteredViewIsLoading() = runBlocking {
        val filtered = url(1, "manhwa")
        val started = CompletableDeferred<Unit>()
        val result = withTimeout(1500L) {
            LatestUpdates().load(filtered) { request ->
                if (request == filtered) {
                    started.await()
                    page(title("a"))
                } else {
                    started.complete(Unit)
                    page(title("b"), title("a"))
                }
            }
        }
        assertEquals(listOf("b", "a"), result.ids())
    }
}
