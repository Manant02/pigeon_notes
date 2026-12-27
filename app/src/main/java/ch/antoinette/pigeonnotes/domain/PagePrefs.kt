package ch.antoinette.pigeonnotes.domain

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * How the pages are shown: their order, colours and rows, as stored in [FILE] in the notes folder.
 * The desktop app reads and writes the same file, so both show the pages alike:
 *
 * ```json
 * { "version": 1, "pages": { "order": ["Pages/Recipes"], "colors": { "Pages/Recipes": "TEAL" }, "rows": 2 } }
 * ```
 */
data class PagePrefs(
    /** User-chosen order of pages (by path); pages not listed follow alphabetically. */
    val order: List<String> = emptyList(),
    /** Accent colour per page path, as the name of a [ch.antoinette.pigeonnotes.ui.notes.CategoryAccent]. */
    val colors: Map<String, String> = emptyMap(),
    /** Rows of page tiles on the home screen; null when never chosen. */
    val rows: Int? = null,
) {
    fun withColor(page: String, accent: String): PagePrefs =
        copy(colors = if (accent == DEFAULT_ACCENT) colors - page else colors + (page to accent))

    /** Keeps the settings pointing at a page that was renamed, or drops those of a deleted one. */
    fun renamed(from: String, to: String?): PagePrefs = copy(
        order = order.mapNotNull { if (it == from) to else it },
        colors = colors.mapNotNull { (page, accent) -> (if (page == from) to else page)?.let { it to accent } }.toMap(),
    )

    /** Fills in from [old] what is not chosen here. */
    fun adopt(old: PagePrefs): PagePrefs = PagePrefs(
        order = order.ifEmpty { old.order },
        colors = old.colors.filterValues { it != DEFAULT_ACCENT } + colors,
        rows = rows ?: old.rows,
    )

    /**
     * The file's new text. [previous] is what it holds now: whatever this version doesn't know in
     * there stays, as a newer version of either app may store more.
     */
    fun toText(previous: String? = null): String {
        val all = previous?.let(::json) ?: JSONObject()
        if (!all.has("version")) all.put("version", 1)
        val pages = all.optJSONObject("pages") ?: JSONObject().also { all.put("pages", it) }
        pages.put("order", JSONArray(order))
        pages.put("colors", JSONObject(colors.toSortedMap() as Map<*, *>))
        rows?.let { pages.put("rows", it) }
        return all.toString(2) + "\n"
    }

    companion object {
        /** No dot in front: sync skips files that have one. */
        const val FILE = "_pigeon.json"
        private const val DEFAULT_ACCENT = "DEFAULT"

        /** Null when [text] can't be understood. */
        fun parse(text: String): PagePrefs? {
            val pages = (json(text) ?: return null).optJSONObject("pages") ?: return PagePrefs()
            val order = pages.optJSONArray("order")
            val colors = pages.optJSONObject("colors")
            return PagePrefs(
                order = (0 until (order?.length() ?: 0)).mapNotNull { order?.opt(it) as? String },
                colors = colors?.keys()?.asSequence()?.mapNotNull { page -> (colors.opt(page) as? String)?.let { page to it } }?.toMap().orEmpty(),
                rows = (pages.opt("rows") as? Number)?.toInt(),
            )
        }

        private fun json(text: String): JSONObject? = try {
            JSONObject(text)
        } catch (_: JSONException) {
            null
        }
    }
}
