package docre.eval

import docre.app.LlamaLlm
import docre.engine.Chunk
import docre.engine.Embedder
import docre.engine.ExtractiveReader
import docre.engine.DbFactory
import docre.engine.Library
import docre.engine.Llm
import docre.engine.SpanAnswerer
import docre.engine.Status
import docre.engine.WordPiece
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.concurrent.thread

/**
 * Tests each stage of the answer pipeline on its own, so a failure can be pinned to one stage:
 *  1. background reading (questions asked while a document is still being read),
 *  2. search (is the passage holding the answer in the top 1/3/5?),
 *  3. answer finding given the right passage ("oracle"), vs. given search results,
 *  4. presentation (is every shown sentence copied word for word from the document?).
 * Usage: component-eval ONNX_FILE VOCAB_FILE DATA_DIR OUT_DIR LLAMA_LIB EMBEDDING_MODEL   (UNCASED=1 for uncased vocab)
 */
fun main(args: Array<String>) {
    val reader = ExtractiveReader(WordPiece(File(args[1]).readLines(), lowercase = System.getenv("UNCASED") == "1"), OnnxQaNet(args[0]))
    val finder = SpanAnswerer(reader, minScore = 0.35, nullRatio = 1.0, minTermCover = 0.34)
    val data = File(args[2]); val out = File(args[3]).apply { mkdirs() }
    LlamaLlm.loadLibrary(args[4])
    val emb = LlamaLlm.embedder(args[5], Runtime.getRuntime().availableProcessors())
    val noLlm = object : Llm { override fun complete(system: String, user: String, grammar: String?, maxTokens: Int) = error("no language model") }
    fun lib(name: String, e: Embedder?) = Library(File(out, name).apply { deleteRecursively() }, DbFactory { p, ro -> JdbcDb(p, ro) },
        { noLlm }, PdfBoxDesktop, e?.let { x -> { x } }, { finder })
    fun gold(f: String) = File(data, f).readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
    fun must(g: JsonObject) = g["must"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
    fun holds(text: String, m: List<String>) = m.isNotEmpty() && m.all { alt -> alt.split("|").any { Regex("\\b" + Regex.escape(it), RegexOption.IGNORE_CASE).containsMatchIn(text) } }
    fun chunksOf(name: String) = JdbcDb(File(out, "$name/library.db").path, true).let { db ->
        db.query("SELECT id, doc_id, text, location FROM chunks ORDER BY doc_id, ord").rows.map { Chunk(it[0] as Long, it[1] as Long, it[2] as String, it[3] as String) }.also { db.close() }
    }
    val pdf = File(data, "testpdf_onepiece_cow.pdf")
    val ram = listOf(File(data, "ramayana_vol1.txt"), File(data, "ramayana_vol2.txt"))

    // ---------- 1. Background reading ----------
    println("=== STAGE 1: background reading ===")
    for ((label, e) in listOf("keywords only" to null, "keywords + meaning" to emb)) {
        val l = lib("bg-$label".replace(" ", "_"), e)
        val t0 = System.nanoTime(); l.ingest(l.add(pdf), pdf); val pdfMs = (System.nanoTime() - t0) / 1_000_000
        val id = l.add(ram[0])
        var steps = 0; var lastStep = ""
        val t1 = System.nanoTime()
        val worker = thread { l.ingest(id, ram[0]) { s -> steps++; lastStep = s } }
        Thread.sleep(300)
        val during1 = l.ask("Who is Rama's father?").first()
        val during2 = l.ask("Who created One Piece?").first()
        val mid = lastStep
        worker.join()
        val ramMs = (System.nanoTime() - t1) / 1_000_000
        val after = l.ask("Who is Rama's father?").first()
        println("[$label] test PDF read in ${pdfMs} ms; Ramayana vol 1 (${ram[0].length() / 1024} KB) read in ${ramMs} ms, $steps progress updates (one seen mid-way: \"$mid\")")
        println("  asked about Ramayana while it was being read -> ${during1.status} ${during1.answer.ifBlank { during1.missing ?: "" }}")
        println("  asked about the ready PDF meanwhile          -> ${during2.status} ${during2.answer.ifBlank { during2.missing ?: "" }}")
        println("  asked about Ramayana after reading finished  -> ${after.status} ${after.answer.ifBlank { after.missing ?: "" }} | ${after.quotes.firstOrNull()?.text?.take(140) ?: ""}")
        l.close()
    }
    // Resume after the app is killed mid-read: the document is left "being read"; a new start finds it.
    run {
        val l = lib("bg-resume", null); l.add(pdf); l.close()
        val l2 = Library(File(out, "bg-resume"), DbFactory { p, ro -> JdbcDb(p, ro) }, { noLlm }, PdfBoxDesktop, null, { finder })
        val left = l2.unfinished()
        val stillReading = l2.ask("Who created One Piece?").first().missing
        left.forEach { (id, f) -> l2.ingest(id, f) }
        println("[resume] after a simulated kill: ${left.size} document(s) found unfinished; asking then gave \"$stillReading\"; after re-reading -> ${l2.ask("Who created One Piece?").first().answer}")
        l2.close()
    }

    // ---------- 2-4. Search, answer finding, presentation ----------
    val sets = listOf(
        Triple("testpdf", listOf(pdf), gold("gold_testpdf.jsonl") + gold("gold_testpdf_holdout.jsonl")),
        Triple("ramayana", ram, gold("gold_ramayana.jsonl")))
    for ((set, docs, qs) in sets) for ((label, e) in listOf("keywords" to null, "keywords+meaning" to emb)) {
        val name = "c-$set-$label"
        val l = lib(name, e)
        docs.forEach { l.ingest(l.add(it), it) }
        val chunks = chunksOf(name)
        val answerable = qs.filter { it["expected_status"]!!.jsonPrimitive.content != "not_found" && must(it).isNotEmpty() }
        val unanswerable = qs.filter { it["expected_status"]!!.jsonPrimitive.content == "not_found" }
        println("\n=== $set, search = $label: ${chunks.size} passages, ${answerable.size} answerable + ${unanswerable.size} unanswerable questions ===")
        var noGold = 0; val ranks = mutableListOf<Int?>()
        var oracleRight = 0; var oracleRaw = 0; var pipeRight = 0; var pipeWrong = 0; var pipeMissed = 0
        var shown = 0; var verbatim = 0; var answerInQuote = 0
        val lines = mutableListOf<String>()
        for (g in answerable) {
            val q = g["question"]!!.jsonPrimitive.content; val m = must(g)
            val goldChunks = chunks.filter { holds(it.text, m) }
            if (goldChunks.isEmpty()) { noGold++; lines += "  ${g["id"]!!.jsonPrimitive.content}: answer words not in any single passage"; continue }
            val goldIds = goldChunks.map { it.id }.toSet()
            val found = l.searchPassages(q, 60)
            val rank = found.indexOfFirst { it.id in goldIds }.takeIf { it >= 0 }?.plus(1)
            ranks += rank
            // Oracle: the answer-finder given only the passages that hold the answer.
            val oc = finder.answer("doc", q, goldChunks.take(5))
            val oOk = oc.status != Status.NOT_FOUND && holds(oc.answer, m)
            if (oOk) oracleRight++
            val raw = goldChunks.take(5).mapNotNull { reader.read(q, it.text) }.maxByOrNull { it.score }
            if (raw != null && holds(raw.text, m)) oracleRaw++
            // Real pipeline.
            val card = l.ask(q).first()
            val verdict = when { card.status == Status.NOT_FOUND -> "missed"; holds(card.answer, m) -> "right"; else -> "wrong" }
            when (verdict) { "right" -> pipeRight++; "wrong" -> pipeWrong++; else -> pipeMissed++ }
            lines += "  ${g["id"]!!.jsonPrimitive.content}: search rank ${rank ?: ">60"} | given right passage: ${if (oOk) "right" else "no (${oc.answer.ifBlank { oc.howWorkedOut ?: "not provided" }})"} | raw model on right passage: ${raw?.text?.take(40)} | full app: $verdict ${card.answer.take(50)}"
        }
        var abstained = 0
        val allCards = (answerable + unanswerable).flatMap { l.ask(it["question"]!!.jsonPrimitive.content) }
        for (g in unanswerable) {
            val c = l.ask(g["question"]!!.jsonPrimitive.content)
            if (c.all { it.status == Status.NOT_FOUND }) abstained++ else lines += "  ${g["id"]!!.jsonPrimitive.content} (not in doc) answered: ${c.first().answer} | ${c.first().quotes.firstOrNull()?.text?.take(100)}"
        }
        for (c in allCards.filter { it.status != Status.NOT_FOUND }) {
            shown++
            val qt = c.quotes.firstOrNull()?.text ?: ""
            if (qt.isNotEmpty() && chunks.any { qt in it.text }) verbatim++
            if (c.answer.isNotEmpty() && c.answer in qt) answerInQuote++
        }
        val n = ranks.size
        fun at(k: Int) = ranks.count { it != null && it <= k }
        lines.forEach(::println)
        println("SEARCH   $set/$label: right passage in top 1: ${at(1)}/$n, top 3: ${at(3)}/$n, top 5: ${at(5)}/$n, not in top 60: ${ranks.count { it == null }}/$n; answer words not in one passage: $noGold")
        println("FINDER   $set/$label: given the right passage, app setting: $oracleRight/$n right; model alone (no checks): $oracleRaw/$n")
        println("PIPELINE $set/$label: $pipeRight right, $pipeWrong wrong, $pipeMissed 'not provided' out of $n answerable; ${abstained}/${unanswerable.size} unanswerable correctly said 'Not Provided'")
        println("PRESENT  $set/$label: $shown answers shown; source sentence word-for-word in document: $verbatim/$shown; answer inside its sentence: $answerInQuote/$shown")
        l.close()
    }
}
