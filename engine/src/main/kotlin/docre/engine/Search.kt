package docre.engine

import kotlin.math.ln

/** Word-level tokenizer with a light English stemmer. Used for both indexing and questions. */
object Text {
    private val STOP = setOf(
        "a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "at", "for", "by", "with", "from", "as",
        "is", "are", "was", "were", "be", "been", "being", "am", "do", "does", "did", "has", "have", "had",
        "it", "its", "this", "that", "these", "those", "there", "their", "they", "them", "he", "she", "his", "her",
        "i", "me", "my", "we", "our", "you", "your", "what", "which", "who", "whom", "whose", "when", "where",
        "why", "how", "can", "could", "would", "should", "will", "shall", "may", "might", "about", "into",
        "than", "then", "so", "if", "not", "no", "any", "all", "some", "tell", "please", "give", "show",
    )

    fun words(s: String): List<String> = Regex("[\\p{L}\\p{N}]+").findAll(s.lowercase()).map { it.value }.toList()

    fun terms(s: String): List<String> = words(s).filter { it !in STOP }.map(::stem)

    fun stem(w: String): String {
        if (w.length <= 3 || w.any { it.isDigit() }) return w
        return when {
            w.endsWith("ies") && w.length > 4 -> w.dropLast(3) + "y"
            w.endsWith("sses") -> w.dropLast(2)
            w.endsWith("ing") && w.length > 5 -> w.dropLast(3)
            w.endsWith("ed") && w.length > 4 -> w.dropLast(2)
            w.endsWith("ly") && w.length > 4 -> w.dropLast(2)
            w.endsWith("es") && w.length > 4 && w[w.length - 3] in "sxz" -> w.dropLast(2)
            w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us") -> w.dropLast(1)
            else -> w
        }
    }

    fun sentences(s: String): List<String> =
        s.split(Regex("(?<=[.!?])\\s+(?=[\"'‘“(\\[]?[A-Z0-9])")).map { it.trim() }.filter { it.isNotEmpty() }
}

data class Chunk(val id: Long, val docId: Long, val text: String, val location: String)

/** Groups text blocks into chunks of about [maxWords]; long blocks are split on sentences. */
object Chunker {
    fun chunk(blocks: List<TextBlock>, maxWords: Int = 120): List<TextBlock> {
        val pieces = blocks.flatMap { b ->
            if (wordCount(b.text) <= maxWords) listOf(b)
            else Text.sentences(b.text).map { TextBlock(it, b.location) }
        }
        val out = mutableListOf<TextBlock>()
        val buf = mutableListOf<TextBlock>()
        var count = 0
        fun flush() {
            if (buf.isEmpty()) return
            val first = buf.first().location; val last = buf.last().location
            out += TextBlock(buf.joinToString("\n") { it.text }, if (first == last) first else "$first to $last")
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

/** In-memory BM25 over all chunks in the library. Rebuilt on load and after each ingest. */
class Bm25(private val chunks: List<Chunk>, private val k1: Double = 1.2, private val b: Double = 0.75) {
    private val docTerms: List<Map<String, Int>> = chunks.map { c -> Text.terms(c.text).groupingBy { it }.eachCount() }
    private val lengths = docTerms.map { it.values.sum() }
    private val avgLen = lengths.average().takeIf { !it.isNaN() && it > 0 } ?: 1.0
    private val df: Map<String, Int> = HashMap<String, Int>().also { m -> docTerms.forEach { t -> t.keys.forEach { m[it] = (m[it] ?: 0) + 1 } } }

    data class Hit(val chunk: Chunk, val score: Double)

    fun search(query: String, limit: Int = 20, docIds: Set<Long>? = null): List<Hit> {
        val q = Text.terms(query).distinct()
        if (q.isEmpty()) return emptyList()
        val n = chunks.size
        val hits = mutableListOf<Hit>()
        for (i in chunks.indices) {
            if (docIds != null && chunks[i].docId !in docIds) continue
            val tf = docTerms[i]
            var s = 0.0
            for (t in q) {
                val f = tf[t] ?: continue
                val d = df[t] ?: continue
                val idf = ln(1 + (n - d + 0.5) / (d + 0.5))
                s += idf * f * (k1 + 1) / (f + k1 * (1 - b + b * lengths[i] / avgLen))
            }
            if (s > 0) hits += Hit(chunks[i], s)
        }
        return hits.sortedByDescending { it.score }.take(limit)
    }
}
