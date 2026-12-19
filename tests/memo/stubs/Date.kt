package keiyoushi.utils

import kotlin.time.Instant

fun Instant.Companion.tryParse(date: String?) = date?.let { parseOrNull(it)?.toEpochMilliseconds() } ?: 0L
