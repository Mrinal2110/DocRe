package docre.app

import docre.engine.Llm

/** llama.cpp on the phone's CPU. One model loaded at a time; calls are serialised in native code. */
object LlamaLlm : Llm {
    private var initialised = false
    var loadedPath: String? = null
        private set

    @JvmStatic private external fun nativeInit(libDir: String)
    @JvmStatic private external fun nativeLoad(path: String, nCtx: Int, nThreads: Int): String?
    @JvmStatic private external fun nativeComplete(system: String, user: String, grammar: String?, maxTokens: Int): String
    @JvmStatic private external fun nativeUnload()

    @Synchronized
    fun load(libDir: String, modelPath: String) {
        if (!initialised) { System.loadLibrary("docre_llm"); nativeInit(libDir); initialised = true }
        if (loadedPath == modelPath) return
        val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)
        nativeLoad(modelPath, 4096, threads)?.let { throw IllegalStateException(it) }
        loadedPath = modelPath
    }

    @Synchronized
    fun unload() { if (initialised) nativeUnload(); loadedPath = null }

    override fun complete(system: String, user: String, grammar: String?, maxTokens: Int): String {
        check(loadedPath != null) { "The language model is not loaded yet." }
        val out = nativeComplete(system, user, grammar, maxTokens)
        if (out.startsWith("ERROR:")) throw IllegalStateException(out.removePrefix("ERROR:").trim())
        return out
    }
}
