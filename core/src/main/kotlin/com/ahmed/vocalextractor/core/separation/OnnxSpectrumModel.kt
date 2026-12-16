package com.ahmed.vocalextractor.core.separation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * MDX-Net model through ONNX Runtime. The same code runs on Android (onnxruntime-android)
 * and on a desktop JVM (onnxruntime), since both expose the `ai.onnxruntime` Java API.
 */
class OnnxSpectrumModel(
    modelFile: File,
    private val spec: MdxModelSpec,
    threads: Int = 4,
) : SpectrumModel {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val shape = longArrayOf(1, 4, spec.dimF.toLong(), spec.dimT.toLong())
    private val inputBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(4 * spec.dimF * spec.dimT * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    init {
        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        }
        session = env.createSession(modelFile.absolutePath, options)
        options.close()
        inputName = session.inputNames.first()
    }

    override fun run(input: FloatArray, output: FloatArray) {
        inputBuffer.clear()
        inputBuffer.put(input)
        inputBuffer.flip()
        OnnxTensor.createTensor(env, inputBuffer, shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val out = result.get(0) as OnnxTensor
                val fb = out.floatBuffer
                require(fb.remaining() == output.size) {
                    "Unexpected model output size ${fb.remaining()}, expected ${output.size}"
                }
                fb.get(output)
            }
        }
    }

    override fun close() {
        session.close()
    }
}
