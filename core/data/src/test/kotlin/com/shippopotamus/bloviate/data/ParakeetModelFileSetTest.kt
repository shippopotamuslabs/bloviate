package com.shippopotamus.bloviate.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The pinned Parakeet file set is the integrity root for a ~640 MiB
 * download: names, sizes, digests, and URLs must stay exactly the values
 * verified against the k2-fsa model zoo (ENC-54, 2026-10-18; re-verified
 * 2026-12-08 for BLO-231 after upstream re-published the ONNX files).
 * The URLs name the repo commit, not `main`, so an upstream re-publish
 * cannot move the files under the pins; if a deliberate pin bump moves
 * them, this test fails on purpose — re-verify every value against
 * Hugging Face before updating a single constant.
 */
class ParakeetModelFileSetTest {

    @Test
    fun `the set is exactly the four recognizer files`() {
        assertEquals(
            listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
            ParakeetModelFileSet.FILES.map { file -> file.fileName },
        )
    }

    @Test
    fun `pinned sizes and digests match the verified upstream values`() {
        val expected = mapOf(
            "encoder.int8.onnx" to (652_282_294L to "1afbe69c1ffdabee94755f42e4daf1d93549131a3da11356bda84fcef0f2c479"),
            "decoder.int8.onnx" to (11_845_274L to "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5"),
            "joiner.int8.onnx" to (6_355_277L to "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98"),
            "tokens.txt" to (93_939L to "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
        )
        for (file in ParakeetModelFileSet.FILES) {
            val (size, sha256) = expected.getValue(file.fileName)
            assertEquals(size, file.sizeBytes, "size of ${file.fileName}")
            assertEquals(sha256, file.sha256, "SHA-256 of ${file.fileName}")
        }
        assertEquals(670_576_784L, ParakeetModelFileSet.TOTAL_SIZE_BYTES)
    }

    @Test
    fun `every digest is a well-formed sha-256 and every url is the hf resolve url`() {
        val sha256Pattern = Regex("[0-9a-f]{64}")
        for (file in ParakeetModelFileSet.FILES) {
            assertTrue(sha256Pattern.matches(file.sha256), "digest of ${file.fileName}")
            assertEquals(
                "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8" +
                    "/resolve/ed5d745623472f97cfc2e6c2916ee248798fc5a8/${file.fileName}",
                file.downloadUrl,
            )
            assertTrue(file.sizeBytes > 0, "size of ${file.fileName}")
        }
    }
}
