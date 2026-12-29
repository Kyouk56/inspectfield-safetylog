import { bytesToBase64Url, base64UrlToBytes } from "./base64";
import { UserRole, USER_ROLES } from "./types";

/**
 * Server-side inspector credentials. Passwords are stored as PBKDF2-SHA256 hashes with a
 * per-account random salt; the app never holds a privileged credential.
 */

const PBKDF2_ITERATIONS = 100_000;
const SALT_BYTES = 16;
// Fixed public dummy salt/hash so an unknown email still costs one PBKDF2 derivation (no enumeration).
const DUMMY_SALT_B64 = "c2FmZXR5bG9nLWR1bW15LXNhbHQ"; // "safetylog-dummy-salt"
const DUMMY_HASH_B64 = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"; // 32 zero bytes

export interface CredentialRecord {
  salt: string;
  hash: string;
  role: UserRole;
  /** Bumped on every password rotation; snapshots carry the version they were issued under. */
  sessionVersion: number;
}

async function emailKey(email: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(email.trim().toLowerCase()));
  const hex = Array.from(new Uint8Array(digest)).map((byte) => byte.toString(16).padStart(2, "0")).join("");
  return `cred:${hex}`;
}

async function deriveHash(password: string, salt: Uint8Array): Promise<string> {
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(password), "PBKDF2", false, ["deriveBits"]);
  const bits = await crypto.subtle.deriveBits(
    { name: "PBKDF2", salt, iterations: PBKDF2_ITERATIONS, hash: "SHA-256" },
    key,
    256
  );
  return bytesToBase64Url(new Uint8Array(bits));
}

export async function getCredential(kv: KVNamespace, email: string): Promise<CredentialRecord | null> {
  const raw = await kv.get(await emailKey(email));
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw) as Partial<CredentialRecord>;
    if (!parsed.salt || !parsed.hash || !USER_ROLES.includes(parsed.role as UserRole)) return null;
    // Records written before sessionVersion existed behave as version 0.
    const version = typeof parsed.sessionVersion === "number" && Number.isInteger(parsed.sessionVersion) && parsed.sessionVersion >= 0
      ? parsed.sessionVersion
      : 0;
    return { salt: parsed.salt, hash: parsed.hash, role: parsed.role as UserRole, sessionVersion: version };
  } catch {
    return null;
  }
}

function constantTimeEquals(a: string, b: string): boolean {
  const left = base64UrlToBytes(a);
  const right = base64UrlToBytes(b);
  if (left.length !== right.length) return false;
  let diff = 0;
  for (let i = 0; i < left.length; i++) diff |= left[i]! ^ right[i]!;
  return diff === 0;
}

export async function verifyPassword(record: CredentialRecord, password: string): Promise<boolean> {
  try {
    const expected = await deriveHash(password, base64UrlToBytes(record.salt));
    return constantTimeEquals(expected, record.hash);
  } catch {
    return false;
  }
}

/**
 * Burn the same PBKDF2 work as a real password check when no credential exists,
 * so sign-in timing/work cannot reveal whether an email is registered.
 */
export async function burnPasswordVerification(password: string): Promise<void> {
  try {
    const expected = await deriveHash(password, base64UrlToBytes(DUMMY_SALT_B64));
    void constantTimeEquals(expected, DUMMY_HASH_B64); // result is intentionally discarded
  } catch {
    // The dummy comparison can never succeed; a derivation failure must not surface as a 500.
  }
}

export async function setCredential(
  kv: KVNamespace,
  email: string,
  password: string,
  role: UserRole
): Promise<CredentialRecord> {
  const existing = await getCredential(kv, email);
  const salt = crypto.getRandomValues(new Uint8Array(SALT_BYTES));
  const record: CredentialRecord = {
    salt: bytesToBase64Url(salt),
    hash: await deriveHash(password, salt),
    role: role === "OWNER" ? "USER" : role,
    // A replaced credential rotates the version so earlier refresh chains stop working.
    sessionVersion: (existing?.sessionVersion ?? 0) + 1,
  };
  await kv.put(await emailKey(email), JSON.stringify(record));
  return record;
}

export async function deleteCredential(kv: KVNamespace, email: string): Promise<void> {
  await kv.delete(await emailKey(email));
}

export async function updateCredentialRole(kv: KVNamespace, email: string, role: UserRole): Promise<boolean> {
  const record = await getCredential(kv, email);
  if (!record) return false;
  record.role = role === "OWNER" ? "USER" : role;
  // sessionVersion is preserved so a role change does not invalidate the user's session.
  await kv.put(await emailKey(email), JSON.stringify(record));
  return true;
}
