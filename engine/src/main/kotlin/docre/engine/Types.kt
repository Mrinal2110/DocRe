package docre.engine

/**
 * Where a piece of text sits in its document, shown to the user as e.g. "Page 3 · Para 2",
 * "Section “Fees” · Para 4" or "Sheet “Prices” · Row 12".
 */
data class Ref(val page: Int? = null, val section: String? = null, val num: Int, val unit: String = "Para") {
    fun label(): String = listOfNotNull(
        page?.let { "Page $it" },
        section?.let { if (unit == "Row") "Sheet “$it”" else "Section “$it”" },
        "$unit $num",
    ).joinToString(" · ")
}

/** One paragraph (or table row) of a document, with where it came from. */
data class TextBlock(val text: String, val ref: Ref)

/**
 * A search passage: a few paragraphs joined by new lines (about 120 words). [parts] says where each
 * paragraph starts in [text], so any sentence can be traced back to its page and paragraph.
 */
data class Chunk(val id: Long, val docId: Long, val text: String, val parts: List<Part>) {
    data class Part(val start: Int, val ref: Ref)

    private fun partIndex(offset: Int) = parts.indexOfLast { it.start <= offset }.coerceAtLeast(0)

    /** Page and paragraph of the character at [offset]. */
    fun refAt(offset: Int): Ref = parts[partIndex(offset)].ref

    /** The whole paragraph holding [offset], exactly as in the document. */
    fun paragraphAt(offset: Int): String {
        val i = partIndex(offset)
        val end = parts.getOrNull(i + 1)?.start ?: text.length
        return text.substring(parts[i].start, end).trim()
    }

    companion object {
        /** Stored in the database as one line per paragraph: start, page, unit, number, section. */
        fun encode(parts: List<Part>) = parts.joinToString("\n") { p ->
            listOf(p.start, p.ref.page ?: "", p.ref.unit, p.ref.num, p.ref.section?.replace(Regex("\\s+"), " ") ?: "").joinToString("\t")
        }

        fun decode(s: String): List<Part> = s.lines().filter { it.isNotBlank() }.map { line ->
            val f = line.split("\t")
            Part(f[0].toInt(), Ref(f[1].toIntOrNull(), f.getOrNull(4)?.ifBlank { null }, f[3].toInt(), f[2]))
        }
    }
}
