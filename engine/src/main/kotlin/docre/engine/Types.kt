package docre.engine

/** How an answer relates to the document. Shown to the user as a label on the answer card. */
enum class Status(val label: String) {
    FOUND("From the document"),
    INFERRED("Inferred"),
    PARTLY("Partly"),
    NOT_FOUND("Not in the document"),
}

/** A verbatim piece of the document that backs an answer, with where it was found. */
data class Quote(val text: String, val location: String)

/** One answer for one document. Several documents give several cards, never merged. */
data class AnswerCard(
    val docName: String,
    val status: Status,
    val answer: String,
    val quotes: List<Quote> = emptyList(),
    /** For maths and inferences: how the result was produced (assumptions, the query run). */
    val howWorkedOut: String? = null,
    /** What could not be confirmed, or why nothing was found. */
    val missing: String? = null,
    /**
     * Set when the phone could not answer safely: which stage failed and why, e.g. "find: top two picks disagree".
     * The app then asks the cloud (once per document). Null for answers and for table results.
     */
    val failedStage: String? = null,
)

/** A block of plain text from a document, with a human-readable location such as "Page 3". */
data class TextBlock(val text: String, val location: String)

/** A table from a spreadsheet or CSV. Cells are raw strings; typing happens at ingest. */
data class Table(val name: String, val headers: List<String>, val rows: List<List<String>>)

data class ParsedDoc(val blocks: List<TextBlock>, val tables: List<Table>)

/** Abstraction over the on-device language model (llama.cpp on Android, a fake in tests). */
interface Llm {
    /** Returns the model's reply. [grammar] is a GBNF grammar that constrains the output, or null. */
    fun complete(system: String, user: String, grammar: String?, maxTokens: Int): String
}

/** Turns text into a normalised vector for meaning-based search (bge-small via llama.cpp on Android). */
interface Embedder {
    fun embed(text: String): FloatArray?
    /** bge models expect this prefix on questions (not on passages). */
    val queryPrefix: String get() = "Represent this sentence for searching relevant passages: "
}
