package docre.app

import docre.engine.Embedder
import docre.engine.Llm

/** Desktop twin of the app's LlamaLlm: same JNI functions, same native code, loaded from a file path. */
object LlamaLlm : Llm {
    @JvmStatic private external fun nativeInit(libDir: String)
    @JvmStatic private external fun nativeLoad(path: String, nCtx: Int, nThreads: Int): String?
    @JvmStatic private external fun nativeComplete(system: String, user: String, grammar: String?, maxTokens: Int): String

    @JvmStatic private external fun nativeEmbedLoad(path: String, nThreads: Int): String?
    @JvmStatic private external fun nativeEmbed(text: String): FloatArray?

    fun embedder(path: String, threads: Int): Embedder {
        nativeEmbedLoad(path, threads)?.let { throw IllegalStateException(it) }
        return object : Embedder { override fun embed(text: String) = nativeEmbed(text) }
    }

    /** Loads the native bridge without a chat model (enough for the embedder). */
    fun loadLibrary(libFile: String) { System.load(libFile); nativeInit("") }

    fun load(libFile: String, modelPath: String, threads: Int) {
        System.load(libFile)
        nativeInit("")
        nativeLoad(modelPath, 4096, threads)?.let { throw IllegalStateException(it) }
    }

    override fun complete(system: String, user: String, grammar: String?, maxTokens: Int): String {
        val out = nativeComplete(system, user, grammar, maxTokens)
        if (out.startsWith("ERROR:")) throw IllegalStateException(out)
        return out
    }
}
