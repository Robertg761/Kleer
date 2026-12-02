// Storage the sync handlers need. The Supabase implementation lives in supabase-store.ts;
// tests use MemoryStore below. Nothing here may log keys, tokens or addon URLs.

export interface SessionRow { id: string; userId: string; revoked: boolean }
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
  createSession(userId: string, keyHash: string, device: string | null): Promise<void>;
  findSession(keyHash: string): Promise<SessionRow | null>;
  touchSession(id: string): Promise<void>;
  revokeSession(keyHash: string): Promise<void>;

  libraryMeta(userId: string): Promise<Array<[string, number]>>;
  libraryGet(userId: string, ids: string[] | null): Promise<LibraryRow[]>;
  /** Stores each item unless the stored copy has a newer mtime. */
  libraryPut(userId: string, items: Record<string, unknown>[]): Promise<void>;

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
  library = new Map<string, Map<string, LibraryRow>>();
  addonRows = new Map<string, Map<string, AddonRow>>();
  tv = new Map<string, TvSignInRow>();
  tokens = new Map<string, { userId: string; expiresAt: number; used: boolean }>();
  users = new Map<string, UserInfo>();
  private nextId = 1;

  async createSession(userId: string, keyHash: string, device: string | null) {
    const id = String(this.nextId++);
    this.sessions.set(keyHash, { id, userId, revoked: false, keyHash, device });
  }
  async findSession(keyHash: string) {
    const s = this.sessions.get(keyHash);
    return s ? { id: s.id, userId: s.userId, revoked: s.revoked } : null;
  }
  async touchSession(_id: string) {}
  async revokeSession(keyHash: string) {
    const s = this.sessions.get(keyHash);
    if (s) s.revoked = true;
  }
  private lib(userId: string) {
    let m = this.library.get(userId);
    if (!m) this.library.set(userId, (m = new Map()));
    return m;
  }
  async libraryMeta(userId: string) {
    return [...this.lib(userId).values()].map((r) => [r.id, r.mtime] as [string, number]);
  }
  async libraryGet(userId: string, ids: string[] | null) {
    const rows = [...this.lib(userId).values()];
    return ids ? rows.filter((r) => ids.includes(r.id)) : rows;
  }
  async libraryPut(userId: string, items: Record<string, unknown>[]) {
    const m = this.lib(userId);
    for (const item of items) {
      const id = item._id as string;
      const mtime = Date.parse(item._mtime as string);
      const prev = m.get(id);
      if (!prev || prev.mtime <= mtime) m.set(id, { id, mtime, item });
    }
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
