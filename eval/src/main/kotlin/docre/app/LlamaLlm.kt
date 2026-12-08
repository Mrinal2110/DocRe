package docre.app

import docre.engine.Llm

/** Desktop twin of the app's LlamaLlm: same JNI functions, same native code, loaded from a file path. */
object LlamaLlm : Llm {
    @JvmStatic private external fun nativeInit(libDir: String)
    @JvmStatic private external fun nativeLoad(path: String, nCtx: Int, nThreads: Int): String?
    @JvmStatic private external fun nativeComplete(system: String, user: String, grammar: String?, maxTokens: Int): String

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
