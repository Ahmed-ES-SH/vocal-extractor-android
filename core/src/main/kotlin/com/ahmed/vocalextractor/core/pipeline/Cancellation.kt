package com.ahmed.vocalextractor.core.pipeline

/** Thrown when the user stops a running job. */
class OperationCancelledException : RuntimeException("Cancelled")

/** Polled by long loops so a running job can stop quickly. */
fun interface Cancellation {
    fun isCancelled(): Boolean

    fun throwIfCancelled() {
        if (isCancelled()) throw OperationCancelledException()
    }

    companion object {
        val NONE = Cancellation { false }
    }
}
