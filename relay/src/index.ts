/**
 * Bloviate ASR relay (BLO-235): a Cloud Run WebSocket service that holds
 * the Meta Model API key server-side and streams live dictation audio
 * to Muse Voice Transcribe realtime, returning display-only partials
 * and one final transcript per turn.
 *
 * Deployed `--allow-unauthenticated` at the IAM layer because an app
 * client cannot present a Google identity token from a Firebase session;
 * every session is verified in-band (Firebase ID token + App Check)
 * before any provider work, mirroring the one-shot broker's posture.
 *
 * Environment:
 * - PORT: set by Cloud Run (default 8080).
 * - META_MODEL_API_KEY: the Meta Model API key, mounted from Secret
 *   Manager (`--set-secrets`). Absent key = sessions fail with
 *   `cloud-unconfigured`, the same key-later state as the broker.
 * - GCLOUD_PROJECT / GOOGLE_CLOUD_PROJECT: Firebase project id
 *   (default bloviate-app).
 */
import { createServer, type IncomingMessage } from "node:http";
import { WebSocketServer } from "ws";
import { getApp, getApps, initializeApp } from "firebase-admin/app";
import { getAuth } from "firebase-admin/auth";
import { getAppCheck } from "firebase-admin/app-check";
import { getFirestore, type DocumentReference } from "firebase-admin/firestore";
import { bearerToken, createFirebaseAuthVerifier } from "./auth";
import { createMetaSession } from "./metaClient";
import { reserveTranscriptionSlot, type QuotaFirestore } from "./quota";
import { handleClientSocket, type SessionLog } from "./session";

const log: SessionLog = (event, fields) => {
  // Reason codes, durations and byte counts only: never tokens, never
  // transcript text, never audio.
  console.log(JSON.stringify({ event, ...fields }));
};

function main() {
  const projectId =
    process.env.GOOGLE_CLOUD_PROJECT ?? process.env.GCLOUD_PROJECT ?? "bloviate-app";
  if (getApps().length === 0) {
    initializeApp({ projectId });
  }
  const app = getApp();
  const verifyAuth = createFirebaseAuthVerifier(getAuth(app), getAppCheck(app));
  const firestore: QuotaFirestore<DocumentReference> = getFirestore(app);

  const server = createServer((req, res) => {
    if (req.method === "GET" && (req.url === "/" || req.url === "/healthz")) {
      res.writeHead(200, { "content-type": "text/plain" });
      res.end("ok");
      return;
    }
    res.writeHead(404, { "content-type": "text/plain" });
    res.end("not found");
  });

  // maxPayload bounds every frame before any handler sees it: control
  // frames are tiny and mic chunks are a few KB, so 1 MB is generous —
  // and an unbounded frame would be a memory-exhaustion vector on an
  // internet-facing socket. ws closes oversized frames with 1009.
  const wss = new WebSocketServer({ noServer: true, maxPayload: 1_000_000 });
  server.on("upgrade", (req: IncomingMessage, socket, head) => {
    const path = (req.url ?? "").split("?")[0];
    if (path !== "/v1/asr/realtime") {
      socket.destroy();
      return;
    }
    wss.handleUpgrade(req, socket, head, (ws) => {
      const appCheckHeader = req.headers["x-firebase-appcheck"];
      handleClientSocket(
        ws,
        {
          idToken: bearerToken(req.headers.authorization),
          appCheckToken: typeof appCheckHeader === "string" ? appCheckHeader : null,
        },
        {
          verifyAuth,
          reserveQuota: (uid) => reserveTranscriptionSlot(firestore, uid, Date.now()),
          metaFactory: createMetaSession,
          getApiKey: () => process.env.META_MODEL_API_KEY,
          log,
        },
      );
    });
  });

  const port = Number(process.env.PORT ?? 8080);
  server.listen(port, () => {
    log("relay.listening", { port, projectId });
  });
}

if (require.main === module) {
  main();
}
