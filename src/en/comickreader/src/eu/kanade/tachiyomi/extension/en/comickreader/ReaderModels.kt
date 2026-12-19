package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.Calendar

const val CHAPTER_ID_MEMO = "chapterId"
const val CHAPTER_VOTES_MEMO = "votes"
const val CHAPTER_OFFICIAL_MEMO = "official"
const val CHAPTER_GROUP_ID_MEMO = "groupId"

@Serializable
internal class Manga(
    val hid: String,
    val title: String,
    val altTitles: List<String> = emptyList(),
    val type: String = "",
    val year: Int? = null,
    val links: Map<String, String?>? = null,
    val hasChapters: Boolean? = null,
)

@Serializable
internal class SearchResponse(val result: Items) {
    @Serializable
    class Items(val items: List<Manga> = emptyList())
}

@Serializable
class ChapterList(
    val chapters: List<Chapter>,
    val complete: Boolean,
    val error: String? = null,
    val partial: Boolean = false,
)

private const val ARCHIVE_COUNT = "comicKArchiveCount"

internal fun SChapter.releaseId() = (memo[CHAPTER_ID_MEMO] as? JsonPrimitive)?.intOrNull
    ?: url.substringAfterLast('/').substringBefore("-chapter-").toIntOrNull()

// Require a full archive from this extension before enabling incremental fetching.
// In particular, a 1.6.72 list may have been filtered by group or chapter number.
internal fun List<SChapter>.knownReleaseIds(): List<Int> {
    if (none { (it.memo[ARCHIVE_COUNT] as? JsonPrimitive)?.intOrNull == size }) return emptyList()
    return mapNotNull { it.releaseId() }.distinct().takeIf { it.size == size }.orEmpty()
}

internal fun ChapterList.releases(slug: String, saved: List<SChapter>, incremental: Boolean): List<SChapter> {
    if (!complete || (partial && !incremental)) throw Exception(error ?: "COMIX returned an incomplete chapter list.")
    val existing = saved.associateBy { it.releaseId() }
    val fresh = chapters.distinctBy { it.id }.map { row ->
        row.toSChapter(slug).apply {
            existing[row.id]?.let { old ->
                // Keep progress and the original timestamp if the provider changed the title slug.
                url = old.url
                if (old.date_upload > 0) date_upload = old.date_upload
            }
        }
    }
    val releases = (if (partial) fresh + saved else fresh)
        .distinctBy { it.releaseId() }
        .sortedWith(compareByDescending<SChapter> { it.chapter_number }.thenByDescending { it.releaseId() })
    val groups = releases.groupingBy { it.chapter_number to it.scanlator }.eachCount()
    return releases.mapIndexed { index, chapter ->
        val group = chapter.scanlator.orEmpty()
        val suffix = " · " + group
        val label = if (groups.getValue(chapter.chapter_number to chapter.scanlator) > 1) {
            suffix + " #" + chapter.releaseId()
        } else {
            suffix
        }
        val base = (chapter.memo["comicKChapterName"] as? JsonPrimitive)?.content ?: chapter.name
        val count = (chapter.memo[ARCHIVE_COUNT] as? JsonPrimitive)?.intOrNull
        if (chapter.name == base + label && count == releases.size.takeIf { index == 0 }) {
            return@mapIndexed chapter
        }
        SChapter.create().apply {
            url = chapter.url
            name = base + label
            chapter_number = chapter.chapter_number
            scanlator = chapter.scanlator
            date_upload = chapter.date_upload
            memo = buildJsonObject {
                chapter.memo.forEach { (key, value) -> if (key != ARCHIVE_COUNT) put(key, value) }
                put("comicKChapterName", base)
                if (index == 0) put(ARCHIVE_COUNT, releases.size)
            }
        }
    }
}

@Serializable
class Chapter(
    val id: Int,
    val url: String = "",
    val number: Double,
    private val name: String = "",
    val votes: Int = 0,
    private val createdAtFormatted: String = "",
    val group: ScanlationGroup? = null,
    val groupId: Int? = null,
    val isOfficial: Boolean = false,
) {
    @Serializable
    class ScanlationGroup(
        val id: Int? = null,
        val name: String? = null,
    )

    fun toSChapter(mangaSlug: String) = SChapter.create().apply {
        url = this@Chapter.url.indexOf("/title/").let { index ->
            if (index != -1) {
                this@Chapter.url.substring(index + 1)
            } else {
                "title/$mangaSlug/${this@Chapter.id}-chapter-${number.toString().removeSuffix(".0")}"
            }
        }
        memo = buildJsonObject {
            put(CHAPTER_ID_MEMO, this@Chapter.id)
            put(CHAPTER_VOTES_MEMO, votes)
            put(CHAPTER_OFFICIAL_MEMO, isOfficial)
            (group?.id ?: groupId)?.let { put(CHAPTER_GROUP_ID_MEMO, it) }
        }
        name = buildString {
            append("Chapter ")
            append(this@Chapter.number.toString().removeSuffix(".0"))
            this@Chapter.name.takeUnless { it.isEmpty() }?.let { append(": $it") }
        }
        date_upload = parseRelativeDate(this@Chapter.createdAtFormatted)
        chapter_number = this@Chapter.number.toFloat()
        scanlator = this@Chapter.group?.name?.trim()?.takeIf(String::isNotBlank)
            ?: if (this@Chapter.isOfficial) "Official" else (group?.id ?: groupId)?.takeIf { it > 0 }?.let { "Group #$it" } ?: "Unknown"
    }
}

@Serializable
class ChapterPages(
    val baseUrl: String = "",
    val items: List<PageDto>,
    private val alt: List<String>? = null,
    private val node: String? = null,
    private val alt2: String? = null,
    @SerialName("alt_node") private val altNode: String? = null,
) {
    // Alt hosts in the site reader's retry order
    fun altHosts(host: String, index: Int): List<String> {
        val label = host.substringBefore('.')
        if (altNode != null || alt2 != null) {
            val domains = listOfNotNull(
                host.substringAfter('.'),
                alt?.takeIf { it.isNotEmpty() }?.let { it[index % it.size] },
                alt2,
            ).distinct()
            return listOfNotNull(label, altNode).distinct()
                .flatMap { node -> domains.map { "$node.$it" } }
                .filter { it != host }
        }
        if (alt.isNullOrEmpty()) return emptyList()
        val start = index % alt.size
        val domains = alt.drop(start) + alt.take(start)
        val hosts = domains.map { "$label.$it" } + domains.map { "${node ?: label}.$it" }
        return List(6) { hosts[it % hosts.size] }
    }

    @Serializable
    class PageDto(
        val url: String,
        val s: Int = 0,
    )
}

private val DATE_REGEX = Regex("""^(\d+)\s*(s|m|h|d|w|mo|mos|y|yr|yrs|min|mins|sec|secs|hr|hrs|day|days|week|weeks|month|months|year|years)$""")

// Relative site date ("2w ago"); with latest, the latest time the text can stand for
fun parseRelativeDate(dateStr: String, latest: Boolean = false): Long {
    if (dateStr.isEmpty()) return 0L
    val trimmed = dateStr.trim().lowercase().removeSuffix(" ago")
    val match = DATE_REGEX.find(trimmed) ?: return 0L

    val amount = (match.groupValues[1].toIntOrNull() ?: return 0L) - if (latest) 1 else 0
    val unit = match.groupValues[2]

    val calendar = Calendar.getInstance()
    when (unit) {
        "s", "sec", "secs" -> calendar.add(Calendar.SECOND, -amount)
        "m", "min", "mins" -> calendar.add(Calendar.MINUTE, -amount)
        "h", "hr", "hrs" -> calendar.add(Calendar.HOUR_OF_DAY, -amount)
        "d", "day", "days" -> calendar.add(Calendar.DAY_OF_YEAR, -amount)
        "w", "week", "weeks" -> calendar.add(Calendar.WEEK_OF_YEAR, -amount)
        "mo", "mos", "month", "months" -> calendar.add(Calendar.MONTH, -amount)
        "y", "yr", "yrs", "year", "years" -> calendar.add(Calendar.YEAR, -amount)
    }
    return calendar.timeInMillis
}
