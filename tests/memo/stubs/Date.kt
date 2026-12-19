package keiyoushi.utils

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Instant
import kotlinx.serialization.json.*

val testJson = Json { ignoreUnknownKeys = true }
inline fun <reified T> JsonElement.parseAs(): T = testJson.decodeFromJsonElement(this)
inline fun <reified T> String.parseAs(): T = testJson.decodeFromString(this)

fun Instant.Companion.tryParse(date: String?) = date?.let { parseOrNull(it)?.toEpochMilliseconds() } ?: 0L

fun DateTimeFormatter.tryParseDate(date: String?, zone: ZoneId? = null): Long = runCatching {
    LocalDate.parse(date, this).atStartOfDay(zone ?: ZoneId.systemDefault()).toInstant().toEpochMilli()
}.getOrDefault(0L)
