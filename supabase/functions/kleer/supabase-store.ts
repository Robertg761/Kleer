// Store backed by the Supabase tables in supabase/migrations/ (service role only).

import { createClient, type SupabaseClient } from "npm:@supabase/supabase-js@2.47.10";
import { Sealer } from "./crypto.ts";
import type { Deps } from "./service.ts";
import type { AddonRow, LibraryRow, Owner, ProfileRow, Store, TvSignInRow } from "./store.ts";

function check<T>(r: { data: T; error: unknown }): T {
  if (r.error) throw new Error("database error");
  return r.data;
}

export class SupabaseStore implements Store {
  private db: SupabaseClient;
  constructor(db: SupabaseClient) {
    this.db = db;
  }

  async createSession(userId: string, keyHash: string, device: string | null, profileId: string) {
    // The main profile is stored as null, like sessions opened before profiles existed.
    check(await this.db.from("sessions").insert({ user_id: userId, key_hash: keyHash, device, profile_id: profileId === userId ? null : profileId }));
  }
  async findSession(keyHash: string) {
    const row = check(await this.db.from("sessions").select("id,user_id,profile_id,revoked_at").eq("key_hash", keyHash).maybeSingle());
    return row ? { id: row.id, userId: row.user_id, profileId: row.profile_id ?? row.user_id, revoked: row.revoked_at !== null } : null;
  }
  async touchSession(id: string) {
    await this.db.from("sessions").update({ last_seen_at: new Date().toISOString() }).eq("id", id);
  }
  async revokeSession(keyHash: string) {
    check(await this.db.from("sessions").update({ revoked_at: new Date().toISOString() }).eq("key_hash", keyHash));
  }

  async libraryMeta(owner: Owner) {
    const rows: Array<[string, number]> = [];
    for (let from = 0; ; from += 1000) {
      const page = check(await this.db.from("profile_library_items").select("id,mtime").eq("user_id", owner.user)
        .eq("profile_id", owner.profile).order("id").range(from, from + 999));
      for (const r of page ?? []) rows.push([r.id, Date.parse(r.mtime)]);
      if (!page || page.length < 1000) return rows;
    }
  }
  async libraryGet(owner: Owner, ids: string[] | null) {
    const rows: LibraryRow[] = [];
    if (ids && ids.length === 0) return rows;
    for (let from = 0; ; from += 500) {
      let q = this.db.from("profile_library_items").select("id,mtime,item").eq("user_id", owner.user).eq("profile_id", owner.profile);
      if (ids) q = q.in("id", ids);
      const page = check(await q.order("id").range(from, from + 499));
      for (const r of page ?? []) rows.push({ id: r.id, mtime: Date.parse(r.mtime), item: r.item });
      if (!page || page.length < 500) return rows;
    }
  }
  async libraryPut(owner: Owner, items: Record<string, unknown>[]) {
    for (let i = 0; i < items.length; i += 500) {
      check(await this.db.rpc("library_put", { p_user: owner.user, p_profile: owner.profile, p_items: items.slice(i, i + 500) }));
    }
  }

  async profiles(userId: string) {
    const rows = check(await this.db.from("profiles")
      .select("id,name,color,position,created_at,pin_hash,kids,max_rating,guard_updated_at").eq("user_id", userId)) ?? [];
    return rows.map((r): ProfileRow => ({
      id: r.id, name: r.name, color: r.color, position: r.position, createdAt: Date.parse(r.created_at),
      pinHash: r.pin_hash ?? null, kids: r.kids ?? null, maxRating: r.max_rating ?? null,
      guardUpdatedAt: r.guard_updated_at == null ? null : Number(r.guard_updated_at),
    }));
  }
  async putProfile(userId: string, row: ProfileRow) {
    check(await this.db.from("profiles").upsert({
      id: row.id,
      user_id: userId,
      name: row.name,
      color: row.color,
      position: row.position,
      created_at: new Date(row.createdAt).toISOString(),
      pin_hash: row.pinHash ?? null,
      kids: row.kids ?? null,
      max_rating: row.maxRating ?? null,
      guard_updated_at: row.guardUpdatedAt ?? null,
    }));
  }
  async removeProfile(userId: string, profileId: string) {
    check(await this.db.from("profile_library_items").delete().eq("user_id", userId).eq("profile_id", profileId));
    check(await this.db.from("profiles").delete().eq("user_id", userId).eq("id", profileId));
  }

  async addons(userId: string) {
    const rows = check(await this.db.from("addons").select("*").eq("user_id", userId)) ?? [];
    return rows.map((r): AddonRow => ({
      key: r.key,
      descriptorEnc: r.descriptor_enc,
      enabled: r.enabled,
      removed: r.removed,
      position: r.position,
      mtime: Date.parse(r.mtime),
    }));
  }
  async putAddon(userId: string, row: AddonRow) {
    check(await this.db.from("addons").upsert({
      user_id: userId,
      key: row.key,
      descriptor_enc: row.descriptorEnc,
      enabled: row.enabled,
      removed: row.removed,
      position: row.position,
      mtime: new Date(row.mtime).toISOString(),
    }));
  }

  async createTvSignIn(row: TvSignInRow) {
    check(await this.db.from("tv_sign_ins").insert({
      code: row.code,
      poll_secret_hash: row.pollSecretHash,
      expires_at: new Date(row.expiresAt).toISOString(),
    }));
  }
  async tvSignIn(code: string) {
    const r = check(await this.db.from("tv_sign_ins").select("*").eq("code", code).maybeSingle());
    return r
      ? { code: r.code, pollSecretHash: r.poll_secret_hash, expiresAt: Date.parse(r.expires_at), approvedUser: r.approved_user, delivered: r.delivered }
      : null;
  }
  async updateTvSignIn(code: string, patch: Partial<TvSignInRow>) {
    const update: Record<string, unknown> = {};
    if (patch.approvedUser !== undefined) update.approved_user = patch.approvedUser;
    if (patch.delivered !== undefined) update.delivered = patch.delivered;
    check(await this.db.from("tv_sign_ins").update(update).eq("code", code));
  }

  async createOneTimeToken(tokenHash: string, userId: string, expiresAt: number) {
    check(await this.db.from("one_time_tokens").insert({ token_hash: tokenHash, user_id: userId, expires_at: new Date(expiresAt).toISOString() }));
  }
  async consumeOneTimeToken(tokenHash: string, now: number) {
    const r = check(
      await this.db.from("one_time_tokens").update({ used: true }).eq("token_hash", tokenHash).eq("used", false)
        .gt("expires_at", new Date(now).toISOString()).select("user_id").maybeSingle(),
    );
    return r?.user_id ?? null;
  }

  async user(userId: string) {
    const { data, error } = await this.db.auth.admin.getUserById(userId);
    if (error || !data.user) return null;
    return { id: data.user.id, email: data.user.email ?? "", createdAt: Date.parse(data.user.created_at) };
  }
}

export async function supabaseDeps(): Promise<Deps> {
  const url = Deno.env.get("SUPABASE_URL")!;
  const db = createClient(url, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false } });
  // The addon key lives in Supabase Vault (see the migration), never in code or function settings.
  const { data: key, error } = await db.rpc("kleer_addon_key");
  if (error || typeof key !== "string") throw new Error("addon key unavailable");
  return {
    store: new SupabaseStore(db),
    sealer: new Sealer(key),
    verifySupabaseToken: async (token) => {
      const { data, error } = await db.auth.getUser(token);
      return error || !data.user ? null : data.user.id;
    },
    fetch: (input, init) => fetch(input, init),
    now: () => Date.now(),
    webUrl: Deno.env.get("KLEER_WEB_URL") ?? "https://kleer-web.vercel.app",
  };
}
