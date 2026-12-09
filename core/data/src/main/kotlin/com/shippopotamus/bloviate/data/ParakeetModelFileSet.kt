package com.shippopotamus.bloviate.data

/** One pinned file of the Parakeet model set: identity, integrity, and source. */
data class ParakeetModelFile(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String,
)

/**
 * The pinned Parakeet TDT 0.6B v3 INT8 model set (ENC-54), verified against
 * the k2-fsa model zoo: sizes and SHA-256 digests are the Hugging Face LFS
 * values for `csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8` (the
 * zoo lives under the sherpa-onnx author's account; the official docs link
 * there). `tokens.txt` is not LFS-hosted, so its digest was computed from
 * the downloaded file itself. Total set size: 670,576,784 bytes (~640 MiB).
 *
 * Re-verified 2026-12-08 (BLO-231): upstream re-published the three ONNX
 * files on 2026-11-07, which silently broke every fresh download against
 * the original 2026-10-18 pins. The download base names the repo commit
 * instead of `main` so a future re-publish cannot move the files under
 * these pins again; moving to a newer upstream export is a deliberate
 * pin bump.
 *
 * The model is NVIDIA Parakeet TDT 0.6B v3, CC-BY-4.0 (attribution in
 * `app/libs/README.md` and on the status screen's engines card).
 */
object ParakeetModelFileSet {

    const val MODEL_NAME: String = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"

    private const val RESOLVE_BASE: String =
        "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8" +
            "/resolve/ed5d745623472f97cfc2e6c2916ee248798fc5a8"

    val ENCODER: ParakeetModelFile = ParakeetModelFile(
        fileName = "encoder.int8.onnx",
        sizeBytes = 652_282_294L,
        sha256 = "1afbe69c1ffdabee94755f42e4daf1d93549131a3da11356bda84fcef0f2c479",
        downloadUrl = "$RESOLVE_BASE/encoder.int8.onnx",
    )

    val DECODER: ParakeetModelFile = ParakeetModelFile(
        fileName = "decoder.int8.onnx",
        sizeBytes = 11_845_274L,
        sha256 = "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5",
        downloadUrl = "$RESOLVE_BASE/decoder.int8.onnx",
    )

    val JOINER: ParakeetModelFile = ParakeetModelFile(
        fileName = "joiner.int8.onnx",
        sizeBytes = 6_355_277L,
        sha256 = "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98",
        downloadUrl = "$RESOLVE_BASE/joiner.int8.onnx",
    )

    val TOKENS: ParakeetModelFile = ParakeetModelFile(
        fileName = "tokens.txt",
        sizeBytes = 93_939L,
        sha256 = "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d",
        downloadUrl = "$RESOLVE_BASE/tokens.txt",
    )

    /** The full set, in download order. */
    val FILES: List<ParakeetModelFile> = listOf(ENCODER, DECODER, JOINER, TOKENS)

    /** Sum of every file's pinned size — the download's total and space floor. */
    val TOTAL_SIZE_BYTES: Long = FILES.sumOf { file -> file.sizeBytes }
}
