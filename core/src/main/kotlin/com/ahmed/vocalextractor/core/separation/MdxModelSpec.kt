package com.ahmed.vocalextractor.core.separation

/**
 * Parameters of an MDX-Net (UVR) ONNX model. They come from UVR's model_data.json,
 * keyed by the MD5 of the model file's last 10 000 KiB.
 */
data class MdxModelSpec(
    val fileName: String,
    val nFft: Int,
    val hop: Int,
    val dimF: Int,
    val dimT: Int,
    val sampleRate: Int,
    /** Download location of the model file. */
    val url: String,
    /** SHA-256 of the model file, checked after download or import. */
    val sha256: String,
    val sizeBytes: Long,
) {
    val chunkSize: Int get() = hop * (dimT - 1)
    val trim: Int get() = nFft / 2

    companion object {
        /**
         * "Kim Vocal 2" by KimberleyJensen, from the UVR public model repository.
         * Vocals are the primary stem. UVR params: n_fft 7680, dim_f 3072, dim_t 2^8, compensate 1.009.
         */
        val KIM_VOCAL_2 = MdxModelSpec(
            fileName = "Kim_Vocal_2.onnx",
            nFft = 7680,
            hop = 1024,
            dimF = 3072,
            dimT = 256,
            sampleRate = 44_100,
            url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/Kim_Vocal_2.onnx",
            sha256 = "ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b",
            sizeBytes = 66_759_214L,
        )

        /**
         * "UVR-MDX-NET 3" (UVR_MDXNET_3_9662), the quick option: about 3.6x less compute than
         * Kim Vocal 2 (225 vs 759 GFLOP per chunk) with a slightly lower published vocal score
         * (SDR 9.70 vs 10.18). UVR params: n_fft 6144, dim_f 2048, dim_t 2^8.
         */
        val UVR_MDXNET_3 = MdxModelSpec(
            fileName = "UVR_MDXNET_3_9662.onnx",
            nFft = 6144,
            hop = 1024,
            dimF = 2048,
            dimT = 256,
            sampleRate = 44_100,
            url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR_MDXNET_3_9662.onnx",
            sha256 = "e02220e80d8253f4c2209f8924298b2b686bbdf2868b788ff5500fb9bd94aadc",
            sizeBytes = 29_704_436L,
        )

        val ALL = listOf(KIM_VOCAL_2, UVR_MDXNET_3)

        fun byFileName(name: String?): MdxModelSpec? = ALL.firstOrNull { it.fileName == name }
    }

    /** Short name used in file names and logs, e.g. "Kim_Vocal_2". */
    val key: String get() = fileName.substringBeforeLast('.')
}

/** How chunks are laid over the song. */
enum class SeparationQuality {
    /**
     * UVR's classic layout: chunks step by (chunk - n_fft), and only the middle of each
     * chunk is kept, so every sample comes from exactly one chunk. Fewest model runs.
     */
    FAST,

    /**
     * 25% overlap with a Hann cross-fade, as audio-separator does by default.
     * About 30% more model runs, smoother joins between chunks.
     */
    STANDARD,
}
