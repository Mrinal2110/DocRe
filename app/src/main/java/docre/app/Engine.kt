package docre.app

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import docre.app.platform.AndroidDb
import docre.app.platform.AnswerFinderFiles
import docre.app.platform.OnnxQaNet
import docre.app.platform.PdfBoxReader
import docre.engine.ChatAnswerer
import docre.engine.ChatReply
import docre.engine.DocInfo
import docre.engine.ExtractiveReader
import docre.engine.Library
import docre.engine.WordPiece
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * The app's link to the engine: the document library, the answer-finder download, reading files in the
 * background and answering chat. Screens call it and listen to [onChange].
 */
class Engine(private val ctx: Context, private val scope: CoroutineScope) {
    private val library = Library(File(ctx.filesDir, "docs"), AndroidDb.factory, PdfBoxReader(ctx))
    private val readLock = Mutex()
    private var answerer: ChatAnswerer? = null
    private val prefs = ctx.getSharedPreferences("docre", Context.MODE_PRIVATE)

    /** Called on the main thread whenever files, reading progress or the download change. */
    var onChange: () -> Unit = {}
    /** Shown to the user when adding a file fails. */
    var onError: (String) -> Unit = {}

    val readyToAnswer get() = AnswerFinderFiles.isReady(ctx)
    var downloadPercent: Int? = null; private set
    var downloadFailed = false; private set

    fun documents(): List<DocInfo> = library.documents()

    init {
        library.unfinished().forEach { (id, f) -> read(id, f) } // files left half-read when the app closed
        prefs.getLong("download", -1).takeIf { it >= 0 }?.let { watchDownload(it) }
    }

    // ---------- Answer-finder download ----------

    fun downloadAnswerFinder() {
        if (readyToAnswer || downloadPercent != null) return
        downloadFailed = false
        val id = AnswerFinderFiles.download(ctx)
        prefs.edit().putLong("download", id).apply()
        watchDownload(id)
    }

    private fun watchDownload(id: Long) = scope.launch {
        while (true) {
            val (pct, status) = AnswerFinderFiles.progress(ctx, id) ?: (0 to DownloadManager.STATUS_FAILED)
            downloadPercent = pct; onChange()
            if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED) {
                delay(1500) // the small word list may still be finishing
                prefs.edit().remove("download").apply()
                downloadPercent = null
                downloadFailed = !readyToAnswer
                onChange(); break
            }
            delay(1000)
        }
    }

    // ---------- Files ----------

    fun add(uri: Uri) = scope.launch {
        try {
            val (id, file) = withContext(Dispatchers.IO) {
                val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: "document"
                val dir = File(ctx.filesDir, "docs/files").apply { mkdirs() }
                val f = File(dir, "${System.currentTimeMillis()}_${name.replace(Regex("[^A-Za-z0-9._ -]"), "_")}")
                ctx.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
                try { library.add(f, name) to f } catch (e: Exception) { f.delete(); throw e }
            }
            onChange()
            read(id, file)
        } catch (e: Exception) {
            onError(e.message ?: "Couldn't add that file.")
        }
    }

    fun remove(id: Long) = scope.launch {
        withContext(Dispatchers.IO) { readLock.withLock { library.remove(id) } }
        onChange()
    }

    private fun read(id: Long, file: File) = scope.launch {
        try {
            withContext(Dispatchers.IO) { readLock.withLock { library.ingest(id, file) } }
        } catch (_: Exception) { /* the error is stored on the file and shown in the list */ }
        onChange()
    }

    // ---------- Chat ----------

    suspend fun ask(question: String, previous: String?): ChatReply = withContext(Dispatchers.Default) {
        val a = answerer ?: ChatAnswerer(ExtractiveReader(
            WordPiece(AnswerFinderFiles.vocabFile(ctx).readLines(), lowercase = true),
            OnnxQaNet(AnswerFinderFiles.modelFile(ctx).path))).also { answerer = it }
        val started = System.currentTimeMillis()
        library.chat(question, previous, a).also { log(question, System.currentTimeMillis() - started, it) }
    }

    // ---------- Log (for scoring accuracy) ----------

    val logFile get() = File(ctx.filesDir, "chat_log.jsonl")

    private fun log(q: String, ms: Long, r: ChatReply) {
        val entry = JsonObject(mapOf(
            "time" to JsonPrimitive(System.currentTimeMillis()),
            "question" to JsonPrimitive(q),
            "ms" to JsonPrimitive(ms),
            "kind" to JsonPrimitive(r.kind.name),
            "not_sure" to JsonPrimitive(r.notSure),
            "passages" to JsonArray(r.passages.map { p ->
                JsonObject(mapOf("doc" to JsonPrimitive(p.docName), "where" to JsonPrimitive(p.ref.label()),
                    "match" to JsonPrimitive(p.match.label), "text" to JsonPrimitive(p.text), "score" to JsonPrimitive(p.score)))
            }),
            "pointers" to JsonArray(r.pointers.map { JsonPrimitive("${it.docName} · ${it.ref.label()}") }),
            "parts" to JsonArray(r.parts.map { JsonPrimitive("${it.part}: ${if (it.passed) "pass" else "fail"} (${it.detail})") }),
        ))
        logFile.appendText(entry.toString() + "\n")
    }
}
