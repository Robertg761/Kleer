// Kleer account service logic, used by the "kleer" edge function and the local test server.
// See docs/adr/0002-kleer-service-speaks-stremio-api.md and the sync spec.

import { randomToken, Sealer, sha256hex, shortCode } from "./crypto.ts";
import type { AddonRow, Owner, ProfileRow, Store, UserInfo } from "./store.ts";

export const SESSION_PREFIX = "kls_";
export const ONE_TIME_PREFIX = "klt_";
export const TV_SIGN_IN_TTL_MS = 10 * 60 * 1000;
export const ONE_TIME_TOKEN_TTL_MS = 5 * 60 * 1000;
export const STREMIO_API = "https://api.strem.io/api/";
const MAX_ITEMS = 20000;
const MAX_ADDONS = 200;
/** Like the big streaming apps: a handful of people per account. */
export const MAX_PROFILES = 6;
/** Avatar colours the apps know (an index into their palette). */
export const PROFILE_COLORS = 8;
const MAX_NAME = 20;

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

export interface Profile {
  id: string; name: string; color: number; main: boolean;
  /** Feature 21. The app checks PINs itself, so every device of the account gets the salted hash (never a PIN). */
  pinHash: string | null; kids: boolean; maxRating: string | null; guardUpdatedAt: number | null;
}

const MAX_RATINGS = ["little", "kids", "teens"];
const PIN_HASH = /^p1\$\d{1,7}\$[A-Za-z0-9+/]{1,64}\$[A-Za-z0-9+/]{1,128}$/;

function toProfile(r: ProfileRow, userId: string): Profile {
  return {
    id: r.id, name: r.name, color: r.color, main: r.id === userId,
    pinHash: r.pinHash ?? null, kids: r.kids === true, maxRating: r.maxRating ?? null, guardUpdatedAt: r.guardUpdatedAt ?? null,
  };
}

/**
 * The PIN and kids fields of a profiles/save body, applied over [prev] when the body carries guardUpdatedAt and it is
 * not older than what is stored (the newer copy wins). A body without them (today's app) leaves them as they are.
 */
function withGuard(prev: ProfileRow | undefined, row: ProfileRow, body: Record<string, unknown>, now: number): ProfileRow {
  const sent = body.guardUpdatedAt;
  if (typeof sent !== "number" || !Number.isFinite(sent) || sent < 0) return row;
  // Never later than the service's own clock: a device whose clock runs ahead (or a made-up time) would otherwise win
  // over every later change, for good.
  const at = Math.min(sent, now);
  if (prev?.guardUpdatedAt != null && at < prev.guardUpdatedAt) return row;
  const pin = body.pinHash;
  if (pin !== undefined && pin !== null && (typeof pin !== "string" || !PIN_HASH.test(pin))) throw new ApiError(2, "That PIN can't be saved");
  const rating = body.maxRating;
  if (rating !== undefined && rating !== null && (typeof rating !== "string" || !MAX_RATINGS.includes(rating))) {
    throw new ApiError(2, "Unknown kids limit");
  }
  return {
    ...row,
    pinHash: pin === undefined ? row.pinHash ?? null : (pin as string | null),
    kids: body.kids === undefined ? row.kids ?? null : body.kids === true,
    maxRating: rating === undefined ? row.maxRating ?? null : (rating as string | null),
    guardUpdatedAt: at,
  };
}

/** A first name from the address, for the main profile until it is renamed: "jane.doe42@x" -> "Jane". */
export function nameFromEmail(email: string): string {
  const word = email.split("@")[0].split(/[^A-Za-z\u00C0-\u024F]+/).find((w) => w.length > 0) ?? "";
  return word ? (word[0].toUpperCase() + word.slice(1).toLowerCase()).slice(0, MAX_NAME) : "Me";
}

function cleanName(value: unknown): string {
  if (typeof value !== "string") throw new ApiError(2, "Missing name");
  const name = value.replace(/[\u0000-\u001f\u007f]/g, "").replace(/\s+/g, " ").trim();
  if (name.length === 0 || [...name].length > MAX_NAME) throw new ApiError(2, "Names are 1 to 20 characters");
  return name;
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

  private async createSession(userId: string, device: string | null, profileId = userId): Promise<string> {
    const key = randomToken(SESSION_PREFIX);
    await this.deps.store.createSession(userId, await sha256hex(key), device, profileId);
    return key;
  }

  /** The account and profile a session key belongs to. */
  async ownerForSession(authKey: unknown): Promise<Owner> {
    if (typeof authKey !== "string" || !authKey.startsWith(SESSION_PREFIX)) {
      throw new ApiError(SESSION_EXPIRED, "Session expired");
    }
    const session = await this.deps.store.findSession(await sha256hex(authKey));
    if (!session || session.revoked) throw new ApiError(SESSION_EXPIRED, "Session expired");
    await this.deps.store.touchSession(session.id);
    return { user: session.userId, profile: session.profileId ?? session.userId };
  }

  async userForSession(authKey: unknown): Promise<string> {
    return (await this.ownerForSession(authKey)).user;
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
      // The library (watch progress, Watched marks, saved titles) belongs to the session's profile.
      // A profile deleted on another device has no history any more, and keeps none.
      case "datastoreMeta": {
        const owner = await this.ownerForSession(body.authKey);
        if (!await this.profileExists(owner)) return [];
        return this.deps.store.libraryMeta(owner);
      }
      case "datastoreGet": {
        const owner = await this.ownerForSession(body.authKey);
        if (!await this.profileExists(owner)) return [];
        const ids = body.all === true ? null : Array.isArray(body.ids) ? body.ids.filter((x) => typeof x === "string") as string[] : [];
        return (await this.deps.store.libraryGet(owner, ids)).map((r) => r.item);
      }
      case "datastorePut": {
        const owner = await this.ownerForSession(body.authKey);
        if (await this.profileExists(owner)) await this.deps.store.libraryPut(owner, validLibraryItems(body.changes));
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
        const owner = await this.ownerForSession(body.authKey);
        if (!await this.profileExists(owner)) return { unsent: [] };
        const local = isObject(body.mtimes) ? body.mtimes : {};
        const remote = new Map(await this.deps.store.libraryMeta(owner));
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
      case "stremio/import": {
        const owner = await this.ownerForSession(body.authKey);
        if (!await this.profileExists(owner)) throw new ApiError(2, "This profile was deleted. Choose who's watching first");
        return this.importFromStremio(owner, str(body, "stremioAuthKey"));
      }
      case "profiles/list": {
        const owner = await this.ownerForSession(body.authKey);
        const profiles = await this.profileList(owner.user);
        // current is null when this device's profile was deleted elsewhere: the app then asks who's watching.
        return { profiles, current: profiles.some((p) => p.id === owner.profile) ? owner.profile : null };
      }
      case "profiles/save": {
        // Create (no id) or rename/recolour (id). Any profile of the account may edit any other, like the big apps.
        const owner = await this.ownerForSession(body.authKey);
        await this.refuseFromKidsProfile(owner);
        const profile = await this.saveProfile(owner.user, body);
        return { profile, profiles: await this.profileList(owner.user), current: owner.profile };
      }
      case "profiles/remove": {
        const owner = await this.ownerForSession(body.authKey);
        await this.refuseFromKidsProfile(owner);
        const id = str(body, "id");
        if (id === owner.user) throw new ApiError(2, "The main profile can't be deleted");
        if (id === owner.profile) throw new ApiError(2, "Switch to another profile before deleting this one");
        if (!(await this.deps.store.profiles(owner.user)).some((p) => p.id === id)) throw new ApiError(2, "No such profile");
        await this.deps.store.removeProfile(owner.user, id);
        return { profiles: await this.profileList(owner.user), current: owner.profile };
      }
      case "profiles/switch": {
        // A new session for another profile of the same account. The device signs its core in with it, then logs the
        // old session out itself, so a failed switch never leaves it signed out.
        const owner = await this.ownerForSession(body.authKey);
        const id = str(body, "id");
        if (!(await this.profileList(owner.user)).some((p) => p.id === id)) throw new ApiError(2, "No such profile");
        const device = typeof body.device === "string" ? body.device.slice(0, 80) : null;
        return { authKey: await this.createSession(owner.user, device, id), current: id };
      }
      default:
        throw new ApiError(404, "Not supported", 404);
    }
  }

  // ---- profiles ----

  /**
   * A session watching as a kids profile may not add, change or delete profiles (as in the app): otherwise it could
   * turn its own kids setting off or take the main profile's PIN away with one call.
   */
  private async refuseFromKidsProfile(owner: Owner) {
    const own = (await this.deps.store.profiles(owner.user)).find((p) => p.id === owner.profile);
    if (own?.kids === true) throw new ApiError(2, "Profiles can't be added, changed or deleted from a kids profile.");
  }

  private async profileExists(owner: Owner): Promise<boolean> {
    if (owner.profile === owner.user) return true;
    return (await this.deps.store.profiles(owner.user)).some((p) => p.id === owner.profile);
  }

  /** Every profile, main first; the main one is stored the first time it's asked for. */
  async profileList(userId: string): Promise<Profile[]> {
    let rows = await this.deps.store.profiles(userId);
    if (!rows.some((r) => r.id === userId)) {
      const info = await this.deps.store.user(userId);
      const main: ProfileRow = { id: userId, name: nameFromEmail(info?.email ?? ""), color: 0, position: 0, createdAt: info?.createdAt ?? 0 };
      await this.deps.store.putProfile(userId, main);
      rows = [...rows, main];
    }
    return rows
      .sort((a, b) => (a.id === userId ? -1 : b.id === userId ? 1 : a.position - b.position || a.createdAt - b.createdAt))
      .map((r) => toProfile(r, userId));
  }

  private async saveProfile(userId: string, body: Record<string, unknown>): Promise<Profile> {
    const name = cleanName(body.name);
    const color = typeof body.color === "number" && Number.isInteger(body.color) ? Math.abs(body.color) % PROFILE_COLORS : 0;
    await this.profileList(userId); // the main profile exists before any other
    const all = await this.deps.store.profiles(userId);
    if (all.some((r) => r.name.toLowerCase() === name.toLowerCase() && r.id !== body.id)) {
      throw new ApiError(2, "Another profile already has that name");
    }
    let row: ProfileRow;
    if (typeof body.id === "string") {
      const prev = all.find((r) => r.id === body.id);
      if (!prev) throw new ApiError(2, "No such profile");
      row = withGuard(prev, { ...prev, name, color }, body, this.deps.now());
    } else {
      if (all.length >= MAX_PROFILES) throw new ApiError(2, `An account can have up to ${MAX_PROFILES} profiles`);
      row = {
        id: crypto.randomUUID(),
        name,
        color,
        position: Math.max(0, ...all.map((r) => r.position)) + 1,
        createdAt: this.deps.now(),
      };
      row = withGuard(undefined, row, body, this.deps.now());
    }
    await this.deps.store.putProfile(userId, row);
    return toProfile(row, userId);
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

  async importFromStremio(owner: Owner, stremioAuthKey: string): Promise<unknown> {
    const userId = owner.user;
    const library = await this.stremioCall("datastoreGet", {
      authKey: stremioAuthKey,
      collection: "libraryItem",
      ids: [],
      all: true,
    });
    const items = validLibraryItems(library);
    await this.deps.store.libraryPut(owner, items);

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
