package docre.engine

/**
 * Part 2 (indexing): groups paragraphs into search passages of about [maxWords] words.
 * Long paragraphs are split on sentences; every piece keeps its page and paragraph number.
 */
object Chunker {
    data class Piece(val text: String, val parts: List<Chunk.Part>)

    fun chunk(blocks: List<TextBlock>, maxWords: Int = 120): List<Piece> {
        val pieces = blocks.flatMap { b ->
            if (wordCount(b.text) <= maxWords) listOf(b) else Text.sentences(b.text).map { TextBlock(it, b.ref) }
        }
        val out = mutableListOf<Piece>()
        val buf = mutableListOf<TextBlock>()
        var count = 0
        fun flush() {
            if (buf.isEmpty()) return
            val text = StringBuilder(); val parts = mutableListOf<Chunk.Part>()
            for (b in buf) {
                if (text.isNotEmpty()) text.append(if (parts.last().ref == b.ref) " " else "\n")
                if (parts.lastOrNull()?.ref != b.ref) parts += Chunk.Part(text.length, b.ref)
                text.append(b.text)
            }
            out += Piece(text.toString(), parts)
            buf.clear(); count = 0
        }
        for (p in pieces) {
            val n = wordCount(p.text)
            if (count > 0 && count + n > maxWords) flush()
            buf += p; count += n
        }
        flush()
        return out
    }

    private fun wordCount(s: String) = s.split(Regex("\\s+")).count { it.isNotEmpty() }
}
