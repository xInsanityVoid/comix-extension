package eu.kanade.tachiyomi.extension.en.comickreader

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class ComicKDetails(
    val comic: ComicKTitle,
    val demographic: String? = null,
    private val authors: List<Credit>? = null,
    private val artists: List<Credit>? = null,
) {
    @Serializable
    class Credit(val name: String)

    private fun names(credits: List<Credit>?) = credits.orEmpty().map { it.name.trim() }
        .filter(String::isNotEmpty).distinct().joinToString(", ").ifEmpty { null }

    val authorNames get() = names(authors)
    val artistNames get() = names(artists)
}

@Serializable
internal class ComicKGenreLink(@SerialName("md_genres") private val genre: Genre? = null) {
    @Serializable
    class Genre(val name: String, val group: String? = null)

    // Lower-case groups refer to the anime catalog, including conflicting demographics.
    fun mangaName() = when (genre?.group) {
        "Genre", "Format", "Theme", "Content" -> genre.name
        else -> null
    }
}

@Serializable
internal class ComicKCategory(
    @SerialName("mu_categories") private val category: Category? = null,
    private val score: Int? = null,
) {
    @Serializable
    class Category(val title: String)

    fun label() = category?.title?.takeIf { score == null || score > 0 }
}
