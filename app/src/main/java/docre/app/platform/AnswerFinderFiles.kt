package docre.app.platform

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import java.io.File

/**
 * The answer-finder's two files (deepset bert-base-uncased-squad2, CC-BY-4.0, int8 ONNX by onnx-community),
 * downloaded once from Hugging Face with Android's download manager (resumes on network loss).
 */
object AnswerFinderFiles {
    private data class Remote(val url: String, val name: String, val bytes: Long)

    private const val BASE = "https://huggingface.co/onnx-community/bert-base-uncased-squad2-ONNX/resolve/main"
    private val model = Remote("$BASE/onnx/model_int8.onnx", "bert-uncased-squad2-int8.onnx", 110_075_318)
    private val vocab = Remote("$BASE/vocab.txt", "bert-uncased-squad2-vocab.txt", 231_508)
    const val SIZE_LABEL = "110 MB"

    private fun dir(ctx: Context) = File(ctx.getExternalFilesDir(null), "models").apply { mkdirs() }
    private fun file(ctx: Context, r: Remote) = File(dir(ctx), r.name)

    fun modelFile(ctx: Context) = file(ctx, model)
    fun vocabFile(ctx: Context) = file(ctx, vocab)
    fun isReady(ctx: Context) = listOf(model, vocab).all { file(ctx, it).length() == it.bytes }

    /** Starts both downloads; returns the id of the big one, for progress. */
    fun download(ctx: Context): Long {
        if (file(ctx, vocab).length() != vocab.bytes) enqueue(ctx, vocab)
        return enqueue(ctx, model)
    }

    private fun enqueue(ctx: Context, r: Remote): Long {
        file(ctx, r).delete()
        val req = DownloadManager.Request(Uri.parse(r.url))
            .setTitle("DocRe answer-finder")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(file(ctx, r)))
        return ctx.getSystemService(DownloadManager::class.java).enqueue(req)
    }

    /** (percent 0..100, DownloadManager status), or null if the download is unknown. */
    fun progress(ctx: Context, id: Long): Pair<Int, Int>? {
        ctx.getSystemService(DownloadManager::class.java).query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) return null
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            return (if (total > 0) (done * 100 / total).toInt() else 0) to status
        }
    }
}
