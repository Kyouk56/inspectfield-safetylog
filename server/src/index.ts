import { UnauthorizedError, verifyGoogleIdToken } from "./google";
import { burnPasswordVerification, deleteCredential, getCredential, setCredential, updateCredentialRole, verifyPassword } from "./credentials";
import { Registry } from "./registry";
import { readSnapshot, issueSnapshot } from "./snapshot";
import {
  canManageBilling,
  canManageTeam,
  EntitlementClaim,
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
// Sized so a max roster (500 members at the field caps below) fits even when every field holds
// 3-byte UTF-8 characters: the tested CJK roster is ~976 KiB and the worst case with every bounded
// field (longest role, 13-digit addedEpochMs) is ~998 KiB, so 1 MiB still leaves headroom.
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
 * Best-effort fixed-window limiter. Workers KV is eventually consistent and per-colo, so for the
 * unauthenticated auth routes this only slows brute force; a Cloudflare WAF rate-limit rule in
 * front of the Worker is the real control. The purchase-verify scope keys on the caller's email
 * hash so a signed-in account cannot hammer Play from rotating IPs.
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
  const raw = await env.AUTH_REGISTRY.get(key);
  const current = Number(raw ?? "0");
  const count = Number.isFinite(current) && current > 0 ? Math.floor(current) : 0;
  if (count >= max) {
    const retryAfter = Math.max(1, windowSeconds - (nowSeconds % windowSeconds));
    const limited = json(env, request, { error: "rate_limited" }, 429);
    limited.headers.set("Retry-After", String(retryAfter));
    return limited;
  }
  await env.AUTH_REGISTRY.put(key, String(count + 1), { expirationTtl: Math.max(60, windowSeconds) });
  return null;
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
  allowExpiredGraceSeconds = 0
): Promise<SnapshotPayload> {
  const token = await bearer(request);
  if (!token) throw new UnauthorizedError("Missing bearer token");
  const payload = await readSnapshot(token, env, { expiredGraceSeconds: allowExpiredGraceSeconds });
  if (!payload) throw new UnauthorizedError("Invalid or expired authorization snapshot");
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
  const claims = await registryFor(env).claimsFor(identity, ttlSeconds(env));
  const snapshot = await issueSnapshot(claims, env);
  return json(env, request, { snapshot, expiresAt: claims.exp, email: claims.email, role: claims.role });
}

async function emailSignIn(request: Request, env: Env): Promise<Response> {
  const body = await readBody(request);
  const email = stringField(body, "email").toLowerCase();
  const password = stringField(body, "password");
  const registry = registryFor(env);
  const credential = await getCredential(env.AUTH_REGISTRY, email);
  if (!credential) {
    // Same PBKDF2 cost as a wrong password so unknown emails are not distinguishable.
    await burnPasswordVerification(password);
    throw new UnauthorizedError("Invalid inspector credentials");
  }
  if (!(await verifyPassword(credential, password))) {
    throw new UnauthorizedError("Invalid inspector credentials");
  }
  const overrideRole = (registry.isOwner(email) || (await registry.hasRoleEntry(email))) ? null : credential.role;
  const claims = await registry.claimsFor(
    { email, subject: `email:${email}`, name: null },
    ttlSeconds(env),
    overrideRole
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
  await deleteCredential(env.AUTH_REGISTRY, email);
  await registryFor(env).setRole(email, "USER", caller.email);
  return json(env, request, { ok: true, email });
}

async function refresh(request: Request, env: Env): Promise<Response> {
  // A signed snapshot is sufficient for refresh; it is re-checked against the
  // authoritative registry on every call. A short grace window lets an app that
  // was briefly offline recover without forcing the user to sign in again.
  const previous = await requireSnapshot(request, env, refreshGraceSeconds(env));
  if (previous.sub.startsWith("email:")) {
    // Inspector credentials can be revoked; a deleted login must not refresh.
    const email = previous.sub.slice("email:".length).trim().toLowerCase();
    const credential = email ? await getCredential(env.AUTH_REGISTRY, email) : null;
    if (!credential) throw new UnauthorizedError("Credential revoked");
  }
  const identity = { email: previous.email, subject: previous.sub, name: previous.name };
  const claims = await registryFor(env).claimsFor(identity, ttlSeconds(env));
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
    // addedEpochMs is echoed into the signed snapshot, so bound it to 13 digits like the other fields.
    if (member.addedEpochMs !== undefined && member.addedEpochMs !== null &&
        (typeof member.addedEpochMs !== "number" || !Number.isFinite(member.addedEpochMs) ||
         member.addedEpochMs < 0 || member.addedEpochMs > MAX_ADDED_EPOCH_MS)) {
      return json(env, request, { error: "invalid_members" }, 400);
    }
  }
  if (members.some((member) => member.role === "OWNER")) return json(env, request, { error: "owner_role_unassignable" }, 400);
  if (members.some((member) => member.role === "ACCOUNT_ADMIN") && !canManageBilling(caller.role)) {
    return json(env, request, { error: "admin_role_forbidden" }, 403);
  }

  const registry = registryFor(env);
  try {
    await registry.setTeam(members);
  } catch (error) {
    // Only registry validation errors are client errors; KV/storage failures must surface as 500.
    const message = error instanceof Error ? error.message : "";
    if (TEAM_VALIDATION_ERRORS.has(message)) {
      return json(env, request, { error: message === "owner_role_unassignable" ? message : "invalid_members" }, 400);
    }
    throw error;
  }

  const claims = await registry.claimsFor(
    { email: caller.email, subject: caller.sub, name: caller.name },
    ttlSeconds(env)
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
  const existingBinding = await env.AUTH_REGISTRY.get(bindingKey);
  if (existingBinding && existingBinding.trim().toLowerCase() !== callerEmail) {
    return json(env, request, { error: "purchase_token_replay", message: "Purchase token already bound to another account" }, 403);
  }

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
  const bindingAfterVerify = await env.AUTH_REGISTRY.get(bindingKey);
  if (bindingAfterVerify && bindingAfterVerify.trim().toLowerCase() !== callerEmail) {
    return json(env, request, { error: "purchase_token_replay", message: "Purchase token already bound to another account" }, 403);
  }

  const registry = registryFor(env);
  if (!result.entitled || !result.tier) {
    // Misconfiguration/unknown SKU says nothing about the purchase: report 503 and keep the entitlement.
    if (!result.code || NON_DOWNGRADING_REASONS.has(result.reason ?? "")) {
      return json(env, request, { error: "verification_unavailable", reason: result.reason }, 503);
    }
    const boundToCaller = (bindingAfterVerify ?? "").trim().toLowerCase() === callerEmail;
    let keptInForce = false;
    if (boundToCaller && DOWNGRADING_CODES.has(result.code)) {
      // Re-verifying a lapsed/cancelled purchase revokes paid access instead of leaving stale Pro,
      // but a recurring tier that is still in force (future expiry, or an admin-granted tier with
      // no expiry at all) stays entitled (Play can report a not-entitled state transiently) and is
      // left for the expiry check to settle.
      const existing = await registry.entitlementFor(callerEmail);
      const inForce = recurringInForce(existing);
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
      await env.AUTH_REGISTRY.put(bindingKey, callerEmail);
      const claims = await registry.claimsFor(
        { email: caller.email, subject: caller.sub, name: caller.name },
        ttlSeconds(env)
      );
      return json(env, request, { ok: true, kept: true, snapshot: await issueSnapshot(claims, env), tier: claims.tier });
    }
    return json(env, request, { error: "purchase_not_entitled", code: result.code, reason: result.reason }, 402);
  }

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
  await env.AUTH_REGISTRY.put(bindingKey, callerEmail);

  const claims = await registry.claimsFor(
    { email: caller.email, subject: caller.sub, name: caller.name },
    ttlSeconds(env)
  );
  return json(env, request, { ok: true, snapshot: await issueSnapshot(claims, env), tier: claims.tier });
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
      return json(env, request, { error: "not_found" }, 404);
    } catch (error) {
      if (error instanceof UnauthorizedError) return json(env, request, { error: "unauthorized", message: error.message }, 401);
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
