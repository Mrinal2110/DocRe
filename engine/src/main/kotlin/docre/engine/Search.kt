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

    /**
     * Names are spelled differently across translations (Dasharatha / Dacaratha, Kausalya / Kaucalya).
     * A question word that never appears in the library is replaced by the closest spellings that do.
     */
    fun expand(terms: List<String>): List<String> = terms.flatMap { t ->
        if (t in df || t.length < 5 || t.any { it.isDigit() }) return@flatMap listOf(t)
        val maxDist = if (t.length >= 8) 2 else 1
        df.keys.asSequence()
            .filter { kotlin.math.abs(it.length - t.length) <= maxDist && it[0] == t[0] }
            .map { it to editDistance(t, it, maxDist) }
            .filter { it.second <= maxDist }
            .sortedWith(compareBy({ it.second }, { -(df[it.first] ?: 0) }))
            .take(2).map { it.first }.toList()
            .ifEmpty { listOf(t) }
    }

    private fun editDistance(a: String, b: String, cap: Int): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                rowMin = minOf(rowMin, cur[j])
            }
            if (rowMin > cap) return cap + 1
            prev = cur
        }
        return prev[b.length]
    }

    fun search(query: String, limit: Int = 20, docIds: Set<Long>? = null): List<Hit> {
        val q = expand(Text.terms(query).distinct()).distinct()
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

/**
 * Keyword search (BM25) plus meaning search (vectors), merged by reciprocal rank fusion.
 * Keywords catch exact names and numbers; vectors catch paraphrases ("how long" vs "fourteen years").
 */
class HybridIndex(private val chunks: List<Chunk>, private val vectors: List<FloatArray?>) {
    private val bm25 = Bm25(chunks)
    val hasVectors = vectors.any { it != null }

    fun search(query: String, queryVector: FloatArray?, limit: Int = 60): List<Bm25.Hit> {
        val keyword = bm25.search(query, limit)
        if (queryVector == null || !hasVectors) return keyword
        val meaning = chunks.indices.mapNotNull { i -> vectors[i]?.let { i to dot(it, queryVector) } }
            .sortedByDescending { it.second }.take(limit)
        // With no keyword match at all, only trust clearly similar passages.
        val meaningUsed = if (keyword.isEmpty()) meaning.filter { it.second >= MIN_SIMILARITY } else meaning
        val fused = HashMap<Long, Double>()
        keyword.forEachIndexed { r, h -> fused[h.chunk.id] = (fused[h.chunk.id] ?: 0.0) + 1.0 / (60 + r + 1) }
        meaningUsed.forEachIndexed { r, (i, _) -> fused[chunks[i].id] = (fused[chunks[i].id] ?: 0.0) + 1.0 / (60 + r + 1) }
        val byId = chunks.associateBy { it.id }
        return fused.entries.sortedByDescending { it.value }.take(limit).map { Bm25.Hit(byId.getValue(it.key), it.value) }
    }

    companion object {
        const val MIN_SIMILARITY = 0.6

        fun dot(a: FloatArray, b: FloatArray): Double {
            var s = 0.0
            for (i in 0 until minOf(a.size, b.size)) s += a[i] * b[i]
            return s
        }

        fun toBytes(v: FloatArray): ByteArray =
            java.nio.ByteBuffer.allocate(v.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply { v.forEach { putFloat(it) } }.array()

        fun fromBytes(b: ByteArray): FloatArray {
            val buf = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return FloatArray(b.size / 4) { buf.getFloat() }
        }
    }
}
