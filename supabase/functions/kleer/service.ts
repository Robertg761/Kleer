// Kleer account service logic, used by the "kleer" edge function and the local test server.
// See docs/adr/0002-kleer-service-speaks-stremio-api.md and the sync spec.

import { randomToken, Sealer, sha256hex, shortCode } from "./crypto.ts";
import type { AddonRow, Store, UserInfo } from "./store.ts";

export const SESSION_PREFIX = "kls_";
export const ONE_TIME_PREFIX = "klt_";
export const TV_SIGN_IN_TTL_MS = 10 * 60 * 1000;
export const ONE_TIME_TOKEN_TTL_MS = 5 * 60 * 1000;
export const STREMIO_API = "https://api.strem.io/api/";
const MAX_ITEMS = 20000;
const MAX_ADDONS = 200;

/** Stremio API error codes the core understands; 1 means "session expired" and signs the device out. */
export const SESSION_EXPIRED = 1;

export class ApiError extends Error {
  code: number;
  status: number;
  constructor(code: number, message: string, status = 200) {
    super(message);
    this.code = code;
    this.status = status;
  }
}

export interface Deps {
  store: Store;
  sealer: Sealer;
  /** Resolves a Supabase Auth access token to its user id, or null. */
  verifySupabaseToken(token: string): Promise<string | null>;
  fetch: typeof fetch;
  now(): number;
  webUrl: string;
}

export interface AddonState {
  key: string;
  descriptor: Record<string, unknown>;
  enabled: boolean;
  position: number;
  mtime: number;
}

export interface AddonChange {
  key: string;
  descriptor?: Record<string, unknown> | null;
  enabled?: boolean;
  removed?: boolean;
  position?: number;
  mtime: number;
}

function isObject(v: unknown): v is Record<string, unknown> {
  return typeof v === "object" && v !== null && !Array.isArray(v);
}

function str(body: Record<string, unknown>, field: string): string {
  const v = body[field];
  if (typeof v !== "string" || v.length === 0 || v.length > 4096) throw new ApiError(2, `Missing ${field}`);
  return v;
}

export async function addonKey(transportUrl: string): Promise<string> {
  return sha256hex(transportUrl);
}

export class SyncService {
  private deps: Deps;
  constructor(deps: Deps) {
    this.deps = deps;
  }

  // ---- sessions ----

  private async createSession(userId: string, device: string | null): Promise<string> {
    const key = randomToken(SESSION_PREFIX);
    await this.deps.store.createSession(userId, await sha256hex(key), device);
    return key;
  }

  async userForSession(authKey: unknown): Promise<string> {
    if (typeof authKey !== "string" || !authKey.startsWith(SESSION_PREFIX)) {
      throw new ApiError(SESSION_EXPIRED, "Session expired");
    }
    const session = await this.deps.store.findSession(await sha256hex(authKey));
    if (!session || session.revoked) throw new ApiError(SESSION_EXPIRED, "Session expired");
    await this.deps.store.touchSession(session.id);
    return session.userId;
  }

  /** A Supabase access token or a Kleer session key, for the web page and the phone. */
  private async userForAnyToken(body: Record<string, unknown>): Promise<string> {
    if (typeof body.authKey === "string") return this.userForSession(body.authKey);
    if (typeof body.accessToken === "string") {
      const user = await this.deps.verifySupabaseToken(body.accessToken);
      if (user) return user;
    }
    throw new ApiError(SESSION_EXPIRED, "Not signed in", 401);
  }

  private async stremioUser(userId: string): Promise<Record<string, unknown>> {
    const info: UserInfo | null = await this.deps.store.user(userId);
    if (!info) throw new ApiError(SESSION_EXPIRED, "Session expired");
    const registered = new Date(info.createdAt).toISOString();
    return {
      _id: info.id,
      email: info.email,
      fbId: null,
      avatar: null,
      lastModified: registered,
      dateRegistered: registered,
      trakt: null,
      premium_expire: null,
      gdpr_consent: { tos: true, privacy: true, marketing: false, from: "kleer" },
    };
  }

  // ---- Stremio API protocol (what stremio-core calls) ----

  async stremio(method: string, rawBody: unknown): Promise<unknown> {
    const body = isObject(rawBody) ? rawBody : {};
    switch (method) {
      case "loginWithToken": {
        const token = str(body, "token");
        const userId = await this.loginToken(token, typeof body.device === "string" ? body.device.slice(0, 80) : null);
        return { authKey: userId.key, user: await this.stremioUser(userId.user) };
      }
      case "logout": {
        if (typeof body.authKey === "string") await this.deps.store.revokeSession(await sha256hex(body.authKey));
        return { success: true };
      }
      case "getUser":
        return this.stremioUser(await this.userForSession(body.authKey));
      case "saveUser":
        // Settings stay on each device; accept and drop them.
        await this.userForSession(body.authKey);
        return { success: true };
      case "addonCollectionGet": {
        const userId = await this.userForSession(body.authKey);
        // Kleer manages which addons may be removed itself; the core must never treat one as locked in.
        const addons = (await this.addonState(userId)).filter((a) => a.enabled).map((a) => ({
          ...a.descriptor,
          flags: { ...(isObject(a.descriptor.flags) ? a.descriptor.flags : {}), protected: false },
        }));
        return { addons, lastModified: new Date(this.deps.now()).toISOString() };
      }
      case "addonCollectionSet":
        // Addon changes merge per addon through kleer/addons/sync.
        await this.userForSession(body.authKey);
        return { success: true };
      case "datastoreMeta": {
        const userId = await this.userForSession(body.authKey);
        return this.deps.store.libraryMeta(userId);
      }
      case "datastoreGet": {
        const userId = await this.userForSession(body.authKey);
        const ids = body.all === true ? null : Array.isArray(body.ids) ? body.ids.filter((x) => typeof x === "string") as string[] : [];
        return (await this.deps.store.libraryGet(userId, ids)).map((r) => r.item);
      }
      case "datastorePut": {
        const userId = await this.userForSession(body.authKey);
        await this.deps.store.libraryPut(userId, validLibraryItems(body.changes));
        return { success: true };
      }
      case "events":
      case "seekLog":
        return { success: true };
      default:
        throw new ApiError(404, "Not supported", 404);
    }
  }

  /** Supabase access token, one-time TV token or existing session key. Returns the session to use. */
  private async loginToken(token: string, device: string | null): Promise<{ key: string; user: string }> {
    if (token.startsWith(SESSION_PREFIX)) return { key: token, user: await this.userForSession(token) };
    if (token.startsWith(ONE_TIME_PREFIX)) {
      const user = await this.deps.store.consumeOneTimeToken(await sha256hex(token), this.deps.now());
      if (!user) throw new ApiError(SESSION_EXPIRED, "This sign-in has expired");
      return { key: await this.createSession(user, device), user };
    }
    const user = await this.deps.verifySupabaseToken(token);
    if (!user) throw new ApiError(SESSION_EXPIRED, "This sign-in has expired");
    return { key: await this.createSession(user, device), user };
  }

  // ---- Kleer-only endpoints ----

  async kleer(path: string, rawBody: unknown): Promise<unknown> {
    const body = isObject(rawBody) ? rawBody : {};
    switch (path) {
      case "addons/sync": {
        const userId = await this.userForSession(body.authKey);
        const changes = Array.isArray(body.changes) ? body.changes : [];
        if (changes.length > MAX_ADDONS) throw new ApiError(2, "Too many addons");
        await this.mergeAddons(userId, changes.filter(isObject) as unknown as AddonChange[]);
        return { addons: await this.addonState(userId) };
      }
      case "library/unsent": {
        // Which of the device's items the account doesn't have at that mtime yet.
        const userId = await this.userForSession(body.authKey);
        const local = isObject(body.mtimes) ? body.mtimes : {};
        const remote = new Map(await this.deps.store.libraryMeta(userId));
        const unsent = Object.entries(local).filter(([id, mtime]) =>
          typeof mtime === "number" && (remote.get(id) ?? -1) < mtime
        ).map(([id]) => id);
        return { unsent };
      }
      case "tv/start": {
        const code = shortCode();
        const pollSecret = randomToken("");
        await this.deps.store.createTvSignIn({
          code,
          pollSecretHash: await sha256hex(pollSecret),
          expiresAt: this.deps.now() + TV_SIGN_IN_TTL_MS,
          approvedUser: null,
          delivered: false,
        });
        return { code, pollSecret, url: `${this.deps.webUrl}/tv?code=${code}`, expiresInSeconds: TV_SIGN_IN_TTL_MS / 1000 };
      }
      case "tv/approve": {
        const userId = await this.userForAnyToken(body);
        const row = await this.liveTvSignIn(str(body, "code").toUpperCase());
        if (row.approvedUser) throw new ApiError(3, "This TV is already signed in");
        await this.deps.store.updateTvSignIn(row.code, { approvedUser: userId });
        return { success: true };
      }
      case "tv/poll": {
        const row = await this.liveTvSignIn(str(body, "code").toUpperCase());
        if (row.pollSecretHash !== await sha256hex(str(body, "pollSecret"))) throw new ApiError(3, "Unknown code", 404);
        if (!row.approvedUser) return { approved: false };
        if (row.delivered) throw new ApiError(3, "This code was already used");
        await this.deps.store.updateTvSignIn(row.code, { delivered: true });
        const token = randomToken(ONE_TIME_PREFIX);
        await this.deps.store.createOneTimeToken(await sha256hex(token), row.approvedUser, this.deps.now() + ONE_TIME_TOKEN_TTL_MS);
        return { approved: true, token };
      }
      case "stremio/import":
        return this.importFromStremio(await this.userForSession(body.authKey), str(body, "stremioAuthKey"));
      default:
        throw new ApiError(404, "Not supported", 404);
    }
  }

  private async liveTvSignIn(code: string) {
    const row = await this.deps.store.tvSignIn(code);
    if (!row || row.expiresAt < this.deps.now()) throw new ApiError(3, "This code has expired", 404);
    return row;
  }

  // ---- addons ----

  async addonState(userId: string): Promise<AddonState[]> {
    const rows = (await this.deps.store.addons(userId)).filter((r) => !r.removed && r.descriptorEnc);
    const out: AddonState[] = [];
    for (const r of rows) {
      const descriptor = JSON.parse(await this.deps.sealer.open(r.descriptorEnc!, `${userId}/${r.key}`));
      out.push({ key: r.key, descriptor, enabled: r.enabled, position: r.position, mtime: r.mtime });
    }
    return out.sort((a, b) => a.position - b.position || a.key.localeCompare(b.key));
  }

  /** Each addon merges on its own: a change replaces the stored row only when it is at least as new. */
  async mergeAddons(userId: string, changes: AddonChange[]): Promise<void> {
    const stored = new Map((await this.deps.store.addons(userId)).map((r) => [r.key, r]));
    for (const c of changes) {
      if (typeof c.key !== "string" || !/^[0-9a-f]{64}$/.test(c.key) || typeof c.mtime !== "number") continue;
      const prev = stored.get(c.key);
      if (prev && prev.mtime > c.mtime) continue;
      let descriptorEnc = prev?.descriptorEnc ?? null;
      if (isObject(c.descriptor)) {
        const transport = c.descriptor.transportUrl;
        if (typeof transport !== "string" || await addonKey(transport) !== c.key) continue;
        descriptorEnc = await this.deps.sealer.seal(JSON.stringify(c.descriptor), `${userId}/${c.key}`);
      }
      const removed = c.removed === true;
      if (!removed && !descriptorEnc) continue;
      const row: AddonRow = {
        key: c.key,
        descriptorEnc: removed ? null : descriptorEnc,
        enabled: c.enabled ?? prev?.enabled ?? true,
        removed,
        position: typeof c.position === "number" ? c.position : prev?.position ?? stored.size,
        mtime: c.mtime,
      };
      await this.deps.store.putAddon(userId, row);
      stored.set(c.key, row);
    }
  }

  // ---- Stremio import ----

  private async stremioCall(method: string, body: Record<string, unknown>): Promise<unknown> {
    const res = await this.deps.fetch(STREMIO_API + method, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify(body),
    });
    const json = await res.json().catch(() => null);
    if (!isObject(json) || !("result" in json)) throw new ApiError(4, "Stremio didn't accept that sign-in");
    return json.result;
  }

  async importFromStremio(userId: string, stremioAuthKey: string): Promise<unknown> {
    const library = await this.stremioCall("datastoreGet", {
      authKey: stremioAuthKey,
      collection: "libraryItem",
      ids: [],
      all: true,
    });
    const items = validLibraryItems(library);
    await this.deps.store.libraryPut(userId, items);

    const collection = await this.stremioCall("addonCollectionGet", { authKey: stremioAuthKey, update: false });
    const descriptors = isObject(collection) && Array.isArray(collection.addons) ? collection.addons.filter(isObject) : [];
    const existing = new Map((await this.deps.store.addons(userId)).map((r) => [r.key, r]));
    let position = Math.max(0, ...[...existing.values()].filter((r) => !r.removed).map((r) => r.position + 1));
    const changes: AddonChange[] = [];
    for (const d of descriptors.slice(0, MAX_ADDONS)) {
      if (typeof d.transportUrl !== "string") continue;
      const key = await addonKey(d.transportUrl);
      const prev = existing.get(key);
      if (prev && !prev.removed) continue; // already installed in Kleer
      changes.push({ key, descriptor: d, enabled: true, position: position++, mtime: this.deps.now() });
    }
    await this.mergeAddons(userId, changes);
    return { libraryItems: items.length, addons: changes.length };
  }
}

function validLibraryItems(value: unknown): Record<string, unknown>[] {
  if (!Array.isArray(value)) return [];
  return value.slice(0, MAX_ITEMS).filter((x): x is Record<string, unknown> =>
    isObject(x) && typeof x._id === "string" && x._id.length <= 512 && typeof x._mtime === "string" &&
    !Number.isNaN(Date.parse(x._mtime)) && JSON.stringify(x).length <= 64 * 1024
  );
}

export function apiResponse(result: unknown): Response {
  return json({ result });
}

export function errorResponse(e: unknown): Response {
  if (e instanceof ApiError) return json({ error: { message: e.message, code: e.code } }, e.status);
  return json({ error: { message: "Something went wrong", code: 500 } }, 500);
}

export const CORS = {
  "access-control-allow-origin": "*",
  "access-control-allow-headers": "content-type, authorization, apikey",
  "access-control-allow-methods": "POST, OPTIONS",
};

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json", ...CORS } });
}
