// Storage the sync handlers need. The Supabase implementation lives in supabase-store.ts;
// tests use MemoryStore below. Nothing here may log keys, tokens or addon URLs.

/** profileId is the user's own id for the main profile (the account's original watch history). */
export interface SessionRow { id: string; userId: string; profileId: string; revoked: boolean }
/** Whose watch history a call reads or writes: an account and one of its profiles. */
export interface Owner { user: string; profile: string }
export interface ProfileRow {
  id: string; name: string; color: number; position: number; createdAt: number;
  /** PIN and kids settings (feature 21): the app's salted PIN hash, the kids flag and limit, and when they changed. */
  pinHash?: string | null; kids?: boolean | null; maxRating?: string | null; guardUpdatedAt?: number | null;
}
export interface LibraryRow { id: string; mtime: number; item: Record<string, unknown> }
export interface AddonRow {
  key: string;
  descriptorEnc: string | null;
  enabled: boolean;
  removed: boolean;
  position: number;
  mtime: number;
}
export interface TvSignInRow {
  code: string;
  pollSecretHash: string;
  expiresAt: number;
  approvedUser: string | null;
  delivered: boolean;
}
export interface UserInfo { id: string; email: string; createdAt: number }

export interface Store {
  createSession(userId: string, keyHash: string, device: string | null, profileId: string): Promise<void>;
  findSession(keyHash: string): Promise<SessionRow | null>;
  touchSession(id: string): Promise<void>;
  revokeSession(keyHash: string): Promise<void>;

  libraryMeta(owner: Owner): Promise<Array<[string, number]>>;
  libraryGet(owner: Owner, ids: string[] | null): Promise<LibraryRow[]>;
  /** Stores each item unless the stored copy has a newer mtime. */
  libraryPut(owner: Owner, items: Record<string, unknown>[]): Promise<void>;

  /** The account's profiles, the main one (id = user id) included once it has been stored. */
  profiles(userId: string): Promise<ProfileRow[]>;
  putProfile(userId: string, row: ProfileRow): Promise<void>;
  /** Deletes a profile with its watch history. Devices using it stay signed in and are asked who's watching. */
  removeProfile(userId: string, profileId: string): Promise<void>;

  addons(userId: string): Promise<AddonRow[]>;
  putAddon(userId: string, row: AddonRow): Promise<void>;

  createTvSignIn(row: TvSignInRow): Promise<void>;
  tvSignIn(code: string): Promise<TvSignInRow | null>;
  updateTvSignIn(code: string, patch: Partial<TvSignInRow>): Promise<void>;

  createOneTimeToken(tokenHash: string, userId: string, expiresAt: number): Promise<void>;
  /** Marks the token used and returns its user, or null when unknown, used or expired. */
  consumeOneTimeToken(tokenHash: string, now: number): Promise<string | null>;

  user(userId: string): Promise<UserInfo | null>;
}

export class MemoryStore implements Store {
  sessions = new Map<string, SessionRow & { keyHash: string; device: string | null }>();
  /** Keyed by "user/profile". */
  library = new Map<string, Map<string, LibraryRow>>();
  profileRows = new Map<string, Map<string, ProfileRow>>();
  addonRows = new Map<string, Map<string, AddonRow>>();
  tv = new Map<string, TvSignInRow>();
  tokens = new Map<string, { userId: string; expiresAt: number; used: boolean }>();
  users = new Map<string, UserInfo>();
  private nextId = 1;

  async createSession(userId: string, keyHash: string, device: string | null, profileId: string) {
    const id = String(this.nextId++);
    this.sessions.set(keyHash, { id, userId, profileId, revoked: false, keyHash, device });
  }
  async findSession(keyHash: string) {
    const s = this.sessions.get(keyHash);
    return s ? { id: s.id, userId: s.userId, profileId: s.profileId, revoked: s.revoked } : null;
  }
  async touchSession(_id: string) {}
  async revokeSession(keyHash: string) {
    const s = this.sessions.get(keyHash);
    if (s) s.revoked = true;
  }
  private lib(owner: Owner) {
    const k = `${owner.user}/${owner.profile}`;
    let m = this.library.get(k);
    if (!m) this.library.set(k, (m = new Map()));
    return m;
  }
  async libraryMeta(owner: Owner) {
    return [...this.lib(owner).values()].map((r) => [r.id, r.mtime] as [string, number]);
  }
  async libraryGet(owner: Owner, ids: string[] | null) {
    const rows = [...this.lib(owner).values()];
    return ids ? rows.filter((r) => ids.includes(r.id)) : rows;
  }
  async libraryPut(owner: Owner, items: Record<string, unknown>[]) {
    const m = this.lib(owner);
    for (const item of items) {
      const id = item._id as string;
      const mtime = Date.parse(item._mtime as string);
      const prev = m.get(id);
      if (!prev || prev.mtime <= mtime) m.set(id, { id, mtime, item });
    }
  }
  private prof(userId: string) {
    let m = this.profileRows.get(userId);
    if (!m) this.profileRows.set(userId, (m = new Map()));
    return m;
  }
  async profiles(userId: string) {
    return [...this.prof(userId).values()];
  }
  async putProfile(userId: string, row: ProfileRow) {
    this.prof(userId).set(row.id, row);
  }
  async removeProfile(userId: string, profileId: string) {
    this.prof(userId).delete(profileId);
    this.library.delete(`${userId}/${profileId}`);
  }
  private add(userId: string) {
    let m = this.addonRows.get(userId);
    if (!m) this.addonRows.set(userId, (m = new Map()));
    return m;
  }
  async addons(userId: string) {
    return [...this.add(userId).values()];
  }
  async putAddon(userId: string, row: AddonRow) {
    this.add(userId).set(row.key, row);
  }
  async createTvSignIn(row: TvSignInRow) {
    this.tv.set(row.code, row);
  }
  async tvSignIn(code: string) {
    return this.tv.get(code) ?? null;
  }
  async updateTvSignIn(code: string, patch: Partial<TvSignInRow>) {
    const row = this.tv.get(code);
    if (row) this.tv.set(code, { ...row, ...patch });
  }
  async createOneTimeToken(tokenHash: string, userId: string, expiresAt: number) {
    this.tokens.set(tokenHash, { userId, expiresAt, used: false });
  }
  async consumeOneTimeToken(tokenHash: string, now: number) {
    const t = this.tokens.get(tokenHash);
    if (!t || t.used || t.expiresAt < now) return null;
    t.used = true;
    return t.userId;
  }
  async user(userId: string) {
    return this.users.get(userId) ?? null;
  }
}
