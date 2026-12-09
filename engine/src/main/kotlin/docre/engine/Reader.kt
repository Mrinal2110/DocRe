package docre.engine

/**
 * The small answer-finder: an extractive question-answering model (DistilBERT fine-tuned on SQuAD)
 * that marks the exact words in a passage that answer a question. It can only point at text that
 * is already in the document, so it cannot invent anything. The neural network itself runs behind
 * [QaNet] (ONNX Runtime on Android and on desktop); tokenising and choosing the span happen here.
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

/**
 * Answers one document's question with the answer-finder: reads the top passages, keeps the most
 * likely span, and shows it with the full sentence it came from. Below [minScore] the answer is
 * "Not Provided in Docs".
 */
class SpanAnswerer(
    private val reader: ExtractiveReader,
    private val minScore: Double = 0.3,
    /** For models that can say "no answer": a passage's span counts only if it beats no-answer by this factor. 0 = ignore. */
    private val nullRatio: Double = 0.0,
    /** Share of the question's key words that must appear in the answer's sentence (stops answers about something else). */
    private val minTermCover: Double = 0.0,
    /** Stage 2: fail when the two best picks (from different passages) disagree with close scores. */
    private val checkAgreement: Boolean = false,
    /** Stage 3: fail when the answer is the wrong kind ("who" without a name, "how many" without a number). */
    private val checkKind: Boolean = false,
) {
    companion object { const val NOT_PROVIDED = "Not Provided in Docs" }

    /**
     * Four stages, each with a strict pass/fail. The answer is shown only if all pass; otherwise the card is
     * "Not Provided in Docs" with [AnswerCard.failedStage] set, which tells the app to ask the cloud.
     */
    fun answer(docName: String, question: String, passages: List<Chunk>): AnswerCard {
        fun fail(stage: String, guess: String? = null) = AnswerCard(docName, Status.NOT_FOUND, "", missing = NOT_PROVIDED,
            howWorkedOut = guess, failedStage = stage)
        // 1. Search: some passage must hold most of the question's key words.
        if (passages.isEmpty()) return fail("search: no passage found")
        if (minTermCover > 0 && passages.maxOf { cover(question, it.text) } < 0.5) return fail("search: no passage holds most of the question's key words")
        // 2. Find: the model's pick in each passage, kept only if it beats "no answer" and the sentence fits the question.
        val picks = mutableListOf<Pair<Chunk, ExtractiveReader.Span>>()
        var bestRejected: ExtractiveReader.Span? = null
        for (c in passages) {
            val s = reader.read(question, c.text) ?: continue
            val beatsNull = nullRatio <= 0 || s.score > s.noAnswer * nullRatio
            val fits = minTermCover <= 0 || cover(question, sentenceAround(c.text, s.start, s.end, before = 1)) >= minTermCover
            if (beatsNull && fits) picks += c to s else if (bestRejected == null || s.score > bestRejected.score) bestRejected = s
        }
        picks.sortByDescending { it.second.score }
        val (chunk, span) = picks.firstOrNull() ?: return fail(
            if (bestRejected == null) "find: no answer in the passages" else "find: no pick fits the question",
            bestRejected?.let { "best guess \"${it.text}\" score %.2f".format(it.score) })
        if (span.score < minScore) return fail("find: low score", "best guess \"${span.text}\" score %.2f".format(span.score))
        if (checkAgreement) picks.getOrNull(1)?.let { (_, s2) ->
            if (s2.score >= 0.7 * span.score && !sameAnswer(span.text, s2.text)) return fail("find: top two picks disagree",
                "\"${span.text}\" %.2f vs \"${s2.text}\" %.2f".format(span.score, s2.score))
        }
        // 3. Check: the answer must be the kind the question asks for, and not just echo the question.
        val answer = span.text.trim()
        if (checkKind) kindProblem(question, answer)?.let { return fail("check: $it", "best guess \"$answer\"") }
        // 4. Present: the shown sentence is copied from the passage and contains the answer.
        val sentence = sentenceAround(chunk.text, span.start, span.end)
        if (sentence !in chunk.text || answer !in sentence) return fail("present: sentence does not hold the answer")
        return AnswerCard(docName, Status.FOUND, answer, quotes = listOf(Quote(sentence, chunk.location)),
            howWorkedOut = "score %.2f".format(span.score))
    }

    private fun sameAnswer(a: String, b: String): Boolean {
        val x = Text.terms(a).toSet(); val y = Text.terms(b).toSet()
        if (x.isEmpty() || y.isEmpty()) return a.trim().equals(b.trim(), ignoreCase = true)
        return x.intersect(y).size.toDouble() / minOf(x.size, y.size) >= 0.5
    }

    /** Why [answer] is the wrong kind of answer for [question], or null if it fits. */
    fun kindProblem(question: String, answer: String): String? {
        val q = question.lowercase().trim()
        val qTerms = Text.terms(question).toSet()
        val aTerms = Text.terms(answer)
        if (aTerms.isNotEmpty() && aTerms.all { it in qTerms }) return "answer only repeats the question"
        val hasNumber = Regex("\\d|\\b(one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|twenty|thirty|forty|fifty|hundred|thousand|dozen|several|many|few)\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer)
        val hasDate = Regex("\\b(1[0-9]{3}|20[0-9]{2})\\b|\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\b|\\b(century|age|year|day|night|morning|evening|spring|summer|winter|autumn|monsoon|before|after|during|when|until)\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer)
        val hasName = Regex("\\b[A-Z][a-z]+").containsMatchIn(answer)
        return when {
            Regex("^(how many|how much|how old|how long|what number|what percentage)\\b").containsMatchIn(q) && !hasNumber -> "asked for a number, answer has none"
            Regex("^(when|what year|in what year|which year|what date|on what date)\\b").containsMatchIn(q) && !hasDate && !hasNumber -> "asked when, answer has no date or time"
            Regex("^(who|whom|whose)\\b").containsMatchIn(q) && !hasName -> "asked who, answer names no one"
            else -> null
        }
    }

    /** Share of the question's key words (stemmed; a shared 4-letter start counts, e.g. child/childhood) found in [sentence]. */
    fun cover(question: String, sentence: String): Double {
        val q = Text.terms(question).distinct()
        if (q.isEmpty()) return 1.0
        val s = Text.terms(sentence).toSet()
        return q.count { t -> t in s || s.any { w -> t.length >= 4 && w.length >= 4 && (w.startsWith(t.take(5)) || t.startsWith(w.take(5))) } }.toDouble() / q.size
    }

    /** The sentence (or sentences) of [text] that contain the span. */
    fun sentenceAround(text: String, start: Int, end: Int, before: Int = 0): String {
        val bounds = Regex("(?<=[.!?])\\s+(?=[\"'‘“(\\[]?[A-Z0-9])|\\n+").findAll(text).map { it.range.first to it.range.last + 1 }.toList()
        val prior = bounds.filter { it.second <= start }
        val s = prior.getOrNull(prior.size - 1 - before)?.second ?: 0
        val e = bounds.firstOrNull { it.first >= end }?.first ?: text.length
        return text.substring(s, e).trim()
    }
}

/** RoBERTa's byte-level BPE tokenizer (vocab.json + merges.txt), with character offsets. */
class ByteBpe(vocabJson: String, merges: List<String>) : QaTokenizer {
    private val vocab: Map<String, Int> = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*(\\d+)").findAll(vocabJson)
        .associate { unescape(it.groupValues[1]) to it.groupValues[2].toInt() }
    private val ranks: Map<Pair<String, String>, Int> = merges.filter { it.isNotBlank() && !it.startsWith("#version") }
        .mapIndexed { i, l -> val (a, b) = l.split(" "); (a to b) to i }.toMap()
    private val bos = vocab.getValue("<s>"); private val eos = vocab.getValue("</s>")
    override val specials = 4
    private val byteChar: CharArray = run {
        val bs = (('!'.code..'~'.code) + ('¡'.code..'¬'.code) + ('®'.code..'ÿ'.code)).toMutableList()
        val cs = bs.toMutableList(); var n = 0
        for (b in 0 until 256) if (b !in bs) { bs += b; cs += 256 + n; n++ }
        val m = CharArray(256); bs.forEachIndexed { i, b -> m[b] = cs[i].toChar() }; m
    }
    private val pre = Regex("'s|'t|'re|'ve|'m|'ll|'d| ?\\p{L}+| ?\\p{N}+| ?[^\\s\\p{L}\\p{N}]+|\\s+(?!\\S)|\\s+")
    private val cache = HashMap<String, List<String>>()

    override fun pair(question: List<Tok>, passage: List<Tok>): Pair<LongArray, Int> {
        val ids = ArrayList<Long>(question.size + passage.size + 4)
        ids += bos.toLong(); question.forEach { ids += it.id.toLong() }; ids += eos.toLong(); ids += eos.toLong()
        val start = ids.size
        passage.forEach { ids += it.id.toLong() }; ids += eos.toLong()
        return ids.toLongArray() to start
    }

    override fun tokenize(text: String): List<Tok> {
        val out = mutableListOf<Tok>()
        for (m in pre.findAll(text)) {
            val piece = m.value
            // Character offset of each byte of the piece, so tokens map back to the text.
            val bytes = piece.toByteArray(Charsets.UTF_8)
            val charOfByte = IntArray(bytes.size + 1)
            var bi = 0
            piece.forEachIndexed { ci, ch ->
                val len = ch.toString().toByteArray(Charsets.UTF_8).size.let { if (Character.isSurrogate(ch)) 2 else it }
                repeat(len) { if (bi < bytes.size) charOfByte[bi++] = m.range.first + ci }
            }
            charOfByte[bytes.size] = m.range.last + 1
            val mapped = String(CharArray(bytes.size) { byteChar[bytes[it].toInt() and 0xff] })
            var b = 0
            for (t in bpe(mapped)) {
                val id = vocab[t] ?: continue
                var s = charOfByte[b]; val e = charOfByte[b + t.length]
                if (t.startsWith("Ġ") && e > s + 1) s += 1 // offsets exclude the leading space
                out += Tok(id, s, e); b += t.length
            }
        }
        return out
    }

    private fun bpe(word: String): List<String> = cache.getOrPut(word) {
        var parts = word.map { it.toString() }
        while (parts.size > 1) {
            var best = -1; var bestRank = Int.MAX_VALUE
            for (i in 0 until parts.size - 1) {
                val r = ranks[parts[i] to parts[i + 1]] ?: continue
                if (r < bestRank) { bestRank = r; best = i }
            }
            if (best < 0) break
            val merged = ArrayList<String>(parts.size)
            var i = 0
            while (i < parts.size) {
                if (i < parts.size - 1 && ranks[parts[i] to parts[i + 1]] == bestRank) { merged += parts[i] + parts[i + 1]; i += 2 }
                else { merged += parts[i]; i++ }
            }
            parts = merged
        }
        parts
    }

    private fun unescape(s: String): String = if ('\\' !in s) s else
        Regex("\\\\u([0-9a-fA-F]{4})|\\\\(.)").replace(s) { r -> r.groups[1]?.let { it.value.toInt(16).toChar().toString() } ?: when (r.groupValues[2]) { "n" -> "\n"; "t" -> "\t"; else -> r.groupValues[2] } }
}
