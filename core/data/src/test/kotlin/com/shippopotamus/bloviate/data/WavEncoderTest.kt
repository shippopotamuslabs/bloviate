package com.shippopotamus.bloviate.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavEncoderTest {

    @Test
    fun `header describes 16 kHz mono PCM16`() {
        val wav = WavEncoder.encode(FloatArray(1_600))

        val buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", wav.decodeAscii(0, 4))
        assertEquals(wav.size - 8, buffer.getInt(4))
        assertEquals("WAVE", wav.decodeAscii(8, 12))
        assertEquals("fmt ", wav.decodeAscii(12, 16))
        assertEquals(1, buffer.getShort(20).toInt()) // PCM format
        assertEquals(1, buffer.getShort(22).toInt()) // mono
        assertEquals(16_000, buffer.getInt(24))
        assertEquals(16, buffer.getShort(34).toInt()) // bits per sample
        assertEquals("data", wav.decodeAscii(36, 40))
        assertEquals(1_600 * 2, buffer.getInt(40))
        assertEquals(44 + 1_600 * 2, wav.size)
    }

    @Test
    fun `samples convert to signed 16-bit little-endian`() {
        val wav = WavEncoder.encode(floatArrayOf(0f, 1f, -1f, 0.5f))

        val buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, buffer.getShort(44).toInt())
        assertEquals(Short.MAX_VALUE.toInt(), buffer.getShort(46).toInt())
        assertEquals((-Short.MAX_VALUE).toInt(), buffer.getShort(48).toInt())
        assertEquals((0.5f * Short.MAX_VALUE).toInt(), buffer.getShort(50).toInt())
    }

    @Test
    fun `samples outside the normalized range clamp instead of wrapping`() {
        val wav = WavEncoder.encode(floatArrayOf(2f, -2f))

        val buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Short.MAX_VALUE.toInt(), buffer.getShort(44).toInt())
        assertEquals((-Short.MAX_VALUE).toInt(), buffer.getShort(46).toInt())
    }

    @Test
    fun `byte size matches the encoded length`() {
        assertEquals(WavEncoder.encode(FloatArray(123)).size, WavEncoder.byteSize(123))
    }

    @Test
    fun `headerless PCM16 matches the WAV data section byte for byte`() {
        val samples = floatArrayOf(0f, 1f, -1f, 0.5f, -0.25f)

        val wav = WavEncoder.encode(samples)
        val pcm = WavEncoder.encodePcm16(samples)

        assertEquals(samples.size * 2, pcm.size)
        assertEquals(wav.copyOfRange(44, wav.size).toList(), pcm.toList())
    }

    private fun ByteArray.decodeAscii(from: Int, until: Int): String =
        String(copyOfRange(from, until), Charsets.US_ASCII)
}
