package docre.app.platform

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import docre.engine.QaNet
import java.nio.LongBuffer

/** Runs the answer-finder model (bert-base-uncased-squad2, int8 ONNX) on the phone's CPU with ONNX Runtime. */
class OnnxQaNet(modelFile: String) : QaNet {
    private val env = OrtEnvironment.getEnvironment()
    private val session = env.createSession(modelFile, OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(maxOf(1, minOf(4, Runtime.getRuntime().availableProcessors())))
    })
    private val wantsTypes = "token_type_ids" in session.inputNames

    override fun run(inputIds: LongArray, attentionMask: LongArray, passageStart: Int): Pair<FloatArray, FloatArray> {
        val shape = longArrayOf(1, inputIds.size.toLong())
        val types = LongArray(inputIds.size) { if (it >= passageStart) 1L else 0L }
        OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), shape).use { ids ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(attentionMask), shape).use { mask ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(types), shape).use { tt ->
                    val inputs = if (wantsTypes) mapOf("input_ids" to ids, "attention_mask" to mask, "token_type_ids" to tt)
                        else mapOf("input_ids" to ids, "attention_mask" to mask)
                    session.run(inputs).use { r ->
                        @Suppress("UNCHECKED_CAST")
                        val s = (r.get("start_logits").get().value as Array<FloatArray>)[0]
                        @Suppress("UNCHECKED_CAST")
                        val e = (r.get("end_logits").get().value as Array<FloatArray>)[0]
                        return s to e
                    }
                }
            }
        }
    }
}
