package docre.engine

/**
 * Part 5 (answer finder): a small extractive question-answering model (bert-base-uncased-squad2, 110 MB)
 * that marks the exact words in a passage that answer a question. It can only point at text that is
 * already in the document, so it cannot invent anything. The network itself runs behind [QaNet]
 * (ONNX Runtime on Android and on desktop); tokenising and choosing the words happen here.
 */
interface QaNet {
    /** Returns (start logits, end logits), one per input token. Tokens from [passageStart] on are the passage. */
    fun run(inputIds: LongArray, attentionMask: LongArray, passageStart: Int): Pair<FloatArray, FloatArray>
}

/** A token id and where it sits in the original text: characters [start, end). */
data class Tok(val id: Int, val start: Int, val end: Int)

/** Turns text into model tokens and builds the "question + passage" input the model expects. */
interface QaTokenizer {
    fun tokenize(text: String): List<Tok>
    /** Number of special tokens around a question/passage pair. */
    val specials: Int
    /** Returns the input ids and the index where the passage tokens start. */
    fun pair(question: List<Tok>, passage: List<Tok>): Pair<LongArray, Int>
}

/** A BERT WordPiece tokenizer that remembers where each token sits in the original text. */
class WordPiece(vocab: List<String>, private val lowercase: Boolean = false) : QaTokenizer {
    private val ids = vocab.withIndex().associate { it.value to it.index }
    val cls = ids.getValue("[CLS]"); val sep = ids.getValue("[SEP]"); val unk = ids.getValue("[UNK]")
    override val specials = 3

    override fun pair(question: List<Tok>, passage: List<Tok>): Pair<LongArray, Int> {
        val ids = ArrayList<Long>(question.size + passage.size + 3)
        ids += cls.toLong(); question.forEach { ids += it.id.toLong() }; ids += sep.toLong()
        val start = ids.size
        passage.forEach { ids += it.id.toLong() }; ids += sep.toLong()
        return ids.toLongArray() to start
    }

    /** Uncased models: lower case and drop accents, one character at a time so offsets stay true. */
    private fun norm(c: Char): Char {
        if (!lowercase) return c
        val d = java.text.Normalizer.normalize(c.toString(), java.text.Normalizer.Form.NFD)
            .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.lowercase()
        return if (d.length == 1) d[0] else c.lowercaseChar()
    }

    override fun tokenize(text: String): List<Tok> {
        val out = mutableListOf<Tok>()
        for ((ws, we) in basicWords(text)) {
            val word = String(CharArray(we - ws) { norm(text[ws + it]) })
            if (word.length > 100) { out += Tok(unk, ws, we); continue }
            val pieces = mutableListOf<Tok>()
            var s = 0
            var bad = false
            while (s < word.length) {
                var e = word.length
                var found: Int? = null
                while (s < e) {
                    val sub = (if (s > 0) "##" else "") + word.substring(s, e)
                    val id = ids[sub]
                    if (id != null) { found = id; break }
                    e--
                }
                if (found == null) { bad = true; break }
                pieces += Tok(found, ws + s, ws + e); s = e
            }
            if (bad) out += Tok(unk, ws, we) else out += pieces
        }
        return out
    }

    /** Whitespace split, then punctuation and CJK characters become words of their own. */
    private fun basicWords(text: String): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        var start = -1
        for (i in text.indices) {
            val c = text[i]
            when {
                c.isWhitespace() || Character.isISOControl(c) -> { if (start >= 0) out += start to i; start = -1 }
                isPunct(c) || isCjk(c) -> { if (start >= 0) out += start to i; out += i to i + 1; start = -1 }
                else -> if (start < 0) start = i
            }
        }
        if (start >= 0) out += start to text.length
        return out
    }

    private fun isPunct(c: Char): Boolean {
        val cp = c.code
        if (cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126) return true
        return when (Character.getType(c).toByte()) {
            Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
            Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
            Character.OTHER_PUNCTUATION -> true
            else -> false
        }
    }

    private fun isCjk(c: Char) = c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF || c.code in 0xF900..0xFAFF
}

class ExtractiveReader(
    private val tokenizer: QaTokenizer,
    private val net: QaNet,
    private val maxLen: Int = 384,
    private val maxAnswerTokens: Int = 30,
) {
    /**
     * [start, end) are character offsets in the passage; [score] is the model's probability (0 to 1).
     * [noAnswer] is the probability the model gives to "this passage does not answer" (SQuAD 2.0 models).
     */
    data class Span(val text: String, val start: Int, val end: Int, val score: Double, val noAnswer: Double = 0.0)

    fun read(question: String, passage: String): Span? {
        val q = tokenizer.tokenize(question).take(64)
        val p = tokenizer.tokenize(passage)
        val room = maxLen - q.size - tokenizer.specials
        if (room <= 0 || p.isEmpty()) return null
        var best: Span? = null
        var noAnswer = 1.0
        // Long passages are read in overlapping windows.
        var from = 0
        while (true) {
            val window = p.subList(from, minOf(p.size, from + room))
            val (ids, ctxStart) = tokenizer.pair(q, window)
            val (sl, el) = net.run(ids, LongArray(ids.size) { 1L }, ctxStart)
            val sp = softmax(sl); val ep = softmax(el)
            noAnswer = minOf(noAnswer, sp[0] * ep[0])
            for (i in window.indices) for (j in i until minOf(window.size, i + maxAnswerTokens)) {
                val score = sp[ctxStart + i] * ep[ctxStart + j]
                if (best == null || score > best.score) {
                    val s = window[i].start; val e = window[j].end
                    best = Span(passage.substring(s, e), s, e, score)
                }
            }
            if (from + room >= p.size) break
            from += room / 2
        }
        return best?.copy(noAnswer = noAnswer)
    }

    private fun softmax(x: FloatArray): DoubleArray {
        val m = x.max().toDouble()
        val e = DoubleArray(x.size) { Math.exp(x[it] - m) }
        val s = e.sum()
        return DoubleArray(x.size) { e[it] / s }
    }
}
