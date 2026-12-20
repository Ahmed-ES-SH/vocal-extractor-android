package com.ahmed.vocalextractor.core.separation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.EnumSet

/** Where ONNX Runtime runs the network. */
enum class InferenceBackend {
    /** ONNX Runtime's own CPU kernels (MLAS). Works everywhere. */
    CPU,

    /** XNNPACK CPU kernels; on some ARM phones faster than the default CPU kernels. */
    XNNPACK,

    /** Android NNAPI in half precision: lets the phone's NPU/GPU (MediaTek APU) run the parts it supports. */
    NNAPI_FP16,
}

/** How to run the model: which backend and how many CPU threads. */
data class InferenceConfig(
    val backend: InferenceBackend = InferenceBackend.CPU,
    val threads: Int = 4,
) {
    /** Stored form, e.g. "CPU:4". */
    fun encode(): String = "${backend.name}:$threads"

    companion object {
        fun decode(value: String?): InferenceConfig? {
            val parts = value?.split(':') ?: return null
            if (parts.size != 2) return null
            val backend = runCatching { InferenceBackend.valueOf(parts[0]) }.getOrNull() ?: return null
            val threads = parts[1].toIntOrNull()?.takeIf { it in 1..16 } ?: return null
            return InferenceConfig(backend, threads)
        }
    }
}

/**
 * MDX-Net model through ONNX Runtime. The same code runs on Android (onnxruntime-android)
 * and on a desktop JVM (onnxruntime), since both expose the `ai.onnxruntime` Java API.
 */
class OnnxSpectrumModel(
    modelFile: File,
    private val spec: MdxModelSpec,
    val config: InferenceConfig = InferenceConfig(),
) : SpectrumModel {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val runOptions = OrtSession.RunOptions()
    private val shape = longArrayOf(1, 4, spec.dimF.toLong(), spec.dimT.toLong())
    private val inputBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(4 * spec.dimF * spec.dimT * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    @Volatile
    private var aborted = false

    init {
        val options = OrtSession.SessionOptions()
        try {
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            // The UVR model declares a free batch dimension; fixing it to 1 lets ONNX Runtime
            // plan memory once and is required by NNAPI, which only takes fixed shapes.
            options.setSymbolicDimensionValue("batch_size", 1)
            when (config.backend) {
                InferenceBackend.CPU -> options.setIntraOpNumThreads(config.threads)
                InferenceBackend.XNNPACK -> {
                    // XNNPACK brings its own thread pool; ONNX Runtime's should not spin next to it.
                    options.addConfigEntry("session.intra_op.allow_spinning", "0")
                    options.addXnnpack(mapOf("intra_op_num_threads" to config.threads.toString()))
                    options.setIntraOpNumThreads(1)
                }
                InferenceBackend.NNAPI_FP16 -> {
                    options.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
                    // Parts NNAPI cannot take fall back to the CPU with these threads.
                    options.setIntraOpNumThreads(config.threads)
                }
            }
            session = env.createSession(modelFile.absolutePath, options)
        } finally {
            options.close()
        }
        inputName = session.inputNames.first()
    }

    override fun run(input: FloatArray, output: FloatArray) {
        inputBuffer.clear()
        inputBuffer.put(input)
        inputBuffer.flip()
        try {
            OnnxTensor.createTensor(env, inputBuffer, shape).use { tensor ->
                session.run(mapOf(inputName to tensor), runOptions).use { result ->
                    val out = result.get(0) as OnnxTensor
                    val fb = out.floatBuffer
                    require(fb.remaining() == output.size) {
                        "Unexpected model output size ${fb.remaining()}, expected ${output.size}"
                    }
                    fb.get(output)
                }
            }
        } catch (e: OrtException) {
            if (aborted) throw ModelAbortedException()
            throw e
        }
    }

    /** Stops a run in progress (from another thread); the running [run] call then throws. */
    override fun abort() {
        aborted = true
        runOptions.setTerminate(true)
    }

    override fun close() {
        runOptions.close()
        session.close()
    }
}
