package docre.engine

import java.io.File

data class DocInfo(val id: Long, val name: String, val status: String, val error: String?, val pages: Int) {
    /** Over [Library.BOOK_PAGES] pages: answered by the one-time online reading, never by the phone. */
    val isLong get() = pages > Library.BOOK_PAGES
}

/**
 * The document library: add files, read and index them (parts 1 and 2), and answer chat questions
 * (part 4 search, then [ChatAnswerer] for parts 5 to 7). All state lives in [dir]/library.db.
 */
class Library(
    private val dir: File,
    private val dbs: DbFactory,
    private val pdf: PdfReader? = null,
    /** Pages above which a document is "long". Tests override it; the app uses [BOOK_PAGES]. */
    private val bookPages: Int = BOOK_PAGES,
) {
    companion object {
        const val MAX_DOCS = 20
        /** The one setting for "long document": more pages than this go to the one-time online reading. */
        const val BOOK_PAGES = 20
        const val READY = "ready"
        const val READING = "reading"
        const val FAILED = "failed"
    }

    private val db: Db
    @Volatile private var bm25 = Bm25(emptyList())

    init {
        dir.mkdirs()
        db = dbs.open(File(dir, "library.db").path, readOnly = false)
        db.exec("CREATE TABLE IF NOT EXISTS docs (id INTEGER PRIMARY KEY, name TEXT, path TEXT, status TEXT, error TEXT, pages INTEGER DEFAULT 0, added INTEGER)")
        db.exec("CREATE TABLE IF NOT EXISTS chunks (id INTEGER PRIMARY KEY, doc_id INTEGER, ord INTEGER, text TEXT, refs TEXT)")
        reindex()
    }

    fun documents(): List<DocInfo> = db.query("SELECT id, name, status, error, pages FROM docs ORDER BY id").rows.map {
        DocInfo(it[0] as Long, it[1] as String, it[2] as String, it[3] as String?, (it[4] as Long).toInt())
    }

    /** Documents left half-read (app closed mid-way). Call [ingest] on each again. */
    fun unfinished(): List<Pair<Long, File>> =
        db.query("SELECT id, path FROM docs WHERE status = ?", listOf(READING)).rows.map { it[0] as Long to File(it[1] as String) }

    /** Registers a file (already copied into app storage) and returns its id. Call [ingest] next. */
    fun add(file: File, displayName: String = file.name): Long {
        require(documents().size < MAX_DOCS) { "You can keep up to $MAX_DOCS files. Remove one first." }
        require(file.extension.lowercase() in Parsers.supported) { "This file type isn't supported yet (.${file.extension})." }
        db.exec("INSERT INTO docs (name, path, status, added) VALUES (?, ?, ?, ?)", listOf(displayName, file.path, READING, System.currentTimeMillis()))
        return db.query("SELECT last_insert_rowid()").rows[0][0] as Long
    }

    /** Parts 1 and 2: read the file into paragraphs, cut them into passages, rebuild the search index. Safe to re-run. */
    fun ingest(id: Long, file: File, progress: (String) -> Unit = {}) {
        try {
            progress("Reading")
            val blocks = Parsers.parse(file, pdf)
            if (blocks.isEmpty()) throw IllegalArgumentException("No text found. Scanned documents aren't supported yet.")
            progress("Indexing")
            val pieces = Chunker.chunk(blocks)
            db.transaction {
                db.exec("DELETE FROM chunks WHERE doc_id = ?", listOf(id))
                pieces.forEachIndexed { i, p -> db.exec("INSERT INTO chunks (doc_id, ord, text, refs) VALUES (?,?,?,?)", listOf(id, i, p.text, Chunk.encode(p.parts))) }
                db.exec("UPDATE docs SET status = ?, error = NULL, pages = ? WHERE id = ?", listOf(READY, Parsers.pageCount(blocks), id))
            }
            reindex()
        } catch (e: Exception) {
            db.exec("UPDATE docs SET status = ?, error = ? WHERE id = ?", listOf(FAILED, e.message ?: e.toString(), id))
            throw e
        }
    }

    fun remove(id: Long) {
        val path = db.query("SELECT path FROM docs WHERE id = ?", listOf(id)).rows.firstOrNull()?.get(0) as String?
        db.transaction {
            db.exec("DELETE FROM chunks WHERE doc_id = ?", listOf(id))
            db.exec("DELETE FROM docs WHERE id = ?", listOf(id))
        }
        path?.let { File(it).delete() }
        reindex()
    }

    private fun reindex() {
        val rows = db.query("SELECT c.id, c.doc_id, c.text, c.refs FROM chunks c JOIN docs d ON d.id = c.doc_id WHERE d.status = ? ORDER BY c.doc_id, c.ord", listOf(READY)).rows
        bm25 = Bm25(rows.map { Chunk(it[0] as Long, it[1] as Long, it[2] as String, Chunk.decode(it[3] as String)) })
    }

    /**
     * One chat reply for [question]. [previousQuestion] lets follow-ups like "and his brother?" reuse the last topic.
     * Long documents are left to the online reading; documents still being read are named in the reply.
     */
    fun chat(question: String, previousQuestion: String?, answerer: ChatAnswerer, perDoc: Int = 8): ChatReply {
        SmallTalk.reply(question)?.let { return ChatReply(ReplyKind.SMALL_TALK, it) }
        val all = documents()
        if (all.isEmpty()) return ChatReply(ReplyKind.NO_DOCUMENTS, "Add a file first, then ask me about it.")
        val ready = all.filter { it.status == READY }
        val reading = all.filter { it.status == READING }.map { it.name }

        val followUp = previousQuestion != null && isFollowUp(question)
        val asked = if (followUp) resolvePronouns(question, previousQuestion!!) ?: question else question
        val searchText = if (followUp && asked == question && Text.terms(question).size < 6) "$question $previousQuestion" else asked
        val hits = bm25.search(searchText, limit = 60)
        val searchPart = PartResult("4 search", hits.isNotEmpty(), "${hits.size} passages hold some of the key words")

        // Documents whose best passage is close to the overall best (at most 3).
        val bestByDoc = hits.groupBy { it.chunk.docId }.mapValues { (_, h) -> h.maxOf { it.score } }
        val top = bestByDoc.values.maxOrNull() ?: 0.0
        val candidates = bestByDoc.entries.sortedByDescending { it.value }.filter { it.value >= 0.6 * top }.take(3).map { it.key }
        val byDoc = linkedMapOf<String, List<Chunk>>()
        val books = mutableListOf<String>()
        for (id in candidates) {
            val doc = ready.find { it.id == id } ?: continue
            if (doc.pages > bookPages) { books += doc.name; continue }
            byDoc[doc.name] = hits.filter { it.chunk.docId == id }.take(perDoc).map { it.chunk }
        }
        val reply = answerer.reply(asked, byDoc, books, reading)
        return reply.copy(parts = listOf(searchPart) + reply.parts)
    }

    /** The passages search returns for [question], best first (used to score the search part). */
    fun searchPassages(question: String, limit: Int = 60): List<Chunk> = bm25.search(question, limit).map { it.chunk }

    /** "And how much does it cost?" refers back; "Who is Rama?" does not. */
    fun isFollowUp(q: String): Boolean =
        Regex("^\\s*(and|also|what about|how about)\\b|\\b(it|its|they|them|their|that|this|those|these|he|she|his|her|him)\\b", RegexOption.IGNORE_CASE).containsMatchIn(q)

    /**
     * "What is his dream?" after "Who is Zoro?" becomes "What is Zoro's dream?". Uses the last name (capitalised
     * words) in the previous question; null when there is no name or no he/she/his/her/him to replace.
     */
    fun resolvePronouns(question: String, previous: String): String? {
        val words = Regex("[A-Za-z][A-Za-z.'’-]*").findAll(previous).toList().drop(1)
        val names = mutableListOf<String>(); var cur = mutableListOf<String>()
        for (w in words) {
            val v = w.value.removeSuffix("'s").removeSuffix("’s")
            if (v[0].isUpperCase()) cur += v else { if (cur.isNotEmpty()) names += cur.joinToString(" "); cur = mutableListOf() }
        }
        if (cur.isNotEmpty()) names += cur.joinToString(" ")
        val name = names.lastOrNull() ?: return null
        var changed = false
        val out = Regex("\\b(his|her|he|she|him)\\b", RegexOption.IGNORE_CASE).replace(question) { m ->
            changed = true
            if (m.value.lowercase() in setOf("his", "her")) "$name's" else name
        }
        return if (changed) out else null
    }

    fun close() = db.close()
}
