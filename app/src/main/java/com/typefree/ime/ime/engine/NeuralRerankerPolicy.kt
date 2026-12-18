package com.typefree.ime.ime.engine

import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class NeuralModelPreset(
    val id: String,
    val displayName: String,
    val sizeLabel: String,
    val subtitle: String,
    val url: String,
    val expectedBytes: Long,
    val expectedSha256: String,
    val badge: String = "",
    val attribution: String = NeuralRerankerPolicy.DEFAULT_ATTRIBUTION
)

/**
 * Pure policy layer for Apache-2.0 `chinese-ime-lm` safetensors on-device neural sentence rerankers
 * (`rerank-6x256.safetensors` 8.0 MB and `rerank-8x448.safetensors` 24.5 MB).
 */
object NeuralRerankerPolicy {

    const val MODEL_ID_RERANK_6X256 = "rerank-6x256"
    const val MODEL_ID_RERANK_8X448 = "rerank-8x448"

    const val FORMAT_MARKER = "\"chinese-ime-lm\""
    const val FORMAT_MARKER_V3 = "\"typeneo-lm-v3\""
    val SUPPORTED_FORMAT_MARKERS: List<String> = listOf(FORMAT_MARKER, FORMAT_MARKER_V3)
    const val MIN_SAFETENSORS_BYTES: Long = 1024L
    const val MAX_HEADER_BYTES: Long = 32L * 1024L * 1024L

    const val DEFAULT_ATTRIBUTION =
        "Weights: metasequoiaime/chinese-ime-lm (Apache-2.0) · Corpus: C4 / FineWeb-2 (ODC-BY), LCCC (MIT), synthetic chat"

    val PRESETS: List<NeuralModelPreset> = listOf(
        NeuralModelPreset(
            id = MODEL_ID_RERANK_6X256,
            displayName = "轻量神经整句重排 (6×256)",
            sizeLabel = "8.0 MB",
            subtitle = "INT8 字级 Transformer · 现代口语聊天语义把关（有上文 90.4%），14 键/T9 搭配 10 MB 八股文即享极速整句纠偏",
            url = "https://github.com/metasequoiaime/chinese-ime-lm/releases/download/rerank-v2-safetensors/rerank-6x256.safetensors",
            expectedBytes = 8_420_392L,
            expectedSha256 = "6582643f0aa6f28d07717d752b20adf09f92ae240c6813bc48e35c016df64dfe",
            badge = "推荐首选"
        ),
        NeuralModelPreset(
            id = MODEL_ID_RERANK_8X448,
            displayName = "旗舰神经整句重排 (8×448)",
            sizeLabel = "24.5 MB",
            subtitle = "更深更宽字级 Transformer · 有上文 91.9% 准确率（支持断点续传 · mmap 只读零堆开销）",
            url = "https://github.com/metasequoiaime/chinese-ime-lm/releases/download/rerank-v2-safetensors/rerank-8x448.safetensors",
            expectedBytes = 25_710_000L,
            expectedSha256 = "94f76e88f8a3fca46c8b1e704f189ce32fedd24d1ea281508733ee3cab986b84",
            badge = "高精进阶"
        )
    )

    fun recommendedPreset(): NeuralModelPreset = PRESETS.first()

    fun findPresetById(id: String?): NeuralModelPreset? {
        if (id.isNullOrBlank()) return null
        return PRESETS.firstOrNull { it.id == id }
    }

    /**
     * Fast header validation for `chinese-ime-lm` v2 and `typeneo-lm-v3` safetensors files:
     * 1. Reads little-endian `uint64` header byte length N at `[0, 8)`.
     * 2. Verifies `16 <= N <= 32 MB` and `8 + N < file.length()`.
     * 3. Scans the header JSON for a supported format marker without mapping the full file.
     */
    fun detectSafetensorsFormat(file: File): String? {
        if (!file.isFile) return null
        val fileLen = file.length()
        if (fileLen < MIN_SAFETENSORS_BYTES) return null
        return runCatching {
            FileInputStream(file).use { fis ->
                val lenBytes = ByteArray(8)
                if (readFully(fis, lenBytes) != 8) return null
                val hdrLen = ByteBuffer.wrap(lenBytes).order(ByteOrder.LITTLE_ENDIAN).long
                if (hdrLen < 16L || hdrLen > MAX_HEADER_BYTES || 8L + hdrLen >= fileLen) {
                    return null
                }
                // Metadata sits inside header JSON; check up to 512 KB (real header is ~95 KB)
                val probeLen = hdrLen.coerceAtMost(512L * 1024L).toInt()
                val hdrBuf = ByteArray(probeLen)
                val actuallyRead = readFully(fis, hdrBuf)
                if (actuallyRead < 16) return null
                val hdrStr = String(hdrBuf, 0, actuallyRead, Charsets.UTF_8)
                if (!hdrStr.trimStart().startsWith("{")) return null
                when {
                    hdrStr.contains(FORMAT_MARKER_V3) -> "typeneo-lm-v3"
                    hdrStr.contains(FORMAT_MARKER) -> "chinese-ime-lm"
                    else -> null
                }
            }
        }.getOrNull()
    }

    fun hasValidSafetensorsHeader(file: File): Boolean = detectSafetensorsFormat(file) != null

    fun verifyStagedNeuralModelFile(
        file: File,
        actualBytes: Long,
        actualSha256: String,
        expectedBytes: Long = -1L,
        expectedSha256: String? = null
    ) {
        if (actualBytes < MIN_SAFETENSORS_BYTES) {
            throw IllegalStateException("神经模型体积异常过小 (actual=$actualBytes)")
        }
        if (expectedBytes > 0L && actualBytes != expectedBytes) {
            throw IllegalStateException(
                "神经模型下载不完整 (expected=$expectedBytes, actual=$actualBytes)"
            )
        }
        if (!hasValidSafetensorsHeader(file)) {
            throw IllegalStateException("神经模型文件头校验失败（非合法 chinese-ime-lm / typeneo-lm-v3 safetensors）")
        }
        val normalizedExpected = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedExpected != null && actualSha256.lowercase() != normalizedExpected) {
            throw IllegalStateException(
                "神经模型 SHA-256 校验失败 (expected=${normalizedExpected.take(12)}..., actual=${actualSha256.take(12)}...)"
            )
        }
    }

    private fun readFully(fis: FileInputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = fis.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }
}
