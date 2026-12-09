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
    var finder = SpanAnswerer(reader, minScore = 0.35, nullRatio = 1.0, minTermCover = 0.34)
    val stages = (System.getenv("STAGES") ?: "1,2,5").split(",")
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
    if ("1" in stages) println("=== STAGE 1: background reading ===")
    if ("1" in stages) for ((label, e) in listOf("keywords only" to null, "keywords + meaning" to emb)) {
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
    if ("1" in stages) run {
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
    if ("2" in stages) for ((set, docs, qs) in sets) for ((label, e) in listOf("keywords" to null, "keywords+meaning" to emb)) {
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

    // ---------- 5. Pass/fail at every stage: what is shown, what goes to the cloud ----------
    if ("5" in stages) {
        val variants = listOf(
            "current checks" to SpanAnswerer(reader, 0.35, 1.0, 0.34),
            "+ top-two agree" to SpanAnswerer(reader, 0.35, 1.0, 0.34, checkAgreement = true),
            "+ answer kind" to SpanAnswerer(reader, 0.35, 1.0, 0.34, checkKind = true),
            "+ both" to SpanAnswerer(reader, 0.35, 1.0, 0.34, checkAgreement = true, checkKind = true))
        for ((set, docs, qs) in sets) {
            val name = "s5-$set"
            val l = Library(File(out, name).apply { deleteRecursively() }, DbFactory { p, ro -> JdbcDb(p, ro) }, { noLlm }, PdfBoxDesktop, null, { finder })
            docs.forEach { l.ingest(l.add(it), it) }
            println("\n=== STAGE CHECKS: $set (${qs.size} questions) ===")
            for ((vName, v) in variants) {
                finder = v
                var right = 0; var wrong = 0; var shownNotInDoc = 0; var cloudAnswerable = 0; var cloudNotInDoc = 0
                val why = mutableMapOf<String, Int>(); val wrongs = mutableListOf<String>()
                for (g in qs) {
                    val q = g["question"]!!.jsonPrimitive.content
                    val c = l.ask(q).first()
                    val inDoc = g["expected_status"]!!.jsonPrimitive.content != "not_found"
                    if (c.status == Status.NOT_FOUND) {
                        if (inDoc) cloudAnswerable++ else cloudNotInDoc++
                        val st = (c.failedStage ?: "none").substringBefore(" (")
                        why[st] = (why[st] ?: 0) + 1
                    } else if (!inDoc) { shownNotInDoc++; wrongs += "${g["id"]!!.jsonPrimitive.content} (not in doc): ${c.answer}" }
                    else if (holds(c.answer, must(g))) right++ else { wrong++; wrongs += "${g["id"]!!.jsonPrimitive.content}: ${c.answer}" }
                }
                val answerable = qs.count { it["expected_status"]!!.jsonPrimitive.content != "not_found" }
                println("CHECKS $set [$vName]: phone shows $right right + $wrong wrong of $answerable answerable, and ${shownNotInDoc} answers to not-in-doc questions; cloud called for $cloudAnswerable answerable + $cloudNotInDoc not-in-doc")
                println("   wrong shown: ${wrongs.joinToString("; ").ifEmpty { "none" }}")
                println("   stage that failed: $why")
            }
            l.close()
        }
    }

    // ---------- 6. Show up to 3 found passages (labelled) instead of one picked answer ----------
    if ("6" in stages) {
        val base = SpanAnswerer(reader, 0.35, 1.0, 0.34)
        for ((set, docs, qs) in sets) for ((label, e) in listOf("keywords" to null, "keywords+meaning" to emb)) {
            val name = "s6-$set-$label"
            val l = lib(name, e)
            docs.forEach { l.ingest(l.add(it), it) }
            val nShow = 3
            var rightTop1 = 0; var rightAny = 0; var directRight = 0; var directWrong = 0; var shownTotal = 0; var shownNoise = 0
            var notInDocShown = 0; var notInDocDirect = 0; var nothing = 0
            val answerable = qs.filter { it["expected_status"]!!.jsonPrimitive.content != "not_found" }
            val lines = mutableListOf<String>()
            for (g in qs) {
                val q = g["question"]!!.jsonPrimitive.content; val m = must(g)
                val passages = l.searchPassages(q, 8)
                data class Item(val sentence: String, val where: String, val score: Double, val direct: Boolean)
                val items = passages.mapNotNull { c ->
                    val sp = reader.read(q, c.text) ?: return@mapNotNull null
                    val sent = base.sentenceAround(c.text, sp.start, sp.end, before = 1)
                    if (sp.score <= sp.noAnswer || base.cover(q, sent) < 0.34) return@mapNotNull null
                    Item(sent, c.location, sp.score, sp.score >= 0.35 && base.kindProblem(q, sp.text.trim()) == null)
                }.sortedByDescending { it.score }.distinctBy { it.sentence }.take(nShow)
                val inDoc = g["expected_status"]!!.jsonPrimitive.content != "not_found"
                if (items.isEmpty()) { nothing++; continue }
                if (!inDoc) { notInDocShown++; if (items.any { it.direct }) notInDocDirect++; lines += "  ${g["id"]!!.jsonPrimitive.content} (not in doc) shown: ${items.first().sentence.take(110)}"; continue }
                shownTotal += items.size
                val ok = items.map { holds(it.sentence, m) }
                shownNoise += ok.count { !it }
                if (ok[0]) rightTop1++
                if (ok.any { it }) rightAny++
                items.forEachIndexed { k, it -> if (it.direct) { if (ok[k]) directRight++ else directWrong++ } }
                if (!ok.any { it }) lines += "  ${g["id"]!!.jsonPrimitive.content} none of ${items.size} shown hold the answer: ${items.first().sentence.take(110)}"
            }
            val n = answerable.size; val nn = qs.size - n
            lines.forEach(::println)
            println("SHOW3 $set/$label: answer in passage #1: $rightTop1/$n, in any of the ${nShow} shown: $rightAny/$n; passages shown ${shownTotal} of which ${shownNoise} don't hold the answer; 'Direct match' labels: $directRight right, $directWrong wrong; not-in-doc questions with passages shown: $notInDocShown/$nn (labelled direct: $notInDocDirect); nothing shown: $nothing")
            l.close()
        }
    }

    // ---------- 7. Different wording: does adding synonyms help search find the passage? ----------
    if ("7" in stages) {
        val syn = mapOf("exile" to "exile banished banishment forest", "kill" to "kill slew slain slay", "win" to "win won obtained")
        for ((label, e) in listOf("keywords" to null, "keywords+meaning" to emb)) {
            val l = lib("s7-$label", e); ram.forEach { l.ingest(l.add(it), it) }
            for (g in gold("gold_ramayana.jsonl").filter { g -> syn.keys.any { it in g["question"]!!.jsonPrimitive.content.lowercase() } }) {
                val q = g["question"]!!.jsonPrimitive.content; val m = must(g)
                val q2 = syn.entries.fold(q) { acc, (k, v) -> Regex("\\b$k\\w*", RegexOption.IGNORE_CASE).replace(acc, v) }
                fun rank(x: String) = l.searchPassages(x, 60).indexOfFirst { holds(it.text, m) }.let { if (it < 0) ">60" else "${it + 1}" }
                println("SYN $label ${g["id"]!!.jsonPrimitive.content}: \"$q\" rank ${rank(q)} -> with synonyms rank ${rank(q2)}")
            }
            l.close()
        }
    }
}
