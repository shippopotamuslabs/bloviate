package com.shippopotamus.bloviate.data

import java.io.ByteArrayOutputStream

/**
 * Encodes 16 kHz mono float samples (normalized to [-1, 1], the capture
 * format) as a WAV file of signed 16-bit little-endian PCM — the shape
 * the cloud transcription endpoint takes (BLO-234). Pure byte work: no
 * Android types, so it is unit-testable on the JVM.
 */
object WavEncoder {

    /** Sample rate of the capture pipeline, and of the WAV this writes. */
    const val SAMPLE_RATE_HZ: Int = 16_000

    private const val CHANNELS: Int = 1
    private const val BITS_PER_SAMPLE: Int = 16
    private const val HEADER_BYTES: Int = 44
    private const val PCM_FORMAT: Int = 1

    /** The WAV byte size for [sampleCount] samples, header included. */
    fun byteSize(sampleCount: Int): Int = HEADER_BYTES + sampleCount * (BITS_PER_SAMPLE / 8)

    /** Encodes [samples] as a complete WAV file (header + PCM16 data). */
    fun encode(samples: FloatArray): ByteArray {
        val dataBytes = samples.size * (BITS_PER_SAMPLE / 8)
        val out = ByteArrayOutputStream(byteSize(samples.size))
        writeHeader(out, dataBytes)
        out.write(encodePcm16(samples))
        return out.toByteArray()
    }

    /**
     * Encodes [samples] as headerless signed 16-bit little-endian PCM —
     * the frame payload the ASR relay streams to the realtime endpoint
     * (BLO-235), which takes raw PCM, not a WAV container.
     */
    fun encodePcm16(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * (BITS_PER_SAMPLE / 8))
        for ((index, sample) in samples.withIndex()) {
            val clamped = sample.coerceIn(-1f, 1f)
            val pcm = (clamped * Short.MAX_VALUE).toInt()
            bytes[index * 2] = (pcm and 0xFF).toByte()
            bytes[index * 2 + 1] = ((pcm shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun writeHeader(out: ByteArrayOutputStream, dataBytes: Int) {
        val byteRate = SAMPLE_RATE_HZ * CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = CHANNELS * (BITS_PER_SAMPLE / 8)
        out.writeAscii("RIFF")
        out.writeIntLe(HEADER_BYTES - 8 + dataBytes)
        out.writeAscii("WAVE")
        out.writeAscii("fmt ")
        out.writeIntLe(16)
        out.writeShortLe(PCM_FORMAT)
        out.writeShortLe(CHANNELS)
        out.writeIntLe(SAMPLE_RATE_HZ)
        out.writeIntLe(byteRate)
        out.writeShortLe(blockAlign)
        out.writeShortLe(BITS_PER_SAMPLE)
        out.writeAscii("data")
        out.writeIntLe(dataBytes)
    }

    private fun ByteArrayOutputStream.writeAscii(text: String) {
        write(text.toByteArray(Charsets.US_ASCII))
    }

    private fun ByteArrayOutputStream.writeIntLe(value: Int) {
        write(value and 0xFF)
        write((value shr 8) and 0xFF)
        write((value shr 16) and 0xFF)
        write((value shr 24) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeShortLe(value: Int) {
        write(value and 0xFF)
        write((value shr 8) and 0xFF)
    }
}
