package eu.kanade.tachiyomi.extension.en.comickreader

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import okhttp3.HttpUrl

internal object ComicKFilters {
    // ComicK's /genre catalog mixes manga and anime. Search accepts the manga
    // slugs, while search results refer to these same terms by numeric ID.
    private val genres = mapOf(
        244 to "Action", 2 to "Adult", 245 to "Adventure", 247 to "Comedy",
        288 to "Crime", 250 to "Drama", 252 to "Fantasy", 1 to "Gender Bender",
        36 to "Hentai", 255 to "Historical", 256 to "Horror", 278 to "Isekai",
        289 to "Magical Girls", 3 to "Mature", 258 to "Mecha", 259 to "Medical",
        261 to "Mystery", 290 to "Philosophical", 263 to "Psychological", 264 to "Romance",
        266 to "Sci-Fi", 267 to "Shoujo Ai", 268 to "Shounen Ai", 269 to "Slice of Life",
        271 to "Sports", 291 to "Superhero", 292 to "Thriller", 273 to "Tragedy",
        293 to "Wuxia", 275 to "Yaoi", 276 to "Yuri",
    )
    private val themes = mapOf(
        294 to "Aliens", 295 to "Animals", 248 to "Cooking", 296 to "Crossdressing",
        298 to "Delinquents", 297 to "Demons", 299 to "Genderswap", 300 to "Ghosts",
        253 to "Gyaru", 254 to "Harem", 320 to "Incest", 302 to "Loli", 321 to "Mafia",
        303 to "Magic", 257 to "Martial Arts", 304 to "Military", 301 to "Monster Girls",
        305 to "Monsters", 260 to "Music", 306 to "Ninja", 307 to "Office Workers",
        308 to "Police", 309 to "Post-Apocalyptic", 310 to "Reincarnation",
        311 to "Reverse Harem", 312 to "Samurai", 265 to "School Life", 313 to "Shota",
        272 to "Supernatural", 314 to "Survival", 315 to "Time Travel", 317 to "Traditional Games",
        316 to "Vampires", 277 to "Video Games", 322 to "Villainess", 318 to "Virtual Reality",
        319 to "Zombies",
    )
    private val formats = mapOf(
        243 to "4-Koma", 279 to "Adaptation", 280 to "Anthology", 246 to "Award Winning",
        249 to "Doujinshi", 285 to "Fan Colored", 282 to "Full Color", 274 to "Long Strip",
        284 to "Official Colored", 262 to "Oneshot", 283 to "User Created", 281 to "Web Comic",
    )
    private val content = mapOf(251 to "Ecchi", 286 to "Gore", 287 to "Sexual Violence", 270 to "Smut")
    private val names = genres + themes + formats + content
    val demographics = mapOf(1 to "Shounen", 2 to "Shoujo", 3 to "Seinen", 4 to "Josei")
    private val origins = mapOf("manga" to listOf("jp"), "manhwa" to listOf("kr"), "manhua" to listOf("cn", "tw"))

    fun labels(ids: List<Int>): List<String> = ids.distinct().mapNotNull(names::get)

    fun label(query: String): Pair<String, List<String>>? {
        if (query.isBlank()) return null
        origins[query.lowercase()]?.let { return "country" to it }
        demographics.entries.firstOrNull { it.value.equals(query, true) }?.let {
            return "demographic" to listOf(it.key.toString())
        }
        if (names.values.any { it.equals(query, true) }) return "genres" to listOf(query.slug())
        if (query.startsWith("tag:", ignoreCase = true)) {
            val slug = query.substringAfter(':').slug()
            require(slug.isNotEmpty()) { "Enter a community tag after tag:" }
            return "tags" to listOf(slug)
        }
        return null
    }

    private class Choice(name: String, val key: String, vararg val options: Pair<String, String>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray())

    private class Option(name: String, val value: String) : Filter.CheckBox(name)
    private class Options(name: String, val key: String, vararg options: Pair<String, String>) : Filter.Group<Option>(name, options.map { Option(it.first, it.second) })

    private class Term(name: String) : Filter.TriState(name)
    private class Terms(name: String, terms: Map<Int, String>) : Filter.Group<Term>(name, terms.values.map(::Term))
    private class Tags : Filter.Text("Tags")
    private class NumberField(name: String, val key: String) : Filter.Text(name)
    private class Completed : Filter.CheckBox("Completed translations only")
    private class UnknownCount : Filter.CheckBox("Include titles with unknown chapter counts")

    fun list() = FilterList(
        Choice(
            "Sort by", "sort", "Default" to "", "Most followed" to "user_follow_count",
            "Most viewed" to "view", "Latest chapter" to "uploaded", "Recently added" to "created_at",
            "Weighted rating" to "rating", "Average rating" to "average_rating", "Follows" to "follow",
        ),
        Options(
            "Origin", "country", "Manga (Japan)" to "jp", "Manhwa (Korea)" to "kr",
            "Manhua (China and Taiwan)" to "cn,tw", "United States" to "us", "United Kingdom" to "gb",
            "France" to "fr", "Indonesia" to "id", "Thailand" to "th", "Vietnam" to "vn",
        ),
        Options(
            "Demographic",
            "demographic",
            *demographics.map { (id, name) -> name to id.toString() }.toTypedArray(),
            "Unspecified" to "5",
        ),
        Choice(
            "Status",
            "status",
            "Any" to "",
            "Ongoing" to "1",
            "Completed" to "2",
            "Cancelled" to "3",
            "Hiatus" to "4",
        ),
        Completed(),
        UnknownCount(),
        Filter.Separator(),
        Terms("Genre", genres),
        Terms("Theme", themes),
        Terms("Format", formats),
        Terms("Content", content),
        Filter.Header("Use the lists above for genres and themes. Separate community tags with commas, e.g. Magic, -Time Travel."),
        Tags(),
        Filter.Separator(),
        NumberField("Minimum chapters", "minimum"),
        NumberField("Maximum chapters", "maximum"),
        NumberField("Minimum rating (0–10)", "minimum_rating"),
        NumberField("Publication year from", "from"),
        NumberField("Publication year to", "to"),
        NumberField("Added in the last N days", "time"),
        Options(
            "Content rating",
            "content_rating",
            "Safe" to "safe",
            "Suggestive" to "suggestive",
            "Erotica" to "erotica",
            "Pornographic" to "pornographic",
        ),
        Choice("Violence", "violence_rating", "Any" to "", "Non-graphic" to "none", "Graphic" to "graphic"),
    )

    fun apply(builder: HttpUrl.Builder, filters: FilterList, allowed: List<String>, label: Pair<String, List<String>>? = null) {
        val included = mutableSetOf<String>()
        val excluded = mutableSetOf<String>()
        val wanted = mutableSetOf<String>()
        val blocked = mutableSetOf<String>()
        if (label != null) {
            val (key, values) = label
            when (key) {
                "genres" -> included.addAll(values)
                "tags" -> wanted.addAll(values)
                else -> values.forEach { builder.addQueryParameter(key, it) }
            }
        }
        val numbers = mutableMapOf<String, Int>()
        for (filter in filters) {
            when (filter) {
                is Choice -> if (filter.state != 0) builder.setQueryParameter(filter.key, filter.options[filter.state].second)
                is Options -> {
                    val values = filter.state.filter { it.state }.flatMap { it.value.split(',') }
                    if (values.isEmpty()) continue
                    if (filter.key == label?.first) {
                        require(values.any { it in label.second }) { "The selected filter conflicts with the searched label." }
                        continue
                    }
                    if (filter.key == "content_rating") {
                        val permitted = values.filter { it in allowed }
                        require(permitted.isNotEmpty()) { "The selected ratings are disabled in ComicK settings." }
                        builder.removeAllQueryParameters(filter.key)
                        permitted.forEach { builder.addQueryParameter(filter.key, it) }
                    } else {
                        values.forEach { builder.addQueryParameter(filter.key, it) }
                    }
                }
                is Terms -> filter.state.forEach {
                    when (it.state) {
                        Filter.TriState.STATE_INCLUDE -> included.add(it.name.slug())
                        Filter.TriState.STATE_EXCLUDE -> excluded.add(it.name.slug())
                    }
                }
                is Tags -> {
                    val tags = filter.state.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    val (negative, positive) = tags.partition { it.startsWith('-') }
                    positive.mapTo(wanted) { it.slug() }
                    negative.mapTo(blocked) { it.drop(1).slug() }
                }
                is Completed -> if (filter.state) builder.addQueryParameter("completed", "true")
                is UnknownCount -> if (filter.state) builder.addQueryParameter("showall", "true")
                is NumberField -> {
                    val input = filter.state.trim()
                    if (input.isEmpty()) continue
                    if (filter.key == "minimum_rating") {
                        require(input.toDoubleOrNull()?.let { it in 0.0..10.0 } == true) { "Enter a rating from 0 to 10." }
                        builder.addQueryParameter(filter.key, input)
                    } else {
                        val number = input.toIntOrNull()
                        val range = when (filter.key) {
                            "from", "to" -> 1000..9999
                            "time" -> 1..Int.MAX_VALUE
                            else -> 0..Int.MAX_VALUE
                        }
                        require(number != null && number in range) { "Invalid value for " + filter.name.lowercase() }
                        numbers[filter.key] = number
                    }
                }
                else -> Unit
            }
        }
        require((numbers["minimum"] ?: 0) <= (numbers["maximum"] ?: Int.MAX_VALUE)) {
            "Minimum chapters cannot exceed maximum chapters."
        }
        require((numbers["from"] ?: 0) <= (numbers["to"] ?: Int.MAX_VALUE)) {
            "The start year cannot exceed the end year."
        }
        numbers.forEach { (key, value) -> builder.addQueryParameter(key, value.toString()) }
        require(wanted.none(String::isEmpty) && blocked.none { it.isEmpty() || it in wanted }) {
            "Enter a tag name and avoid including and excluding the same tag."
        }
        require(wanted.size <= 10 && blocked.size <= 30) { "ComicK allows up to 10 included and 30 excluded tags." }
        wanted.forEach { builder.addQueryParameter("tags", it) }
        blocked.forEach { builder.addQueryParameter("excluded-tags", it) }
        require(included.none { it in excluded }) { "A genre cannot be included and excluded at the same time." }
        require(included.size <= 10 && excluded.size <= 40) { "ComicK allows up to 10 included and 40 excluded genre selections." }
        included.forEach { builder.addQueryParameter("genres", it) }
        excluded.forEach { builder.addQueryParameter("excludes", it) }
    }

    private val tagSeparator = Regex("[^a-z0-9]+")

    private fun String.slug() = lowercase().replace(tagSeparator, "-").trim('-')
}
