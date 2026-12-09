package docre.engine

import java.io.File

data class DocInfo(val id: Long, val name: String, val status: String, val error: String?, val hasTables: Boolean)

/**
 * The document library: ingest files, then answer questions with one answer card per document.
 * All state lives in [dir]: library.db (documents + text chunks) and tables/doc_N.db (typed tables).
 */
class Library(
    private val dir: File,
    private val dbs: DbFactory,
    private val llm: () -> Llm,
    private val pdf: PdfReader? = null,
    /** Optional meaning-based search. Without it, search is keywords only. */
    private val embedder: (() -> Embedder?)? = null,
    /** Optional small answer-finder. When set, text questions use it instead of [llm]. */
    private val spans: (() -> SpanAnswerer?)? = null,
    /** Documents with more passages than this are "books": the phone answer-finder does not answer them (tests: too many wrong picks). */
    private val bookPassages: Int = Int.MAX_VALUE,
) {
    companion object {
        const val MAX_DOCS = 20
        const val READY = "ready"
        const val INGESTING = "ingesting"
        const val FAILED = "failed"
        /**
         * The one setting for "book": documents longer than this many pages are answered from the cloud's
         * one-time reading, never by the phone. A page is about [PASSAGES_PER_PAGE] search passages.
         */
        const val BOOK_PAGES = 20
        const val PASSAGES_PER_PAGE = 4
        const val BOOK_PASSAGES = BOOK_PAGES * PASSAGES_PER_PAGE
        const val STILL_READING = "Still reading this document. Ask again in a moment."
        private val MATHS = Regex("\\b(total|sum|average|mean|count|how many|how much|highest|lowest|most|least|max|maximum|min|minimum|profit|revenue|sales|sold|compare|percent|percentage|margin|stock|price|cost|rank|top)\\b", RegexOption.IGNORE_CASE)
    }

    private val db: Db
    @Volatile private var index = HybridIndex(emptyList(), emptyList())
    @Volatile private var passageCount = emptyMap<Long, Int>()

    init {
        dir.mkdirs(); File(dir, "tables").mkdirs()
        db = dbs.open(File(dir, "library.db").path, readOnly = false)
        db.exec("CREATE TABLE IF NOT EXISTS docs (id INTEGER PRIMARY KEY, name TEXT, path TEXT, status TEXT, error TEXT, has_tables INTEGER DEFAULT 0, added INTEGER)")
        db.exec("CREATE TABLE IF NOT EXISTS chunks (id INTEGER PRIMARY KEY, doc_id INTEGER, ord INTEGER, text TEXT, location TEXT, vec BLOB)")
        runCatching { db.exec("ALTER TABLE chunks ADD COLUMN vec BLOB") } // libraries made by v0.1
        reindex()
    }

    fun documents(): List<DocInfo> = db.query("SELECT id, name, status, error, has_tables FROM docs ORDER BY id").rows.map {
        DocInfo(it[0] as Long, it[1] as String, it[2] as String, it[3] as String?, (it[4] as Long) == 1L)
    }

    /** Documents left half-ingested (app killed mid-way) are restarted by calling [ingest] again. */
    fun unfinished(): List<Pair<Long, File>> =
        db.query("SELECT id, path FROM docs WHERE status = ?", listOf(INGESTING)).rows.map { it[0] as Long to File(it[1] as String) }

    /** Registers a file (already copied into app storage) and returns its id. Call [ingest] next. */
    fun add(file: File, displayName: String = file.name): Long {
        require(documents().size < MAX_DOCS) { "The library holds up to $MAX_DOCS documents. Remove one first." }
        require(file.extension.lowercase() in Parsers.supported) { "This file type is not supported yet: .${file.extension}" }
        db.exec("INSERT INTO docs (name, path, status, added) VALUES (?, ?, ?, ?)", listOf(displayName, file.path, INGESTING, System.currentTimeMillis()))
        return db.query("SELECT last_insert_rowid()").rows[0][0] as Long
    }

    /** Slow, one-off work per document: parse, chunk, store tables. Safe to re-run after a crash. */
    fun ingest(id: Long, file: File, progress: (String) -> Unit = {}) {
        try {
            progress("Reading the file")
            val parsed = Parsers.parse(file, pdf)
            progress("Storing tables")
            val tablesFile = File(dir, "tables/doc_$id.db"); tablesFile.delete()
            val rowBlocks = mutableListOf<TextBlock>()
            if (parsed.tables.isNotEmpty()) {
                val tdb = dbs.open(tablesFile.path, readOnly = false)
                try { tdb.transaction { Tables.write(tdb, parsed.tables) } } finally { tdb.close() }
                // Rows also become searchable text, so lookups like "price of X" work via search too.
                for (t in parsed.tables) t.rows.forEachIndexed { i, r ->
                    rowBlocks += TextBlock(t.headers.zip(r).filter { it.second.isNotBlank() }.joinToString("; ") { "${it.first}: ${it.second}" },
                        "Sheet \"${t.name}\", row ${i + 2}")
                }
            }
            progress("Splitting text")
            val chunks = Chunker.chunk(parsed.blocks) + rowBlocks
            if (chunks.isEmpty()) throw IllegalArgumentException("No text could be read from this file. Scanned documents are not supported yet.")
            val emb = embedder?.invoke()
            val vectors = chunks.mapIndexed { i, c ->
                if (emb == null) null else {
                    if (i % 20 == 0) progress("Building the meaning index ${i * 100 / chunks.size}%")
                    emb.embed(c.text)?.let { HybridIndex.toBytes(it) }
                }
            }
            db.transaction {
                db.exec("DELETE FROM chunks WHERE doc_id = ?", listOf(id))
                chunks.forEachIndexed { i, c -> db.exec("INSERT INTO chunks (doc_id, ord, text, location, vec) VALUES (?,?,?,?,?)", listOf(id, i, c.text, c.location, vectors[i])) }
                db.exec("UPDATE docs SET status = ?, error = NULL, has_tables = ? WHERE id = ?", listOf(READY, if (parsed.tables.isNotEmpty()) 1 else 0, id))
            }
            progress("Building the search index")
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
        File(dir, "tables/doc_$id.db").delete()
        path?.let { File(it).delete() }
        reindex()
    }

    private fun reindex() {
        val rows = db.query("SELECT c.id, c.doc_id, c.text, c.location, c.vec FROM chunks c JOIN docs d ON d.id = c.doc_id WHERE d.status = ? ORDER BY c.doc_id, c.ord", listOf(READY)).rows
        passageCount = rows.groupingBy { it[1] as Long }.eachCount()
        index = HybridIndex(rows.map { Chunk(it[0] as Long, it[1] as Long, it[2] as String, it[3] as String) },
            rows.map { (it[4] as ByteArray?)?.let(HybridIndex::fromBytes) })
    }

    /**
     * Answers [question] with one card per document that has an answer. Documents are never
     * compared or merged. [previous] is the last question and answer, for follow-ups like "and it?".
     */
    fun ask(question: String, previous: Pair<String, String>? = null): List<AnswerCard> {
        val docs = documents().filter { it.status == READY }
        if (docs.isEmpty()) return stillReading() ?: listOf(AnswerCard("Your documents", Status.NOT_FOUND, "", missing = "Add a document first."))
        val previous = previous?.takeIf { isFollowUp(question) }
        val prevText = previous?.let { "Q: ${it.first} A: ${it.second.take(300)}" }
        val searchText = if (previous != null && Text.terms(question).size < 6) "$question ${previous.first}" else question

        val qVec = if (index.hasVectors) embedder?.invoke()?.let { e -> e.embed(e.queryPrefix + searchText) } else null
        val hits = index.search(searchText, qVec, limit = 60)
        val bestByDoc = hits.groupBy { it.chunk.docId }.mapValues { (_, h) -> h.maxOf { it.score } }
        val top = bestByDoc.values.maxOrNull() ?: 0.0
        val candidates = linkedSetOf<Long>()
        bestByDoc.entries.sortedByDescending { it.value }.filter { it.value >= 0.6 * top }.take(3).forEach { candidates += it.key }
        if (MATHS.containsMatchIn(question) || hits.isEmpty()) docs.filter { it.hasTables }.take(3).forEach { candidates += it.id }
        if (candidates.isEmpty()) return stillReading() ?: listOf(AnswerCard("Your documents", Status.NOT_FOUND, "", missing = "None of your documents mention this."))

        val model by lazy { llm() }
        val finder = spans?.invoke()
        val cards = candidates.mapNotNull { id -> docs.find { it.id == id } }.map { doc ->
            val docHits = hits.filter { it.chunk.docId == doc.id }.take(5).map { it.chunk }
            val tableCard = if (doc.hasTables) answerFromTables(model, doc, question, prevText) else null
            val book = finder != null && (passageCount[doc.id] ?: 0) > bookPassages
            tableCard ?: (if (book) AnswerCard(doc.name, Status.NOT_FOUND, "", missing = SpanAnswerer.NOT_PROVIDED,
                failedStage = "search: long document, answered from the cloud pack") else null)
                ?: finder?.answer(doc.name, question, docHits) ?: TextAnswerer(model).answer(doc.name, question, docHits, prevText)
        }
        val answered = cards.filter { it.status != Status.NOT_FOUND }
        return answered.ifEmpty { stillReading() ?: listOf(cards.first().copy(docName = if (cards.size == 1) cards[0].docName else "Your documents")) }
    }

    /**
     * The chat answer layer: one reply for [question] with up to 3 of the documents' own passages
     * (see [ChatAnswerer]). [previousQuestion] lets follow-ups like "and his brother?" reuse the last topic.
     * Documents with more than [bookPassages] passages are left to the cloud reading; documents still
     * being read are named in the reply.
     */
    fun chat(question: String, previousQuestion: String?, answerer: ChatAnswerer, perDoc: Int = 8): ChatReply {
        SmallTalk.reply(question)?.let { return ChatReply(ReplyKind.SMALL_TALK, it) }
        val all = documents()
        val docs = all.filter { it.status == READY }
        val reading = all.filter { it.status == INGESTING }.map { it.name }
        if (all.isEmpty()) return ChatReply(ReplyKind.NO_DOCUMENTS, "Add a document first, then ask me about it.")
        val followUp = previousQuestion != null && isFollowUp(question)
        val asked = if (followUp) resolvePronouns(question, previousQuestion!!) ?: question else question
        val searchText = if (followUp && asked == question && Text.terms(question).size < 6) "$question $previousQuestion" else asked
        val hits = index.search(searchText, null, limit = 60)
        val understand = PartResult("4 search", hits.isNotEmpty(), "${hits.size} passages hold some of the key words")
        // Same rule as [ask]: documents whose best passage is close to the overall best.
        val bestByDoc = hits.groupBy { it.chunk.docId }.mapValues { (_, h) -> h.maxOf { it.score } }
        val top = bestByDoc.values.maxOrNull() ?: 0.0
        val candidates = bestByDoc.entries.sortedByDescending { it.value }.filter { it.value >= 0.6 * top }.take(3).map { it.key }
        val byDoc = linkedMapOf<String, List<Chunk>>()
        val books = mutableListOf<String>()
        for (id in candidates) {
            val doc = docs.find { it.id == id } ?: continue
            if ((passageCount[id] ?: 0) > bookPassages) { books += doc.name; continue }
            byDoc[doc.name] = hits.filter { it.chunk.docId == id }.take(perDoc).map { it.chunk }
        }
        val reply = answerer.reply(asked, byDoc, books, reading)
        return reply.copy(parts = listOf(understand) + reply.parts)
    }

    /**
     * When nothing was found but some documents are still being read, say so instead of
     * "not in the document": the answer may be in a document that is not ready yet.
     */
    private fun stillReading(): List<AnswerCard>? {
        val busy = documents().filter { it.status == INGESTING }
        if (busy.isEmpty()) return null
        return listOf(AnswerCard(busy.joinToString(", ") { it.name }, Status.NOT_FOUND, "", missing = STILL_READING))
    }

    /** The passages search returns for [question], best first (used by tests of the search stage). */
    fun searchPassages(question: String, limit: Int = 60): List<Chunk> {
        val qVec = if (index.hasVectors) embedder?.invoke()?.let { e -> e.embed(e.queryPrefix + question) } else null
        return index.search(question, qVec, limit = limit).map { it.chunk }
    }

    /**
     * "What is his dream?" after "Who is Zoro?" becomes "What is Zoro's dream?". Uses the last name (capitalised
     * words) in the previous question; returns null when there is no name or no he/she/his/her/him to replace.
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

    /** "And how much stock of it is left?" refers back; "Who is Rama?" does not. */
    fun isFollowUp(q: String): Boolean =
        Regex("^\\s*(and|also|what about|how about)\\b|\\b(it|its|they|them|their|that|this|those|these|he|she|his|her|him)\\b", RegexOption.IGNORE_CASE).containsMatchIn(q)

    private fun answerFromTables(model: Llm, doc: DocInfo, question: String, prev: String?): AnswerCard? {
        val tdb = dbs.open(File(dir, "tables/doc_${doc.id}.db").path, readOnly = true)
        return try {
            TableAnswerer(model).answer(doc.name, question, tdb, Tables.read(tdb), prev)
        } finally { tdb.close() }
    }

    fun close() = db.close()
}
