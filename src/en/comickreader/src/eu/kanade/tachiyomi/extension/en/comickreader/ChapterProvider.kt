package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter

internal interface ChapterProvider {
    // The key is the permanent first component of a chapter URL, including in backups.
    val key: String
    val label: String
    suspend fun chapters(title: ComicKTitle, saved: List<SChapter>): List<SChapter>
    suspend fun pages(chapter: SChapter): List<Page>
    fun webUrl(chapter: SChapter): String
}

internal fun SChapter.providerKey() = url.substringBefore('/')

internal fun List<ChapterProvider>.forChapter(chapter: SChapter): ChapterProvider? {
    if (chapter.providerKey() == "title") return null
    return singleOrNull { it.key == chapter.providerKey() }
        ?: throw IllegalArgumentException("This chapter belongs to an unavailable site. Refresh the series.")
}

internal fun SChapter.labelRelease(site: String): SChapter {
    val group = scanlator?.takeIf(String::isNotBlank)
    if (group == null) scanlator = site
    if (name.endsWith(" · $site")) return this
    if (group != null && group != site && !name.contains(" · $group")) name += " · $group"
    name += " · $site"
    return this
}
