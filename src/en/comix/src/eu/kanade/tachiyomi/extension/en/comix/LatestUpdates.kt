package eu.kanade.tachiyomi.extension.en.comix

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl

internal class LatestUpdates {
    private class PreviousPage(val feed: HttpUrl, val number: Int, val ids: Set<String>)

    @Volatile
    private var previous: PreviousPage? = null

    suspend fun load(url: HttpUrl, fetch: suspend (HttpUrl) -> SearchResponse.Items): SearchResponse.Items {
        val page = url.queryParameter("page")?.toIntOrNull() ?: 1
        val feed = url.newBuilder().removeAllQueryParameters("page").build()
        val types = url.queryParameterValues("types").filterNotNull().toSet()
        val result = if (page == 1 && types.isNotEmpty()) {
            coroutineScope {
                // COMIX caches the type-specific and general lists independently. Keep the
                // same rating, demographic and genre restrictions on both requests.
                val broader = async {
                    try {
                        withTimeoutOrNull(3500L) {
                            fetch(url.newBuilder().removeAllQueryParameters("types").build())
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                val selected = fetch(url)
                val recent = broader.await()?.items.orEmpty().filter { it.type in types }
                val first = selected.items.firstOrNull()?.hid
                val boundary = recent.indexOfFirst { it.hid == first }
                // Relative times are frozen when each page is cached. Only take the
                // prefix ahead of the selected list's first title in the site's own order.
                if (boundary > 0) {
                    val existing = selected.items.mapTo(mutableSetOf(), Manga::hid)
                    val newTitles = recent.take(boundary).filterNot { it.hid in existing }
                    selected.withItems(newTitles + selected.items)
                } else {
                    selected
                }
            }
        } else {
            fetch(url)
        }

        // Adjacent pages can overlap as new chapters arrive. Never reuse a cached response.
        val preceding = previous?.takeIf { it.feed == feed && it.number == page - 1 }
        val unique = result.items.distinctBy(Manga::hid)
        val rows = if (preceding == null) unique else unique.filterNot { it.hid in preceding.ids }
        previous = PreviousPage(feed, page, unique.mapTo(mutableSetOf(), Manga::hid))
        return result.withItems(rows)
    }
}
