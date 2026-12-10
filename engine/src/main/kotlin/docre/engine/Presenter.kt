package docre.engine

/**
 * Part 7 (presenter): turns the checker's kept picks into one chat reply. Direct matches first, then by
 * strength; at most [maxShown]; the same sentence never twice; answers from different documents side by
 * side, never merged or judged. Every shown sentence is checked to be word for word in its passage.
 * When nothing can be shown, it points to the paragraph most likely to be about the question.
 */
object Presenter {
    /** A "look here" pointer needs a paragraph holding at least this share of the question's key words. */
    private const val POINTER_COVER = 0.5

    fun present(question: String, kept: List<ChatAnswerer.Candidate>, searched: Map<String, List<Chunk>>,
                books: List<String>, reading: List<String>, maxShown: Int): ChatReply {
        val ranked = kept.sortedWith(compareByDescending<ChatAnswerer.Candidate> { it.verdict.direct }.thenByDescending { it.span.score })
        val shown = mutableListOf<ShownPassage>()
        for (c in ranked) {
            if (shown.size >= maxShown) break
            if (shown.any { it.docName == c.docName && (it.text.contains(c.sentence) || c.sentence.contains(it.text)) }) continue
            val at = c.chunk.text.indexOf(c.sentence)
            if (at < 0) continue // never show anything we cannot trace to the document
            val hs = if (c.verdict.direct) c.sentence.indexOf(c.span.text) else -1
            shown += ShownPassage(c.docName, c.chunk.refAt(at), c.sentence, if (c.verdict.direct) Match.DIRECT else Match.RELATED,
                hs, if (hs >= 0) hs + c.span.text.length else -1, c.chunk.paragraphAt(at), c.span.score)
        }
        val part = PartResult("7 presenter", shown.isNotEmpty(), "${shown.size} shown, all word for word")

        if (shown.isNotEmpty()) {
            val anyDirect = shown.any { it.match == Match.DIRECT }
            val manyDocs = shown.map { it.docName }.distinct().size > 1
            val intro = if (!anyDirect) ChatAnswerer.INTRO_RELATED else if (manyDocs) ChatAnswerer.INTRO_DIRECT_MANY else ChatAnswerer.INTRO_DIRECT
            return ChatReply(ReplyKind.FOUND, intro, shown, stillReading = reading, cloudDocs = books, notSure = !anyDirect, parts = listOf(part))
        }
        if (books.isNotEmpty()) return ChatReply(ReplyKind.NEEDS_CLOUD, cloudLine(books), stillReading = reading,
            cloudDocs = books, notSure = true, parts = listOf(part))
        if (reading.isNotEmpty()) return ChatReply(ReplyKind.STILL_READING, readingLine(reading), stillReading = reading, parts = listOf(part))
        return ChatReply(ReplyKind.NOT_PROVIDED, ChatAnswerer.NOT_PROVIDED, pointers = pointers(question, searched),
            notSure = searched.isNotEmpty(), parts = listOf(part))
    }

    /** Up to 2 paragraphs (one per document) that hold most of the question's key words. */
    fun pointers(question: String, searched: Map<String, List<Chunk>>): List<Pointer> =
        searched.mapNotNull { (doc, chunks) ->
            chunks.take(3).flatMap { c -> c.parts.map { p -> c to p } }
                .map { (c, p) -> Triple(c, p, Checker.cover(question, c.paragraphAt(p.start))) }
                .filter { it.third >= POINTER_COVER }
                .maxByOrNull { it.third }
                ?.let { (c, p, _) -> Pointer(doc, p.ref, c.paragraphAt(p.start)) }
        }.take(2)

    fun cloudLine(books: List<String>) =
        "${names(books)} ${if (books.size > 1) "are long documents" else "is a long document"}. " +
            "Long documents are answered by a one-time online reading, which this test version doesn't have yet."

    fun readingLine(docs: List<String>) = "Still reading ${names(docs)}. Ask again in a moment."

    private fun names(n: List<String>) = n.joinToString(", ") { "“$it”" }
}
