// Kleer's account service, one function:
//   POST /functions/v1/kleer/api/<method>  Stremio API protocol for stremio-core (ADR 0002)
//   POST /functions/v1/kleer/<path>        Kleer-only endpoints (addons/sync, library/unsent, tv/*, stremio/import, profiles/*)
import { ApiError, apiResponse, CORS, errorResponse, SyncService } from "./service.ts";
import { supabaseDeps } from "./supabase-store.ts";

const service = new SyncService(await supabaseDeps());

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
  const path = new URL(req.url).pathname.replace(/^.*?\/kleer\//, "");
  // Ratings (likes) requests from the core end up under likes/; there is nothing to rate.
  if (req.method !== "POST" || path.startsWith("likes/")) return errorResponse(new ApiError(404, "Not found", 404));
  try {
    const body = await req.json().catch(() => ({}));
    const method = path.match(/^api\/([A-Za-z]+)$/)?.[1];
    return apiResponse(method ? await service.stremio(method, body) : await service.kleer(path, body));
  } catch (e) {
    return errorResponse(e);
  }
});
