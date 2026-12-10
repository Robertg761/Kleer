// Run: node --test --experimental-strip-types supabase/tests/
import assert from "node:assert/strict";
import { test } from "node:test";
import { b64url, Sealer, sha256hex } from "../functions/kleer/crypto.ts";
import { addonKey, ApiError, SyncService } from "../functions/kleer/service.ts";
import { MemoryStore } from "../functions/kleer/store.ts";

const KEY = b64url(new Uint8Array(32).fill(7));

function setup(stremioResponses: Record<string, unknown> = {}) {
  const store = new MemoryStore();
  store.users.set("u1", { id: "u1", email: "a@example.com", createdAt: 0 });
  store.users.set("u2", { id: "u2", email: "b@example.com", createdAt: 0 });
  let now = 1_000_000;
  const calls: string[] = [];
  const service = new SyncService({
    store,
    sealer: new Sealer(KEY),
    verifySupabaseToken: async (t) => (t === "jwt-u1" ? "u1" : t === "jwt-u2" ? "u2" : null),
    fetch: (async (url: string, init: RequestInit) => {
      const method = String(url).split("/").pop()!;
      calls.push(method + " " + JSON.parse(String(init.body)).authKey);
      return new Response(JSON.stringify(stremioResponses[method] ?? { error: { code: 1, message: "x" } }));
    }) as unknown as typeof fetch,
    now: () => now,
    webUrl: "https://web.test",
  });
  return { store, service, calls, tick: (ms: number) => (now += ms) };
}

async function signIn(service: SyncService, token = "jwt-u1") {
  const r = await service.stremio("loginWithToken", { type: "Auth", token }) as { authKey: string; user: { _id: string } };
  return r.authKey;
}

function item(id: string, mtime: string, offset = 0) {
  return { _id: id, name: id, type: "series", removed: false, temp: false, _mtime: mtime, state: { timeOffset: offset } };
}

async function code(p: Promise<unknown>): Promise<number> {
  try {
    await p;
  } catch (e) {
    assert.ok(e instanceof ApiError);
    return e.code;
  }
  return 0;
}

test("Supabase token signs in and returns a Stremio-shaped user", async () => {
  const { service, store } = setup();
  const r = await service.stremio("loginWithToken", { type: "Auth", token: "jwt-u1" }) as Record<string, any>;
  assert.match(r.authKey, /^kls_/);
  assert.equal(r.user._id, "u1");
  assert.equal(r.user.email, "a@example.com");
  assert.ok(r.user.gdpr_consent);
  // Only the hash of the session key is stored.
  assert.ok(![...store.sessions.keys()].includes(r.authKey));
  assert.ok(store.sessions.has(await sha256hex(r.authKey)));
});

test("bad tokens and revoked sessions answer with the session-expired code", async () => {
  const { service } = setup();
  assert.equal(await code(service.stremio("loginWithToken", { token: "nope" })), 1);
  const key = await signIn(service);
  assert.equal(await code(service.stremio("getUser", { authKey: key })), 0);
  await service.stremio("logout", { authKey: key });
  assert.equal(await code(service.stremio("getUser", { authKey: key })), 1);
});

test("an existing session key logs in to the same session", async () => {
  const { service, store } = setup();
  const key = await signIn(service);
  const again = await service.stremio("loginWithToken", { token: key }) as { authKey: string };
  assert.equal(again.authKey, key);
  assert.equal(store.sessions.size, 1);
});

test("library: latest change wins per title, and accounts stay apart", async () => {
  const { service } = setup();
  const a = await signIn(service);
  const b = await signIn(service, "jwt-u2");
  await service.stremio("datastorePut", { authKey: a, collection: "libraryItem", changes: [item("tt1", "2026-12-01T10:00:00Z", 100), item("tt2", "2026-12-01T10:00:00Z")] });
  // An older copy from another device doesn't overwrite.
  await service.stremio("datastorePut", { authKey: a, collection: "libraryItem", changes: [item("tt1", "2026-12-01T09:00:00Z", 5)] });
  // A newer one does.
  await service.stremio("datastorePut", { authKey: a, collection: "libraryItem", changes: [item("tt2", "2026-12-01T11:00:00Z", 42)] });
  const all = await service.stremio("datastoreGet", { authKey: a, collection: "libraryItem", ids: [], all: true }) as any[];
  assert.deepEqual(all.map((i) => [i._id, i.state.timeOffset]).sort(), [["tt1", 100], ["tt2", 42]]);
  const meta = await service.stremio("datastoreMeta", { authKey: a, collection: "libraryItem" }) as [string, number][];
  assert.deepEqual(new Map(meta).get("tt2"), Date.parse("2026-12-01T11:00:00Z"));
  assert.deepEqual(await service.stremio("datastoreGet", { authKey: b, ids: [], all: true }), []);
  const some = await service.stremio("datastoreGet", { authKey: a, ids: ["tt2"], all: false }) as any[];
  assert.deepEqual(some.map((i) => i._id), ["tt2"]);
});

test("library: malformed items are dropped", async () => {
  const { service } = setup();
  const a = await signIn(service);
  await service.stremio("datastorePut", { authKey: a, changes: [{ _id: "x" }, { _mtime: "2026-01-01T00:00:00Z" }, item("ok", "2026-01-01T00:00:00Z"), "junk"] });
  const all = await service.stremio("datastoreGet", { authKey: a, all: true }) as any[];
  assert.deepEqual(all.map((i) => i._id), ["ok"]);
});

test("library/unsent lists items the account doesn't have at that time yet", async () => {
  const { service } = setup();
  const a = await signIn(service);
  await service.stremio("datastorePut", { authKey: a, changes: [item("tt1", "2026-12-01T10:00:00Z")] });
  const r = await service.kleer("library/unsent", {
    authKey: a,
    mtimes: { tt1: Date.parse("2026-12-01T10:00:00Z"), tt2: 5, tt3: Date.parse("2026-12-01T12:00:00Z") },
  }) as { unsent: string[] };
  assert.deepEqual(r.unsent.sort(), ["tt2", "tt3"]);
});

async function descriptor(url: string) {
  return { key: await addonKey(url), descriptor: { transportUrl: url, manifest: { id: url, name: url } } };
}

test("addons merge one addon at a time", async () => {
  const { service, store } = setup();
  const a = await signIn(service);
  const comet = await descriptor("https://comet.test/SECRET-RD-KEY/manifest.json");
  const torrentio = await descriptor("https://torrentio.test/manifest.json");
  const opensubs = await descriptor("https://subs.test/manifest.json");
  // TV installs Comet, phone installs Torrentio, both offline; they sync in either order.
  await service.kleer("addons/sync", { authKey: a, changes: [{ ...comet, enabled: true, position: 0, mtime: 10 }] });
  const r = await service.kleer("addons/sync", { authKey: a, changes: [{ ...torrentio, enabled: true, position: 0, mtime: 20 }] }) as any;
  assert.deepEqual(r.addons.map((x: any) => x.key).sort(), [comet.key, torrentio.key].sort());
  // Removing one keeps the other; an older re-add of the removed one loses.
  await service.kleer("addons/sync", { authKey: a, changes: [{ key: comet.key, removed: true, mtime: 30 }, { ...opensubs, position: 2, mtime: 30 }] });
  const after = await service.kleer("addons/sync", { authKey: a, changes: [{ ...comet, enabled: true, position: 0, mtime: 25 }] }) as any;
  assert.deepEqual(after.addons.map((x: any) => x.key).sort(), [torrentio.key, opensubs.key].sort());
  // Debrid keys never sit in the database in the clear.
  const raw = JSON.stringify([...store.addonRows.get("u1")!.values()]);
  assert.ok(!raw.includes("SECRET-RD-KEY"));
  assert.ok(!raw.includes("torrentio.test"));
});

test("addons: order follows positions, disabled addons stay out of the core's collection", async () => {
  const { service } = setup();
  const a = await signIn(service);
  const one = await descriptor("https://one.test/manifest.json");
  const two = await descriptor("https://two.test/manifest.json");
  await service.kleer("addons/sync", { authKey: a, changes: [{ ...one, position: 1, mtime: 1 }, { ...two, position: 0, mtime: 1 }] });
  const col = await service.stremio("addonCollectionGet", { authKey: a, update: false }) as any;
  assert.deepEqual(col.addons.map((d: any) => d.transportUrl), ["https://two.test/manifest.json", "https://one.test/manifest.json"]);
  await service.kleer("addons/sync", { authKey: a, changes: [{ key: two.key, enabled: false, mtime: 2 }] });
  const col2 = await service.stremio("addonCollectionGet", { authKey: a, update: false }) as any;
  assert.deepEqual(col2.addons.map((d: any) => d.transportUrl), ["https://one.test/manifest.json"]);
  const all = await service.kleer("addons/sync", { authKey: a, changes: [] }) as any;
  assert.equal(all.addons.find((x: any) => x.key === two.key).enabled, false);
});

test("addons: a descriptor whose URL doesn't match its key is refused", async () => {
  const { service } = setup();
  const a = await signIn(service);
  const one = await descriptor("https://one.test/manifest.json");
  const r = await service.kleer("addons/sync", { authKey: a, changes: [{ key: one.key, descriptor: { transportUrl: "https://evil.test/m.json" }, mtime: 1 }] }) as any;
  assert.deepEqual(r.addons, []);
});

test("addonCollectionSet from the core changes nothing", async () => {
  const { service } = setup();
  const a = await signIn(service);
  await service.stremio("addonCollectionSet", { authKey: a, addons: [{ transportUrl: "https://x.test/manifest.json" }] });
  assert.deepEqual((await service.stremio("addonCollectionGet", { authKey: a }) as any).addons, []);
});

test("TV sign-in: start, approve from the phone, poll once, sign in once", async () => {
  const { service, store } = setup();
  const phone = await signIn(service);
  const start = await service.kleer("tv/start", {}) as any;
  assert.match(start.code, /^[A-Z2-9]{8}$/);
  assert.equal(start.url, `https://web.test/tv?code=${start.code}`);
  assert.deepEqual(await service.kleer("tv/poll", { code: start.code, pollSecret: start.pollSecret }), { approved: false });
  // Someone without the poll secret can't collect the sign-in.
  assert.equal(await code(service.kleer("tv/poll", { code: start.code, pollSecret: "guess" })), 3);
  await service.kleer("tv/approve", { code: start.code.toLowerCase(), authKey: phone });
  const poll = await service.kleer("tv/poll", { code: start.code, pollSecret: start.pollSecret }) as any;
  assert.equal(poll.approved, true);
  assert.match(poll.token, /^klt_/);
  assert.equal(await code(service.kleer("tv/poll", { code: start.code, pollSecret: start.pollSecret })), 3);
  const tv = await service.stremio("loginWithToken", { token: poll.token }) as any;
  assert.equal(tv.user._id, "u1");
  assert.notEqual(tv.authKey, phone);
  assert.equal(await code(service.stremio("loginWithToken", { token: poll.token })), 1);
  assert.equal(store.sessions.size, 2);
});

test("TV sign-in: the web page approves with a Supabase token; codes expire", async () => {
  const { service, tick } = setup();
  const start = await service.kleer("tv/start", {}) as any;
  await service.kleer("tv/approve", { code: start.code, accessToken: "jwt-u2" });
  const poll = await service.kleer("tv/poll", { code: start.code, pollSecret: start.pollSecret }) as any;
  assert.equal((await service.stremio("loginWithToken", { token: poll.token }) as any).user._id, "u2");

  const late = await service.kleer("tv/start", {}) as any;
  tick(11 * 60 * 1000);
  assert.equal(await code(service.kleer("tv/approve", { code: late.code, accessToken: "jwt-u1" })), 3);
  assert.equal(await code(service.kleer("tv/approve", { code: "ZZZZZZZZ", accessToken: "nope" })), 1);
});

test("Stremio import merges library and adds missing addons without keeping the Stremio key", async () => {
  const cinemeta = { transportUrl: "https://v3-cinemeta.strem.io/manifest.json", manifest: { id: "cinemeta" } };
  const torrentio = { transportUrl: "https://torrentio.test/rd=KEY/manifest.json", manifest: { id: "torrentio" } };
  const { service, store, calls } = setup({
    datastoreGet: { result: [item("tt1", "2026-11-01T00:00:00Z", 7), item("tt9", "2026-11-01T00:00:00Z", 9)] },
    addonCollectionGet: { result: { addons: [cinemeta, torrentio], lastModified: "2026-11-01T00:00:00Z" } },
  });
  const a = await signIn(service);
  await service.stremio("datastorePut", { authKey: a, changes: [item("tt1", "2026-12-01T00:00:00Z", 100)] });
  await service.kleer("addons/sync", { authKey: a, changes: [{ key: await addonKey(cinemeta.transportUrl), descriptor: cinemeta, position: 0, mtime: 1 }] });
  const r = await service.kleer("stremio/import", { authKey: a, stremioAuthKey: "stremio-key" }) as any;
  assert.deepEqual(r, { libraryItems: 2, addons: 1 });
  const lib = await service.stremio("datastoreGet", { authKey: a, all: true }) as any[];
  assert.deepEqual(lib.map((i) => [i._id, i.state.timeOffset]).sort(), [["tt1", 100], ["tt9", 9]]);
  const col = await service.stremio("addonCollectionGet", { authKey: a }) as any;
  assert.deepEqual(col.addons.map((d: any) => d.manifest.id), ["cinemeta", "torrentio"]);
  assert.deepEqual(calls, ["datastoreGet stremio-key", "addonCollectionGet stremio-key"]);
  assert.ok(!JSON.stringify([...store.sessions.values(), ...store.tokens.values()]).includes("stremio-key"));
});

test("Stremio import reports a refused Stremio sign-in", async () => {
  const { service } = setup();
  const a = await signIn(service);
  assert.equal(await code(service.kleer("stremio/import", { authKey: a, stremioAuthKey: "bad" })), 4);
});

test("unknown methods are refused, harmless ones succeed", async () => {
  const { service } = setup();
  assert.equal(await code(service.stremio("deleteUser", {})), 404);
  assert.deepEqual(await service.stremio("events", {}), { success: true });
});

// ---- profiles ----

async function profiles(service: SyncService, authKey: string) {
  return await service.kleer("profiles/list", { authKey }) as { profiles: { id: string; name: string; color: number; main: boolean }[]; current: string };
}

test("profiles: the main profile is the account's own history, named from the email", async () => {
  const { service } = setup();
  const a = await signIn(service);
  await service.stremio("datastorePut", { authKey: a, changes: [item("tt1", "2026-12-01T10:00:00Z", 100)] });
  const list = await profiles(service, a);
  assert.deepEqual(list.profiles, [{ id: "u1", name: "A", color: 0, main: true, pinHash: null, kids: false, maxRating: null, guardUpdatedAt: null }]);
  assert.equal(list.current, "u1");
  const lib = await service.stremio("datastoreGet", { authKey: a, all: true }) as any[];
  assert.deepEqual(lib.map((i) => i._id), ["tt1"]);
});

test("profiles: each profile has its own watch history; addons stay shared", async () => {
  const { service } = setup();
  const a = await signIn(service);
  await service.stremio("datastorePut", { authKey: a, changes: [item("tt1", "2026-12-01T10:00:00Z", 100)] });
  const comet = await descriptor("https://comet.test/manifest.json");
  await service.kleer("addons/sync", { authKey: a, changes: [{ ...comet, enabled: true, position: 0, mtime: 1 }] });
  const saved = await service.kleer("profiles/save", { authKey: a, name: "  Sam  ", color: 3 }) as any;
  assert.equal(saved.profile.name, "Sam");
  assert.equal(saved.profile.color, 3);
  assert.deepEqual(saved.profiles.map((p: any) => p.name), ["A", "Sam"]);
  const sw = await service.kleer("profiles/switch", { authKey: a, id: saved.profile.id, device: "TV" }) as any;
  assert.match(sw.authKey, /^kls_/);
  assert.equal(sw.current, saved.profile.id);
  const sam = sw.authKey;
  assert.deepEqual(await service.stremio("datastoreGet", { authKey: sam, all: true }), []);
  await service.stremio("datastorePut", { authKey: sam, changes: [item("tt2", "2026-12-01T10:00:00Z", 5)] });
  assert.deepEqual((await service.stremio("datastoreGet", { authKey: a, all: true }) as any[]).map((i) => i._id), ["tt1"]);
  assert.deepEqual((await service.stremio("datastoreMeta", { authKey: sam }) as any[]).map((m) => m[0]), ["tt2"]);
  const unsent = await service.kleer("library/unsent", { authKey: sam, mtimes: { tt1: 1, tt2: Date.parse("2026-12-01T10:00:00Z") } }) as any;
  assert.deepEqual(unsent.unsent, ["tt1"]);
  // Same account to the core, and the same addons.
  assert.equal((await service.stremio("getUser", { authKey: sam }) as any)._id, "u1");
  assert.deepEqual((await service.stremio("addonCollectionGet", { authKey: sam }) as any).addons.map((d: any) => d.transportUrl), ["https://comet.test/manifest.json"]);
  assert.equal((await profiles(service, sam)).current, saved.profile.id);
  // Switching back to main works from the other profile's session.
  const back = await service.kleer("profiles/switch", { authKey: sam, id: "u1" }) as any;
  assert.deepEqual((await service.stremio("datastoreGet", { authKey: back.authKey, all: true }) as any[]).map((i) => i._id), ["tt1"]);
});

test("profiles: rename, limits, duplicate names and other accounts' profiles", async () => {
  const { service } = setup();
  const a = await signIn(service);
  const b = await signIn(service, "jwt-u2");
  const kid = (await service.kleer("profiles/save", { authKey: a, name: "Kid" }) as any).profile;
  const renamed = await service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kids", color: 9 }) as any;
  assert.equal(renamed.profile.name, "Kids");
  assert.equal(renamed.profile.color, 1);
  assert.equal(await code(service.kleer("profiles/save", { authKey: a, name: "kids" })), 2);
  assert.equal(await code(service.kleer("profiles/save", { authKey: a, name: "" })), 2);
  assert.equal(await code(service.kleer("profiles/save", { authKey: a, name: "x".repeat(21) })), 2);
  assert.equal(await code(service.kleer("profiles/save", { authKey: a, id: "u1", name: "Robert" })), 0);
  for (const n of ["C", "D", "E", "F"]) await service.kleer("profiles/save", { authKey: a, name: n });
  assert.equal((await profiles(service, a)).profiles.length, 6);
  assert.equal(await code(service.kleer("profiles/save", { authKey: a, name: "G" })), 2);
  // Another account can neither see nor use them.
  assert.equal((await profiles(service, b)).profiles.length, 1);
  assert.equal(await code(service.kleer("profiles/switch", { authKey: b, id: kid.id })), 2);
  assert.equal(await code(service.kleer("profiles/remove", { authKey: b, id: kid.id })), 2);
  assert.equal(await code(service.kleer("profiles/save", { authKey: b, id: kid.id, name: "Mine" })), 2);
});

test("profiles: deleting one removes its history; its devices stay signed in and are asked who's watching", async () => {
  const { service } = setup();
  const a = await signIn(service);
  const kid = (await service.kleer("profiles/save", { authKey: a, name: "Kid" }) as any).profile;
  const k = (await service.kleer("profiles/switch", { authKey: a, id: kid.id }) as any).authKey;
  await service.stremio("datastorePut", { authKey: k, changes: [item("tt5", "2026-12-01T10:00:00Z")] });
  assert.equal(await code(service.kleer("profiles/remove", { authKey: k, id: kid.id })), 2);
  assert.equal(await code(service.kleer("profiles/remove", { authKey: a, id: "u1" })), 2);
  const r = await service.kleer("profiles/remove", { authKey: a, id: kid.id }) as any;
  assert.deepEqual(r.profiles.map((p: any) => p.id), ["u1"]);
  // The device that was using it keeps its sign-in but has no profile: nothing is read or kept, and it can switch.
  assert.deepEqual(await service.stremio("datastoreGet", { authKey: k, all: true }), []);
  await service.stremio("datastorePut", { authKey: k, changes: [item("tt6", "2026-12-01T10:00:00Z")] });
  assert.deepEqual(await service.stremio("datastoreMeta", { authKey: k }), []);
  assert.deepEqual((await service.kleer("library/unsent", { authKey: k, mtimes: { tt6: 1 } }) as any).unsent, []);
  assert.equal((await profiles(service, k)).current, null);
  const moved = (await service.kleer("profiles/switch", { authKey: k, id: "u1" }) as any).authKey;
  assert.deepEqual((await service.stremio("datastoreGet", { authKey: moved, all: true }) as any[]).map((i) => i._id), []);
  // A new profile with the same name starts empty.
  const again = (await service.kleer("profiles/save", { authKey: a, name: "Kid" }) as any).profile;
  const k2 = (await service.kleer("profiles/switch", { authKey: a, id: again.id }) as any).authKey;
  assert.deepEqual(await service.stremio("datastoreGet", { authKey: k2, all: true }), []);
});

test("nameFromEmail picks a first name", async () => {
  const { nameFromEmail } = await import("../functions/kleer/service.ts");
  assert.equal(nameFromEmail("jane.doe42@x.com"), "Jane");
  assert.equal(nameFromEmail("ROBERT_g@x.com"), "Robert");
  assert.equal(nameFromEmail("1234@x.com"), "Me");
});

test("profiles: a PIN hash and kids settings are kept per profile, newer wins, today's app leaves them alone", async () => {
  const { service } = setup();
  const a = await signIn(service);
  const hash = "p1$20000$c2FsdHNhbHRzYWx0c2FsdA$aGFzaGhhc2hoYXNoaGFzaGhhc2hoYXNoaGFzaGhhc2g";
  const kid = (await service.kleer("profiles/save", { authKey: a, name: "Kid", pinHash: hash, kids: true, maxRating: "little", guardUpdatedAt: 100 }) as any).profile;
  assert.equal(kid.pinHash, hash);
  assert.equal(kid.kids, true);
  assert.equal(kid.maxRating, "little");
  assert.equal(kid.guardUpdatedAt, 100);
  // A rename from today's app (no guard fields) keeps them.
  await service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kids", color: 2 });
  let listed = (await profiles(service, a)).profiles.find((p) => p.id === kid.id) as any;
  assert.equal(listed.name, "Kids");
  assert.equal(listed.pinHash, hash);
  assert.equal(listed.maxRating, "little");
  // An older copy is ignored; a newer one wins (the PIN removed, the limit raised).
  await service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kids", kids: false, guardUpdatedAt: 50 });
  listed = (await profiles(service, a)).profiles.find((p) => p.id === kid.id);
  assert.equal(listed.kids, true);
  await service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kids", pinHash: null, maxRating: "teens", guardUpdatedAt: 200 });
  listed = (await profiles(service, a)).profiles.find((p) => p.id === kid.id);
  assert.equal(listed.pinHash, null);
  assert.equal(listed.kids, true);
  assert.equal(listed.maxRating, "teens");
  assert.equal(listed.guardUpdatedAt, 200);
  // Never a PIN itself, nor an unknown limit.
  assert.equal(await code(service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kids", pinHash: "1234", guardUpdatedAt: 300 })), 2);
  assert.equal(await code(service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kids", maxRating: "adults", guardUpdatedAt: 300 })), 2);
  // The main profile has none of it.
  const main = (await profiles(service, a)).profiles[0] as any;
  assert.deepEqual([main.pinHash, main.kids, main.maxRating], [null, false, null]);
});

test("profiles: a kids profile's session cannot change profiles, and a time from the future never wins for good", async () => {
  const { service, tick } = setup();
  const a = await signIn(service);
  const kid = (await service.kleer("profiles/save", { authKey: a, name: "Kid", kids: true, maxRating: "little", guardUpdatedAt: 1_000_000 }) as any).profile;
  // A device clock far ahead is held to the service's time, so a later change from a correct clock still wins.
  await service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kid", kids: true, maxRating: "kids", guardUpdatedAt: 9e15 });
  let listed = (await profiles(service, a)).profiles.find((p) => p.id === kid.id) as any;
  assert.equal(listed.guardUpdatedAt, 1_000_000);
  tick(10);
  await service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kid", kids: true, maxRating: "teens", guardUpdatedAt: 1_000_010 });
  listed = (await profiles(service, a)).profiles.find((p) => p.id === kid.id) as any;
  assert.equal(listed.maxRating, "teens");
  // Watching as the kids profile: no turning it off, no taking the main PIN away, no deleting.
  const k = (await service.kleer("profiles/switch", { authKey: a, id: kid.id }) as any).authKey;
  assert.equal(await code(service.kleer("profiles/save", { authKey: k, id: kid.id, name: "Kid", kids: false, guardUpdatedAt: 1_000_020 })), 2);
  assert.equal(await code(service.kleer("profiles/save", { authKey: k, id: "u1", name: "A", pinHash: null, guardUpdatedAt: 1_000_020 })), 2);
  assert.equal(await code(service.kleer("profiles/save", { authKey: k, name: "New" })), 2);
  listed = (await profiles(service, a)).profiles.find((p) => p.id === kid.id) as any;
  assert.equal(listed.kids, true);
  // Another profile's session still manages profiles.
  await service.kleer("profiles/save", { authKey: a, id: kid.id, name: "Kid", kids: false, guardUpdatedAt: 1_000_020 });
  listed = (await profiles(service, a)).profiles.find((p) => p.id === kid.id) as any;
  assert.equal(listed.kids, false);
});
