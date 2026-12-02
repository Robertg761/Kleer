// Stremio API protocol for stremio-core: POST /functions/v1/stremio/api/<method>. See ADR 0002.
import { apiResponse, CORS, errorResponse, SyncService } from "../_shared/service.ts";
import { supabaseDeps } from "../_shared/supabase-store.ts";

const service = new SyncService(supabaseDeps());

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
  const method = new URL(req.url).pathname.match(/\/api\/([A-Za-z]+)$/)?.[1];
  // Ratings (likes) requests from the core land here too; there is nothing to rate.
  if (req.method !== "POST" || !method) return errorResponse(new Error("not found"));
  try {
    return apiResponse(await service.stremio(method, await req.json().catch(() => ({}))));
  } catch (e) {
    return errorResponse(e);
  }
});
