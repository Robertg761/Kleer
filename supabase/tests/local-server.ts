// The real account service on an in-memory store, for the app's integration tests.
// node --experimental-strip-types supabase/tests/local-server.ts --port 18765
// Supabase access tokens are faked as "jwt:<email>"; Stremio import is not available here.
import { createServer } from "node:http";
import { b64url, Sealer } from "../functions/kleer/crypto.ts";
import { ApiError, SyncService } from "../functions/kleer/service.ts";
import { MemoryStore } from "../functions/kleer/store.ts";

const port = Number(process.argv[process.argv.indexOf("--port") + 1] || 18765);
const store = new MemoryStore();
const service = new SyncService({
  store,
  sealer: new Sealer(b64url(crypto.getRandomValues(new Uint8Array(32)))),
  verifySupabaseToken: async (token) => {
    if (!token.startsWith("jwt:")) return null;
    const email = token.slice(4);
    const id = "user-" + email;
    if (!store.users.has(id)) store.users.set(id, { id, email, createdAt: Date.now() });
    return id;
  },
  fetch: (async () => new Response("{}")) as unknown as typeof fetch,
  now: () => Date.now(),
  webUrl: "http://127.0.0.1:" + port,
});

createServer(async (req, res) => {
  let body = "";
  for await (const chunk of req) body += chunk;
  const path = req.url ?? "";
  let out: unknown;
  let status = 200;
  try {
    const json = body ? JSON.parse(body) : {};
    const stremio = path.match(/\/kleer\/api\/([A-Za-z]+)$/);
    const kleer = path.match(/\/kleer\/(.+)$/);
    if (stremio) out = { result: await service.stremio(stremio[1], json) };
    else if (kleer) out = { result: await service.kleer(kleer[1], json) };
    else throw new ApiError(404, "Not found", 404);
  } catch (e) {
    status = e instanceof ApiError ? e.status : 500;
    out = { error: { message: e instanceof Error ? e.message : "error", code: e instanceof ApiError ? e.code : 500 } };
  }
  res.writeHead(status, { "content-type": "application/json" });
  res.end(JSON.stringify(out));
}).listen(port, "127.0.0.1", () => console.log("Kleer service: http://127.0.0.1:" + port));
