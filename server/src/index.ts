import { UnauthorizedError, UnavailableError, verifyGoogleIdToken } from "./google";
import { burnPasswordVerification, deleteCredential, getCredential, setCredential, updateCredentialRole, verifyPassword } from "./credentials";
import { Registry } from "./registry";
import { readSnapshot, issueSnapshot } from "./snapshot";
import {
  canManageBilling,
  canManageTeam,
  EntitlementClaim,
  KV_MIN_CACHE_TTL_SECONDS,
  MAX_ADDED_EPOCH_MS,
  MAX_TEAM_MEMBER_EMAIL_LENGTH,
  MAX_TEAM_MEMBER_ID_LENGTH,
  MAX_TEAM_MEMBER_NAME_LENGTH,
  MAX_TEAM_MEMBERS,
  PAYMENT_STATUSES,
  SnapshotPayload,
  SUBSCRIPTION_TIERS,
  USER_ROLES,
  UserRole,
  hasUnsafeTextChars,
  isRecurringTier,
  ownsAdFree,
  realizedEntitlement,
} from "./types";
import { AD_FREE_PRODUCT_ID, PurchaseVerdictCode, PurchaseVerification, verifyPlayPurchase } from "./play";

export interface Env {
  AUTH_REGISTRY: KVNamespace;
  WEB_CLIENT_ID: string;
  ANDROID_PACKAGE: string;
  OWNER_EMAILS: string;
  SNAPSHOT_TTL_SECONDS?: string;
  SIGNING_KEY_PKCS8_BASE64: string;
  SIGNING_KEY_SPKI_BASE64: string;
  GOOGLE_SERVICE_ACCOUNT_JSON?: string;
  /** Optional comma-separated list of allowed CORS origins; defaults to "*" for mobile-only clients. */
  ALLOWED_ORIGINS?: string;
  /** Seconds an expired snapshot can still be exchanged for a fresh one (default 86400, clamp 60..604800). */
  REFRESH_GRACE_SECONDS?: string;
  /** Absolute session lifetime in seconds from original sign-in, across refreshes (default 30 days, clamp 60..31536000). */
  MAX_SESSION_SECONDS?: string;
  /** Max auth requests per client IP per route per window (default 20). */
  AUTH_RATE_LIMIT_MAX?: string;
  /** Fixed rate-limit window in seconds (default 60, clamp 10..3600). */
  AUTH_RATE_LIMIT_WINDOW_SECONDS?: string;
  /** Max /v1/purchases/verify calls per account (email hash) per window (default 20). */
  PURCHASE_VERIFY_RATE_LIMIT_MAX?: string;
  /** Fixed rate-limit window in seconds for purchase verification (default 60, clamp 10..3600). */
  PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS?: string;
}

const utf8Decoder = new TextDecoder();
const CORS_METHODS = "GET, POST, PUT, DELETE, OPTIONS";
const CORS_ALLOW_HEADERS = "Authorization, Content-Type";
// General request body ceiling; the team roster itself is capped far lower (16 KiB serialized,
// MAX_TEAM_SNAPSHOT_BYTES) so a roster never blows the snapshot JWT/bearer header budget.
const MAX_BODY_BYTES = 1024 * 1024;
const MAX_FIELD_LENGTHS: Record<string, number> = {
  email: 320,
  password: 1024,
  idToken: 8192,
  nonce: 512,
  purchaseToken: 4096,
  productId: 64,
  role: 32,
  tier: 32,
  paymentStatus: 32,
};
const DEFAULT_REFRESH_GRACE_SECONDS = 86400;
const DEFAULT_MAX_SESSION_SECONDS = 30 * 86400;
// Per-account email login failure lockout tiers (mirrors the app's backoff ladder).
// Sorted descending; lockSecondsForFailures reads this as the single source of the ladder.
const LOGIN_LOCKOUT_TIERS: Array<{ failures: number; lockSeconds: number }> = [
  { failures: 15, lockSeconds: 900 },
  { failures: 10, lockSeconds: 120 },
  { failures: 5, lockSeconds: 30 },
];
const LOGIN_FAILURE_TTL_SECONDS = 3600;
// Account-deletion tombstone outlives any refresh chain so old snapshots stay rejected; it is
// never cleared, and fresh sign-ins land strictly after it.
const DELETION_TOMBSTONE_PREFIX = "deleted:";
const DELETION_COMPLETE_PREFIX = "deleted_done:";
const DELETION_PENDING_PREFIX = "deleted_pending:";
// Credential revocation marker (DELETE /v1/admin/credential): separate from the account
// deletion tombstone so it invalidates snapshots on every route without enabling the
// account-deletion repeat/no-op branch.
const REVOCATION_MARKER_PREFIX = "revoked:";
const DELETION_TOMBSTONE_TTL_SECONDS = 90 * 86400;
// Per-account purchase-token binding index: `purchase_token_by_email:<emailHash>:<tokenHash>`.
// Deletion only lists this small per-account prefix (10 pages x 1000 keys) and never reads
// binding values, instead of scanning every binding in the namespace.
const BINDING_INDEX_PREFIX = "purchase_token_by_email:";
const BINDING_INDEX_MAX_PAGES = 10;
const BINDING_INDEX_PAGE_SIZE = 1000;
const DEFAULT_AUTH_RATE_LIMIT_MAX = 20;
const DEFAULT_AUTH_RATE_LIMIT_WINDOW_SECONDS = 60;
const DEFAULT_PURCHASE_VERIFY_RATE_LIMIT_MAX = 20;
const DEFAULT_PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS = 60;
// Play reasons that mean our own configuration is broken, not that the purchase lapsed.
const NON_DOWNGRADING_REASONS = new Set([
  "Unknown product id",
  "Play verification is not configured",
  "Malformed service account configuration",
  "Invalid service account configuration",
  "Invalid Android package configuration",
  "Subscription expiry missing",
]);
// Verdicts that mean the bound purchase itself lapsed, so a stored entitlement may be revoked.
const DOWNGRADING_CODES = new Set<PurchaseVerdictCode>(["not_entitled", "not_found"]);
// Validation errors registry.setTeam raises for client-supplied input. The /v1/admin/team route
// validates members first, so this mapping is unreachable defense-in-depth: it keeps a future
// registry-only check a 400 instead of letting it surface as a 500.
const TEAM_VALIDATION_ERRORS = new Set([
  "invalid_members",
  "invalid_team_members",
  "invalid_team_member",
  "invalid_team_member_email",
  "invalid_team_member_role",
  "owner_role_unassignable",
  "team_too_large",
]);

/** A client-input error that maps to a 400 response with a message. */
class BadRequestError extends Error {}

function parseAllowedOrigins(raw: string | undefined): string[] {
  return (raw ?? "").split(",").map((origin) => origin.trim()).filter(Boolean);
}

function responseHeaders(env: Env, request: Request): Record<string, string> {
  const headers: Record<string, string> = {
    "Access-Control-Allow-Methods": CORS_METHODS,
    "Access-Control-Allow-Headers": CORS_ALLOW_HEADERS,
    // Let browser clients read the rate-limit retry hint on 429 responses, in both CORS modes.
    "Access-Control-Expose-Headers": "Retry-After",
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store",
  };
  const allowed = parseAllowedOrigins(env.ALLOWED_ORIGINS);
  if (allowed.length === 0) {
    headers["Access-Control-Allow-Origin"] = "*";
    return headers;
  }
  headers["Vary"] = "Origin";
  const origin = request.headers.get("Origin");
  if (origin && allowed.includes(origin)) headers["Access-Control-Allow-Origin"] = origin;
  return headers;
}

function json(env: Env, request: Request, body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: responseHeaders(env, request) });
}

/** Parses an integer env var; blank, whitespace-only or non-numeric values fall back instead of parsing as 0. */
function envInt(raw: string | undefined, fallback: number, min: number, max: number): number {
  const trimmed = (raw ?? "").trim();
  if (trimmed === "") return fallback;
  const value = Number(trimmed);
  if (!Number.isFinite(value)) return fallback;
  return Math.min(max, Math.max(min, Math.floor(value)));
}

export function ttlSeconds(env: Env): number {
  return envInt(env.SNAPSHOT_TTL_SECONDS, 900, 60, 86400);
}

export function refreshGraceSeconds(env: Env): number {
  return envInt(env.REFRESH_GRACE_SECONDS, DEFAULT_REFRESH_GRACE_SECONDS, 60, 604800);
}

export function maxSessionSeconds(env: Env): number {
  return envInt(env.MAX_SESSION_SECONDS, DEFAULT_MAX_SESSION_SECONDS, 60, 31536000);
}

/**
 * TTL for every deletion/revocation marker. Markers must outlive any snapshot they invalidate,
 * including refresh grace, so a long MAX_SESSION_SECONDS (clamped up to 365d) can never let a
 * pre-deletion/pre-revocation snapshot become valid again after the marker expires.
 */
export function markerTtlSeconds(env: Env): number {
  return Math.max(
    DELETION_TOMBSTONE_TTL_SECONDS,
    maxSessionSeconds(env) + refreshGraceSeconds(env) + 60
  );
}

export interface AuthRateLimitConfig {
  max: number;
  windowSeconds: number;
}

export function authRateLimitConfig(env: Env): AuthRateLimitConfig {
  return {
    max: envInt(env.AUTH_RATE_LIMIT_MAX, DEFAULT_AUTH_RATE_LIMIT_MAX, 1, 10000),
    windowSeconds: envInt(env.AUTH_RATE_LIMIT_WINDOW_SECONDS, DEFAULT_AUTH_RATE_LIMIT_WINDOW_SECONDS, 10, 3600),
  };
}

export function purchaseVerifyRateLimitConfig(env: Env): AuthRateLimitConfig {
  return {
    max: envInt(env.PURCHASE_VERIFY_RATE_LIMIT_MAX, DEFAULT_PURCHASE_VERIFY_RATE_LIMIT_MAX, 1, 10000),
    windowSeconds: envInt(
      env.PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS,
      DEFAULT_PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS,
      10,
      3600
    ),
  };
}

/**
 * Best-effort fixed-window limiter. Workers KV is eventually consistent, per-colo and write-priced
 * (free tier: 1k writes/day), so for the unauthenticated auth routes this only slows brute force;
 * a Cloudflare WAF rate-limit rule in front of the Worker is the primary control. Reads use the
 * documented minimum KV cache TTL (30s; caching cannot be disabled) so the staleness window is
 * as small as KV allows — strong consistency would require a Durable Object. 429 responses never
 * write, and a failed counter write fails open (the request proceeds) instead of turning every
 * sign-in into a 500. The purchase-verify scope keys on the caller's email hash so a signed-in
 * account cannot hammer Play from rotating IPs.
 */
async function enforceRateLimit(
  env: Env,
  request: Request,
  scope: string,
  identity: string,
  config: AuthRateLimitConfig
): Promise<Response | null> {
  const { max, windowSeconds } = config;
  const nowSeconds = Math.floor(Date.now() / 1000);
  const bucket = Math.floor(nowSeconds / windowSeconds);
  const key = `${scope}:${await sha256Hex(identity)}:${bucket}`;
  const raw = await env.AUTH_REGISTRY.get(key, { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
  const current = Number(raw ?? "0");
  const count = Number.isFinite(current) && current > 0 ? Math.floor(current) : 0;
  if (count >= max) {
    const retryAfter = Math.max(1, windowSeconds - (nowSeconds % windowSeconds));
    const limited = json(env, request, { error: "rate_limited" }, 429);
    limited.headers.set("Retry-After", String(retryAfter));
    return limited;
  }
  try {
    await env.AUTH_REGISTRY.put(key, String(count + 1), { expirationTtl: Math.max(60, windowSeconds) });
  } catch (error) {
    // Fail open: a KV write quota/outage must not lock every user out of signing in.
    console.warn("rate limiter write failed", error);
  }
  return null;
}

async function deletionTombstoneKey(email: string): Promise<string> {
  return `${DELETION_TOMBSTONE_PREFIX}${await sha256Hex(email.trim().toLowerCase())}`;
}

async function revocationMarkerKey(email: string): Promise<string> {
  return `${REVOCATION_MARKER_PREFIX}${await sha256Hex(email.trim().toLowerCase())}`;
}

/** Epoch seconds of an inspector-credential revocation, or null when none exists. */
async function readRevocationMarker(env: Env, email: string): Promise<number | null> {
  const raw = await env.AUTH_REGISTRY.get(await revocationMarkerKey(email), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
  if (raw === null) return null;
  const epochSeconds = Number(raw);
  return Number.isFinite(epochSeconds) && epochSeconds > 0 ? Math.floor(epochSeconds) : null;
}

async function writeRevocationMarker(env: Env, email: string, epochSeconds: number): Promise<void> {
  await env.AUTH_REGISTRY.put(await revocationMarkerKey(email), String(epochSeconds), {
    expirationTtl: markerTtlSeconds(env),
  });
}

/** Epoch seconds of a completed account deletion, or null when no tombstone exists. */
async function readDeletionTombstone(env: Env, email: string): Promise<number | null> {
  const raw = await env.AUTH_REGISTRY.get(await deletionTombstoneKey(email), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
  if (raw === null) return null;
  const epochSeconds = Number(raw);
  return Number.isFinite(epochSeconds) && epochSeconds > 0 ? Math.floor(epochSeconds) : null;
}

async function writeDeletionTombstone(env: Env, email: string, epochSeconds: number): Promise<void> {
  await env.AUTH_REGISTRY.put(await deletionTombstoneKey(email), String(epochSeconds), {
    expirationTtl: markerTtlSeconds(env),
  });
}

/**
 * Monotonic tombstone epoch: strictly past any existing tombstone, never below now (or the
 * caller's authTime floor), so a same-second revoke/delete always invalidates a tombstone+1
 * fresh sign-in instead of writing a lower epoch.
 */
function nextTombstoneEpoch(nowSeconds: number, existing: number | null, floorEpoch = 0): number {
  return Math.max(nowSeconds, (existing ?? 0) + 1, floorEpoch);
}

function deletionCompleteKey(emailHash: string): string {
  return `${DELETION_COMPLETE_PREFIX}${emailHash}`;
}

/** Tombstone epoch the last completed deletion wrote, or null when no deletion finished. */
async function readDeletionComplete(env: Env, emailHash: string): Promise<number | null> {
  const raw = await env.AUTH_REGISTRY.get(deletionCompleteKey(emailHash), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
  if (raw === null) return null;
  const epochSeconds = Number(raw);
  return Number.isFinite(epochSeconds) && epochSeconds > 0 ? Math.floor(epochSeconds) : null;
}

async function writeDeletionComplete(env: Env, emailHash: string, epochSeconds: number): Promise<void> {
  await env.AUTH_REGISTRY.put(deletionCompleteKey(emailHash), String(epochSeconds), {
    expirationTtl: markerTtlSeconds(env),
  });
}

interface DeletionPending {
  /** Tombstone epoch of the in-flight deletion. */
  deletedAt: number;
  /** authTime of the snapshot that started the in-flight sweep (resume key). */
  authTime: number;
}

function deletionPendingKey(emailHash: string): string {
  return `${DELETION_PENDING_PREFIX}${emailHash}`;
}

/** Marks an in-flight (possibly partially failed) deletion so only its initiator may resume it. */
async function writeDeletionPending(env: Env, emailHash: string, pending: DeletionPending): Promise<void> {
  await env.AUTH_REGISTRY.put(deletionPendingKey(emailHash), JSON.stringify(pending), {
    expirationTtl: markerTtlSeconds(env),
  });
}

async function readDeletionPending(env: Env, emailHash: string): Promise<DeletionPending | null> {
  const raw = await env.AUTH_REGISTRY.get(deletionPendingKey(emailHash), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
  if (raw === null) return null;
  try {
    const parsed = JSON.parse(raw) as { deletedAt?: unknown; authTime?: unknown };
    if (typeof parsed.deletedAt !== "number" || !Number.isFinite(parsed.deletedAt) || parsed.deletedAt <= 0) return null;
    if (typeof parsed.authTime !== "number" || !Number.isFinite(parsed.authTime)) return null;
    return { deletedAt: Math.floor(parsed.deletedAt), authTime: Math.floor(parsed.authTime) };
  } catch {
    return null;
  }
}

async function clearDeletionPending(env: Env, emailHash: string): Promise<void> {
  await env.AUTH_REGISTRY.delete(deletionPendingKey(emailHash));
}

interface FreshSignInMarkers {
  deletedAt: number | null;
  revokedAt: number | null;
}

/**
 * Completes any interrupted account deletion before a fresh explicit sign-in is processed.
 *
 * A deletion whose sweep failed mid-way leaves its tombstone without a matching completion
 * marker. The sweep is COMPLETED here (before credentials are read or claims are built), so no
 * partially deleted data (role, entitlement, roster row, bindings, login counter) leaks into
 * the re-created account. An orphan pending marker (pending written, tombstone never written)
 * never touched account data and is simply dropped. The tombstone and revocation marker are
 * never cleared; the caller computes authTime strictly after them.
 */
async function prepareFreshSignIn(env: Env, email: string): Promise<FreshSignInMarkers> {
  const normalized = email.trim().toLowerCase();
  const emailHash = await sha256Hex(normalized);
  const pending = await readDeletionPending(env, emailHash);
  const deletedAt = await readDeletionTombstone(env, normalized);
  const revokedAt = await readRevocationMarker(env, normalized);

  if (deletedAt !== null) {
    if (pending && pending.deletedAt === deletedAt) {
      // Only a deletion with a matching pending marker may destructively sweep: a legacy
      // tombstone (from a build without pending markers) or a completed deletion's leftover
      // marker must never wipe an account re-created since.
      const completedAt = await readDeletionComplete(env, emailHash);
      if (completedAt !== deletedAt) {
        // Finish the interrupted deletion sweep before the new account starts.
        await deleteAccountData(env, normalized);
        await writeDeletionComplete(env, emailHash, deletedAt);
      }
      // Clear the pending marker now that the sweep is complete (unconditional delete only
      // for accounts with a matching pending marker, so a just-written marker cannot hide
      // behind a cached read).
      await clearDeletionPending(env, emailHash);
    } else if (pending) {
      // Pending for a different/never-written tombstone: an orphan, dropped without sweeping.
      await clearDeletionPending(env, emailHash);
    }
    // Legacy tombstone without a pending marker: keep it enforcing snapshot rejection but do
    // not destructively sweep.
  } else if (pending) {
    // Orphan pending from a deletion that failed before its tombstone was written: nothing was
    // deleted yet, so just drop the marker.
    await clearDeletionPending(env, emailHash);
  }
  return { deletedAt, revokedAt };
}

/** authTime for a fresh sign-in: strictly after the newest tombstone/revocation marker. */
function freshAuthTime(nowSeconds: number, markers: FreshSignInMarkers): number {
  const floor = Math.max(markers.deletedAt ?? 0, markers.revokedAt ?? 0);
  return nowSeconds <= floor ? floor + 1 : nowSeconds;
}

/** Per-account email login failure state; only failed password attempts write to KV. */
async function readLoginFailures(env: Env, key: string): Promise<{ failures: number; lockedUntil: number }> {
  const raw = await env.AUTH_REGISTRY.get(key, { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
  if (!raw) return { failures: 0, lockedUntil: 0 };
  try {
    const parsed = JSON.parse(raw) as { failures?: unknown; lockedUntil?: unknown };
    const failures = typeof parsed.failures === "number" && Number.isFinite(parsed.failures) && parsed.failures > 0
      ? Math.min(100000, Math.floor(parsed.failures))
      : 0;
    const lockedUntil = typeof parsed.lockedUntil === "number" && Number.isFinite(parsed.lockedUntil) && parsed.lockedUntil > 0
      ? Math.floor(parsed.lockedUntil)
      : 0;
    return { failures, lockedUntil };
  } catch {
    return { failures: 0, lockedUntil: 0 };
  }
}

function lockSecondsForFailures(failures: number): number {
  // Lock only when a threshold is crossed (5 -> 30s, 10 -> 2m, 15 -> 15m, and every failure
  // past the top threshold re-arms its duration). A failure between thresholds after an
  // expired lock does not re-lock, so the count accumulates toward the next tier while idle
  // TTL expiry resets it.
  const highest = LOGIN_LOCKOUT_TIERS[0];
  if (highest && failures >= highest.failures) return highest.lockSeconds;
  for (const tier of LOGIN_LOCKOUT_TIERS) {
    if (failures === tier.failures) return tier.lockSeconds;
  }
  return 0;
}

async function recordLoginFailure(env: Env, key: string, failures: number, nowSeconds: number): Promise<void> {
  const nextFailures = Math.min(100000, failures + 1);
  const lockSeconds = lockSecondsForFailures(nextFailures);
  const record = { failures: nextFailures, lockedUntil: lockSeconds > 0 ? nowSeconds + lockSeconds : 0 };
  try {
    await env.AUTH_REGISTRY.put(key, JSON.stringify(record), {
      expirationTtl: Math.max(LOGIN_FAILURE_TTL_SECONDS, lockSeconds + 60),
    });
  } catch (error) {
    // A failed counter write must not turn a wrong password into a 500.
    console.warn("login failure counter write failed", error);
  }
}

function enforceAuthRateLimit(env: Env, request: Request, route: string): Promise<Response | null> {
  const ip = (request.headers.get("CF-Connecting-IP") ?? "").trim() || "unknown";
  return enforceRateLimit(env, request, `auth_rate:${route}`, ip, authRateLimitConfig(env));
}

function registryFor(env: Env): Registry {
  return new Registry(env.AUTH_REGISTRY, (env.OWNER_EMAILS ?? "").split(","));
}

async function bearer(request: Request): Promise<string | null> {
  const header = request.headers.get("Authorization") ?? "";
  const match = /^Bearer\s+(.+)$/i.exec(header.trim());
  return match?.[1] ?? null;
}

async function requireSnapshot(
  request: Request,
  env: Env,
  allowExpiredGraceSeconds = 0,
  options: { allowDeleted?: boolean } = {}
): Promise<SnapshotPayload> {
  const token = await bearer(request);
  if (!token) throw new UnauthorizedError("Missing bearer token");
  const payload = await readSnapshot(token, env, { expiredGraceSeconds: allowExpiredGraceSeconds });
  if (!payload) throw new UnauthorizedError("Invalid or expired authorization snapshot");
  // A password rotation bumps the credential sessionVersion: snapshots carrying an older
  // version are invalid on every authenticated route, including the account-deletion repeat
  // path (a mismatched credential is never allowed to delete the re-provisioned state). A
  // missing credential is inert here; credential removal writes a tombstone.
  if (payload.sub.startsWith("email:") && payload.sessionVersion !== undefined) {
    const email = payload.sub.slice("email:".length).trim().toLowerCase();
    const credential = email ? await getCredential(env.AUTH_REGISTRY, email) : null;
    if (credential && payload.sessionVersion !== credential.sessionVersion) {
      throw new UnauthorizedError("Session revoked");
    }
  }
  const authTime = payload.authTime ?? payload.iat;
  // An inspector-credential revocation invalidates every snapshot issued before it on every
  // route, including the account-deletion path (a revoked credential's old snapshot must not
  // reach DELETE /v1/account). Kept in a separate marker from the account-deletion tombstone.
  const revokedAt = await readRevocationMarker(env, payload.email);
  if (revokedAt !== null && typeof authTime === "number" && authTime <= revokedAt) {
    throw new UnauthorizedError("account_deleted");
  }
  if (!options.allowDeleted) {
    // A completed account deletion invalidates every snapshot issued before it on every route.
    // The tombstone is retained for its TTL; a fresh sign-in gets an authTime strictly after it.
    const deletedAt = await readDeletionTombstone(env, payload.email);
    if (deletedAt !== null && typeof authTime === "number" && authTime <= deletedAt) {
      throw new UnauthorizedError("account_deleted");
    }
  }
  return payload;
}

/**
 * Reads the body chunk by chunk and stops as soon as the cumulative UTF-8 byte count passes the
 * cap, so an oversized body is never buffered whole (Content-Length can be absent or understated).
 */
async function readBodyText(request: Request): Promise<string> {
  const stream = request.body;
  if (!stream) return "";
  const reader = stream.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      const chunk = value as Uint8Array | undefined;
      if (!chunk || chunk.byteLength === 0) continue;
      total += chunk.byteLength;
      if (total > MAX_BODY_BYTES) throw new BadRequestError("Request body too large");
      chunks.push(chunk);
    }
  } catch (error) {
    if (error instanceof BadRequestError) throw error;
    throw new BadRequestError("Invalid JSON body");
  } finally {
    // Drop any unread remainder before releasing the lock.
    await reader.cancel().catch(() => undefined);
    reader.releaseLock();
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return utf8Decoder.decode(bytes);
}

async function readBody(request: Request): Promise<Record<string, unknown>> {
  const declared = request.headers.get("Content-Length");
  if (declared !== null) {
    const length = Number(declared);
    if (Number.isFinite(length) && length > MAX_BODY_BYTES) throw new BadRequestError("Request body too large");
  }
  // Byte counting happens on the raw stream, not on the decoded string: one UTF-16 unit can be 3 UTF-8 bytes.
  const raw = await readBodyText(request);
  let body: unknown;
  try {
    body = JSON.parse(raw);
  } catch {
    throw new BadRequestError("Invalid JSON body");
  }
  return body && typeof body === "object" && !Array.isArray(body) ? (body as Record<string, unknown>) : {};
}

function stringField(body: Record<string, unknown>, name: string): string {
  const value = body[name];
  if (typeof value !== "string") throw new Error(`Missing or invalid '${name}'`);
  const max = MAX_FIELD_LENGTHS[name];
  if (name === "password") {
    if (value.length === 0 || (max !== undefined && value.length > max)) throw new Error(`Missing or invalid '${name}'`);
    return value;
  }
  const trimmed = value.trim();
  if (trimmed.length === 0 || (max !== undefined && trimmed.length > max)) {
    throw new Error(`Missing or invalid '${name}'`);
  }
  return trimmed;
}

async function exchange(request: Request, env: Env): Promise<Response> {
  const body = await readBody(request);
  const idToken = stringField(body, "idToken");
  const nonce = stringField(body, "nonce");

  const identity = await verifyGoogleIdToken(idToken, env.WEB_CLIENT_ID, nonce);
  // Google sessions carry authTime (for the absolute session ceiling and the deletion
  // tombstone) and never a sessionVersion. Any interrupted deletion is completed first; the
  // tombstone is kept and authTime lands after it.
  const markers = await prepareFreshSignIn(env, identity.email);
  const authTime = freshAuthTime(Math.floor(Date.now() / 1000), markers);
  const claims = await registryFor(env).claimsFor(identity, ttlSeconds(env), null, { authTime });
  const snapshot = await issueSnapshot(claims, env);
  return json(env, request, { snapshot, expiresAt: claims.exp, email: claims.email, role: claims.role });
}

async function emailSignIn(request: Request, env: Env): Promise<Response> {
  const body = await readBody(request);
  const email = stringField(body, "email").toLowerCase();
  const password = stringField(body, "password");
  const now = Math.floor(Date.now() / 1000);
  const failureKey = `login_fail:${await sha256Hex(email)}`;
  const failureState = await readLoginFailures(env, failureKey);
  if (failureState.lockedUntil > now) {
    const locked = json(env, request, { error: "account_locked" }, 429);
    locked.headers.set("Retry-After", String(Math.max(1, failureState.lockedUntil - now)));
    return locked;
  }
  // The failure count accumulates across expired locks (so the 10- and 15-failure tiers are
  // reachable); only the KV record's idle TTL expiry or a successful sign-in resets it.
  const priorFailures = failureState.failures;
  // Complete any interrupted deletion BEFORE reading the credential, so a leftover credential
  // from a partially failed deletion cannot sign in and partial data never reaches claims.
  const markers = await prepareFreshSignIn(env, email);
  const registry = registryFor(env);
  const credential = await getCredential(env.AUTH_REGISTRY, email);
  if (!credential) {
    // Same PBKDF2 cost as a wrong password so unknown emails are not distinguishable.
    await burnPasswordVerification(password);
    await recordLoginFailure(env, failureKey, priorFailures, now);
    throw new UnauthorizedError("Invalid inspector credentials");
  }
  if (!(await verifyPassword(credential, password))) {
    await recordLoginFailure(env, failureKey, priorFailures, now);
    throw new UnauthorizedError("Invalid inspector credentials");
  }
  if (failureState.failures > 0 || failureState.lockedUntil > 0) {
    // Clear the backoff only for accounts that had failures, so the happy path never writes KV.
    try {
      await env.AUTH_REGISTRY.delete(failureKey);
    } catch (error) {
      console.warn("login failure counter clear failed", error);
    }
  }
  // The deletion tombstone is kept; this fresh sign-in lands strictly after it.
  const authTime = freshAuthTime(now, markers);
  const overrideRole = (registry.isOwner(email) || (await registry.hasRoleEntry(email))) ? null : credential.role;
  const claims = await registry.claimsFor(
    { email, subject: `email:${email}`, name: null },
    ttlSeconds(env),
    overrideRole,
    { authTime, sessionVersion: credential.sessionVersion }
  );
  return json(env, request, { snapshot: await issueSnapshot(claims, env), expiresAt: claims.exp, email: claims.email, role: claims.role });
}

async function setCredentialForOwner(request: Request, env: Env): Promise<Response> {
  const caller = await requireSnapshot(request, env);
  if (caller.role !== "OWNER") return json(env, request, { error: "owner_only" }, 403);
  const body = await readBody(request);
  const email = stringField(body, "email").toLowerCase();
  const password = stringField(body, "password");
  if (password.length < 12) return json(env, request, { error: "password_too_short" }, 400);
  const role = stringField(body, "role") as UserRole;
  if (!USER_ROLES.includes(role) || role === "OWNER") return json(env, request, { error: "invalid_role" }, 400);
  await setCredential(env.AUTH_REGISTRY, email, password, role);
  const registry = registryFor(env);
  await registry.setRole(email, role, caller.email);
  return json(env, request, { ok: true, email, role });
}

async function removeCredentialForOwner(request: Request, env: Env): Promise<Response> {
  const caller = await requireSnapshot(request, env);
  if (caller.role !== "OWNER") return json(env, request, { error: "owner_only" }, 403);
  const body = await readBody(request);
  const email = stringField(body, "email").toLowerCase();
  // Monotonic revocation marker written BEFORE the destructive writes, so every already-issued
  // snapshot for the email stops working now (including a same-second fresh sign-in at a
  // marker + 1) even if a later credential/role write fails mid-way; a retry repeats it
  // idempotently. It is a separate key from the account-deletion tombstone, so it never puts
  // DELETE /v1/account into its repeat/no-op branch; it is monotonic over the deletion
  // tombstone too so same-second sign-ins after a deletion are covered.
  const now = Math.floor(Date.now() / 1000);
  const previousRevocation = await readRevocationMarker(env, email);
  const previousDeletion = await readDeletionTombstone(env, email);
  const base = Math.max(previousRevocation ?? 0, previousDeletion ?? 0);
  await writeRevocationMarker(env, email, nextTombstoneEpoch(now, base));
  await deleteCredential(env.AUTH_REGISTRY, email);
  await registryFor(env).setRole(email, "USER", caller.email);
  return json(env, request, { ok: true, email });
}

async function refresh(request: Request, env: Env): Promise<Response> {
  // A signed snapshot is sufficient for refresh; it is re-checked against the
  // authoritative registry on every call. A short grace window lets an app that
  // was briefly offline recover without forcing the user to sign in again.
  const previous = await requireSnapshot(request, env, refreshGraceSeconds(env));
  const now = Math.floor(Date.now() / 1000);
  // The original authentication time bounds the whole refresh chain (legacy snapshots without
  // authTime fall back to iat).
  const authTime = previous.authTime ?? previous.iat;
  if (typeof authTime !== "number" || !Number.isFinite(authTime) || now - authTime > maxSessionSeconds(env)) {
    throw new UnauthorizedError("Session expired");
  }
  const registry = registryFor(env);
  let sessionVersion: number | undefined;
  let roleOverride: UserRole | null = null;
  if (previous.sub.startsWith("email:")) {
    // Inspector credentials can be revoked, and a password rotation invalidates older chains.
    const email = previous.sub.slice("email:".length).trim().toLowerCase();
    const credential = email ? await getCredential(env.AUTH_REGISTRY, email) : null;
    if (!credential) throw new UnauthorizedError("Credential revoked");
    // Legacy snapshots without a sessionVersion were issued under credential version 0.
    if ((previous.sessionVersion ?? 0) !== credential.sessionVersion) throw new UnauthorizedError("Session revoked");
    sessionVersion = credential.sessionVersion;
    // Same role source as email sign-in: a credential role with no role KV entry must survive
    // refresh instead of dropping to USER.
    roleOverride = (registry.isOwner(email) || (await registry.hasRoleEntry(email))) ? null : credential.role;
  }
  const identity = { email: previous.email, subject: previous.sub, name: previous.name };
  const claims = await registry.claimsFor(identity, ttlSeconds(env), roleOverride, { authTime, sessionVersion });
  const snapshot = await issueSnapshot(claims, env);
  return json(env, request, { snapshot, expiresAt: claims.exp, role: claims.role, tier: claims.tier });
}

async function me(request: Request, env: Env): Promise<Response> {
  const payload = await requireSnapshot(request, env);
  return json(env, request, {
    email: payload.email,
    role: payload.role,
    tier: payload.tier,
    effectiveTier: payload.effectiveTier,
    paymentStatus: payload.paymentStatus,
    seats: payload.seats,
    expiresAt: payload.exp,
  });
}

async function setRole(request: Request, env: Env): Promise<Response> {
  const caller = await requireSnapshot(request, env);
  if (caller.role !== "OWNER") return json(env, request, { error: "owner_only" }, 403);

  const body = await readBody(request);
  const email = stringField(body, "email");
  const role = stringField(body, "role") as UserRole;
  if (!USER_ROLES.includes(role) || role === "OWNER") return json(env, request, { error: "invalid_role" }, 400);

  const registry = registryFor(env);
  await registry.setRole(email, role, caller.email);
  await updateCredentialRole(env.AUTH_REGISTRY, email, role);
  return json(env, request, { ok: true, email, role });
}

async function setEntitlement(request: Request, env: Env): Promise<Response> {
  const caller = await requireSnapshot(request, env);
  if (!canManageBilling(caller.role)) return json(env, request, { error: "billing_forbidden" }, 403);

  const body = await readBody(request);
  const email = stringField(body, "email");
  const registry = registryFor(env);
  if (caller.role === "ACCOUNT_ADMIN") {
    // ACCOUNT_ADMIN manages customers, never their own or an OWNER's entitlement.
    const target = email.trim().toLowerCase();
    if (target === caller.email.trim().toLowerCase() || registry.isOwner(email)) {
      return json(env, request, { error: "billing_forbidden" }, 403);
    }
  }
  const tier = stringField(body, "tier") as SnapshotPayload["tier"];
  const paymentStatus = (body.paymentStatus === undefined
    ? "ACTIVE"
    : stringField(body, "paymentStatus")) as SnapshotPayload["paymentStatus"];
  const seatsRaw = body.seats === undefined ? 1 : body.seats;
  if (typeof seatsRaw !== "number" || !Number.isFinite(seatsRaw)) return json(env, request, { error: "invalid_seats" }, 400);
  const seats = Math.floor(seatsRaw);
  if (seats < 1 || seats > 100000) return json(env, request, { error: "invalid_seats" }, 400);
  if (!SUBSCRIPTION_TIERS.includes(tier)) return json(env, request, { error: "invalid_tier" }, 400);
  if (!PAYMENT_STATUSES.includes(paymentStatus)) return json(env, request, { error: "invalid_payment_status" }, 400);

  const existing = await registry.entitlementFor(email);
  // Lifetime AD_FREE ownership is preserved on AD_FREE/recurring writes so a tier change keeps the
  // perk; an admin write of tier FREE deliberately revokes it (no marker is written).
  const preserveAdFree = ownsAdFree(existing) && (tier === "AD_FREE" || isRecurringTier(tier));
  // Editing seats/status on the same recurring tier must not silently drop its Play expiry, or the
  // subscription would look perpetual. A tier change clears the stale expiry instead.
  const expiresAtMs = isRecurringTier(tier) && tier === existing.tier ? existing.expiresAtMs : undefined;
  const written: EntitlementClaim = { tier, paymentStatus, seats, expiresAtMs, hasAdFree: preserveAdFree ? true : undefined };
  await registry.setEntitlement(email, written, caller.email);
  // Report what the write actually grants: a carried past expiry makes claimsFor yield FREE/CANCELLED.
  const realized = realizedEntitlement(written);
  return json(env, request, {
    ok: true,
    email,
    tier: realized.tier,
    effectiveTier: realized.effectiveTier,
    paymentStatus: realized.paymentStatus,
  });
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value) &&
    (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null);
}

async function setTeam(request: Request, env: Env): Promise<Response> {
  const caller = await requireSnapshot(request, env);
  if (!canManageTeam(caller.role)) return json(env, request, { error: "team_forbidden" }, 403);

  const body = await readBody(request);
  if (!Array.isArray(body.members)) return json(env, request, { error: "invalid_members" }, 400);
  const rawMembers = body.members as unknown[];
  if (rawMembers.length > MAX_TEAM_MEMBERS) return json(env, request, { error: "invalid_members" }, 400);
  if (rawMembers.some((member) => !isPlainObject(member))) return json(env, request, { error: "invalid_members" }, 400);

  const members = rawMembers as SnapshotPayload["team"];
  for (const member of members) {
    if (typeof member.email !== "string" || member.email.trim().length === 0) return json(env, request, { error: "invalid_members" }, 400);
    if (member.email.trim().length > MAX_TEAM_MEMBER_EMAIL_LENGTH) return json(env, request, { error: "invalid_members" }, 400);
    // Control chars and lone surrogates would serialize as 6-byte \uXXXX escapes and blow the
    // 1 MiB body cap past a full roster; reject them at the edge as well as in the registry.
    if (hasUnsafeTextChars(member.email)) return json(env, request, { error: "invalid_members" }, 400);
    if (typeof member.role !== "string" || !USER_ROLES.includes(member.role as UserRole)) return json(env, request, { error: "invalid_members" }, 400);
    if (member.id !== undefined && member.id !== null &&
        (typeof member.id !== "string" || member.id.length > MAX_TEAM_MEMBER_ID_LENGTH || hasUnsafeTextChars(member.id))) {
      return json(env, request, { error: "invalid_members" }, 400);
    }
    if (member.name !== undefined && member.name !== null &&
        (typeof member.name !== "string" || member.name.length > MAX_TEAM_MEMBER_NAME_LENGTH || hasUnsafeTextChars(member.name))) {
      return json(env, request, { error: "invalid_members" }, 400);
    }
    if (member.isActive !== undefined && typeof member.isActive !== "boolean") {
      return json(env, request, { error: "invalid_members" }, 400);
    }
    // addedEpochMs is echoed into the signed snapshot, so bound it to 13 digits like the other fields.
    if (member.addedEpochMs !== undefined && member.addedEpochMs !== null &&
        (typeof member.addedEpochMs !== "number" || !Number.isFinite(member.addedEpochMs) ||
         member.addedEpochMs < 0 || member.addedEpochMs > MAX_ADDED_EPOCH_MS)) {
      return json(env, request, { error: "invalid_members" }, 400);
    }
  }
  // One row per email: duplicate rows (e.g. admin as USER and ACCOUNT_ADMIN) would let the first
  // active match shadow the later role.
  const seenEmails = new Set<string>();
  for (const member of members) {
    const key = member.email.trim().toLowerCase();
    if (seenEmails.has(key)) return json(env, request, { error: "invalid_members" }, 400);
    seenEmails.add(key);
  }
  if (members.some((member) => member.role === "OWNER")) return json(env, request, { error: "owner_role_unassignable" }, 400);
  const registry = registryFor(env);
  const existingTeam = await registry.getTeam();
  const canonicalMembers = new Map(members.map((member) => [member.email.trim().toLowerCase(), member] as const));
  if (caller.role !== "OWNER") {
    // OWNER-allowlisted roster rows (and poisoned OWNER-role rows) must survive unchanged.
    const protectedOwners = existingTeam.filter(
      (member) => member.role === "OWNER" || registry.isOwner(member.email)
    );
    for (const ownerRow of protectedOwners) {
      const kept = canonicalMembers.get(ownerRow.email.trim().toLowerCase());
      if (!kept || kept.role !== ownerRow.role || (kept.isActive !== false) !== (ownerRow.isActive !== false)) {
        return json(env, request, { error: "owner_role_forbidden" }, 403);
      }
    }
  }
  if (!canManageBilling(caller.role)) {
    // MANAGER cannot create, edit, disable or remove ACCOUNT_ADMIN rows: the roster is replaced
    // wholesale, so every existing ACCOUNT_ADMIN must survive unchanged and no new one may appear.
    const existingAdmins = new Map<string, boolean>();
    for (const member of existingTeam) {
      if (member.role !== "ACCOUNT_ADMIN") continue;
      const key = member.email.trim().toLowerCase();
      existingAdmins.set(key, (existingAdmins.get(key) ?? false) || member.isActive !== false);
    }
    for (const member of members) {
      if (member.role !== "ACCOUNT_ADMIN") continue;
      const wasActive = existingAdmins.get(member.email.trim().toLowerCase());
      if (wasActive === undefined || wasActive !== (member.isActive !== false)) {
        return json(env, request, { error: "admin_role_forbidden" }, 403);
      }
    }
    for (const [adminEmail, wasActive] of existingAdmins) {
      const kept = canonicalMembers.get(adminEmail);
      if (!kept || kept.role !== "ACCOUNT_ADMIN" || (wasActive && kept.isActive === false)) {
        return json(env, request, { error: "admin_role_forbidden" }, 403);
      }
    }
  }

  try {
    await registry.setTeam(members);
  } catch (error) {
    // Only registry validation errors are client errors; KV/storage failures must surface as 500.
    const message = error instanceof Error ? error.message : "";
    if (TEAM_VALIDATION_ERRORS.has(message)) {
      const passthrough = message === "owner_role_unassignable" || message === "team_too_large";
      return json(env, request, { error: passthrough ? message : "invalid_members" }, 400);
    }
    throw error;
  }

  const claims = await registry.claimsFor(
    { email: caller.email, subject: caller.sub, name: caller.name },
    ttlSeconds(env),
    null,
    { authTime: caller.authTime, sessionVersion: caller.sessionVersion }
  );
  return json(env, request, { ok: true, count: members.length, snapshot: await issueSnapshot(claims, env) });
}

function storedStatusEntitled(status: EntitlementClaim["paymentStatus"]): boolean {
  return status === "ACTIVE" || status === "GRACE_PERIOD";
}

/**
 * The one in-force predicate for a recurring tier, used by every Play write path: an entitled
 * status with either no Play expiry (admin-granted tier) or an expiry still in the future.
 */
function recurringInForce(entitlement: EntitlementClaim): boolean {
  return isRecurringTier(entitlement.tier) &&
    storedStatusEntitled(entitlement.paymentStatus) &&
    (entitlement.expiresAtMs === undefined || entitlement.expiresAtMs > Date.now());
}

async function sha256Hex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest)).map((byte) => byte.toString(16).padStart(2, "0")).join("");
}

interface PurchaseTokenBinding {
  email: string;
  /** Null for legacy bare-email bindings written before productId was recorded. */
  productId: string | null;
}

/** Parses a stored token binding; malformed JSON fails closed as an unowned binding. */
function parsePurchaseBinding(raw: string | null): PurchaseTokenBinding | null {
  if (raw === null) return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  if (trimmed.startsWith("{")) {
    try {
      const parsed = JSON.parse(trimmed) as { email?: unknown; productId?: unknown };
      const email = typeof parsed.email === "string" ? parsed.email.trim().toLowerCase() : "";
      const productId = typeof parsed.productId === "string" && parsed.productId.trim() ? parsed.productId.trim() : null;
      return { email, productId };
    } catch {
      // Treat an unreadable record as bound to someone else instead of releasing it.
      return { email: "", productId: null };
    }
  }
  // Legacy bindings stored the bare email string; the bound product is unknown.
  return { email: trimmed.toLowerCase(), productId: null };
}

function serializePurchaseBinding(email: string, productId: string): string {
  return JSON.stringify({ email, productId });
}

/**
 * Stores a token binding plus its per-account alias, so account deletion can find every binding
 * by listing the small `purchase_token_by_email:<emailHash>:` prefix instead of scanning values.
 */
async function putPurchaseBinding(env: Env, email: string, tokenHash: string, productId: string): Promise<void> {
  await env.AUTH_REGISTRY.put(`purchase_token:${tokenHash}`, serializePurchaseBinding(email, productId));
  const emailHash = await sha256Hex(email.trim().toLowerCase());
  await env.AUTH_REGISTRY.put(`${BINDING_INDEX_PREFIX}${emailHash}:${tokenHash}`, productId);
}

/** Rejects a token bound to another account (403 replay). */
function replayRejection(env: Env, request: Request, raw: string | null, callerEmail: string): Response | null {
  const binding = parsePurchaseBinding(raw);
  if (!binding) return null;
  if (binding.email !== callerEmail) {
    return json(env, request, { error: "purchase_token_replay", message: "Purchase token already bound to another account" }, 403);
  }
  return null;
}

/**
 * Rejects a token bound to a different product (402 product_mismatch) so a subscription token can
 * never be replayed as the AD_FREE product (Play 404s on the wrong product and used to clear
 * lifetime ownership). A legacy bare-email binding has an unknown product and passes this check.
 */
function productBindingRejection(
  env: Env,
  request: Request,
  binding: PurchaseTokenBinding | null,
  productId: string
): Response | null {
  if (!binding || binding.productId === null || binding.productId === productId) return null;
  return json(env, request, {
    error: "purchase_not_entitled",
    code: "product_mismatch",
    reason: "Purchase token is bound to a different product",
  }, 402);
}

async function verifyPurchase(request: Request, env: Env): Promise<Response> {
  const caller = await requireSnapshot(request, env);
  const callerEmail = caller.email.trim().toLowerCase();
  const body = await readBody(request);
  const purchaseToken = stringField(body, "purchaseToken");
  const productId = stringField(body, "productId");
  // Cap Play verification per account before any Google call is made, but after body validation
  // so malformed requests (400) do not burn the caller's quota.
  const limited = await enforceRateLimit(
    env,
    request,
    "purchase_verify_rate",
    callerEmail,
    purchaseVerifyRateLimitConfig(env)
  );
  if (limited) return limited;

  const tokenHash = await sha256Hex(purchaseToken);
  const bindingKey = `purchase_token:${tokenHash}`;
  const preBindingReject = replayRejection(
    env,
    request,
    await env.AUTH_REGISTRY.get(bindingKey, { cacheTtl: KV_MIN_CACHE_TTL_SECONDS }),
    callerEmail
  );
  if (preBindingReject) return preBindingReject;

  // Android sets Play's obfuscatedAccountId to sha256Hex(lowercased email).
  const accountId = await sha256Hex(callerEmail);
  let result: PurchaseVerification;
  try {
    result = await verifyPlayPurchase(env.GOOGLE_SERVICE_ACCOUNT_JSON, env.ANDROID_PACKAGE, purchaseToken, productId, accountId);
  } catch (error) {
    // Anything thrown here (unusable private key, Google OAuth token failure, Play 401/403/5xx
    // after the token retry, network error) is us failing to reach a verdict, not a purchase
    // verdict: report 503 and touch neither the binding nor the stored entitlement.
    console.error("Play purchase verification failed", error);
    return json(env, request, { error: "verification_unavailable", reason: "Play verification unavailable" }, 503);
  }

  // KV is eventually consistent: another account may have bound this token while Play was queried.
  const rawBindingAfterVerify = await env.AUTH_REGISTRY.get(bindingKey, { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
  const postReplayReject = replayRejection(env, request, rawBindingAfterVerify, callerEmail);
  if (postReplayReject) return postReplayReject;
  const bindingAfterVerify = parsePurchaseBinding(rawBindingAfterVerify);

  const registry = registryFor(env);
  if (!result.entitled || !result.tier) {
    // Misconfiguration/unknown SKU says nothing about the purchase: report 503 and keep the entitlement.
    if (!result.code || NON_DOWNGRADING_REASONS.has(result.reason ?? "")) {
      return json(env, request, { error: "verification_unavailable", reason: result.reason }, 503);
    }
    const productReject = productBindingRejection(env, request, bindingAfterVerify, productId);
    if (productReject) return productReject;
    const boundToCaller = bindingAfterVerify?.email === callerEmail;
    let keptInForce = false;
    if (boundToCaller && DOWNGRADING_CODES.has(result.code)) {
      // Re-verifying a lapsed/cancelled purchase revokes paid access instead of leaving stale Pro,
      // but a recurring tier that is still in force (future expiry, or an admin-granted tier with
      // no expiry at all) stays entitled (Play can report a not-entitled state transiently) and is
      // left for the expiry check to settle.
      const existing = await registry.entitlementFor(callerEmail);
      const inForce = recurringInForce(existing);
      if (productId === AD_FREE_PRODUCT_ID && bindingAfterVerify?.productId !== AD_FREE_PRODUCT_ID) {
        // Legacy binding recorded no product: never revoke lifetime ownership from a verdict that
        // cannot prove the token belongs to the AD_FREE product (a subscription token sent with
        // the AD_FREE productId 404s and used to clear hasAdFree).
        return json(env, request, {
          error: "purchase_not_entitled",
          code: "product_mismatch",
          reason: "Purchase token binding does not identify the AD_FREE product",
        }, 402);
      }
      if (productId === AD_FREE_PRODUCT_ID && ownsAdFree(existing)) {
        // A refunded/revoked lifetime AD_FREE purchase removes lifetime ownership so ad-free is
        // revocable. A recurring tier still in force survives with only the marker removed;
        // otherwise the account falls back to FREE. Seats come from the stored record.
        const revoked = inForce
          ? {
              tier: existing.tier,
              paymentStatus: existing.paymentStatus,
              seats: existing.seats,
              expiresAtMs: existing.expiresAtMs,
            }
          : { tier: "FREE" as const, paymentStatus: "CANCELLED" as const, seats: existing.seats };
        await registry.setEntitlement(callerEmail, revoked, "play_store");
      } else if (isRecurringTier(existing.tier) && storedStatusEntitled(existing.paymentStatus) && !inForce) {
        // A lapsed (expired) Pro/Enterprise downgrades; a still-owned lifetime AD_FREE survives the
        // lapse. An admin-granted recurring tier without an expiry is in force and never lands here.
        // Seats come from the stored record, not the (up to a TTL old) caller snapshot.
        const downgrade = ownsAdFree(existing)
          ? { tier: "AD_FREE" as const, paymentStatus: "ACTIVE" as const, seats: existing.seats, hasAdFree: true }
          : { tier: "FREE" as const, paymentStatus: "CANCELLED" as const, seats: existing.seats };
        await registry.setEntitlement(callerEmail, downgrade, "play_store");
      } else {
        // Nothing was written: an in-force recurring tier is kept. Returning 402 here would make
        // the client roll its grant back, so report 200 kept with a fresh snapshot instead.
        keptInForce = inForce;
      }
    }
    if (keptInForce) {
      await putPurchaseBinding(env, callerEmail, tokenHash, productId);
      const claims = await registry.claimsFor(
        { email: caller.email, subject: caller.sub, name: caller.name },
        ttlSeconds(env),
        null,
        { authTime: caller.authTime, sessionVersion: caller.sessionVersion }
      );
      return json(env, request, { ok: true, kept: true, snapshot: await issueSnapshot(claims, env), tier: claims.tier });
    }
    return json(env, request, { error: "purchase_not_entitled", code: result.code, reason: result.reason }, 402);
  }

  const entitledProductReject = productBindingRejection(env, request, bindingAfterVerify, productId);
  if (entitledProductReject) return entitledProductReject;
  const existingEntitlement = await registry.entitlementFor(callerEmail);
  const blocksOverwrite = result.tier === "AD_FREE" && recurringInForce(existingEntitlement);

  if (blocksOverwrite) {
    // Lifetime AD_FREE bought while a recurring tier is in force only records the marker: the
    // active Pro/Enterprise tier, status, seats and expiry stay as they are.
    await registry.setEntitlement(callerEmail, { ...existingEntitlement, hasAdFree: true }, "play_store");
  } else {
    // Lifetime AD_FREE survives a later Pro subscription, so carry it forward on every grant.
    const hasAdFree = result.tier === "AD_FREE" || ownsAdFree(existingEntitlement);
    await registry.setEntitlement(
      callerEmail,
      {
        tier: result.tier,
        paymentStatus: result.paymentStatus ?? "ACTIVE",
        // Seats are the registry's: the snapshot's seats can be stale for up to a full TTL.
        seats: existingEntitlement.seats,
        expiresAtMs: result.expiresAtMs,
        hasAdFree: hasAdFree || undefined,
      },
      "play_store"
    );
  }
  await putPurchaseBinding(env, callerEmail, tokenHash, productId);

  const claims = await registry.claimsFor(
    { email: caller.email, subject: caller.sub, name: caller.name },
    ttlSeconds(env),
    null,
    { authTime: caller.authTime, sessionVersion: caller.sessionVersion }
  );
  return json(env, request, { ok: true, snapshot: await issueSnapshot(claims, env), tier: claims.tier });
}

/**
 * Deletes purchase-token bindings via the per-account index (`purchase_token_by_email:`), so
 * deletion only lists that small prefix and never reads binding values. Bindings written
 * before the index existed (no alias) are not swept; there are none expected in production.
 * Bounded: at most BINDING_INDEX_MAX_PAGES list pages x 1000 keys.
 */
async function deletePurchaseBindingsForEmail(env: Env, callerEmail: string): Promise<number> {
  const emailHash = await sha256Hex(callerEmail);
  const prefix = `${BINDING_INDEX_PREFIX}${emailHash}:`;
  let removed = 0;
  // Each pass lists from the start and deletes everything it sees, so a KV cursor can never
  // point past keys removed during pagination (bounded to MAX_PAGES x PAGE_SIZE keys).
  for (let page = 0; page < BINDING_INDEX_MAX_PAGES; page += 1) {
    const result = await env.AUTH_REGISTRY.list({ prefix, limit: BINDING_INDEX_PAGE_SIZE });
    if (result.keys.length === 0) break;
    for (const key of result.keys) {
      const tokenHash = key.name.slice(prefix.length);
      if (tokenHash) {
        await env.AUTH_REGISTRY.delete(`purchase_token:${tokenHash}`);
        removed += 1;
      }
      await env.AUTH_REGISTRY.delete(key.name);
    }
    if (result.list_complete) break;
  }
  return removed;
}

interface DeletionCounts {
  credential: boolean;
  role: boolean;
  entitlement: boolean;
  rosterMember: boolean;
  bindings: number;
}

/** One destructive sweep of the account's stored data; safe to repeat after a partial failure. */
async function deleteAccountData(env: Env, callerEmail: string): Promise<DeletionCounts> {
  const registry = registryFor(env);
  const credential = (await getCredential(env.AUTH_REGISTRY, callerEmail)) !== null;
  await deleteCredential(env.AUTH_REGISTRY, callerEmail);
  const role = await registry.deleteRoleEntry(callerEmail);
  const entitlement = await registry.deleteEntitlement(callerEmail);
  const rosterMember = await registry.removeFromTeam(callerEmail);
  const bindings = await deletePurchaseBindingsForEmail(env, callerEmail);
  // Login failure counters are account-scoped KV data too.
  await env.AUTH_REGISTRY.delete(`login_fail:${await sha256Hex(callerEmail)}`);
  return { credential, role, entitlement, rosterMember, bindings };
}

/**
 * Self-service account deletion (Google Play data-deletion requirement). Deletes only the data
 * keyed by the caller's verified snapshot email — never another account's — and writes a
 * monotonic tombstone BEFORE the sweeps so snapshots issued before the deletion are rejected on
 * every authenticated route immediately, even if a sweep fails mid-way.
 */
async function deleteAccount(request: Request, env: Env): Promise<Response> {
  // allowDeleted lets the repeat path apply its own tombstone/completion rules below; the
  // credential sessionVersion check in requireSnapshot still rejects rotated credentials.
  const caller = await requireSnapshot(request, env, 0, { allowDeleted: true });
  const callerEmail = caller.email.trim().toLowerCase();
  const limited = await enforceRateLimit(env, request, "account_delete_rate", callerEmail, authRateLimitConfig(env));
  if (limited) return limited;

  const emailHash = await sha256Hex(callerEmail);
  const now = Math.floor(Date.now() / 1000);
  const authTimeRaw = caller.authTime ?? caller.iat;
  const authTime = typeof authTimeRaw === "number" && Number.isFinite(authTimeRaw) ? Math.floor(authTimeRaw) : now;
  const existingTombstone = await readDeletionTombstone(env, callerEmail);

  if (existingTombstone !== null && authTime <= existingTombstone) {
    const completedAt = await readDeletionComplete(env, emailHash);
    if (completedAt === existingTombstone) {
      // Idempotent repeat from a pre-deletion snapshot: no account-state writes, and the
      // tombstone stays exactly as it was (a later fresh account is untouched).
      return json(env, request, { ok: true, deleted: { credential: false, role: false, entitlement: false, rosterMember: false, bindings: 0 } });
    }
    const pending = await readDeletionPending(env, emailHash);
    if (!pending || pending.deletedAt !== existingTombstone || pending.authTime !== authTime) {
      // No pending sweep owned by this exact snapshot: a fresh post-deletion sign-in re-created
      // the account (and cleared the pending marker), so never sweep its state. Idempotent no-op.
      return json(env, request, { ok: true, deleted: { credential: false, role: false, entitlement: false, rosterMember: false, bindings: 0 } });
    }
    // Same initiator retrying its own failed sweep: finish it under the same tombstone epoch.
    const deleted = await deleteAccountData(env, callerEmail);
    await writeDeletionComplete(env, emailHash, existingTombstone);
    await clearDeletionPending(env, emailHash);
    return json(env, request, { ok: true, deleted });
  }

  // Pending marker written BEFORE the tombstone: if the pending write fails no tombstone was
  // written either, so a retry still takes this normal path and deletes the data (a tombstone
  // without a pending marker would make every retry look like an unrelated repeat no-op). The
  // tombstone is monotonic: >= now, strictly past any earlier tombstone, and >= this caller's
  // authTime so the snapshot that triggered the deletion is invalidated too.
  const nextTombstone = nextTombstoneEpoch(now, existingTombstone, authTime);
  await writeDeletionPending(env, emailHash, { deletedAt: nextTombstone, authTime });
  await writeDeletionTombstone(env, callerEmail, nextTombstone);
  const deleted = await deleteAccountData(env, callerEmail);
  await writeDeletionComplete(env, emailHash, nextTombstone);
  await clearDeletionPending(env, emailHash);
  return json(env, request, { ok: true, deleted });
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (request.method === "OPTIONS") return new Response(null, { status: 204, headers: responseHeaders(env, request) });

    try {
      const path = new URL(request.url).pathname;
      if (path === "/health" && request.method === "GET") {
        return json(env, request, { ok: true, service: "safetylog-auth", version: 1 });
      }
      if (path === "/v1/auth/exchange" && request.method === "POST") {
        const limited = await enforceAuthRateLimit(env, request, "exchange");
        if (limited) return limited;
        return await exchange(request, env);
      }
      if (path === "/v1/auth/email" && request.method === "POST") {
        const limited = await enforceAuthRateLimit(env, request, "email");
        if (limited) return limited;
        return await emailSignIn(request, env);
      }
      if (path === "/v1/admin/credential" && request.method === "POST") return await setCredentialForOwner(request, env);
      if (path === "/v1/admin/credential" && request.method === "DELETE") return await removeCredentialForOwner(request, env);
      if (path === "/v1/auth/refresh" && request.method === "POST") return await refresh(request, env);
      if (path === "/v1/me" && request.method === "GET") return await me(request, env);
      if (path === "/v1/admin/role" && request.method === "POST") return await setRole(request, env);
      if (path === "/v1/admin/entitlement" && request.method === "POST") return await setEntitlement(request, env);
      if (path === "/v1/admin/team" && request.method === "PUT") return await setTeam(request, env);
      if (path === "/v1/purchases/verify" && request.method === "POST") return await verifyPurchase(request, env);
      // Self-service account deletion: DELETE /v1/account (POST /v1/account/delete alias for clients).
      if (path === "/v1/account" && request.method === "DELETE") return await deleteAccount(request, env);
      if (path === "/v1/account/delete" && request.method === "POST") return await deleteAccount(request, env);
      return json(env, request, { error: "not_found" }, 404);
    } catch (error) {
      if (error instanceof UnauthorizedError) {
        if (error.message === "account_deleted") {
          return json(env, request, { error: "account_deleted", message: "Account was deleted" }, 401);
        }
        return json(env, request, { error: "unauthorized", message: error.message }, 401);
      }
      if (error instanceof UnavailableError) {
        return json(env, request, { error: "verification_unavailable", reason: "Google identity verification unavailable" }, 503);
      }
      if (error instanceof BadRequestError) return json(env, request, { error: "bad_request", message: error.message }, 400);
      if (error instanceof Error && error.message.startsWith("Missing or invalid") === true) {
        return json(env, request, { error: "bad_request", message: error.message }, 400);
      }
      if (error instanceof Error && error.message === "Invalid JSON body") return json(env, request, { error: "bad_request" }, 400);
      console.error("Unhandled auth worker error", error);
      return json(env, request, { error: "internal_error" }, 500);
    }
  },
};
