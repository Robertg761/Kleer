// Kleer-only endpoints: POST /functions/v1/kleer/<path> (addons/sync, library/unsent, tv/*, stremio/import).
import { apiResponse, CORS, errorResponse, SyncService } from "../_shared/service.ts";
import { supabaseDeps } from "../_shared/supabase-store.ts";

const service = new SyncService(supabaseDeps());

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
  const path = new URL(req.url).pathname.replace(/^.*\/kleer\//, "");
  if (req.method !== "POST") return errorResponse(new Error("not found"));
  try {
    return apiResponse(await service.kleer(path, await req.json().catch(() => ({}))));
  } catch (e) {
    return errorResponse(e);
  }
});
