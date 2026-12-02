// WebCrypto helpers shared by Deno (edge functions) and Node (tests).

const enc = new TextEncoder();
const dec = new TextDecoder();

export function b64url(bytes: Uint8Array): string {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function fromB64url(text: string): Uint8Array {
  const s = atob(text.replace(/-/g, "+").replace(/_/g, "/"));
  return Uint8Array.from(s, (c) => c.charCodeAt(0));
}

export function randomToken(prefix: string): string {
  return prefix + b64url(crypto.getRandomValues(new Uint8Array(32)));
}

export async function sha256hex(text: string): Promise<string> {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(text)));
  return [...digest].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/** Unambiguous upper-case code for typing on a TV or reading aloud. */
export function shortCode(length = 8): string {
  const alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  const bytes = crypto.getRandomValues(new Uint8Array(length));
  return [...bytes].map((b) => alphabet[b % alphabet.length]).join("");
}

/** AES-GCM with a 32-byte key given as base64url. Output: "v1." + iv|ciphertext. */
export class Sealer {
  private key: Promise<CryptoKey>;
  constructor(rawKeyB64url: string) {
    const raw = fromB64url(rawKeyB64url);
    if (raw.length !== 32) throw new Error("ADDON_ENCRYPTION_KEY must be 32 bytes");
    this.key = crypto.subtle.importKey("raw", raw, "AES-GCM", false, ["encrypt", "decrypt"]);
  }
  async seal(plain: string, context: string): Promise<string> {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const ct = new Uint8Array(
      await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: enc.encode(context) }, await this.key, enc.encode(plain)),
    );
    const out = new Uint8Array(iv.length + ct.length);
    out.set(iv);
    out.set(ct, iv.length);
    return "v1." + b64url(out);
  }
  async open(sealed: string, context: string): Promise<string> {
    if (!sealed.startsWith("v1.")) throw new Error("unknown envelope");
    const bytes = fromB64url(sealed.slice(3));
    const plain = await crypto.subtle.decrypt(
      { name: "AES-GCM", iv: bytes.slice(0, 12), additionalData: enc.encode(context) },
      await this.key,
      bytes.slice(12),
    );
    return dec.decode(plain);
  }
}
