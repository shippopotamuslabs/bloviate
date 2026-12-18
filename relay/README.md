# Bloviate ASR relay (BLO-235)

Cloud Run WebSocket service that streams live dictation audio from the
Bloviate app to Muse Voice Transcribe realtime and returns display-only
partial transcripts plus one final transcript per turn. It exists
because Firebase Callable functions cannot host WebSockets; the
BLO-234 one-shot broker remains the fallback path.

The client-facing protocol is documented in `src/protocol.ts`; the Meta
realtime protocol handling in `src/metaClient.ts`.

## Guarantees

- The Meta Model API key exists only here, mounted from Secret Manager.
  The APK never carries it.
- Every session is verified in-band before any provider work: a
  Firebase ID token for a signed-in, non-anonymous user, plus a valid
  App Check token. The service is deployed `--allow-unauthenticated`
  because an app client cannot present a Google identity token from a
  Firebase session; the in-band check is the gate.
- One fair-use slot per session (300/day, 3,000/month) is reserved in
  Firestore before the provider socket opens, against the same
  `users/{uid}/transcriptionCalls` counters the one-shot broker uses.
- Partials are forwarded verbatim, never stored or logged. Logs carry
  reason codes, durations and byte counts only.
- Cancel or disconnect aborts the provider session and produces no
  final.

## Deploy

The relay compiles the shared server core in `../shared` (the fair-use
quota and keyword cores it shares with the one-shot broker), so the
image builds from the **repo root** context, not from `relay/`:

```sh
# from the repo root
gcloud builds submit --config relay/cloudbuild.yaml .
gcloud run deploy bloviate-asr-relay \
  --image us-central1-docker.pkg.dev/bloviate-app/cloud-run-source-deploy/bloviate-asr-relay:latest \
  --project bloviate-app \
  --region us-central1 \
  --allow-unauthenticated \
  --set-secrets META_MODEL_API_KEY=META_MODEL_API_KEY:latest \
  --min-instances 0 --max-instances 2 \
  --concurrency 20 --timeout 3600 \
  --cpu 1 --memory 512Mi
```

Scales to zero when idle. The service URL is stable:
`https://bloviate-asr-relay-74044613867.us-central1.run.app`, and the
app connects to its `/v1/asr/realtime` path over wss.

## Provider smoke check

`src/smoke.ts` streams a 16 kHz mono PCM16 WAV to the real Meta
endpoint through the same session code the relay runs, paced at
realtime. Build, then run it anywhere the key is available:

```sh
npm run build
META_MODEL_API_KEY=... node lib/relay/src/smoke.js sample.wav
```

## Tests

```sh
npm ci
npm run build
npm test
```
