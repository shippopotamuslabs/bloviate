/**
 * Provider-side smoke check for the relay's Meta realtime client
 * (BLO-235). Streams a WAV file to Muse Voice Transcribe realtime
 * through the exact `createMetaSession` code the relay runs, paced at
 * realtime the way a live microphone would deliver it, and prints the
 * resulting transcript.
 *
 * This verifies the provider half end to end (key, handshake, pacing,
 * endStream, final) without needing a signed-in app client. Run it as a
 * one-off Cloud Run job with the same secret mount as the service:
 *
 *   npm run build
 *   gcloud run jobs create bloviate-asr-smoke \
 *     --image <relay image> --region us-central1 \
 *     --set-secrets META_MODEL_API_KEY=META_MODEL_API_KEY:latest \
 *     --args "lib/relay/src/smoke.js,/tmp/sample.wav" ...
 *
 * Usage: node lib/relay/src/smoke.js <wav-file> [keywords-csv]
 * The WAV must be 16 kHz mono PCM16 (the app's capture format with its
 * 44-byte header; a longer header is tolerated by scanning for `data`).
 */
import { readFileSync } from "node:fs";
import { createMetaSession } from "./metaClient";

const FRAME_MS = 100;
const SAMPLE_RATE_HZ = 16_000;
const BYTES_PER_FRAME = (SAMPLE_RATE_HZ / 1000) * FRAME_MS * 2;

function pcmPayload(wav: Buffer): Buffer {
  const dataMarker = wav.indexOf("data");
  if (dataMarker < 0 || wav.subarray(0, 4).toString("ascii") !== "RIFF") {
    throw new Error("not a RIFF WAV file");
  }
  // "data" + uint32 size.
  return wav.subarray(dataMarker + 8);
}

async function main() {
  const [, , wavPath, keywordsCsv] = process.argv;
  const apiKey = process.env.META_MODEL_API_KEY;
  if (!wavPath || !apiKey) {
    console.error("usage: META_MODEL_API_KEY=... node lib/relay/src/smoke.js <wav-file> [keywords-csv]");
    process.exit(2);
  }
  const keywords = keywordsCsv ? keywordsCsv.split(",").filter((k) => k.length > 0) : [];
  const pcm = pcmPayload(readFileSync(wavPath));
  console.log(`streaming ${pcm.length} PCM bytes (${(pcm.length / 32_000).toFixed(1)}s of audio)`);

  const done = new Promise<number>((resolve) => {
    const session = createMetaSession(
      { apiKey, keywords },
      {
        onReady: (sessionId) => console.log(`ready: ${sessionId}`),
        onPartial: (text) => console.log(`partial: ${text}`),
        onFinal: (text) => {
          console.log(`final: ${text}`);
          resolve(0);
        },
        onError: (reason) => {
          console.error(`error: ${reason}`);
          resolve(1);
        },
      },
    );
    let offset = 0;
    const timer = setInterval(() => {
      if (offset >= pcm.length) {
        clearInterval(timer);
        session.finish();
        return;
      }
      const frame = pcm.subarray(offset, offset + BYTES_PER_FRAME);
      offset += frame.length;
      session.sendAudio(Buffer.from(frame));
    }, FRAME_MS);
  });

  process.exit(await done);
}

void main();
