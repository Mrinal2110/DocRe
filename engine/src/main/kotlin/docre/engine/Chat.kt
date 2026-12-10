package docre.engine

/**
 * Chat replies. A reply never contains an answer in DocRe's own words: it shows up to 3 sentences copied
 * from the documents, each with document, page and paragraph, or exactly "Not Provided in Docs".
 * The only words DocRe adds are fixed lines such as "Here is what your document says:".
 */
enum class Match(val label: String) { DIRECT("Direct match"), RELATED("Related match") }

/** One passage shown in chat. [highlightStart, highlightEnd) marks the answer words inside [text], or -1. */
data class ShownPassage(
    val docName: String,
    val ref: Ref,
    val text: String,
    val match: Match,
    val highlightStart: Int = -1,
    val highlightEnd: Int = -1,
    /** The whole paragraph [text] comes from, shown when the user taps the reference. */
    val paragraph: String = text,
    val score: Double = 0.0,
)

/** "Look here" guidance when no passage could be shown: the paragraph most likely to be about the question. */
data class Pointer(val docName: String, val ref: Ref, val paragraph: String)

enum class ReplyKind {
    /** Passages found (at least one). */
    FOUND,
    /** Nothing fits: the reply text is exactly "Not Provided in Docs" (maybe with [ChatReply.pointers]). */
    NOT_PROVIDED,
    /** Nothing found yet, and some documents are still being read. */
    STILL_READING,
    /** The only documents that could answer are long ones: they are answered by the one-time online reading. */
    NEEDS_CLOUD,
    /** Greetings, thanks, "what can you do?": a fixed reply, no search. */
    SMALL_TALK,
    /** No documents yet. */
    NO_DOCUMENTS,
}

/** Pass/fail of one part for one question, so tests and logs can say which part failed. */
data class PartResult(val part: String, val passed: Boolean, val detail: String)

data class ChatReply(
    val kind: ReplyKind,
    /** DocRe's fixed line above the passages. */
    val text: String,
    val passages: List<ShownPassage> = emptyList(),
    val pointers: List<Pointer> = emptyList(),
    /** Documents still being read when the question was asked. */
    val stillReading: List<String> = emptyList(),
    /** Long documents that are answered by the one-time online reading. */
    val cloudDocs: List<String> = emptyList(),
    /** True when the phone found no Direct match: the online check would be asked (once per document). */
    val notSure: Boolean = false,
    val parts: List<PartResult> = emptyList(),
)

/**
 * Parts 5 to 7 for one question: the answer finder reads each passage search found, the checker judges
 * each pick, and the presenter turns what is kept into one reply.
 */
class ChatAnswerer(
    private val reader: ExtractiveReader,
    private val checker: Checker = Checker(),
    private val maxShown: Int = 3,
) {
    companion object {
        const val NOT_PROVIDED = "Not Provided in Docs"
        const val INTRO_DIRECT = "Here is what your document says:"
        const val INTRO_DIRECT_MANY = "Here is what your documents say:"
        const val INTRO_RELATED = "No direct answer. These parts look related:"
    }

    /** What the finder picked in one passage, and what the checker said. */
    data class Candidate(val chunk: Chunk, val docName: String, val span: ExtractiveReader.Span, val sentence: String,
                         val verdict: Checker.Verdict)

    /** Parts 5 and 6 for one passage. */
    fun judge(question: String, docName: String, c: Chunk): Candidate? {
        val s = reader.read(question, c.text) ?: return null
        return Candidate(c, docName, s, Checker.shownSentence(c.text, s.start, s.end), checker.judge(question, s, c.text))
    }

    /**
     * Builds the reply from the passages search found, grouped by document (best first).
     * [books] are long documents the phone does not answer; [reading] are documents not ready yet.
     */
    fun reply(question: String, passagesByDoc: Map<String, List<Chunk>>, books: List<String> = emptyList(),
              reading: List<String> = emptyList()): ChatReply {
        val cands = passagesByDoc.flatMap { (doc, ps) -> ps.mapNotNull { judge(question, doc, it) } }
        val kept = cands.filter { it.verdict.kept }
        val parts = listOf(
            PartResult("5 finder", cands.isNotEmpty(), "${cands.size} picks from ${passagesByDoc.values.sumOf { it.size }} passages"),
            PartResult("6 checker", kept.isNotEmpty(), "${kept.size} kept (${kept.count { it.verdict.direct }} direct), ${cands.size - kept.size} dropped"))
        val reply = Presenter.present(question, kept, passagesByDoc, books, reading, maxShown)
        return reply.copy(parts = parts + reply.parts)
    }
}

/** Fixed replies for messages that are not questions about the documents. Never searches, never invents. */
object SmallTalk {
    private val greet = Regex("^(hi+|hello|hey|hai|namaste|namaskar|good (morning|afternoon|evening))[!. ]*$", RegexOption.IGNORE_CASE)
    private val thanks = Regex("^(thanks|thank you|thank u|thx|ok|okay|great|nice|cool|good)[!. ]*( (thanks|thank you))?[!. ]*$", RegexOption.IGNORE_CASE)
    private val help = Regex("^(help|what can you do\\??|how (do|does) (this|it|you) work\\??|who are you\\??)$", RegexOption.IGNORE_CASE)

    const val HELLO = "Hi! Ask me anything about your files."
    const val WELCOME = "You're welcome."
    const val HELP = "I answer only from your files, in their own words, with the page. If they don't cover it, I say “Not Provided in Docs”."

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
