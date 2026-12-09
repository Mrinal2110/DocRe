package docre.app

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import java.io.File

/** Free, commercially usable (Apache-2.0) models, downloaded once from Hugging Face. */
data class ModelChoice(val id: String, val title: String, val note: String, val url: String, val fileName: String, val bytes: Long)

object Models {
    val choices = listOf(
        ModelChoice(
            "qwen35-0.8b", "Small (Qwen3.5 0.8B, 533 MB)", "Fits 4 GB phones. The target model for v1.",
            "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
            "Qwen3.5-0.8B-Q4_K_M.gguf", 532_517_120,
        ),
        ModelChoice(
            "qwen35-2b", "Better (Qwen3.5 2B, 1.28 GB)", "Needs 6 GB+ RAM. For comparing accuracy.",
            "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
            "Qwen3.5-2B-Q4_K_M.gguf", 1_280_835_840,
        ),
    )

    /** Small search model (MIT licence), always downloaded with the answer model. */
    val search = ModelChoice(
        "bge-small", "Search model (bge-small, 37 MB)", "Finds passages by meaning.",
        "https://huggingface.co/ggml-org/bge-small-en-v1.5-Q8_0-GGUF/resolve/main/bge-small-en-v1.5-q8_0.gguf",
        "bge-small-en-v1.5-q8_0.gguf", 36_685_152,
    )

    /**
     * The answer-finder used by chat (deepset bert-base-uncased-squad2, CC-BY-4.0, int8 ONNX by onnx-community)
     * and its word list. About 110 MB, downloaded once.
     */
    val reader = ModelChoice(
        "reader", "Answer-finder (110 MB)", "Finds the words in your document that answer a question.",
        "https://huggingface.co/onnx-community/bert-base-uncased-squad2-ONNX/resolve/main/onnx/model_int8.onnx",
        "bert-uncased-squad2-int8.onnx", 110_075_318,
    )
    val readerVocab = ModelChoice(
        "reader-vocab", "Answer-finder word list", "",
        "https://huggingface.co/onnx-community/bert-base-uncased-squad2-ONNX/resolve/main/vocab.txt",
        "bert-uncased-squad2-vocab.txt", 231_508,
    )

    fun dir(ctx: Context) = File(ctx.getExternalFilesDir(null), "models").apply { mkdirs() }
    fun file(ctx: Context, m: ModelChoice) = File(dir(ctx), m.fileName)
    fun isReady(ctx: Context, m: ModelChoice) = file(ctx, m).length() == m.bytes

    /** Starts a system download (resumes on network loss, shows a notification). Returns the download id. */
    fun download(ctx: Context, m: ModelChoice): Long {
        file(ctx, m).delete()
        val req = DownloadManager.Request(Uri.parse(m.url))
            .setTitle("DocRe model: ${m.title}")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(file(ctx, m)))
        return ctx.getSystemService(DownloadManager::class.java).enqueue(req)
    }

    /** Progress 0..100 and a status text, or null if the download is unknown. */
    fun progress(ctx: Context, id: Long): Pair<Int, Int>? {
        val dm = ctx.getSystemService(DownloadManager::class.java)
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) return null
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            return (if (total > 0) (done * 100 / total).toInt() else 0) to status
        }
    }
}
