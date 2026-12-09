package docre.engine

/**
 * The chat answer layer (parts 5 to 7): takes the passages search found for a question and turns them
 * into one chat reply. It never writes an answer of its own: every passage shown is the document's
 * own sentence(s), copied word for word, with document name and page. The only words DocRe adds are
 * fixed lines such as "Here is what your document says:".
 *
 *  5. Answer finder: the small extractive model marks the words in each passage that best answer the question.
 *  6. Checker: a pick is kept only if the model prefers it to "no answer" and its sentence holds the
 *     question's key words. It is labelled "Direct match" only if it is also strong and the right kind
 *     of answer (a name for "who", a number for "how many", a date for "when"); otherwise "Related match".
 *  7. Presenter: up to [maxShown] passages, strongest first, nothing judged or merged. Nothing left
 *     means exactly "Not Provided in Docs".
 */
enum class Match(val label: String) { DIRECT("Direct match"), RELATED("Related match") }

/** One passage shown in chat. [highlightStart, highlightEnd) marks the answer words inside [text], or -1. */
data class ShownPassage(
    val docName: String,
    val location: String,
    val text: String,
    val match: Match,
    val highlightStart: Int = -1,
    val highlightEnd: Int = -1,
    val score: Double = 0.0,
)

enum class ReplyKind {
    /** Passages found (at least one). */
    FOUND,
    /** Nothing relevant: the reply text is exactly "Not Provided in Docs". */
    NOT_PROVIDED,
    /** Nothing found yet, and some documents are still being read. */
    STILL_READING,
    /** The only documents that could answer are long ones ("books"): they are answered from the one-time cloud reading. */
    NEEDS_CLOUD,
    /** Greetings, thanks, "what can you do?": a fixed reply, no document search. */
    SMALL_TALK,
    /** No documents yet. */
    NO_DOCUMENTS,
}

/** Pass/fail of one part for one question, so tests and logs can say which part failed. */
data class PartResult(val part: String, val passed: Boolean, val detail: String)

data class ChatReply(
    val kind: ReplyKind,
    /** DocRe's own fixed line above the passages (never an answer in DocRe's words). */
    val text: String,
    val passages: List<ShownPassage> = emptyList(),
    /** Documents still being read when the question was asked. */
    val stillReading: List<String> = emptyList(),
    /** Long documents whose answers come from the cloud's one-time reading. */
    val cloudDocs: List<String> = emptyList(),
    /** True when the phone found no Direct match: under the agreed design this is when the cloud would be asked (once per document). */
    val wouldAskCloud: Boolean = false,
    val parts: List<PartResult> = emptyList(),
)

class ChatAnswerer(
    private val reader: ExtractiveReader,
    private val maxShown: Int = 3,
    /** A pick must beat the model's "no answer" score by this factor (SQuAD 2.0 models). */
    private val nullRatio: Double = 1.0,
    /** Share of the question's key words that the passage's sentence must hold. */
    private val minCover: Double = 0.34,
    /** Score needed (with the right kind of answer) for a "Direct match". */
    private val directScore: Double = 0.35,
    /**
     * "Why" and "how" answers are whole clauses, which this model tends to score below "no answer". Such a pick is
     * still kept as a Related match when it is at least this share of the "no answer" score and its sentence holds
     * half the question's key words.
     */
    private val relatedRatio: Double = 0.01,
    private val relatedCover: Double = 0.5,
) {
    companion object {
        const val NOT_PROVIDED = "Not Provided in Docs"
        const val INTRO_DIRECT = "Here is what your document says:"
        const val INTRO_DIRECT_MANY = "Here is what your documents say:"
        const val INTRO_RELATED = "I couldn't find a direct answer. These parts of your documents look related:"
        /** A sentence that opens with a link word or has he/she/it… in its first words needs the sentence before it to make sense. */
        private val NEEDS_BEFORE = Regex("^[\"'‘“(]?(however|but|also|therefore|thus|so|then|this|that|these|those)\\b|^(\\S+\\s+){0,5}(he|she|it|they|his|her|its|their|him|them)\\b", RegexOption.IGNORE_CASE)
    }

    private val helper = SpanAnswerer(reader)

    /** A candidate before ranking: what the finder picked in one passage and what the checker said. */
    data class Candidate(val chunk: Chunk, val docName: String, val span: ExtractiveReader.Span, val sentence: String,
                         val kept: Boolean, val direct: Boolean, val why: String)

    /** Parts 5 and 6 for one passage. */
    fun judge(question: String, docName: String, c: Chunk): Candidate? {
        val s = reader.read(question, c.text) ?: return null
        val sentence = helper.sentenceAround(c.text, s.start, s.end)
        val withBefore = helper.sentenceAround(c.text, s.start, s.end, before = 1)
        val shown = if (NEEDS_BEFORE.containsMatchIn(sentence) && withBefore != sentence) withBefore else sentence
        val beatsNull = nullRatio <= 0 || s.score > s.noAnswer * nullRatio
        val cover = helper.cover(question, withBefore)
        val kind = helper.kindProblem(question, s.text.trim())
        val closeToNull = !beatsNull && s.noAnswer > 0 && s.score / s.noAnswer >= relatedRatio && cover >= relatedCover
        val why = when {
            closeToNull -> "related only: model leans to 'no answer' (%.3f vs %.2f) but the sentence fits".format(s.score, s.noAnswer)
            !beatsNull -> "model prefers 'no answer' (%.3f vs %.2f)".format(s.score, s.noAnswer)
            cover < minCover -> "sentence lacks the question's key words (%.0f%%)".format(cover * 100)
            s.score < directScore -> "related only: weak pick %.2f".format(s.score)
            kind != null -> "related only: $kind"
            else -> "direct: score %.2f".format(s.score)
        }
        val kept = (beatsNull && cover >= minCover) || closeToNull
        return Candidate(c, docName, s, shown, kept, beatsNull && kept && s.score >= directScore && kind == null, why)
    }

    /**
     * Builds the reply from passages search found, grouped by document (best first in each list).
     * [books] are long documents: the phone does not answer them. [reading] are documents not ready yet.
     */
    fun reply(question: String, passagesByDoc: Map<String, List<Chunk>>, books: List<String> = emptyList(),
              reading: List<String> = emptyList()): ChatReply {
        val parts = mutableListOf<PartResult>()
        val cands = passagesByDoc.flatMap { (doc, ps) -> ps.mapNotNull { judge(question, doc, it) } }
        parts += PartResult("5 finder", cands.isNotEmpty(), "${cands.size} picks from ${passagesByDoc.values.sumOf { it.size }} passages")
        val kept = cands.filter { it.kept }
        parts += PartResult("6 checker", kept.isNotEmpty(),
            "${kept.size} kept (${kept.count { it.direct }} direct), ${cands.size - kept.size} dropped")

        // Strongest first: Direct before Related, then by score. Same sentence twice is shown once.
        val ranked = kept.sortedWith(compareByDescending<Candidate> { it.direct }.thenByDescending { it.span.score })
        val shown = mutableListOf<ShownPassage>()
        for (c in ranked) {
            if (shown.size >= maxShown) break
            if (shown.any { it.docName == c.docName && (it.text.contains(c.sentence) || c.sentence.contains(it.text)) }) continue
            val hs = if (c.direct) c.sentence.indexOf(c.span.text) else -1
            shown += ShownPassage(c.docName, c.chunk.location, c.sentence, if (c.direct) Match.DIRECT else Match.RELATED,
                hs, if (hs >= 0) hs + c.span.text.length else -1, c.span.score)
        }
        // Part 7 checks itself: every shown passage must be copied word for word from its passage.
        val verbatim = shown.all { p -> ranked.any { it.sentence == p.text && it.chunk.text.contains(p.text) } }
        parts += PartResult("7 presenter", verbatim, "${shown.size} shown, word for word: $verbatim")
        if (!verbatim) shown.clear() // never show anything we cannot trace to the document

        if (shown.isNotEmpty()) {
            val anyDirect = shown.any { it.match == Match.DIRECT }
            val manyDocs = shown.map { it.docName }.distinct().size > 1
            return ChatReply(ReplyKind.FOUND,
                if (!anyDirect) INTRO_RELATED else if (manyDocs) INTRO_DIRECT_MANY else INTRO_DIRECT,
                shown, reading, books, wouldAskCloud = !anyDirect, parts = parts)
        }
        if (books.isNotEmpty()) return ChatReply(ReplyKind.NEEDS_CLOUD, cloudLine(books), stillReading = reading,
            cloudDocs = books, wouldAskCloud = true, parts = parts)
        if (reading.isNotEmpty()) return ChatReply(ReplyKind.STILL_READING, readingLine(reading), stillReading = reading, parts = parts)
        return ChatReply(ReplyKind.NOT_PROVIDED, NOT_PROVIDED, wouldAskCloud = passagesByDoc.isNotEmpty(), parts = parts)
    }

    fun cloudLine(books: List<String>) =
        "${quoteNames(books)} ${if (books.size > 1) "are long documents" else "is a long document"}. " +
            "Long documents are answered after DocRe reads them online once, which this test version cannot do yet."

    fun readingLine(docs: List<String>) = "Still reading ${quoteNames(docs)}. Ask again in a moment."

    private fun quoteNames(names: List<String>) = names.joinToString(", ") { "“$it”" }
}

/** Fixed replies for messages that are not questions about the documents. Never searches, never invents. */
object SmallTalk {
    private val greet = Regex("^(hi|hii+|hello|hey|hai|namaste|namaskar|good (morning|afternoon|evening))[!. ]*$", RegexOption.IGNORE_CASE)
    private val thanks = Regex("^(thanks|thank you|thank u|thx|ok|okay|great|nice|cool|good)[!. ]*( (thanks|thank you))?[!. ]*$", RegexOption.IGNORE_CASE)
    private val help = Regex("^(help|what can you do\\??|how (do|does) (this|it|you) work\\??|who are you\\??)$", RegexOption.IGNORE_CASE)

    const val HELLO = "Hello! Ask me anything about your documents and I'll show you the parts that answer it, with the page."
    const val WELCOME = "You're welcome. Ask another question whenever you like."
    const val HELP = "I find answers in the documents you've added. I show up to 3 passages in the document's own words, " +
        "each with its page and a label: “Direct match” when it answers your question, “Related match” when it is only close. " +
        "If your documents don't cover it, I say “Not Provided in Docs”. I never make up an answer."

    fun reply(message: String): String? {
        val m = message.trim()
        return when {
            greet.matches(m) -> HELLO
            thanks.matches(m) -> WELCOME
            help.matches(m) -> HELP
            else -> null
        }
    }
}
