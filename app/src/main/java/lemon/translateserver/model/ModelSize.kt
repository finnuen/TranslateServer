package lemon.translateserver.model

/**
 * Conservative, pure estimates used to warn about and refuse oversized models.
 * A GGUF file needs its weights in RAM plus runtime buffers; the app loads
 * dense weights through llama.cpp, which copies/repacks them into RAM.
 */
object ModelSize {
    private const val MB = 1024L * 1024L
    private const val MIN_OVERHEAD = 384L * MB
    private const val MAX_OVERHEAD = 2L * 1024L * MB
    private const val HARD_RESERVE = 256L * MB

    fun estimatedRamBytes(modelBytes: Long): Long {
        if (modelBytes <= 0L) return 0L
        val overhead = (modelBytes / 4).coerceIn(MIN_OVERHEAD, MAX_OVERHEAD)
        return modelBytes + overhead
    }

    /** Soft warning: more than 75% of total RAM, so other apps/Android may suffer. */
    fun probablyTooBig(modelBytes: Long, totalRamBytes: Long): Boolean {
        if (modelBytes <= 0L || totalRamBytes <= 0L) return false
        return estimatedRamBytes(modelBytes) > (totalRamBytes * 3L) / 4L
    }

    /** Hard guard: the file alone (plus minimal reserve) cannot fit in physical RAM. */
    fun cannotPossiblyFit(modelBytes: Long, totalRamBytes: Long): Boolean {
        if (modelBytes <= 0L || totalRamBytes <= 0L) return false
        return modelBytes + HARD_RESERVE > totalRamBytes
    }
}
