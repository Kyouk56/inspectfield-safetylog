import { test } from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync } from "node:crypto";
import worker, { Env, authRateLimitConfig, markerTtlSeconds, maxSessionSeconds, purchaseVerifyRateLimitConfig, refreshGraceSeconds, ttlSeconds } from "../src/index";
import { deleteCredential, getCredential, setCredential } from "../src/credentials";
import { issueSnapshot, readSnapshot } from "../src/snapshot";
import { EntitlementClaim, SnapshotPayload } from "../src/types";
import { Registry } from "../src/registry";
import { resetGoogleJwksCache } from "../src/google";
import { resetPlayAccessTokenCache } from "../src/play";
import { bytesToBase64Url, encodeJsonSegment, utf8 } from "../src/base64";

function fakeKv(): KVNamespace {
  const store = new Map<string, string>();
  return {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => { store.delete(key); },
    list: async (options?: { prefix?: string | null; limit?: number; cursor?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const all = [...store.keys()].filter((key) => key.startsWith(prefix)).sort();
      const start = options?.cursor ? Number(options.cursor) : 0;
      const limit = options?.limit ?? 1000;
      const page = all.slice(start, start + limit);
      const next = start + page.length;
      const keys = page.map((name) => ({ name }));
      if (next < all.length) return { list_complete: false, keys, cursor: String(next), cacheStatus: null };
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
}

function makeEnv(kv: KVNamespace = fakeKv(), ownerEmails = "owner@example.com"): Env {
  const pair = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    publicKeyEncoding: { type: "spki", format: "pem" },
    privateKeyEncoding: { type: "pkcs8", format: "pem" },
  });
  const strip = (pem: string) => pem.replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  return {
    AUTH_REGISTRY: kv,
    WEB_CLIENT_ID: "web-client-id",
    ANDROID_PACKAGE: "com.safetylog.inspection.app",
    OWNER_EMAILS: ownerEmails,
    SNAPSHOT_TTL_SECONDS: "900",
    SIGNING_KEY_PKCS8_BASE64: strip(pair.privateKey),
    SIGNING_KEY_SPKI_BASE64: strip(pair.publicKey),
  };
}

function claims(overrides: Partial<SnapshotPayload> = {}): SnapshotPayload {
  const now = Math.floor(Date.now() / 1000);
  return {
    v: 1,
    sub: "sub-1",
    email: "owner@example.com",
    name: "Owner",
    role: "OWNER",
    tier: "ENTERPRISE",
    effectiveTier: "ENTERPRISE",
    paymentStatus: "ACTIVE",
    seats: 5,
    team: [],
    iat: now,
    exp: now + 900,
    jti: "jti-1",
    ...overrides,
  };
}

async function req(
  env: Env,
  path: string,
  method = "GET",
  body?: unknown,
  token?: string,
  extraHeaders: Record<string, string> = {}
): Promise<Response> {
  const headers: Record<string, string> = { ...extraHeaders };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  if (token) headers["Authorization"] = `Bearer ${token}`;
  return worker.fetch(
    new Request(`https://auth.example.com${path}`, {
      method,
      headers,
      body: typeof body === "string" ? body : body !== undefined ? JSON.stringify(body) : undefined,
    }),
    env
  );
}

test("CORS OPTIONS preflight returns 204 with DELETE allowed", async () => {
  const res = await req(makeEnv(), "/v1/admin/credential", "OPTIONS");
  assert.equal(res.status, 204);
  const methods = res.headers.get("Access-Control-Allow-Methods") ?? "";
  assert.match(methods, /\bDELETE\b/);
  assert.match(methods, /\bPUT\b/);
});

test("/health returns 200 and unknown route returns 404", async () => {
  const env = makeEnv();
  const health = await req(env, "/health", "GET");
  assert.equal(health.status, 200);
  assert.deepEqual(await health.json(), { ok: true, service: "safetylog-auth", version: 1 });

  const notFound = await req(env, "/v1/nope", "GET");
  assert.equal(notFound.status, 404);
});

test("malformed JSON returns 400 and unexpected internal error returns 500 without leaking message", async () => {
  const env = makeEnv();
  const bad = await req(env, "/v1/auth/email", "POST", "{bad json");
  assert.equal(bad.status, 400);

  const failingKv = {
    get: async () => { throw new Error("secret-internal-kv-failure"); },
    put: async () => {},
    delete: async () => {},
  } as unknown as KVNamespace;
  const errEnv = makeEnv(failingKv);
  const errRes = await req(errEnv, "/v1/auth/email", "POST", { email: "a@b.com", password: "password1234" });
  assert.equal(errRes.status, 500);
  const payload = await errRes.json() as Record<string, unknown>;
  assert.equal(payload.error, "internal_error");
  assert.equal(JSON.stringify(payload).includes("secret-internal-kv-failure"), false);
});

test("/v1/auth/email preserves password whitespace and rejects wrong password", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv);
  await setCredential(kv, "tech@example.com", "  spaced pass  ", "MANAGER");

  const okRes = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "  spaced pass  " });
  assert.equal(okRes.status, 200);
  const okBody = await okRes.json() as { snapshot: string; role: string };
  assert.equal(okBody.role, "MANAGER");
  assert.ok(await readSnapshot(okBody.snapshot, env));

  const trimmedRes = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "spaced pass" });
  assert.equal(trimmedRes.status, 401);
});

test("/v1/admin/credential validates owner, password length, role, and supports DELETE", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerToken = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const userToken = await issueSnapshot(claims({ email: "user@example.com", role: "USER" }), env);

  const nonOwner = await req(env, "/v1/admin/credential", "POST", { email: "a@b.com", password: "password1234", role: "USER" }, userToken);
  assert.equal(nonOwner.status, 403);

  const shortPw = await req(env, "/v1/admin/credential", "POST", { email: "a@b.com", password: "short", role: "USER" }, ownerToken);
  assert.equal(shortPw.status, 400);

  const ownerRole = await req(env, "/v1/admin/credential", "POST", { email: "a@b.com", password: "password1234", role: "OWNER" }, ownerToken);
  assert.equal(ownerRole.status, 400);

  const created = await req(env, "/v1/admin/credential", "POST", { email: "a@b.com", password: "password1234", role: "MANAGER" }, ownerToken);
  assert.equal(created.status, 200);

  const deleted = await req(env, "/v1/admin/credential", "DELETE", { email: "a@b.com" }, ownerToken);
  assert.equal(deleted.status, 200);

  const afterDelete = await req(env, "/v1/auth/email", "POST", { email: "a@b.com", password: "password1234" });
  assert.equal(afterDelete.status, 401);
});

test("/v1/admin/role syncs credential role and /v1/admin/entitlement validates seat bounds", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerToken = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);

  await req(env, "/v1/admin/credential", "POST", { email: "tech@example.com", password: "password1234", role: "USER" }, ownerToken);
  const roleRes = await req(env, "/v1/admin/role", "POST", { email: "tech@example.com", role: "MANAGER" }, ownerToken);
  assert.equal(roleRes.status, 200);

  const signInRes = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" });
  assert.equal(signInRes.status, 200);
  const signInBody = await signInRes.json() as { role: string };
  assert.equal(signInBody.role, "MANAGER");

  const zeroSeats = await req(env, "/v1/admin/entitlement", "POST", { email: "tech@example.com", tier: "ENTERPRISE", seats: 0 }, ownerToken);
  assert.equal(zeroSeats.status, 400);
  const hugeSeats = await req(env, "/v1/admin/entitlement", "POST", { email: "tech@example.com", tier: "ENTERPRISE", seats: 100001 }, ownerToken);
  assert.equal(hugeSeats.status, 400);
});

test("/v1/admin/team returns updated snapshot and rejects malformed members", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerToken = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);

  const badMember = await req(env, "/v1/admin/team", "PUT", { members: [null] }, ownerToken);
  assert.equal(badMember.status, 400);

  const okTeam = await req(env, "/v1/admin/team", "PUT", {
    members: [{ id: "m1", email: "member@example.com", name: "Member", role: "USER", isActive: true, addedEpochMs: 1000 }],
  }, ownerToken);
  assert.equal(okTeam.status, 200);
  const body = await okTeam.json() as { ok: boolean; count: number; snapshot: string };
  assert.equal(body.ok, true);
  assert.equal(body.count, 1);
  const verified = await readSnapshot(body.snapshot, env);
  assert.equal(verified?.team.length, 1);
  assert.equal(verified?.team[0]?.addedEpochMs, 1000);
});

test("/v1/admin/team returns 500 on a registry storage failure but still 400 on invalid members", async () => {
  const base = new Map<string, string>();
  const failingKv = {
    get: async (key: string) => base.get(key) ?? null,
    put: async (key: string, value: string) => {
      if (key.startsWith("team:")) throw new Error("secret-kv-outage");
      base.set(key, value);
    },
    delete: async (key: string) => { base.delete(key); },
  } as unknown as KVNamespace;
  const env = makeEnv(failingKv, "owner@example.com");
  const ownerToken = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);

  const invalid = await req(env, "/v1/admin/team", "PUT", { members: [null] }, ownerToken);
  assert.equal(invalid.status, 400);
  assert.deepEqual(await invalid.json(), { error: "invalid_members" });

  const failed = await req(env, "/v1/admin/team", "PUT", {
    members: [{ id: "m1", email: "member@example.com", name: "Member", role: "USER", isActive: true }],
  }, ownerToken);
  assert.equal(failed.status, 500);
  const payload = await failed.json() as Record<string, unknown>;
  assert.equal(payload.error, "internal_error");
  assert.equal(JSON.stringify(payload).includes("secret-kv-outage"), false);
});

test("/v1/admin/team rejects control characters and lone surrogates in member fields", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerToken = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const base = { id: "m1", email: "member@example.com", name: "Member", role: "USER", isActive: true };
  const put = (member: Record<string, unknown>) => req(env, "/v1/admin/team", "PUT", { members: [member] }, ownerToken);

  for (const member of [
    { ...base, id: "m\u0000" },
    { ...base, name: "tab\tname" },
    { ...base, email: "del\u007f@example.com" },
    { ...base, name: "lone \ud800 high" },
    { ...base, name: "lone \udc00 low" },
    { ...base, id: "new\nline" },
  ]) {
    const res = await put(member);
    assert.equal(res.status, 400, JSON.stringify(member));
    assert.deepEqual(await res.json(), { error: "invalid_members" });
  }
  // A valid surrogate pair (emoji) is still accepted.
  assert.equal((await put({ ...base, name: "Member \u{1F9EF}" })).status, 200);
});

test("/v1/purchases/verify blocks cross-account replay and protects active Pro from AD_FREE overwrite", async () => {
  const kv = fakeKv();
  const pair = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    privateKeyEncoding: { type: "pkcs8", format: "pem" },
    publicKeyEncoding: { type: "spki", format: "pem" },
  });
  const env: Env = {
    ...makeEnv(kv, "owner@example.com"),
    GOOGLE_SERVICE_ACCOUNT_JSON: JSON.stringify({ client_email: "svc@example.com", private_key: pair.privateKey }),
  };

  const userAToken = await issueSnapshot(claims({ email: "usera@example.com", role: "USER", tier: "INDIVIDUAL_PRO" }), env);
  const userBToken = await issueSnapshot(claims({ email: "userb@example.com", role: "USER", tier: "FREE" }), env);

  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    const url = String(input);
    if (url.includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify({
      purchaseState: 0,
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    }), { status: 200 });
  }) as typeof fetch;

  try {
    const first = await req(env, "/v1/purchases/verify", "POST", { purchaseToken: "shared-tok", productId: "safetylog_pro_monthly_99" }, userAToken);
    assert.equal(first.status, 200);

    const replay = await req(env, "/v1/purchases/verify", "POST", { purchaseToken: "shared-tok", productId: "safetylog_pro_monthly_99" }, userBToken);
    assert.equal(replay.status, 403);

    const adFree = await req(env, "/v1/purchases/verify", "POST", { purchaseToken: "adfree-tok", productId: "safetylog_adfree_299" }, userAToken);
    assert.equal(adFree.status, 200);
    const adFreeBody = await adFree.json() as { tier: string };
    assert.equal(adFreeBody.tier, "INDIVIDUAL_PRO");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

function serviceAccountJson(): string {
  const pair = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    privateKeyEncoding: { type: "pkcs8", format: "pem" },
    publicKeyEncoding: { type: "spki", format: "pem" },
  });
  return JSON.stringify({ client_email: "svc@example.com", private_key: pair.privateKey });
}

/** Mocks Google's JWKS endpoint and can sign ID tokens with the matching test key. */
async function googleExchangeFixture(): Promise<{
  sign: (claims: Record<string, unknown>) => Promise<string>;
  restore: () => void;
}> {
  const pair = await crypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  ) as CryptoKeyPair;
  const jwk = await crypto.subtle.exportKey("jwk", pair.publicKey) as unknown as Record<string, unknown>;
  jwk.kid = "kid-exchange";
  jwk.alg = "RS256";
  jwk.use = "sig";
  const header = { alg: "RS256", kid: "kid-exchange", typ: "JWT" };
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("googleapis.com/oauth2/v3/certs")) {
      return new Response(JSON.stringify({ keys: [jwk] }), { status: 200, headers: { "Cache-Control": "max-age=600" } });
    }
    throw new Error(`unexpected fetch ${String(input)}`);
  }) as typeof fetch;
  return {
    sign: async (claims: Record<string, unknown>) => {
      const signingInput = `${encodeJsonSegment(header)}.${encodeJsonSegment(claims)}`;
      const signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", pair.privateKey, utf8(signingInput));
      return `${signingInput}.${bytesToBase64Url(new Uint8Array(signature))}`;
    },
    restore: () => { globalThis.fetch = originalFetch; },
  };
}

test("/v1/me returns decoded authoritative claims and rejects anonymous callers", async () => {
  const env = makeEnv();
  const token = await issueSnapshot(claims({
    email: "insp@example.com", role: "MANAGER", tier: "AD_FREE", effectiveTier: "AD_FREE",
  }), env);
  const res = await req(env, "/v1/me", "GET", undefined, token);
  assert.equal(res.status, 200);
  const body = await res.json() as Record<string, unknown>;
  assert.equal(body.email, "insp@example.com");
  assert.equal(body.role, "MANAGER");
  assert.equal(body.tier, "AD_FREE");
  assert.equal(body.effectiveTier, "AD_FREE");
  assert.equal(body.paymentStatus, "ACTIVE");
  assert.equal(body.seats, 5);
  assert.equal(res.headers.get("Cache-Control"), "no-store");

  assert.equal((await req(env, "/v1/me", "GET")).status, 401);
});

test("/v1/auth/exchange requires a nonce and accepts the raw value or its SHA-256 hash", async () => {
  const env = makeEnv(fakeKv(), "owner@example.com");
  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  const nonce = "nonce-for-exchange";
  const baseClaims = {
    iss: "https://accounts.google.com",
    aud: "web-client-id",
    sub: "google-sub-9",
    email: "owner@example.com",
    email_verified: true,
    iat: now - 5,
    exp: now + 600,
  };
  try {
    const missing = await req(env, "/v1/auth/exchange", "POST", { idToken: await fixture.sign({ ...baseClaims, nonce }) });
    assert.equal(missing.status, 400);
    assert.deepEqual(await missing.json(), { error: "bad_request", message: "Missing or invalid 'nonce'" });

    const blank = await req(env, "/v1/auth/exchange", "POST", { idToken: await fixture.sign({ ...baseClaims, nonce }), nonce: "   " });
    assert.equal(blank.status, 400);

    const mismatch = await req(env, "/v1/auth/exchange", "POST", { idToken: await fixture.sign({ ...baseClaims, nonce: "different-nonce" }), nonce });
    assert.equal(mismatch.status, 401);

    const rawMatch = await req(env, "/v1/auth/exchange", "POST", { idToken: await fixture.sign({ ...baseClaims, nonce }), nonce });
    assert.equal(rawMatch.status, 200);
    const body = await rawMatch.json() as { snapshot: string; role: string; email: string };
    assert.equal(body.role, "OWNER");
    assert.equal(body.email, "owner@example.com");
    assert.ok(await readSnapshot(body.snapshot, env));

    const digest = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(nonce))))
      .map((b) => b.toString(16).padStart(2, "0")).join("");
    const hashed = await req(env, "/v1/auth/exchange", "POST", { idToken: await fixture.sign({ ...baseClaims, nonce: digest }), nonce });
    assert.equal(hashed.status, 200);
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }
});

test("/v1/auth/refresh rejects a revoked inspector credential but keeps Google sessions", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  await setCredential(kv, "tech@example.com", "password1234", "MANAGER");
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" });
  assert.equal(signIn.status, 200);
  const { snapshot } = await signIn.json() as { snapshot: string };

  const before = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot);
  assert.equal(before.status, 200);

  await deleteCredential(kv, "tech@example.com");
  const after = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot);
  assert.equal(after.status, 401);
  const afterBody = await after.json() as { error: string; message: string };
  assert.equal(afterBody.error, "unauthorized");
  assert.match(afterBody.message, /Credential revoked/i);

  const googleToken = await issueSnapshot(claims({ sub: "google-123", email: "owner@example.com", role: "OWNER" }), env);
  const googleRefresh = await req(env, "/v1/auth/refresh", "POST", undefined, googleToken);
  assert.equal(googleRefresh.status, 200);
});

test("/v1/auth/refresh accepts snapshots inside the grace window and rejects older ones", async () => {
  const env = makeEnv();
  const now = Math.floor(Date.now() / 1000);

  const withinDefault = await issueSnapshot(claims({ sub: "google-1", exp: now - 3600 }), env);
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, withinDefault)).status, 200);

  const pastDefault = await issueSnapshot(claims({ sub: "google-1", exp: now - 86400 - 120 }), env);
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, pastDefault)).status, 401);

  const shortGrace: Env = { ...makeEnv(), REFRESH_GRACE_SECONDS: "60" };
  const withinShort = await issueSnapshot(claims({ sub: "google-1", exp: Math.floor(Date.now() / 1000) - 30 }), shortGrace);
  assert.equal((await req(shortGrace, "/v1/auth/refresh", "POST", undefined, withinShort)).status, 200);
  const pastShort = await issueSnapshot(claims({ sub: "google-1", exp: Math.floor(Date.now() / 1000) - 120 }), shortGrace);
  assert.equal((await req(shortGrace, "/v1/auth/refresh", "POST", undefined, pastShort)).status, 401);
});

test("ALLOWED_ORIGINS echoes only allowlisted origins and defaults to wildcard", async () => {
  const wildcard = makeEnv();
  const defaultHealth = await req(wildcard, "/health", "GET", undefined, undefined, { Origin: "https://anything.example" });
  assert.equal(defaultHealth.headers.get("Access-Control-Allow-Origin"), "*");
  assert.equal(defaultHealth.headers.get("Vary"), null);
  // The retry hint stays readable in wildcard mode too.
  assert.equal(defaultHealth.headers.get("Access-Control-Expose-Headers"), "Retry-After");

  const env: Env = { ...makeEnv(), ALLOWED_ORIGINS: "https://app.example.com, https://ops.example.com " };
  const allowed = await req(env, "/health", "GET", undefined, undefined, { Origin: "https://app.example.com" });
  assert.equal(allowed.headers.get("Access-Control-Allow-Origin"), "https://app.example.com");
  assert.equal(allowed.headers.get("Vary"), "Origin");
  assert.equal(allowed.headers.get("Access-Control-Expose-Headers"), "Retry-After");
  assert.equal(allowed.headers.get("Cache-Control"), "no-store");
  assert.match(allowed.headers.get("Access-Control-Allow-Methods") ?? "", /DELETE/);
  assert.match(allowed.headers.get("Access-Control-Allow-Headers") ?? "", /Authorization/);

  const denied = await req(env, "/health", "GET", undefined, undefined, { Origin: "https://evil.example" });
  assert.equal(denied.status, 200);
  assert.equal(denied.headers.get("Access-Control-Allow-Origin"), null);
  assert.equal(denied.headers.get("Vary"), "Origin");

  const noOrigin = await req(env, "/health", "GET");
  assert.equal(noOrigin.headers.get("Access-Control-Allow-Origin"), null);

  const preflightAllowed = await req(env, "/v1/admin/team", "OPTIONS", undefined, undefined, { Origin: "https://ops.example.com" });
  assert.equal(preflightAllowed.status, 204);
  assert.equal(preflightAllowed.headers.get("Access-Control-Allow-Origin"), "https://ops.example.com");
  assert.equal(preflightAllowed.headers.get("Vary"), "Origin");

  const preflightDenied = await req(env, "/v1/admin/team", "OPTIONS", undefined, undefined, { Origin: "https://evil.example" });
  assert.equal(preflightDenied.status, 204);
  assert.equal(preflightDenied.headers.get("Access-Control-Allow-Origin"), null);

  const unauthorized = await req(env, "/v1/me", "GET", undefined, undefined, { Origin: "https://app.example.com" });
  assert.equal(unauthorized.status, 401);
  assert.equal(unauthorized.headers.get("Access-Control-Allow-Origin"), "https://app.example.com");
});

test("auth routes are rate limited per client IP with 429 and Retry-After", async () => {
  // A 3600s window keeps the bucket stable for the duration of the test.
  const env: Env = {
    ...makeEnv(),
    AUTH_RATE_LIMIT_MAX: "2",
    AUTH_RATE_LIMIT_WINDOW_SECONDS: "3600",
    ALLOWED_ORIGINS: "https://app.example.com",
  };
  const headers = { "CF-Connecting-IP": "203.0.113.7", Origin: "https://app.example.com" };
  const attempt = () => req(env, "/v1/auth/email", "POST", { email: "nobody@example.com", password: "password1234" }, undefined, headers);

  assert.equal((await attempt()).status, 401);
  assert.equal((await attempt()).status, 401);
  const limited = await attempt();
  assert.equal(limited.status, 429);
  assert.deepEqual(await limited.json(), { error: "rate_limited" });
  assert.equal(limited.headers.get("Access-Control-Allow-Origin"), "https://app.example.com");
  assert.equal(limited.headers.get("Vary"), "Origin");
  assert.equal(limited.headers.get("Access-Control-Expose-Headers"), "Retry-After");
  assert.equal(limited.headers.get("Cache-Control"), "no-store");
  const retryAfter = Number(limited.headers.get("Retry-After"));
  assert.ok(Number.isFinite(retryAfter) && retryAfter >= 1 && retryAfter <= 3600);

  const otherIp = await req(env, "/v1/auth/email", "POST", { email: "nobody@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.8" });
  assert.equal(otherIp.status, 401);

  const exchangeEnv: Env = { ...makeEnv(), AUTH_RATE_LIMIT_MAX: "1", AUTH_RATE_LIMIT_WINDOW_SECONDS: "3600" };
  const exchangeHeaders = { "CF-Connecting-IP": "203.0.113.9" };
  assert.equal((await req(exchangeEnv, "/v1/auth/exchange", "POST", {}, undefined, exchangeHeaders)).status, 400);
  const exchangeLimited = await req(exchangeEnv, "/v1/auth/exchange", "POST", {}, undefined, exchangeHeaders);
  assert.equal(exchangeLimited.status, 429);
  // Wildcard CORS mode exposes the retry hint as well.
  assert.equal(exchangeLimited.headers.get("Access-Control-Allow-Origin"), "*");
  assert.equal(exchangeLimited.headers.get("Access-Control-Expose-Headers"), "Retry-After");
});

test("email sign-in returns identical 401s for unknown emails and wrong passwords", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  await setCredential(kv, "known@example.com", "password1234", "USER");
  const unknown = await req(env, "/v1/auth/email", "POST", { email: "nobody@example.com", password: "password1234" });
  const wrong = await req(env, "/v1/auth/email", "POST", { email: "known@example.com", password: "wrong-password" });
  assert.equal(unknown.status, 401);
  assert.equal(wrong.status, 401);
  assert.deepEqual(await unknown.json(), await wrong.json());
});

test("/v1/auth/email drops paid access once the stored subscription expiry has passed", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await setCredential(kv, "pro@example.com", "password1234", "USER");

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: Date.now() - 1000,
  }, "owner");
  const lapsedRes = await req(env, "/v1/auth/email", "POST", { email: "pro@example.com", password: "password1234" });
  assert.equal(lapsedRes.status, 200);
  const lapsed = await readSnapshot((await lapsedRes.json() as { snapshot: string }).snapshot, env);
  assert.equal(lapsed?.tier, "INDIVIDUAL_PRO");
  assert.equal(lapsed?.effectiveTier, "FREE");
  assert.equal(lapsed?.paymentStatus, "CANCELLED");

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "GRACE_PERIOD", seats: 1, expiresAtMs: Date.now() + 60_000,
  }, "owner");
  const activeRes = await req(env, "/v1/auth/email", "POST", { email: "pro@example.com", password: "password1234" });
  const active = await readSnapshot((await activeRes.json() as { snapshot: string }).snapshot, env);
  assert.equal(active?.effectiveTier, "INDIVIDUAL_PRO");
  assert.equal(active?.paymentStatus, "GRACE_PERIOD");
});

test("admin role matrix: role assignment, manager team limits, ACCOUNT_ADMIN billing guard", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const adminTok = await issueSnapshot(claims({ email: "admin@example.com", role: "ACCOUNT_ADMIN" }), env);
  const managerTok = await issueSnapshot(claims({ email: "manager@example.com", role: "MANAGER" }), env);
  const userTok = await issueSnapshot(claims({ email: "user@example.com", role: "USER" }), env);

  assert.equal((await req(env, "/v1/admin/role", "POST", { email: "user@example.com", role: "MANAGER" }, adminTok)).status, 403);
  assert.equal((await req(env, "/v1/admin/role", "POST", { email: "user@example.com", role: "MANAGER" }, managerTok)).status, 403);
  assert.equal((await req(env, "/v1/admin/role", "POST", { email: "user@example.com", role: "MANAGER" }, userTok)).status, 403);

  const managerAdmin = await req(env, "/v1/admin/team", "PUT", {
    members: [{ id: "1", email: "admin@example.com", name: "A", role: "ACCOUNT_ADMIN", isActive: true }],
  }, managerTok);
  assert.equal(managerAdmin.status, 403);
  assert.deepEqual(await managerAdmin.json(), { error: "admin_role_forbidden" });

  const adminTeam = await req(env, "/v1/admin/team", "PUT", {
    members: [{ id: "1", email: "admin@example.com", name: "A", role: "ACCOUNT_ADMIN", isActive: true }],
  }, adminTok);
  assert.equal(adminTeam.status, 200);

  const self = await req(env, "/v1/admin/entitlement", "POST", {
    email: "Admin@Example.com", tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1,
  }, adminTok);
  assert.equal(self.status, 403);
  assert.deepEqual(await self.json(), { error: "billing_forbidden" });

  const ownerTarget = await req(env, "/v1/admin/entitlement", "POST", {
    email: "owner@example.com", tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1,
  }, adminTok);
  assert.equal(ownerTarget.status, 403);
  assert.deepEqual(await ownerTarget.json(), { error: "billing_forbidden" });

  const customer = await req(env, "/v1/admin/entitlement", "POST", {
    email: "customer@example.com", tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 4,
  }, adminTok);
  assert.equal(customer.status, 200);

  const ownerSelf = await req(env, "/v1/admin/entitlement", "POST", {
    email: "owner@example.com", tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 1,
  }, ownerTok);
  assert.equal(ownerSelf.status, 200);

  assert.equal((await req(env, "/v1/admin/entitlement", "POST", { email: "x@example.com", tier: "AD_FREE" }, userTok)).status, 403);
  assert.equal((await req(env, "/v1/admin/team", "PUT", { members: [] }, userTok)).status, 403);
});

test("request bodies and fields are capped", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);

  const oversized = await req(env, "/v1/auth/email", "POST", JSON.stringify({ email: "a@b.com", password: "p".repeat(1024 * 1024) }));
  assert.equal(oversized.status, 400);
  assert.equal((await oversized.json() as { error: string }).error, "bad_request");

  assert.equal((await req(env, "/v1/auth/email", "POST", { email: `${"a".repeat(321)}@b.com`, password: "password1234" })).status, 400);
  assert.equal((await req(env, "/v1/auth/email", "POST", { email: "a@b.com", password: "p".repeat(1025) })).status, 400);
  assert.equal((await req(env, "/v1/admin/credential", "POST", { email: "a@b.com", password: "password1234", role: "r".repeat(33) }, ownerTok)).status, 400);
  assert.equal((await req(env, "/v1/admin/entitlement", "POST", { email: "a@b.com", tier: "t".repeat(33) }, ownerTok)).status, 400);
  assert.equal((await req(env, "/v1/admin/entitlement", "POST", { email: "a@b.com", tier: "FREE", paymentStatus: "s".repeat(33) }, ownerTok)).status, 400);
  assert.equal((await req(env, "/v1/purchases/verify", "POST", { purchaseToken: "t".repeat(4097), productId: "safetylog_adfree_299" }, ownerTok)).status, 400);
  assert.equal((await req(env, "/v1/purchases/verify", "POST", { purchaseToken: "tok", productId: "p".repeat(65) }, ownerTok)).status, 400);

  const tooMany = await req(env, "/v1/admin/team", "PUT", {
    members: Array.from({ length: 501 }, (_, i) => ({ id: `m${i}`, email: `m${i}@example.com`, name: "M", role: "USER", isActive: true })),
  }, ownerTok);
  assert.equal(tooMany.status, 400);
  assert.equal((await req(env, "/v1/admin/team", "PUT", { members: [{ id: "i".repeat(129), email: "m@example.com", name: "M", role: "USER" }] }, ownerTok)).status, 400);
  assert.equal((await req(env, "/v1/admin/team", "PUT", { members: [{ id: "1", email: "m@example.com", name: "n".repeat(201), role: "USER" }] }, ownerTok)).status, 400);
  assert.equal((await req(env, "/v1/admin/team", "PUT", { members: [{ id: "1", email: `${"e".repeat(320)}@example.com`, name: "M", role: "USER" }] }, ownerTok)).status, 400);
});

test("/v1/admin/team bounds addedEpochMs to 13 digits", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const put = (addedEpochMs: unknown) => req(env, "/v1/admin/team", "PUT", {
    members: [{ id: "1", email: "m@example.com", name: "M", role: "USER", addedEpochMs }],
  }, ownerTok);

  for (const bad of [10_000_000_000_000, -1, 1e300, "1700000000000", true]) {
    const res = await put(bad);
    assert.equal(res.status, 400, `addedEpochMs ${String(bad)} must be rejected`);
    assert.deepEqual(await res.json(), { error: "invalid_members" });
  }

  // 13 digits is the ceiling and round-trips into the signed snapshot.
  const atCap = await put(9_999_999_999_999);
  assert.equal(atCap.status, 200);
  const snapshot = await readSnapshot((await atCap.json() as { snapshot: string }).snapshot, env);
  assert.equal(snapshot?.team[0]?.addedEpochMs, 9_999_999_999_999);

  // An absent or null value is accepted and filled in by the registry.
  assert.equal((await put(null)).status, 200);
  assert.equal((await put(undefined)).status, 200);
});

test("request body cap is 1 MiB of UTF-8 and the team roster is capped far smaller", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);

  const tooLarge = await req(env, "/v1/auth/email", "POST", JSON.stringify({ email: "a@b.com", password: "password1234", extra: "x".repeat(1024 * 1024) }));
  assert.equal(tooLarge.status, 400);
  assert.deepEqual(await tooLarge.json(), { error: "bad_request", message: "Request body too large" });

  // 600k multibyte chars fit in 1M UTF-16 code units but not in 1 MiB of UTF-8 bytes.
  const multibyte = await req(env, "/v1/auth/email", "POST", JSON.stringify({ email: "a@b.com", password: "password1234", extra: "é".repeat(600_000) }));
  assert.equal(multibyte.status, 400);
  assert.equal((await multibyte.json() as { message: string }).message, "Request body too large");

  // Just under the cap is read and processed normally (unknown email -> 401, not 400).
  const underCap = await req(env, "/v1/auth/email", "POST", JSON.stringify({ email: "a@b.com", password: "password1234", extra: "x".repeat(1_000_000) }));
  assert.equal(underCap.status, 401);

  // A roster over MAX_TEAM_MEMBERS (100) is rejected even though the body fits 1 MiB.
  const tooManyMembers = Array.from({ length: 101 }, (_, i) => ({
    id: `m${i}`, email: `m${i}@example.com`, name: "M", role: "USER", isActive: true,
  }));
  const tooManyRoster = await req(env, "/v1/admin/team", "PUT", { members: tooManyMembers }, ownerTok);
  assert.equal(tooManyRoster.status, 400);
  assert.deepEqual(await tooManyRoster.json(), { error: "invalid_members" });
});

/** Builds a POST whose body arrives as a stream, so no honest Content-Length rides along. */
function streamedPost(url: string, chunks: Uint8Array[], extraHeaders: Record<string, string> = {}): Request {
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(chunk);
      controller.close();
    },
  });
  const init = {
    method: "POST",
    headers: { "Content-Type": "application/json", ...extraHeaders },
    body: stream,
    duplex: "half",
  };
  return new Request(url, init as unknown as RequestInit);
}

test("streamed bodies are capped while reading, without trusting Content-Length", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  const bytes = (value: string) => new TextEncoder().encode(value);
  const url = "https://auth.example.com/v1/auth/email";

  // Oversized body with no Content-Length header: the cap trips on the streamed byte count.
  const oversized = await worker.fetch(
    streamedPost(url, [
      bytes(`{"email":"a@b.com","password":"password1234","extra":"`),
      bytes("x".repeat(700_000)),
      bytes("x".repeat(700_000)),
      bytes('"}'),
    ]),
    env
  );
  assert.equal(oversized.status, 400);
  assert.deepEqual(await oversized.json(), { error: "bad_request", message: "Request body too large" });

  // Oversized body that understates its Content-Length: the streamed count still rejects it.
  const understated = await worker.fetch(
    streamedPost(url, [bytes(`{"email":"a@b.com","extra":"`), bytes("x".repeat(1100 * 1024)), bytes('"}')], { "Content-Length": "24" }),
    env
  );
  assert.equal(understated.status, 400);
  assert.equal((await understated.json() as { message: string }).message, "Request body too large");

  // A chunked body just under 1 MiB is read to the end and processed (unknown email -> 401).
  const underCap = await worker.fetch(
    streamedPost(url, [
      bytes(`{"email":"nobody@example.com","password":"password1234","extra":"`),
      bytes("x".repeat(900 * 1024)),
      bytes('"}'),
    ]),
    env
  );
  assert.equal(underCap.status, 401);

  // Normal JSON over a stream (also chunked) is read and processed.
  const ok = await worker.fetch(
    streamedPost(url, [bytes('{"email":"tech@'), bytes('example.com","password":"password1234"}')]),
    env
  );
  assert.equal(ok.status, 200);
  assert.ok(await readSnapshot((await ok.json() as { snapshot: string }).snapshot, env));

  // An absent body and an empty body both stay a 400 bad_request.
  const absent = await worker.fetch(new Request(url, { method: "POST", headers: { "Content-Type": "application/json" } }), env);
  assert.equal(absent.status, 400);
  assert.deepEqual(await absent.json(), { error: "bad_request", message: "Invalid JSON body" });
  const empty = await worker.fetch(new Request(url, { method: "POST", body: "" }), env);
  assert.equal(empty.status, 400);
  assert.deepEqual(await empty.json(), { error: "bad_request", message: "Invalid JSON body" });

  // A stream that errors mid-read is a client error, not a 500.
  const erroredStream = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.error(new Error("socket closed"));
    },
  });
  const errored = await worker.fetch(
    new Request(url, { method: "POST", body: erroredStream, duplex: "half" } as unknown as RequestInit),
    env
  );
  assert.equal(errored.status, 400);
  assert.deepEqual(await errored.json(), { error: "bad_request", message: "Invalid JSON body" });
});

test("/v1/purchases/verify downgrades a lapsed subscription but ignores misconfiguration failures", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-1", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  const originalFetch = globalThis.fetch;
  let playState = "SUBSCRIPTION_STATE_ACTIVE";
  let accountId: string | undefined;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify({
      subscriptionState: playState,
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      externalAccountIdentifiers: accountId ? { obfuscatedExternalAccountId: accountId } : undefined,
    }), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId = "safetylog_pro_monthly_99") =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    const granted = await verify("tok-1");
    assert.equal(granted.status, 200);
    assert.equal((await granted.json() as { tier: string }).tier, "INDIVIDUAL_PRO");
    const stored = await registry.entitlementFor("buyer@example.com");
    assert.equal(stored.tier, "INDIVIDUAL_PRO");
    assert.equal(stored.paymentStatus, "ACTIVE");
    assert.equal(stored.expiresAtMs, Date.parse("2030-01-01T00:00:00.000Z"));

    // Account mismatch on a token with no binding does not touch the existing entitlement.
    accountId = "f".repeat(64);
    const mismatch = await verify("tok-2");
    assert.equal(mismatch.status, 402);
    const mismatchBody = await mismatch.json() as { error: string; code: string; reason: string };
    assert.equal(mismatchBody.error, "purchase_not_entitled");
    assert.equal(mismatchBody.code, "account_mismatch");
    assert.equal(mismatchBody.reason, "Account mismatch");
    assert.equal((await registry.entitlementFor("buyer@example.com")).tier, "INDIVIDUAL_PRO");
    accountId = undefined;

    // Misconfiguration reasons never downgrade a paying subscriber and are reported as 503, not 402.
    const unknownSku = await verify("tok-3", "not_a_real_product");
    assert.equal(unknownSku.status, 503);
    const unknownBody = await unknownSku.json() as { error: string; reason: string };
    assert.equal(unknownBody.error, "verification_unavailable");
    assert.equal(unknownBody.reason, "Unknown product id");
    // Seats come from the registry (default 1), not from the caller snapshot's stale 5.
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: Date.parse("2030-01-01T00:00:00.000Z"),
    });

    // Re-verifying the bound token after the stored subscription expiry has passed revokes paid access.
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.now() - 1000,
    }, "play_store");
    playState = "SUBSCRIPTION_STATE_EXPIRED";
    const lapsed = await verify("tok-1");
    assert.equal(lapsed.status, 402);
    const lapsedBody = await lapsed.json() as { error: string; code: string };
    assert.equal(lapsedBody.error, "purchase_not_entitled");
    assert.equal(lapsedBody.code, "not_entitled");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "FREE", paymentStatus: "CANCELLED", seats: 5,
    });
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("misconfiguration returns 503 verification_unavailable and never downgrades a bound lapsed token", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-4", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify({
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    }), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const verify = (productId: string, target: Env = env) =>
      req(target, "/v1/purchases/verify", "POST", { purchaseToken: "tok-bound", productId }, userToken);

    assert.equal((await verify("safetylog_pro_monthly_99")).status, 200);
    // Force the stored expiry into the past so the genuine-lapse downgrade path would fire if allowed.
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.now() - 1000,
    }, "play_store");
    const stored = await registry.entitlementFor("buyer@example.com");

    const unknownSku = await verify("not_a_real_product");
    assert.equal(unknownSku.status, 503);
    assert.deepEqual(await unknownSku.json(), { error: "verification_unavailable", reason: "Unknown product id" });
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), stored);

    const unconfigured: Env = { ...env, GOOGLE_SERVICE_ACCOUNT_JSON: undefined };
    const notConfigured = await verify("safetylog_pro_monthly_99", unconfigured);
    assert.equal(notConfigured.status, 503);
    assert.deepEqual(await notConfigured.json(), { error: "verification_unavailable", reason: "Play verification is not configured" });
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), stored);

    const malformed: Env = { ...env, GOOGLE_SERVICE_ACCOUNT_JSON: "{not json" };
    const malformedRes = await verify("safetylog_pro_monthly_99", malformed);
    assert.equal(malformedRes.status, 503);
    assert.equal((await malformedRes.json() as { error: string; reason: string }).reason, "Malformed service account configuration");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), stored);

    const invalid: Env = { ...env, GOOGLE_SERVICE_ACCOUNT_JSON: JSON.stringify({ client_email: "", private_key: "" }) };
    const invalidRes = await verify("safetylog_pro_monthly_99", invalid);
    assert.equal(invalidRes.status, 503);
    assert.equal((await invalidRes.json() as { error: string; reason: string }).reason, "Invalid service account configuration");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), stored);
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify preserves lifetime AD_FREE across a Pro subscription lapse", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-5", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  const originalFetch = globalThis.fetch;
  let playBody: Record<string, unknown> = {};
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify(playBody), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    // Lifetime AD_FREE purchase.
    playBody = { purchaseState: 0 };
    const adFree = await verify("tok-adfree", "safetylog_adfree_299");
    assert.equal(adFree.status, 200);
    assert.equal((await adFree.json() as { tier: string }).tier, "AD_FREE");
    // Grants keep the registry's seats (default 1), not the caller snapshot's 5.
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 1, hasAdFree: true,
    });

    // A later Pro subscription keeps the lifetime AD_FREE marker.
    playBody = {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    };
    const pro = await verify("tok-pro", "safetylog_pro_monthly_99");
    assert.equal(pro.status, 200);
    assert.equal((await pro.json() as { tier: string }).tier, "INDIVIDUAL_PRO");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1,
      expiresAtMs: Date.parse("2030-01-01T00:00:00.000Z"), hasAdFree: true,
    });

    // Pro lapses: re-verifying the bound Pro token after the stored expiry passes falls back to AD_FREE.
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.now() - 1000, hasAdFree: true,
    }, "play_store");
    playBody = {
      subscriptionState: "SUBSCRIPTION_STATE_EXPIRED",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2020-01-01T00:00:00.000Z" }],
    };
    const lapsed = await verify("tok-pro", "safetylog_pro_monthly_99");
    assert.equal(lapsed.status, 402);
    assert.equal((await lapsed.json() as { code: string }).code, "not_entitled");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 5, hasAdFree: true,
    });
    const snapshot = await registry.claimsFor({ email: "buyer@example.com", subject: "google-sub-5", name: null }, 900);
    assert.equal(snapshot.tier, "AD_FREE");
    assert.equal(snapshot.effectiveTier, "AD_FREE");
    assert.equal(snapshot.paymentStatus, "ACTIVE");
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify: expired Pro does not block AD_FREE; mismatch keeps entitlement; Play 404/410 downgrade", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-6", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  const originalFetch = globalThis.fetch;
  let playStatus = 200;
  let playBody: Record<string, unknown> = {};
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify(playBody), { status: playStatus });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    // An expired-but-stored-ACTIVE Pro must not block buying lifetime AD_FREE.
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.now() - 1000,
    }, "play_store");
    playBody = { purchaseState: 0 };
    const adFree = await verify("tok-adfree", "safetylog_adfree_299");
    assert.equal(adFree.status, 200);
    assert.equal((await adFree.json() as { tier: string }).tier, "AD_FREE");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 5, hasAdFree: true,
    });

    // Bind a Pro token, then force the stored expiry into the past to exercise genuine verdicts.
    playBody = {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    };
    assert.equal((await verify("tok-pro", "safetylog_pro_monthly_99")).status, 200);
    const resetToLapsedPro = () => registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.now() - 1000, hasAdFree: true,
    }, "play_store");

    // Product mismatch is a 402 verdict but not a lapse, so the stored entitlement is left alone.
    await resetToLapsedPro();
    const lapsedPro = await registry.entitlementFor("buyer@example.com");
    playBody = {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "some_other_sku", expiryTime: "2030-01-01T00:00:00.000Z" }],
    };
    const mismatch = await verify("tok-pro", "safetylog_pro_monthly_99");
    assert.equal(mismatch.status, 402);
    const mismatchBody = await mismatch.json() as { error: string; code: string };
    assert.equal(mismatchBody.error, "purchase_not_entitled");
    assert.equal(mismatchBody.code, "product_mismatch");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), lapsedPro);

    // Play 404 and 410 are authoritative not_found verdicts and do downgrade (to AD_FREE when owned).
    for (const status of [404, 410]) {
      await resetToLapsedPro();
      playStatus = status;
      playBody = {};
      const gone = await verify("tok-pro", "safetylog_pro_monthly_99");
      assert.equal(gone.status, 402, `Play ${status} maps to 402 not_found`);
      const goneBody = await gone.json() as { error: string; code: string };
      assert.equal(goneBody.error, "purchase_not_entitled");
      assert.equal(goneBody.code, "not_found");
      assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
        tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 5, hasAdFree: true,
      });
    }
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("numeric env config falls back on blank or non-numeric values and clamps", async () => {
  const base = makeEnv();
  const blank: Env = {
    ...base, SNAPSHOT_TTL_SECONDS: "   ", REFRESH_GRACE_SECONDS: "", AUTH_RATE_LIMIT_MAX: " ", AUTH_RATE_LIMIT_WINDOW_SECONDS: "",
    PURCHASE_VERIFY_RATE_LIMIT_MAX: "", PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS: "  ",
  };
  assert.equal(ttlSeconds(blank), 900);
  assert.equal(refreshGraceSeconds(blank), 86400);
  assert.deepEqual(authRateLimitConfig(blank), { max: 20, windowSeconds: 60 });
  assert.deepEqual(purchaseVerifyRateLimitConfig(blank), { max: 20, windowSeconds: 60 });

  const nonNumeric: Env = {
    ...base, SNAPSHOT_TTL_SECONDS: "15m", REFRESH_GRACE_SECONDS: "soon",
    AUTH_RATE_LIMIT_MAX: "many", AUTH_RATE_LIMIT_WINDOW_SECONDS: "1e999",
    PURCHASE_VERIFY_RATE_LIMIT_MAX: "lots", PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS: "NaN",
  };
  assert.equal(ttlSeconds(nonNumeric), 900);
  assert.equal(refreshGraceSeconds(nonNumeric), 86400);
  assert.deepEqual(authRateLimitConfig(nonNumeric), { max: 20, windowSeconds: 60 });
  assert.deepEqual(purchaseVerifyRateLimitConfig(nonNumeric), { max: 20, windowSeconds: 60 });

  const lowerClamp: Env = {
    ...base, SNAPSHOT_TTL_SECONDS: "1", REFRESH_GRACE_SECONDS: "5",
    AUTH_RATE_LIMIT_MAX: "0", AUTH_RATE_LIMIT_WINDOW_SECONDS: "1",
    PURCHASE_VERIFY_RATE_LIMIT_MAX: "0", PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS: "1",
  };
  assert.equal(ttlSeconds(lowerClamp), 60);
  assert.equal(refreshGraceSeconds(lowerClamp), 60);
  assert.deepEqual(authRateLimitConfig(lowerClamp), { max: 1, windowSeconds: 10 });
  assert.deepEqual(purchaseVerifyRateLimitConfig(lowerClamp), { max: 1, windowSeconds: 10 });

  const upperClamp: Env = {
    ...base, SNAPSHOT_TTL_SECONDS: "999999", REFRESH_GRACE_SECONDS: "99999999",
    AUTH_RATE_LIMIT_MAX: "50000", AUTH_RATE_LIMIT_WINDOW_SECONDS: "99999",
    PURCHASE_VERIFY_RATE_LIMIT_MAX: "50000", PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS: "99999",
  };
  assert.equal(ttlSeconds(upperClamp), 86400);
  assert.equal(refreshGraceSeconds(upperClamp), 604800);
  assert.deepEqual(authRateLimitConfig(upperClamp), { max: 10000, windowSeconds: 3600 });
  assert.deepEqual(purchaseVerifyRateLimitConfig(upperClamp), { max: 10000, windowSeconds: 3600 });

  // Behaviourally: blank vars must give a full 900s snapshot and the default 20-request allowance,
  // not Number("") === 0 (instant expiry / lockout after one request).
  const kv = fakeKv();
  const env: Env = {
    ...makeEnv(kv, "owner@example.com"),
    SNAPSHOT_TTL_SECONDS: "", AUTH_RATE_LIMIT_MAX: "", AUTH_RATE_LIMIT_WINDOW_SECONDS: "",
  };
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  const signIn = () => req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.50" });
  const first = await signIn();
  assert.equal(first.status, 200);
  assert.equal((await signIn()).status, 200, "default allowance is 20, not 1");
  const payload = await readSnapshot((await first.json() as { snapshot: string }).snapshot, env);
  assert.equal((payload?.exp ?? 0) - (payload?.iat ?? 0), 900);
});

test("/v1/purchases/verify keeps a bound entitlement with a future expiry in force and reports 200 kept", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-3", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  const originalFetch = globalThis.fetch;
  const futureExpiry = "2030-01-01T00:00:00.000Z";
  let playState = "SUBSCRIPTION_STATE_ACTIVE";
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify({
      subscriptionState: playState,
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: futureExpiry }],
    }), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId: "safetylog_pro_monthly_99" }, userToken);

    const granted = await verify("tok-keep");
    assert.equal(granted.status, 200);
    // Seats come from the registry (default 1), not from the caller snapshot's stale 5.
    const stored = {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: Date.parse(futureExpiry),
    };
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), stored);

    // Play reporting a non-entitled state must not wipe an entitlement that has not expired yet:
    // the server keeps it in force and returns 200 kept with a fresh snapshot, never a 402 (a 402
    // makes the client roll back the grant).
    for (const state of ["SUBSCRIPTION_STATE_EXPIRED", "SUBSCRIPTION_STATE_ON_HOLD", "SUBSCRIPTION_STATE_PAUSED"]) {
      playState = state;
      const res = await verify("tok-keep");
      assert.equal(res.status, 200, `${state} is kept in force, not a 402`);
      const body = await res.json() as { ok: boolean; kept: boolean; tier: string; snapshot: string };
      assert.equal(body.ok, true);
      assert.equal(body.kept, true);
      assert.equal(body.tier, "INDIVIDUAL_PRO");
      const snapshot = await readSnapshot(body.snapshot, env);
      assert.equal(snapshot?.tier, "INDIVIDUAL_PRO");
      assert.equal(snapshot?.effectiveTier, "INDIVIDUAL_PRO");
      assert.equal(snapshot?.paymentStatus, "ACTIVE");
      assert.deepEqual(await registry.entitlementFor("buyer@example.com"), stored, `${state} must not downgrade`);
    }
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify re-checks the token binding after Play verification", async () => {
  const base = new Map<string, string>();
  let bindingReads = 0;
  const kv = {
    get: async (key: string) => {
      if (key.startsWith("purchase_token:")) {
        bindingReads += 1;
        return bindingReads === 1 ? null : "otherowner@example.com";
      }
      return base.get(key) ?? null;
    },
    put: async (key: string, value: string) => { base.set(key, value); },
    delete: async (key: string) => { base.delete(key); },
  } as unknown as KVNamespace;
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-2", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify({
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    }), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const res = await req(env, "/v1/purchases/verify", "POST", {
      purchaseToken: "race-token", productId: "safetylog_pro_monthly_99",
    }, userToken);
    assert.equal(res.status, 403);
    assert.equal((await res.json() as { error: string }).error, "purchase_token_replay");
    assert.equal(bindingReads, 2);
    assert.equal([...base.keys()].filter((key) => key.startsWith("entitlement:")).length, 0);
    assert.equal([...base.keys()].filter((key) => key.startsWith("purchase_token:")).length, 0);
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

/** Mocks the OAuth token + Play Developer API endpoints for purchase-verify worker tests. */
function mockPlayFetch(play: () => { status: number; body?: Record<string, unknown> }): () => void {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    const reply = play();
    return new Response(JSON.stringify(reply.body ?? {}), { status: reply.status });
  }) as typeof fetch;
  return () => { globalThis.fetch = originalFetch; };
}

test("/v1/purchases/verify maps every thrown Play failure to 503 without touching the entitlement", async () => {
  const store = new Map<string, string>();
  const kv = {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => { store.delete(key); },
  } as unknown as KVNamespace;
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-7", email: "buyer@example.com", role: "USER", tier: "INDIVIDUAL_PRO", effectiveTier: "INDIVIDUAL_PRO",
  }), env);
  const seeded: EntitlementClaim = {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: Date.now() + 60_000,
  };
  await registry.setEntitlement("buyer@example.com", seeded, "owner");

  const verify = (target: Env) =>
    req(target, "/v1/purchases/verify", "POST", { purchaseToken: "tok-throw", productId: "safetylog_pro_monthly_99" }, userToken);
  const assertUnavailable = async (res: Response, label: string) => {
    assert.equal(res.status, 503, label);
    assert.deepEqual(await res.json(), { error: "verification_unavailable", reason: "Play verification unavailable" }, label);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), seeded, `${label} must leave the entitlement alone`);
    assert.equal([...store.keys()].filter((key) => key.startsWith("purchase_token:")).length, 0, `${label} must not bind the token`);
  };

  // A non-empty but unusable private key throws inside verifyPlayPurchase (bad base64 and bad DER).
  for (const privateKey of [
    "-----BEGIN PRIVATE KEY-----\nnot-a-key\n-----END PRIVATE KEY-----\n",
    "-----BEGIN PRIVATE KEY-----\nMIIB\n-----END PRIVATE KEY-----\n",
  ]) {
    resetPlayAccessTokenCache();
    const badKey: Env = {
      ...env,
      GOOGLE_SERVICE_ACCOUNT_JSON: JSON.stringify({ client_email: "svc@example.com", private_key: privateKey }),
    };
    await assertUnavailable(await verify(badKey), "unusable private key");
  }

  // Google OAuth token failure, Play 401/403/500 and a network error all throw out of verification.
  let mode: "oauth" | "play401" | "play403" | "play500" | "network" = "oauth";
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (mode === "network") throw new TypeError("fetch failed");
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return mode === "oauth"
        ? new Response("{}", { status: 500 })
        : new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response("{}", { status: Number(mode.replace("play", "")) });
  }) as typeof fetch;
  try {
    for (const scenario of ["oauth", "play401", "play403", "play500", "network"] as const) {
      mode = scenario;
      resetPlayAccessTokenCache();
      await assertUnavailable(await verify(env), scenario);
    }
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("/v1/admin/entitlement preserves lifetime AD_FREE on AD_FREE/recurring writes and revokes it on FREE", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const set = (email: string, tier: string, seats: number, paymentStatus = "ACTIVE") =>
    req(env, "/v1/admin/entitlement", "POST", { email, tier, paymentStatus, seats }, ownerTok);

  await registry.setEntitlement("buyer@example.com", {
    tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 3, hasAdFree: true,
  }, "play_store");
  assert.equal((await set("buyer@example.com", "ENTERPRISE", 9)).status, 200);
  assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 9, hasAdFree: true,
  });
  assert.equal((await set("buyer@example.com", "AD_FREE", 9)).status, 200);
  assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
    tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 9, hasAdFree: true,
  });
  // Writing FREE explicitly revokes lifetime ownership (no marker is kept).
  assert.equal((await set("buyer@example.com", "FREE", 1, "CANCELLED")).status, 200);
  assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
    tier: "FREE", paymentStatus: "CANCELLED", seats: 1,
  });
  const revokedClaims = await registry.claimsFor({ email: "buyer@example.com", subject: "google-sub-11", name: null }, 900);
  assert.equal(revokedClaims.tier, "FREE");
  assert.equal(revokedClaims.effectiveTier, "FREE");
  assert.equal(revokedClaims.paymentStatus, "CANCELLED");

  // A legacy tier AD_FREE record without the marker is owned too, and the admin write adds the marker.
  await registry.setEntitlement("legacy@example.com", { tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 5 }, "owner");
  assert.equal((await registry.entitlementFor("legacy@example.com")).hasAdFree, undefined);
  assert.equal((await set("legacy@example.com", "ENTERPRISE", 5)).status, 200);
  assert.deepEqual(await registry.entitlementFor("legacy@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 5, hasAdFree: true,
  });

  // A legacy AD_FREE record whose stored status is CANCELLED also still grants AD_FREE.
  await registry.setEntitlement("legacycancel@example.com", { tier: "AD_FREE", paymentStatus: "CANCELLED", seats: 1 }, "owner");
  const legacyCancelClaims = await registry.claimsFor({ email: "legacycancel@example.com", subject: "google-sub-11b", name: null }, 900);
  assert.equal(legacyCancelClaims.tier, "AD_FREE");
  assert.equal(legacyCancelClaims.effectiveTier, "AD_FREE");
  assert.equal(legacyCancelClaims.paymentStatus, "CANCELLED");

  // A lapsed recurring tier that owns AD_FREE reports AD_FREE as both tier and effectiveTier.
  await registry.setEntitlement("lapsed@example.com", {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.now() - 1000, hasAdFree: true,
  }, "owner");
  const lapsed = await registry.claimsFor({ email: "lapsed@example.com", subject: "google-sub-11", name: null }, 900);
  assert.equal(lapsed.tier, "AD_FREE");
  assert.equal(lapsed.effectiveTier, "AD_FREE");
  assert.equal(lapsed.paymentStatus, "CANCELLED");

  // A customer without lifetime AD_FREE is written exactly as before.
  assert.equal((await set("plain@example.com", "FREE", 1, "CANCELLED")).status, 200);
  assert.deepEqual(await registry.entitlementFor("plain@example.com"), {
    tier: "FREE", paymentStatus: "CANCELLED", seats: 1,
  });
});

test("/v1/admin/entitlement keeps an existing recurring expiry on same-tier edits and clears it on tier change", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const set = (email: string, tier: string, seats: number, paymentStatus = "ACTIVE") =>
    req(env, "/v1/admin/entitlement", "POST", { email, tier, paymentStatus, seats }, ownerTok);

  const future = Date.now() + 86_400_000;
  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 3, expiresAtMs: future,
  }, "play_store");

  // Seat/status edits on the same recurring tier preserve the stored Play expiry.
  const proRes = await set("pro@example.com", "INDIVIDUAL_PRO", 7);
  assert.equal(proRes.status, 200);
  assert.deepEqual(await proRes.json(), {
    ok: true, email: "pro@example.com", tier: "INDIVIDUAL_PRO", effectiveTier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE",
  });
  assert.deepEqual(await registry.entitlementFor("pro@example.com"), {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 7, expiresAtMs: future,
  });
  const activeClaims = await registry.claimsFor({ email: "pro@example.com", subject: "google-sub-13", name: null }, 900);
  assert.equal(activeClaims.effectiveTier, "INDIVIDUAL_PRO");

  // An expiry carried through an admin edit still demotes the snapshot once it has passed, and
  // the admin response reports that realized state instead of echoing the requested values.
  const past = Date.now() - 1000;
  await registry.setEntitlement("lapsed@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 3, expiresAtMs: past,
  }, "play_store");
  const lapsedRes = await set("lapsed@example.com", "INDIVIDUAL_PRO", 4, "GRACE_PERIOD");
  assert.equal(lapsedRes.status, 200);
  assert.deepEqual(await lapsedRes.json(), {
    ok: true, email: "lapsed@example.com", tier: "INDIVIDUAL_PRO", effectiveTier: "FREE", paymentStatus: "CANCELLED",
  });
  assert.deepEqual(await registry.entitlementFor("lapsed@example.com"), {
    tier: "INDIVIDUAL_PRO", paymentStatus: "GRACE_PERIOD", seats: 4, expiresAtMs: past,
  });
  const lapsedClaims = await registry.claimsFor({ email: "lapsed@example.com", subject: "google-sub-13b", name: null }, 900);
  assert.equal(lapsedClaims.effectiveTier, "FREE");
  assert.equal(lapsedClaims.paymentStatus, "CANCELLED");

  // A lapsed record that owns lifetime AD_FREE realizes as AD_FREE rather than FREE.
  await registry.setEntitlement("lapsedadfree@example.com", {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: past, hasAdFree: true,
  }, "play_store");
  const lapsedAdFreeRes = await set("lapsedadfree@example.com", "ENTERPRISE", 2);
  assert.equal(lapsedAdFreeRes.status, 200);
  assert.deepEqual(await lapsedAdFreeRes.json(), {
    ok: true, email: "lapsedadfree@example.com", tier: "AD_FREE", effectiveTier: "AD_FREE", paymentStatus: "CANCELLED",
  });

  // Changing tier clears the stale expiry instead of carrying it onto the new tier.
  assert.equal((await set("pro@example.com", "ENTERPRISE", 2)).status, 200);
  assert.deepEqual(await registry.entitlementFor("pro@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 2,
  });
  assert.equal((await set("pro@example.com", "FREE", 1, "CANCELLED")).status, 200);
  assert.equal((await registry.entitlementFor("pro@example.com")).expiresAtMs, undefined);
});

test("/v1/purchases/verify is rate limited per account before Play is called", async () => {
  const kv = fakeKv();
  const env: Env = {
    ...makeEnv(kv, "owner@example.com"),
    GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson(),
    PURCHASE_VERIFY_RATE_LIMIT_MAX: "1",
    PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS: "3600",
    ALLOWED_ORIGINS: "https://app.example.com",
  };
  const registry = new Registry(kv, ["owner@example.com"]);
  const buyerToken = await issueSnapshot(claims({
    sub: "google-sub-14", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);
  const otherToken = await issueSnapshot(claims({
    sub: "google-sub-15", email: "other@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  let playCalls = 0;
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    playCalls += 1;
    return new Response(JSON.stringify({ purchaseState: 0 }), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, purchaseToken: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken, productId: "safetylog_adfree_299" }, token,
        { Origin: "https://app.example.com" });

    const first = await verify(buyerToken, "tok-a");
    assert.equal(first.status, 200);
    assert.equal(playCalls, 1);

    const limited = await verify(buyerToken, "tok-b");
    assert.equal(limited.status, 429);
    assert.deepEqual(await limited.json(), { error: "rate_limited" });
    assert.equal(limited.headers.get("Access-Control-Allow-Origin"), "https://app.example.com");
    assert.equal(limited.headers.get("Access-Control-Expose-Headers"), "Retry-After");
    assert.equal(limited.headers.get("Cache-Control"), "no-store");
    const retryAfter = Number(limited.headers.get("Retry-After"));
    assert.ok(Number.isFinite(retryAfter) && retryAfter >= 1 && retryAfter <= 3600);
    assert.equal(playCalls, 1, "Play must not be called once the caller is rate limited");
    assert.equal((await registry.entitlementFor("buyer@example.com")).hasAdFree, true);

    // Another account is unaffected by this account's bucket.
    const other = await verify(otherToken, "tok-c");
    assert.equal(other.status, 200);
    assert.equal(playCalls, 2);

    // Unauthenticated callers are rejected (401) before the limiter.
    const anonymous = await req(env, "/v1/purchases/verify", "POST", { purchaseToken: "tok-d", productId: "safetylog_adfree_299" });
    assert.equal(anonymous.status, 401);
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify validates the request before the limiter so malformed 400s do not burn quota", async () => {
  const kv = fakeKv();
  const env: Env = {
    ...makeEnv(kv, "owner@example.com"),
    GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson(),
    PURCHASE_VERIFY_RATE_LIMIT_MAX: "1",
    PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS: "3600",
    ALLOWED_ORIGINS: "https://app.example.com",
  };
  const buyerToken = await issueSnapshot(claims({
    sub: "google-sub-17", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  let playCalls = 0;
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    playCalls += 1;
    return new Response(JSON.stringify({ purchaseState: 0 }), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const headers = { Origin: "https://app.example.com" };
    // Malformed requests are rejected (400) before the limiter runs: no Play call, no quota burned.
    const missingProduct = await req(env, "/v1/purchases/verify", "POST", { purchaseToken: "tok-a" }, buyerToken, headers);
    assert.equal(missingProduct.status, 400);
    assert.deepEqual(await missingProduct.json(), { error: "bad_request", message: "Missing or invalid 'productId'" });
    assert.equal(playCalls, 0);

    const ok = await req(env, "/v1/purchases/verify", "POST", {
      purchaseToken: "tok-b", productId: "safetylog_adfree_299",
    }, buyerToken, headers);
    assert.equal(ok.status, 200);
    assert.equal(playCalls, 1);

    const limited = await req(env, "/v1/purchases/verify", "POST", {
      purchaseToken: "tok-c", productId: "safetylog_adfree_299",
    }, buyerToken, headers);
    assert.equal(limited.status, 429);
    assert.equal(limited.headers.get("Access-Control-Allow-Origin"), "https://app.example.com");
    assert.match(limited.headers.get("Access-Control-Expose-Headers") ?? "", /\bRetry-After\b/);
    assert.equal(playCalls, 1);
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify: a refunded AD_FREE token revokes lifetime ownership and leaves an in-force Pro alone", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-16", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  let play: { status: number; body?: Record<string, unknown> } = { status: 200 };
  const restore = mockPlayFetch(() => play);
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    // Buy lifetime AD_FREE, then simulate a refund: Play reports the product as not purchased.
    play = { status: 200, body: { purchaseState: 0 } };
    assert.equal((await verify("tok-adfree", "safetylog_adfree_299")).status, 200);
    assert.equal((await registry.entitlementFor("buyer@example.com")).hasAdFree, true);

    play = { status: 200, body: { purchaseState: 1 } };
    const refunded = await verify("tok-adfree", "safetylog_adfree_299");
    assert.equal(refunded.status, 402);
    assert.equal((await refunded.json() as { code: string }).code, "not_entitled");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "FREE", paymentStatus: "CANCELLED", seats: 1,
    });
    const revokedClaims = await registry.claimsFor({ email: "buyer@example.com", subject: "google-sub-16", name: null }, 900);
    assert.equal(revokedClaims.tier, "FREE");
    assert.equal(revokedClaims.effectiveTier, "FREE");

    // A legacy record written as tier AD_FREE (no marker) is revoked the same way via any genuine verdict.
    play = { status: 200, body: { purchaseState: 0 } };
    assert.equal((await verify("tok-adfree-2", "safetylog_adfree_299")).status, 200);
    await registry.setEntitlement("buyer@example.com", { tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 2 }, "owner");
    play = { status: 404, body: {} };
    assert.equal((await verify("tok-adfree-2", "safetylog_adfree_299")).status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "FREE", paymentStatus: "CANCELLED", seats: 2,
    });

    // AD_FREE owned while an active Pro is in force: revoking AD_FREE keeps Pro and drops the marker.
    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      },
    };
    assert.equal((await verify("tok-pro-r", "safetylog_pro_monthly_99")).status, 200);
    const proExpiry = Date.parse("2030-01-01T00:00:00.000Z");
    play = { status: 200, body: { purchaseState: 0 } };
    assert.equal((await verify("tok-adfree-3", "safetylog_adfree_299")).status, 200);
    assert.equal((await registry.entitlementFor("buyer@example.com")).hasAdFree, true);

    play = { status: 200, body: { purchaseState: 1 } };
    assert.equal((await verify("tok-adfree-3", "safetylog_adfree_299")).status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: proExpiry,
    });
    const proClaims = await registry.claimsFor({ email: "buyer@example.com", subject: "google-sub-16", name: null }, 900);
    assert.equal(proClaims.tier, "INDIVIDUAL_PRO");
    assert.equal(proClaims.effectiveTier, "INDIVIDUAL_PRO");
  } finally {
    restore();
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify keeps an admin-granted recurring tier with no expiry through a not_entitled verdict", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-17", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  let play: { status: number; body?: Record<string, unknown> } = { status: 200 };
  const restore = mockPlayFetch(() => play);
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    // Bind the Pro token to the buyer, then replace the record with an admin grant that carries no expiry.
    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      },
    };
    assert.equal((await verify("tok-pro-admin", "safetylog_pro_monthly_99")).status, 200);
    await registry.setEntitlement("buyer@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 4 }, "owner");
    const adminGrant = await registry.entitlementFor("buyer@example.com");
    assert.equal(adminGrant.expiresAtMs, undefined);

    // Play reports the subscription as on hold (not_entitled): the in-force tier must not be wiped.
    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_ON_HOLD",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      },
    };
    const held = await verify("tok-pro-admin", "safetylog_pro_monthly_99");
    assert.equal(held.status, 200);
    const heldBody = await held.json() as { ok: boolean; kept: boolean; tier: string; snapshot: string };
    assert.equal(heldBody.ok, true);
    assert.equal(heldBody.kept, true);
    assert.equal(heldBody.tier, "INDIVIDUAL_PRO");
    const heldSnapshot = await readSnapshot(heldBody.snapshot, env);
    assert.equal(heldSnapshot?.tier, "INDIVIDUAL_PRO");
    assert.equal(heldSnapshot?.effectiveTier, "INDIVIDUAL_PRO");
    assert.equal(heldSnapshot?.paymentStatus, "ACTIVE");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), adminGrant);
    const afterClaims = await registry.claimsFor({ email: "buyer@example.com", subject: "google-sub-17", name: null }, 900);
    assert.equal(afterClaims.tier, "INDIVIDUAL_PRO");
    assert.equal(afterClaims.effectiveTier, "INDIVIDUAL_PRO");
    assert.equal(afterClaims.paymentStatus, "ACTIVE");
  } finally {
    restore();
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify: revoking AD_FREE keeps an in-force recurring tier without the marker", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-18", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  let play: { status: number; body?: Record<string, unknown> } = { status: 200, body: { purchaseState: 0 } };
  const restore = mockPlayFetch(() => play);
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    // Bind the lifetime AD_FREE token to the buyer.
    assert.equal((await verify("tok-adfree-keep", "safetylog_adfree_299")).status, 200);

    // A GRACE_PERIOD Pro with a future expiry survives the AD_FREE refund with only the marker removed.
    const graceExpiry = Date.now() + 86_400_000;
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "GRACE_PERIOD", seats: 2, expiresAtMs: graceExpiry, hasAdFree: true,
    }, "owner");
    play = { status: 200, body: { purchaseState: 1 } };
    assert.equal((await verify("tok-adfree-keep", "safetylog_adfree_299")).status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "INDIVIDUAL_PRO", paymentStatus: "GRACE_PERIOD", seats: 2, expiresAtMs: graceExpiry,
    });

    // An admin-granted recurring tier with no expiry is in force the same way.
    await registry.setEntitlement("buyer@example.com", {
      tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 7, hasAdFree: true,
    }, "owner");
    assert.equal((await verify("tok-adfree-keep", "safetylog_adfree_299")).status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 7,
    });
    const keptClaims = await registry.claimsFor({ email: "buyer@example.com", subject: "google-sub-18", name: null }, 900);
    assert.equal(keptClaims.tier, "ENTERPRISE");
    assert.equal(keptClaims.effectiveTier, "ENTERPRISE");

    // Without an in-force recurring tier the same verdict revokes ownership down to FREE.
    await registry.setEntitlement("buyer@example.com", {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 2, hasAdFree: true,
    }, "owner");
    assert.equal((await verify("tok-adfree-keep", "safetylog_adfree_299")).status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "FREE", paymentStatus: "CANCELLED", seats: 2,
    });
  } finally {
    restore();
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify records lifetime AD_FREE bought while a recurring tier is in force", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-9", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  let play: { status: number; body?: Record<string, unknown> } = { status: 200 };
  const restore = mockPlayFetch(() => play);
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    // Buy Pro first so the recurring tier is in force.
    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      },
    };
    assert.equal((await verify("tok-pro", "safetylog_pro_monthly_99")).status, 200);
    const proExpiry = Date.parse("2030-01-01T00:00:00.000Z");

    // Buying AD_FREE while Pro is in force keeps Pro and records the lifetime marker.
    play = { status: 200, body: { purchaseState: 0 } };
    const adFree = await verify("tok-adfree", "safetylog_adfree_299");
    assert.equal(adFree.status, 200);
    assert.equal((await adFree.json() as { tier: string }).tier, "INDIVIDUAL_PRO");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: proExpiry, hasAdFree: true,
    });

    // Let the stored Pro expiry pass: the snapshot demotes to AD_FREE, not FREE.
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: Date.now() - 1000, hasAdFree: true,
    }, "play_store");
    const expiredClaims = await registry.claimsFor({ email: "buyer@example.com", subject: "google-sub-9", name: null }, 900);
    assert.equal(expiredClaims.tier, "AD_FREE");
    assert.equal(expiredClaims.effectiveTier, "AD_FREE");

    // Re-verifying the lapsed Pro token writes the AD_FREE record.
    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_EXPIRED",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2020-01-01T00:00:00.000Z" }],
      },
    };
    const lapsed = await verify("tok-pro", "safetylog_pro_monthly_99");
    assert.equal(lapsed.status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 1, hasAdFree: true,
    });
  } finally {
    restore();
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify treats a legacy AD_FREE record without the marker as owning ad-free", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-10", email: "buyer@example.com", role: "USER", tier: "AD_FREE", effectiveTier: "AD_FREE",
  }), env);
  // Records written before the marker existed only carried tier AD_FREE.
  await registry.setEntitlement("buyer@example.com", { tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 5 }, "owner");
  assert.equal((await registry.entitlementFor("buyer@example.com")).hasAdFree, undefined);

  let play: { status: number; body?: Record<string, unknown> } = { status: 200 };
  const restore = mockPlayFetch(() => play);
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      },
    };
    const pro = await verify("tok-pro", "safetylog_pro_monthly_99");
    assert.equal(pro.status, 200);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5,
      expiresAtMs: Date.parse("2030-01-01T00:00:00.000Z"), hasAdFree: true,
    });

    // Pro lapses: the marker now written by the grant keeps the lifetime AD_FREE.
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.now() - 1000, hasAdFree: true,
    }, "play_store");
    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_EXPIRED",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2020-01-01T00:00:00.000Z" }],
      },
    };
    const lapsed = await verify("tok-pro", "safetylog_pro_monthly_99");
    assert.equal(lapsed.status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 5, hasAdFree: true,
    });
  } finally {
    restore();
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify keeps the stored seat count instead of the snapshot's stale seats", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  // The signed snapshot still claims 5 seats from an older issue; the registry is the authority.
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-12", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE", seats: 5,
  }), env);
  await registry.setEntitlement("buyer@example.com", { tier: "FREE", paymentStatus: "ACTIVE", seats: 3 }, "owner");

  let play: { status: number; body?: Record<string, unknown> } = { status: 200, body: { purchaseState: 0 } };
  const restore = mockPlayFetch(() => play);
  resetPlayAccessTokenCache();
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    assert.equal((await verify("tok-seats", "safetylog_adfree_299")).status, 200);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 3, hasAdFree: true,
    });

    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      },
    };
    assert.equal((await verify("tok-pro-seats", "safetylog_pro_monthly_99")).status, 200);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 3,
      expiresAtMs: Date.parse("2030-01-01T00:00:00.000Z"), hasAdFree: true,
    });

    // The lapse downgrade writes the stored seat count too.
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 3, expiresAtMs: Date.now() - 1000, hasAdFree: true,
    }, "play_store");
    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_EXPIRED",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2020-01-01T00:00:00.000Z" }],
      },
    };
    assert.equal((await verify("tok-pro-seats", "safetylog_pro_monthly_99")).status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 3, hasAdFree: true,
    });
  } finally {
    restore();
    resetPlayAccessTokenCache();
  }
});

test("/v1/auth/email issues authTime and sessionVersion, refresh carries them, and password rotation revokes old chains", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const created = await req(env, "/v1/admin/credential", "POST", {
    email: "tech@example.com", password: "password1234", role: "MANAGER",
  }, ownerTok);
  assert.equal(created.status, 200);

  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" });
  assert.equal(signIn.status, 200);
  const snapshot1 = (await signIn.json() as { snapshot: string }).snapshot;
  const first = await readSnapshot(snapshot1, env);
  assert.ok(typeof first?.authTime === "number" && Math.abs(first.authTime - Math.floor(Date.now() / 1000)) <= 2);
  assert.equal(first?.sessionVersion, 1);
  assert.equal(first?.role, "MANAGER");

  const refreshedRes = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot1);
  assert.equal(refreshedRes.status, 200);
  const snapshot2 = (await refreshedRes.json() as { snapshot: string }).snapshot;
  const refreshed = await readSnapshot(snapshot2, env);
  assert.equal(refreshed?.authTime, first?.authTime, "authTime is carried unchanged across refresh");
  assert.equal(refreshed?.sessionVersion, 1);

  // Rotating the password bumps the credential version and kills the old refresh chain.
  const rotate = await req(env, "/v1/admin/credential", "POST", {
    email: "tech@example.com", password: "new-password-1234", role: "MANAGER",
  }, ownerTok);
  assert.equal(rotate.status, 200);
  const stale = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot2);
  assert.equal(stale.status, 401);
  assert.match((await stale.json() as { message: string }).message, /Session revoked/);
  assert.equal((await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" })).status, 401);
  const reSignIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "new-password-1234" });
  assert.equal(reSignIn.status, 200);
  const snapshot3 = (await reSignIn.json() as { snapshot: string }).snapshot;
  const fresh = await readSnapshot(snapshot3, env);
  assert.equal(fresh?.sessionVersion, 2);
  const freshRefresh = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot3);
  assert.equal(freshRefresh.status, 200);

  // A role change preserves sessionVersion, so the current chain keeps working.
  await req(env, "/v1/admin/role", "POST", { email: "tech@example.com", role: "USER" }, ownerTok);
  const afterRole = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot3);
  assert.equal(afterRole.status, 200);
  assert.equal((await readSnapshot((await afterRole.json() as { snapshot: string }).snapshot, env))?.role, "USER");
});

test("/v1/auth/refresh keeps legacy credential records and legacy snapshots working", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  // Legacy snapshot for an inspector credential: no authTime, no sessionVersion.
  const legacySnapshot = await issueSnapshot(
    claims({ sub: "email:legacy@example.com", email: "legacy@example.com", role: "USER", authTime: undefined, sessionVersion: undefined }),
    env
  );
  // No credential yet: rejected.
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, legacySnapshot)).status, 401);

  // Legacy credential record written without sessionVersion reads as version 0.
  const digest = Array.from(
    new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode("legacy@example.com")))
  ).map((b) => b.toString(16).padStart(2, "0")).join("");
  const created = await setCredential(kv, "legacy@example.com", "password1234", "USER");
  await kv.put(`cred:${digest}`, JSON.stringify({ salt: created.salt, hash: created.hash, role: "USER" }));
  assert.equal((await getCredential(kv, "legacy@example.com"))?.sessionVersion, 0);

  const before = Math.floor(Date.now() / 1000);
  const refreshedRes = await req(env, "/v1/auth/refresh", "POST", undefined, legacySnapshot);
  assert.equal(refreshedRes.status, 200);
  const payload = await readSnapshot((await refreshedRes.json() as { snapshot: string }).snapshot, env);
  assert.equal(payload?.sessionVersion, 0);
  // The legacy snapshot had no authTime, so the refresh chain falls back to its iat.
  assert.deepEqual(payload?.authTime, legacySnapshot ? (await readSnapshot(legacySnapshot, env, { expiredGraceSeconds: 1 }))?.iat : undefined);
  assert.ok(payload && payload.authTime !== undefined && payload.authTime <= before);

  // Rotating the password fails the legacy chain (version 0 -> 1).
  await setCredential(kv, "legacy@example.com", "password5678", "USER");
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, legacySnapshot)).status, 401);
});

test("/v1/auth/refresh enforces the absolute session ceiling for credential and Google sessions", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const now = Math.floor(Date.now() / 1000);
  await setCredential(kv, "tech@example.com", "password1234", "MANAGER");

  // Google session past the default 30-day ceiling.
  const oldGoogle = await issueSnapshot(claims({
    sub: "google-old", email: "owner@example.com", role: "OWNER", authTime: now - 31 * 86400,
  }), env);
  const oldGoogleRes = await req(env, "/v1/auth/refresh", "POST", undefined, oldGoogle);
  assert.equal(oldGoogleRes.status, 401);
  assert.match((await oldGoogleRes.json() as { message: string }).message, /Session expired/);

  const recentGoogle = await issueSnapshot(claims({
    sub: "google-recent", email: "owner@example.com", role: "OWNER", authTime: now - 29 * 86400,
  }), env);
  const recentRes = await req(env, "/v1/auth/refresh", "POST", undefined, recentGoogle);
  assert.equal(recentRes.status, 200);
  const recent = await readSnapshot((await recentRes.json() as { snapshot: string }).snapshot, env);
  assert.equal(recent?.authTime, now - 29 * 86400, "ceiling check never resets authTime");

  // Legacy snapshots without authTime fall back to iat.
  const legacyOld = await issueSnapshot(claims({
    sub: "google-legacy", email: "owner@example.com", role: "OWNER", iat: now - 31 * 86400, exp: now + 900,
  }), env);
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, legacyOld)).status, 401);

  // Custom ceiling: a 3600s ceiling rejects a 3601s-old session and keeps a recent one.
  const shortEnv: Env = { ...makeEnv(fakeKv(), "owner@example.com"), MAX_SESSION_SECONDS: "3600" };
  assert.equal(maxSessionSeconds(shortEnv), 3600);
  assert.equal((await req(shortEnv, "/v1/auth/refresh", "POST", undefined, await issueSnapshot(claims({
    sub: "google-x", email: "owner@example.com", role: "OWNER", authTime: now - 3601,
  }), shortEnv))).status, 401);
  assert.equal((await req(shortEnv, "/v1/auth/refresh", "POST", undefined, await issueSnapshot(claims({
    sub: "google-y", email: "owner@example.com", role: "OWNER", authTime: now - 3500,
  }), shortEnv))).status, 200);

  // Credential session past the ceiling is rejected even with a matching sessionVersion.
  const credential = await import("../src/credentials");
  const record = await credential.getCredential(kv, "tech@example.com");
  const oldEmail = await issueSnapshot(claims({
    sub: "email:tech@example.com", email: "tech@example.com", role: "MANAGER",
    authTime: now - 31 * 86400, sessionVersion: record?.sessionVersion,
  }), env);
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, oldEmail)).status, 401);

  // Numeric env parsing/clamping.
  assert.equal(maxSessionSeconds(makeEnv()), 30 * 86400);
  assert.equal(maxSessionSeconds({ ...makeEnv(), MAX_SESSION_SECONDS: "" }), 30 * 86400);
  assert.equal(maxSessionSeconds({ ...makeEnv(), MAX_SESSION_SECONDS: "soon" }), 30 * 86400);
  assert.equal(maxSessionSeconds({ ...makeEnv(), MAX_SESSION_SECONDS: "1" }), 60);
  assert.equal(maxSessionSeconds({ ...makeEnv(), MAX_SESSION_SECONDS: "999999999" }), 31536000);
});

test("/v1/auth/exchange issues authTime without sessionVersion and returns 503 when Google JWKS is unavailable", async () => {
  const env = makeEnv(fakeKv(), "owner@example.com");
  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  const nonce = "nonce-ceiling";
  const idTokenClaims = {
    iss: "https://accounts.google.com",
    aud: "web-client-id",
    sub: "google-sub-ceil",
    email: "owner@example.com",
    email_verified: true,
    iat: now - 5,
    exp: now + 600,
    nonce,
  };
  try {
    const res = await req(env, "/v1/auth/exchange", "POST", { idToken: await fixture.sign(idTokenClaims), nonce });
    assert.equal(res.status, 200);
    const snapshot = await readSnapshot((await res.json() as { snapshot: string }).snapshot, env);
    assert.ok(typeof snapshot?.authTime === "number" && Math.abs(snapshot.authTime - now) <= 2);
    assert.equal(snapshot?.sessionVersion, undefined, "Google sessions never carry a credential sessionVersion");

    const refreshed = await req(env, "/v1/auth/refresh", "POST", undefined, (await (await req(env, "/v1/auth/exchange", "POST", { idToken: await fixture.sign(idTokenClaims), nonce })).json() as { snapshot: string }).snapshot);
    assert.equal(refreshed.status, 200);
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }

  // JWKS fetch failure is a retryable 503, not a 500 or a 401.
  const originalFetch = globalThis.fetch;
  const shapedToken = `${encodeJsonSegment({ alg: "RS256", kid: "kid-unavailable" })}.${encodeJsonSegment(idTokenClaims)}.AAAA`;
  try {
    for (const mode of ["throw", "503"] as const) {
      resetGoogleJwksCache();
      globalThis.fetch = (async () => {
        if (mode === "throw") throw new TypeError("fetch failed");
        return new Response("{}", { status: 503 });
      }) as typeof fetch;
      const res = await req(env, "/v1/auth/exchange", "POST", { idToken: shapedToken, nonce });
      assert.equal(res.status, 503, mode);
      assert.equal((await res.json() as { error: string }).error, "verification_unavailable");
    }
    // A malformed token is still a 401 without touching JWKS.
    assert.equal((await req(env, "/v1/auth/exchange", "POST", { idToken: "not-a-jwt", nonce })).status, 401);
  } finally {
    globalThis.fetch = originalFetch;
    resetGoogleJwksCache();
  }
});

test("/v1/admin/team roster roles drive the next snapshot and MANAGER cannot create, edit or remove ACCOUNT_ADMIN rows", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const managerTok = await issueSnapshot(claims({ email: "manager@example.com", role: "MANAGER" }), env);

  const setTeam = (token: string, members: unknown[]) =>
    req(env, "/v1/admin/team", "PUT", { members }, token);

  const admin = { id: "a1", email: "admin@example.com", name: "Admin", role: "ACCOUNT_ADMIN", isActive: true };
  const member = { id: "m1", email: "member@example.com", name: "Member", role: "USER", isActive: true };
  assert.equal((await setTeam(ownerTok, [member, admin])).status, 200);

  // Roster promotion is reflected in the next snapshot via a real Google exchange.
  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  const exchangeRole = async (email: string): Promise<string | undefined> => {
    const nonce = `nonce-${email}`;
    const res = await req(env, "/v1/auth/exchange", "POST", {
      idToken: await fixture.sign({
        iss: "https://accounts.google.com", aud: "web-client-id", sub: `sub-${email}`, email,
        email_verified: true, iat: now - 5, exp: now + 600, nonce,
      }),
      nonce,
    });
    assert.equal(res.status, 200);
    return (await readSnapshot((await res.json() as { snapshot: string }).snapshot, env))?.role;
  };
  try {
    await setTeam(ownerTok, [{ ...member, role: "MANAGER" }, admin]);
    assert.equal(await exchangeRole("member@example.com"), "MANAGER");

    await setTeam(ownerTok, [{ ...member, role: "USER" }, admin]);
    assert.equal(await exchangeRole("member@example.com"), "USER");

    // Inactive members lose the roster role.
    await setTeam(ownerTok, [{ ...member, role: "MANAGER", isActive: false }, admin]);
    assert.equal(await exchangeRole("member@example.com"), "USER");

    // The owner stays OWNER even with a USER roster row.
    await setTeam(ownerTok, [{ ...member, id: "o1", email: "owner@example.com", name: "Owner", role: "USER" }, admin]);
    assert.equal(await exchangeRole("owner@example.com"), "OWNER");
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }

  // A MANAGER cannot drop or alter the OWNER-allowlisted roster row.
  const ownerRow = { id: "o1", email: "owner@example.com", name: "Owner", role: "USER", isActive: true };
  const dropOwner = await setTeam(managerTok, [{ ...member, role: "USER" }, admin]);
  assert.equal(dropOwner.status, 403);
  assert.deepEqual(await dropOwner.json(), { error: "owner_role_forbidden" });
  assert.equal((await setTeam(managerTok, [{ ...ownerRow, role: "MANAGER" }, admin])).status, 403);
  assert.equal((await setTeam(managerTok, [{ ...ownerRow, isActive: false }, admin])).status, 403);

  // Reset to a roster without the owner row for the admin-protection checks.
  assert.equal((await setTeam(ownerTok, [{ ...member, role: "USER" }, admin])).status, 200);

  // MANAGER cannot promote to ACCOUNT_ADMIN, remove an existing admin, disable one or demote one.
  assert.equal((await setTeam(managerTok, [member, admin, { ...member, id: "m2", email: "new@example.com", role: "ACCOUNT_ADMIN" }])).status, 403);
  const removed = await setTeam(managerTok, [member]);
  assert.equal(removed.status, 403);
  assert.deepEqual(await removed.json(), { error: "admin_role_forbidden" });
  assert.equal((await setTeam(managerTok, [member, { ...admin, role: "MANAGER" }])).status, 403);
  assert.equal((await setTeam(managerTok, [member, { ...admin, isActive: false }])).status, 403);
  assert.equal((await setTeam(managerTok, [member])).status, 403);
  // Duplicate-email reordering trick: admin listed first as USER, then as ACCOUNT_ADMIN.
  const reorder = await setTeam(managerTok, [
    { ...admin, role: "USER", isActive: true }, admin, member,
  ]);
  assert.equal(reorder.status, 400);
  assert.deepEqual(await reorder.json(), { error: "invalid_members" });
  assert.equal((await new Registry(kv, ["owner@example.com"]).getTeam()).find((row) => row.email === "admin@example.com")?.role, "ACCOUNT_ADMIN");
  // A manager edit that keeps the admin row intact is allowed.
  assert.equal((await setTeam(managerTok, [{ ...member, name: "Renamed" }, admin])).status, 200);
  // An OWNER (or ACCOUNT_ADMIN) may remove the admin row.
  assert.equal((await setTeam(ownerTok, [{ ...member, name: "Renamed" }])).status, 200);
});

test("/v1/admin/team keeps the issued token under 24 KiB and rejects oversized rosters with team_too_large", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const put = (members: unknown[]) => req(env, "/v1/admin/team", "PUT", { members }, ownerTok);

  const bigMember = (i: number) => ({
    id: `m${i}`.padEnd(128, "d"),
    email: `${`m${i}`.padEnd(306, "e")}@x.com`,
    name: "n".repeat(200),
    role: "USER",
    isActive: true,
  });
  const nearCap = Array.from({ length: 20 }, (_, i) => bigMember(i));
  const accepted = await put(nearCap);
  assert.equal(accepted.status, 200);
  const body = await accepted.json() as { snapshot: string; count: number };
  assert.equal(body.count, 20);
  const tokenBytes = new TextEncoder().encode(body.snapshot).length;
  assert.ok(tokenBytes < 24 * 1024, `snapshot JWT is ${tokenBytes} bytes, must stay under 24 KiB`);
  assert.equal((await readSnapshot(body.snapshot, env))?.team.length, 20);

  // 100 members with 200-char names serializes far past the 16 KiB budget.
  const tooLarge = Array.from({ length: 100 }, (_, i) => bigMember(i));
  const rejected = await put(tooLarge);
  assert.equal(rejected.status, 400);
  assert.deepEqual(await rejected.json(), { error: "team_too_large" });
  assert.equal((await new Registry(kv, ["owner@example.com"]).getTeam()).length, 20, "rejected roster leaves the stored roster intact");

  // Normal roster of 50 short members still fits.
  const normal = Array.from({ length: 50 }, (_, i) => ({
    id: `m${i}`, email: `m${i}@example.com`, name: "Member", role: "USER", isActive: true,
  }));
  assert.equal((await put(normal)).status, 200);

  // A poisoned oversized roster already in KV is truncated in the issued snapshot.
  const huge = Array.from({ length: 500 }, (_, i) => bigMember(i));
  await kv.put("team:default", JSON.stringify(huge));
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" });
  assert.equal(signIn.status, 200);
  const poisoned = await signIn.json() as { snapshot: string };
  assert.ok(new TextEncoder().encode(poisoned.snapshot).length < 24 * 1024);
  const truncated = await readSnapshot(poisoned.snapshot, env);
  assert.ok(truncated && truncated.team.length > 0 && truncated.team.length < 500);
});

test("email login failures back off per account with 429 and Retry-After after 5 failures", async () => {
  const kv = fakeKv();
  const env: Env = {
    ...makeEnv(kv, "owner@example.com"),
    AUTH_RATE_LIMIT_MAX: "1000",
    AUTH_RATE_LIMIT_WINDOW_SECONDS: "3600",
  };
  await setCredential(kv, "known@example.com", "password1234", "USER");
  const attempt = (email: string, password: string, ip = "203.0.113.60") =>
    req(env, "/v1/auth/email", "POST", { email, password }, undefined, { "CF-Connecting-IP": ip });

  for (let i = 0; i < 4; i += 1) {
    assert.equal((await attempt("known@example.com", "wrong-password")).status, 401);
  }
  // The 5th failure arms the 30s lockout.
  assert.equal((await attempt("known@example.com", "wrong-password")).status, 401);
  const locked = await attempt("known@example.com", "password1234");
  assert.equal(locked.status, 429);
  assert.deepEqual(await locked.json(), { error: "account_locked" });
  const retryAfter = Number(locked.headers.get("Retry-After"));
  assert.ok(Number.isFinite(retryAfter) && retryAfter >= 1 && retryAfter <= 30);
  assert.equal(locked.headers.get("Access-Control-Expose-Headers"), "Retry-After");

  // Unknown emails get the same lockout shape (no enumeration signal).
  for (let i = 0; i < 5; i += 1) {
    assert.equal((await attempt("nobody@example.com", "password1234", "203.0.113.61")).status, 401);
  }
  const unknownLocked = await attempt("nobody@example.com", "password1234", "203.0.113.61");
  assert.equal(unknownLocked.status, 429);
  assert.deepEqual(await unknownLocked.json(), { error: "account_locked" });

  // A success under the threshold clears the counter (separate account, not the locked one).
  await setCredential(kv, "reset@example.com", "password1234", "USER");
  for (let i = 0; i < 2; i += 1) {
    assert.equal((await attempt("reset@example.com", "wrong-password")).status, 401);
  }
  assert.equal((await attempt("reset@example.com", "password1234")).status, 200);
  for (let i = 0; i < 4; i += 1) {
    assert.equal((await attempt("reset@example.com", "wrong-password")).status, 401);
  }
  assert.equal((await attempt("reset@example.com", "password1234")).status, 200, "counter reset after a successful login");
});

test("rate limiter reads use the minimum KV cache TTL and failed counter writes fail open", async () => {
  const store = new Map<string, string>();
  const getOptions: Array<{ key: string; options: unknown }> = [];
  let failWrites = false;
  const kv = {
    get: async (key: string, options?: unknown) => {
      getOptions.push({ key, options });
      return store.get(key) ?? null;
    },
    put: async (key: string, value: string) => {
      if (failWrites && (key.startsWith("auth_rate:") || key.startsWith("login_fail:"))) throw new Error("kv write quota exceeded");
      store.set(key, value);
    },
    delete: async (key: string) => { store.delete(key); },
  } as unknown as KVNamespace;
  const env = makeEnv(kv, "owner@example.com");
  await setCredential(kv, "tech@example.com", "password1234", "USER");

  const ok = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.70" });
  assert.equal(ok.status, 200);
  const limiterReads = getOptions.filter((entry) => entry.key.startsWith("auth_rate:") || entry.key.startsWith("login_fail:"));
  assert.ok(limiterReads.length > 0);
  for (const read of limiterReads) assert.deepEqual(read.options, { cacheTtl: 30 }, read.key);

  // KV write quota exhausted: auth still succeeds (fail open) instead of 500.
  failWrites = true;
  const stillOk = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.71" });
  assert.equal(stillOk.status, 200);
  const stillWrong = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "wrong-password" }, undefined, { "CF-Connecting-IP": "203.0.113.71" });
  assert.equal(stillWrong.status, 401);
});

test("/v1/purchases/verify binds {email, productId} and never clears AD_FREE from a mismatched or legacy binding", async () => {
  const store = new Map<string, string>();
  const kv = {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => { store.delete(key); },
  } as unknown as KVNamespace;
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-19", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  let play: { status: number; body?: Record<string, unknown> } = { status: 200, body: { purchaseState: 0 } };
  const restore = mockPlayFetch(() => play);
  resetPlayAccessTokenCache();
  const bindingKeyFor = async (token: string) => {
    const digest = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(token))))
      .map((b) => b.toString(16).padStart(2, "0")).join("");
    return `purchase_token:${digest}`;
  };
  try {
    const verify = (token: string, productId: string) =>
      req(env, "/v1/purchases/verify", "POST", { purchaseToken: token, productId }, userToken);

    assert.equal((await verify("tok-adfree", "safetylog_adfree_299")).status, 200);
    assert.deepEqual(JSON.parse(store.get(await bindingKeyFor("tok-adfree")) ?? "null"), {
      email: "buyer@example.com", productId: "safetylog_adfree_299",
    });
    // The per-account binding index alias is written alongside the binding.
    assert.equal(
      store.get(`purchase_token_by_email:${await digestHex("buyer@example.com")}:${await digestHex("tok-adfree")}`),
      "safetylog_adfree_299"
    );

    // Bind a Pro token, then re-send it with the AD_FREE productId (the old 404-clears-hasAdFree bug).
    play = {
      status: 200,
      body: {
        subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      },
    };
    assert.equal((await verify("tok-pro", "safetylog_pro_monthly_99")).status, 200);
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: Date.now() - 1000, hasAdFree: true,
    }, "play_store");
    const lapsedPro = await registry.entitlementFor("buyer@example.com");
    play = { status: 404, body: {} };
    const mismatch = await verify("tok-pro", "safetylog_adfree_299");
    assert.equal(mismatch.status, 402);
    const mismatchBody = await mismatch.json() as { code: string; error: string };
    assert.equal(mismatchBody.error, "purchase_not_entitled");
    assert.equal(mismatchBody.code, "product_mismatch");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), lapsedPro, "mismatched productId no longer revokes AD_FREE");

    // Legacy bare-email binding (unknown product): AD_FREE is never revoked from it.
    await kv.put(await bindingKeyFor("tok-legacy"), "buyer@example.com");
    await registry.setEntitlement("buyer@example.com", {
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 1, hasAdFree: true,
    }, "play_store");
    const legacyBefore = await registry.entitlementFor("buyer@example.com");
    play = { status: 404, body: {} };
    const legacy = await verify("tok-legacy", "safetylog_adfree_299");
    assert.equal(legacy.status, 402);
    assert.equal((await legacy.json() as { code: string }).code, "product_mismatch");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), legacyBefore, "legacy binding keeps AD_FREE");

    // A legacy binding still blocks other accounts and malformed bindings fail closed.
    await kv.put(await bindingKeyFor("tok-other"), "someone-else@example.com");
    assert.equal((await verify("tok-other", "safetylog_adfree_299")).status, 403);
    await kv.put(await bindingKeyFor("tok-corrupt"), "{not json");
    assert.equal((await verify("tok-corrupt", "safetylog_adfree_299")).status, 403);
  } finally {
    restore();
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify keeps Enterprise seats operator-provisioned and rejects a malformed Android package as 503", async () => {
  const kv = fakeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-20", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);

  let play: { status: number; body?: Record<string, unknown> } = {
    status: 200,
    body: {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{
        productId: "safetylog_enterprise_monthly_seat", expiryTime: "2030-01-01T00:00:00.000Z", quantity: 5,
      }],
    },
  };
  const restore = mockPlayFetch(() => play);
  resetPlayAccessTokenCache();
  try {
    const verify = (target: Env = env) =>
      req(target, "/v1/purchases/verify", "POST", {
        purchaseToken: "tok-ent", productId: "safetylog_enterprise_monthly_seat",
      }, userToken);

    // Enterprise seats are provisioned by an admin; Play's line item is not treated as a seat count.
    await registry.setEntitlement("buyer@example.com", { tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 7 }, "owner");
    const res = await verify();
    assert.equal(res.status, 200);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 7, expiresAtMs: Date.parse("2030-01-01T00:00:00.000Z"),
    });

    // A malformed ANDROID_PACKAGE is our misconfiguration: 503, never a verdict.
    const badPackage: Env = { ...env, ANDROID_PACKAGE: "not a package!" };
    const unavailable = await verify(badPackage);
    assert.equal(unavailable.status, 503);
    assert.deepEqual(await unavailable.json(), { error: "verification_unavailable", reason: "Invalid Android package configuration" });
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 7, expiresAtMs: Date.parse("2030-01-01T00:00:00.000Z"),
    });
  } finally {
    restore();
    resetPlayAccessTokenCache();
  }
});

/** KV fake backed by an exposed map plus prefix listing, for deletion tests. */
function storeKv(): { kv: KVNamespace; store: Map<string, string> } {
  const store = new Map<string, string>();
  const kv = {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => { store.delete(key); },
    list: async (options?: { prefix?: string | null; limit?: number; cursor?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const all = [...store.keys()].filter((key) => key.startsWith(prefix)).sort();
      const start = options?.cursor ? Number(options.cursor) : 0;
      const limit = options?.limit ?? 1000;
      const page = all.slice(start, start + limit);
      const next = start + page.length;
      const keys = page.map((name) => ({ name }));
      if (next < all.length) return { list_complete: false, keys, cursor: String(next), cacheStatus: null };
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  return { kv, store };
}

async function digestHex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest)).map((b) => b.toString(16).padStart(2, "0")).join("");
}

test("DELETE /v1/account removes only the caller's server data and blocks the old refresh token", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await setCredential(kv, "buyer@example.com", "password1234", "MANAGER");
  await setCredential(kv, "other@example.com", "password1234", "ACCOUNT_ADMIN");
  await registry.setRole("buyer@example.com", "MANAGER", "owner@example.com");
  await registry.setRole("other@example.com", "ACCOUNT_ADMIN", "owner@example.com");
  await registry.setEntitlement("buyer@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 3, expiresAtMs: Date.now() + 86_400_000, hasAdFree: true,
  }, "play_store");
  await registry.setEntitlement("other@example.com", {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 5,
  }, "owner");
  await registry.setTeam([
    { id: "b", email: "buyer@example.com", name: "Buyer", role: "MANAGER", isActive: true },
    { id: "o", email: "other@example.com", name: "Other", role: "ACCOUNT_ADMIN", isActive: true },
  ]);
  const buyerHash = await digestHex("buyer@example.com");
  const otherHash = await digestHex("other@example.com");
  const buyerBinding = `purchase_token:${await digestHex("tok-buyer-json")}`;
  const buyerLegacy = `purchase_token:${await digestHex("tok-buyer-legacy")}`;
  const otherBinding = `purchase_token:${await digestHex("tok-other-json")}`;
  const otherLegacy = `purchase_token:${await digestHex("tok-other-legacy")}`;
  const buyerIndex1 = `purchase_token_by_email:${buyerHash}:${await digestHex("tok-buyer-json")}`;
  const buyerIndex2 = `purchase_token_by_email:${buyerHash}:${await digestHex("tok-buyer-legacy")}`;
  const otherIndex = `purchase_token_by_email:${otherHash}:${await digestHex("tok-other-json")}`;
  await kv.put(buyerBinding, JSON.stringify({ email: "buyer@example.com", productId: "safetylog_adfree_299" }));
  await kv.put(buyerLegacy, "Buyer@Example.com");
  await kv.put(otherBinding, JSON.stringify({ email: "other@example.com", productId: "safetylog_pro_monthly_99" }));
  await kv.put(otherLegacy, "other@example.com");
  await kv.put(buyerIndex1, "safetylog_adfree_299");
  await kv.put(buyerIndex2, "safetylog_adfree_299");
  await kv.put(otherIndex, "safetylog_pro_monthly_99");
  const loginFailKey = `login_fail:${await digestHex("buyer@example.com")}`;
  await kv.put(loginFailKey, JSON.stringify({ failures: 1, lockedUntil: 0 }));

  const buyerSnapshot = await issueSnapshot(claims({
    sub: "google-buyer", email: "buyer@example.com", role: "MANAGER", tier: "INDIVIDUAL_PRO",
    effectiveTier: "INDIVIDUAL_PRO", authTime: Math.floor(Date.now() / 1000) - 60,
  }), env);

  // No snapshot -> 401; no data touched.
  assert.equal((await req(env, "/v1/account", "DELETE")).status, 401);
  assert.ok((await getCredential(kv, "buyer@example.com")) !== null);

  const res = await req(env, "/v1/account", "DELETE", undefined, buyerSnapshot, { "CF-Connecting-IP": "203.0.113.90" });
  assert.equal(res.status, 200);
  assert.deepEqual(await res.json(), {
    ok: true,
    deleted: { credential: true, role: true, entitlement: true, rosterMember: true, bindings: 2 },
  });

  assert.equal(await getCredential(kv, "buyer@example.com"), null);
  assert.ok((await getCredential(kv, "other@example.com")) !== null);
  assert.equal(await registry.hasRoleEntry("buyer@example.com"), false);
  assert.equal(await registry.hasRoleEntry("other@example.com"), true);
  assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
    tier: "FREE", paymentStatus: "ACTIVE", seats: 1,
  });
  assert.deepEqual(await registry.entitlementFor("other@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 5,
  });
  assert.deepEqual((await registry.getTeam()).map((member) => member.email), ["other@example.com"]);
  assert.equal(store.has(buyerBinding), false);
  assert.equal(store.has(buyerLegacy), false);
  assert.equal(store.has(buyerIndex1), false);
  assert.equal(store.has(buyerIndex2), false);
  assert.equal(store.has(otherBinding), true);
  assert.equal(store.has(otherLegacy), true);
  assert.equal(store.has(otherIndex), true);
  assert.equal(store.has(loginFailKey), false);
  assert.ok(store.has(`deleted:${await digestHex("buyer@example.com")}`));

  // Fresh claims for the deleted account are back to the default USER/FREE with no roster row.
  const claimsAfter = await registry.claimsFor({ email: "buyer@example.com", subject: "google-buyer", name: null }, 900);
  assert.equal(claimsAfter.role, "USER");
  assert.equal(claimsAfter.tier, "FREE");
  assert.equal(claimsAfter.effectiveTier, "FREE");
  assert.deepEqual(claimsAfter.team.map((member) => member.email), ["other@example.com"]);

  // Snapshots issued before deletion can no longer refresh.
  const stale = await req(env, "/v1/auth/refresh", "POST", undefined, buyerSnapshot);
  assert.equal(stale.status, 401);
  assert.equal((await stale.json() as { error: string }).error, "account_deleted");

  // Repeated deletion is safe and reports nothing left to delete; the POST alias accepts no email
  // parameter and never touches another account.
  const repeat = await req(env, "/v1/account/delete", "POST", { email: "other@example.com" }, buyerSnapshot, {
    "CF-Connecting-IP": "203.0.113.90",
  });
  assert.equal(repeat.status, 200);
  assert.deepEqual(await repeat.json(), {
    ok: true,
    deleted: { credential: false, role: false, entitlement: false, rosterMember: false, bindings: 0 },
  });
  assert.ok((await getCredential(kv, "other@example.com")) !== null);
  assert.equal((await registry.entitlementFor("other@example.com")).seats, 5);
  assert.equal(store.has(otherBinding), true);
});

test("a fresh Google exchange after account deletion creates a clean account and keeps the tombstone", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await registry.setRole("buyer@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("buyer@example.com", {
    tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 2, hasAdFree: true,
  }, "play_store");
  await registry.setTeam([{ id: "b", email: "buyer@example.com", name: "Buyer", role: "MANAGER", isActive: true }]);

  const buyerSnapshot = await issueSnapshot(claims({
    sub: "google-buyer", email: "buyer@example.com", role: "MANAGER", tier: "AD_FREE",
    effectiveTier: "AD_FREE", authTime: Math.floor(Date.now() / 1000) - 30,
  }), env);
  const deleted = await req(env, "/v1/account", "DELETE", undefined, buyerSnapshot, { "CF-Connecting-IP": "203.0.113.91" });
  assert.equal(deleted.status, 200);
  assert.ok(store.has(`deleted:${await digestHex("buyer@example.com")}`));

  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  try {
    const nonce = "nonce-after-delete";
    const res = await req(env, "/v1/auth/exchange", "POST", {
      idToken: await fixture.sign({
        iss: "https://accounts.google.com", aud: "web-client-id", sub: "google-buyer",
        email: "buyer@example.com", email_verified: true, iat: now - 5, exp: now + 600, nonce,
      }),
      nonce,
    });
    assert.equal(res.status, 200);
    const body = await res.json() as { snapshot: string; role: string };
    assert.equal(body.role, "USER");
    const snapshot = await readSnapshot(body.snapshot, env);
    assert.equal(snapshot?.role, "USER");
    assert.equal(snapshot?.tier, "FREE");
    assert.equal(snapshot?.effectiveTier, "FREE");
    assert.deepEqual(snapshot?.team, [], "deleted member row stays removed");
    const tombstoneKey = `deleted:${await digestHex("buyer@example.com")}`;
    assert.equal(store.has(tombstoneKey), true, "fresh sign-in keeps the tombstone");
    const tombstoneEpoch = Number(store.get(tombstoneKey));
    assert.ok(typeof snapshot?.authTime === "number" && snapshot.authTime > tombstoneEpoch, "fresh authTime lands after the tombstone");
    assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, body.snapshot)).status, 200);
    // The pre-deletion token stays rejected on read and refresh routes even after the fresh sign-in.
    for (const [path, method] of [["/v1/me", "GET"], ["/v1/auth/refresh", "POST"]] as const) {
      const stale = await req(env, path, method, undefined, buyerSnapshot, { "CF-Connecting-IP": "203.0.113.91" });
      assert.equal(stale.status, 401, `${method} ${path}`);
      assert.equal((await stale.json() as { error: string }).error, "account_deleted");
    }
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }
});

test("email-credential account deletion removes the login and a re-provisioned credential signs in fresh", async () => {
  const { kv } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const registry = new Registry(kv, ["owner@example.com"]);
  await setCredential(kv, "tech@example.com", "password1234", "MANAGER");
  await registry.setEntitlement("tech@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1 }, "owner");

  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.92" });
  assert.equal(signIn.status, 200);
  const snapshot = (await signIn.json() as { snapshot: string }).snapshot;
  const deleted = await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.92" });
  assert.equal(deleted.status, 200);
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, snapshot)).status, 401);
  assert.equal((await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.92" })).status, 401);

  // An OWNER can re-provision the inspector login; the next explicit sign-in starts fresh.
  const recreated = await req(env, "/v1/admin/credential", "POST", {
    email: "tech@example.com", password: "new-password-1234", role: "USER",
  }, ownerTok);
  assert.equal(recreated.status, 200);
  const fresh = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "new-password-1234" }, undefined, { "CF-Connecting-IP": "203.0.113.92" });
  assert.equal(fresh.status, 200);
  const freshBody = await fresh.json() as { snapshot: string; role: string };
  assert.equal(freshBody.role, "USER");
  const payload = await readSnapshot(freshBody.snapshot, env);
  assert.equal(payload?.tier, "FREE");
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, freshBody.snapshot)).status, 200);
});

test("OWNER-allowlisted account deletion clears stored data while the configured OWNER role remains", async () => {
  const { kv } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await registry.setEntitlement("owner@example.com", { tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 4 }, "owner");
  await registry.setTeam([
    { id: "o", email: "owner@example.com", name: "Owner", role: "USER", isActive: true },
    { id: "m", email: "member@example.com", name: "Member", role: "MANAGER", isActive: true },
  ]);
  const bindingKey = `purchase_token:${await digestHex("tok-owner")}`;
  const bindingIndexKey = `purchase_token_by_email:${await digestHex("owner@example.com")}:${await digestHex("tok-owner")}`;
  await kv.put(bindingKey, JSON.stringify({ email: "owner@example.com", productId: "safetylog_pro_monthly_99" }));
  await kv.put(bindingIndexKey, "safetylog_pro_monthly_99");

  const ownerSnapshot = await issueSnapshot(claims({
    sub: "google-owner", email: "owner@example.com", role: "OWNER", authTime: Math.floor(Date.now() / 1000) - 10,
  }), env);
  const res = await req(env, "/v1/account", "DELETE", undefined, ownerSnapshot, { "CF-Connecting-IP": "203.0.113.93" });
  assert.equal(res.status, 200);
  assert.deepEqual(await res.json(), {
    ok: true,
    deleted: { credential: false, role: false, entitlement: true, rosterMember: true, bindings: 1 },
  });
  assert.deepEqual(await registry.entitlementFor("owner@example.com"), {
    tier: "FREE", paymentStatus: "ACTIVE", seats: 1,
  });
  assert.deepEqual((await registry.getTeam()).map((member) => member.email), ["member@example.com"]);

  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  try {
    const nonce = "nonce-owner-again";
    const exchange = await req(env, "/v1/auth/exchange", "POST", {
      idToken: await fixture.sign({
        iss: "https://accounts.google.com", aud: "web-client-id", sub: "google-owner",
        email: "owner@example.com", email_verified: true, iat: now - 5, exp: now + 600, nonce,
      }),
      nonce,
    });
    assert.equal(exchange.status, 200);
    const snapshot = await readSnapshot((await exchange.json() as { snapshot: string }).snapshot, env);
    assert.equal(snapshot?.role, "OWNER", "OWNER_EMAILS still grants OWNER after deletion");
    assert.equal(snapshot?.tier, "FREE");
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }
});

test("a pre-deletion snapshot is rejected on every authenticated route until a fresh sign-in", async () => {
  const { kv } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await registry.setRole("buyer@example.com", "MANAGER", "owner@example.com");
  await registry.setRole("admin@example.com", "ACCOUNT_ADMIN", "owner@example.com");

  const buyerSnapshot = await issueSnapshot(claims({
    sub: "google-buyer", email: "buyer@example.com", role: "MANAGER", tier: "FREE", effectiveTier: "FREE",
    authTime: Math.floor(Date.now() / 1000) - 30,
  }), env);
  const adminSnapshot = await issueSnapshot(claims({
    sub: "google-admin", email: "admin@example.com", role: "ACCOUNT_ADMIN",
    authTime: Math.floor(Date.now() / 1000) - 30,
  }), env);
  const deleted = await req(env, "/v1/account", "DELETE", undefined, buyerSnapshot, { "CF-Connecting-IP": "203.0.113.94" });
  assert.equal(deleted.status, 200);

  const expectDeleted = async (path: string, method: string, body?: unknown, token = buyerSnapshot) => {
    const res = await req(env, path, method, body, token, { "CF-Connecting-IP": "203.0.113.95" });
    assert.equal(res.status, 401, `${method} ${path}`);
    assert.equal((await res.json() as { error: string }).error, "account_deleted", `${method} ${path}`);
  };
  await expectDeleted("/v1/me", "GET");
  await expectDeleted("/v1/admin/entitlement", "POST", { email: "buyer@example.com", tier: "ENTERPRISE", seats: 2 });
  await expectDeleted("/v1/admin/team", "PUT", { members: [] });
  await expectDeleted("/v1/purchases/verify", "POST", { purchaseToken: "tok", productId: "safetylog_adfree_299" });
  await expectDeleted("/v1/auth/refresh", "POST");
  // Another account's snapshot is unaffected.
  assert.equal((await req(env, "/v1/me", "GET", undefined, adminSnapshot)).status, 200);

  // A fresh Google sign-in lands after the retained tombstone and works on authenticated routes.
  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  try {
    const nonce = "nonce-revive";
    const exchange = await req(env, "/v1/auth/exchange", "POST", {
      idToken: await fixture.sign({
        iss: "https://accounts.google.com", aud: "web-client-id", sub: "google-buyer",
        email: "buyer@example.com", email_verified: true, iat: now - 5, exp: now + 600, nonce,
      }),
      nonce,
    });
    assert.equal(exchange.status, 200);
    const fresh = (await exchange.json() as { snapshot: string }).snapshot;
    const me = await req(env, "/v1/me", "GET", undefined, fresh);
    assert.equal(me.status, 200);
    const meBody = await me.json() as { role: string; tier: string };
    assert.equal(meBody.role, "USER");
    assert.equal(meBody.tier, "FREE");
    // The pre-deletion token is still rejected even now that a fresh account exists.
    await expectDeleted("/v1/me", "GET");
    await expectDeleted("/v1/auth/refresh", "POST");
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }
});

test("password rotation rejects an existing snapshot on read and write routes, not just refresh", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  await setCredential(kv, "tech@example.com", "password1234", "MANAGER");
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.99" });
  assert.equal(signIn.status, 200);
  const oldToken = (await signIn.json() as { snapshot: string }).snapshot;
  assert.equal((await readSnapshot(oldToken, env))?.sessionVersion, 1);
  assert.equal((await req(env, "/v1/me", "GET", undefined, oldToken)).status, 200);

  // Rotate the password (bumps sessionVersion to 2).
  const rotated = await req(env, "/v1/admin/credential", "POST", {
    email: "tech@example.com", password: "new-password-1234", role: "MANAGER",
  }, ownerTok);
  assert.equal(rotated.status, 200);

  for (const [path, method, body] of [
    ["/v1/me", "GET", undefined],
    ["/v1/admin/entitlement", "POST", { email: "someone@example.com", tier: "ENTERPRISE", seats: 1 }],
    ["/v1/admin/team", "PUT", { members: [] }],
    ["/v1/auth/refresh", "POST", undefined],
  ] as const) {
    const res = await req(env, path, method, body, oldToken, { "CF-Connecting-IP": "203.0.113.99" });
    assert.equal(res.status, 401, `${method} ${path}`);
    assert.match((await res.json() as { message: string }).message, /Session revoked/, `${method} ${path}`);
  }

  const fresh = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "new-password-1234" }, undefined, { "CF-Connecting-IP": "203.0.113.99" });
  assert.equal(fresh.status, 200);
  assert.equal((await req(env, "/v1/me", "GET", undefined, (await fresh.json() as { snapshot: string }).snapshot)).status, 200);
});

test("deleting an inspector credential revokes its existing snapshots and same-second re-sign-in is not self-rejected", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  await setCredential(kv, "tech@example.com", "password1234", "MANAGER");
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.100" });
  assert.equal(signIn.status, 200);
  const oldToken = (await signIn.json() as { snapshot: string }).snapshot;

  const removed = await req(env, "/v1/admin/credential", "DELETE", { email: "tech@example.com" }, ownerTok);
  assert.equal(removed.status, 200);
  const techHash = await digestHex("tech@example.com");
  assert.ok(store.has(`revoked:${techHash}`), "credential removal writes its revocation marker");
  assert.equal(store.has(`deleted:${techHash}`), false, "credential removal does not write the account-deletion tombstone");

  for (const [path, method] of [["/v1/me", "GET"], ["/v1/auth/refresh", "POST"]] as const) {
    const res = await req(env, path, method, undefined, oldToken, { "CF-Connecting-IP": "203.0.113.100" });
    assert.equal(res.status, 401, `${method} ${path}`);
    assert.equal((await res.json() as { error: string }).error, "account_deleted");
  }

  // Simulate a same-second edge: completed deletion tombstone at/after "now"; a fresh sign-in
  // must still land after it.
  const futureTombstone = Math.floor(Date.now() / 1000) + 50;
  const edgeHash = await digestHex("edge@example.com");
  await kv.put(`deleted:${edgeHash}`, String(futureTombstone));
  await kv.put(`deleted_done:${edgeHash}`, String(futureTombstone));
  const edgeCredential = await setCredential(kv, "edge@example.com", "password1234", "USER");
  assert.ok(edgeCredential.sessionVersion >= 1);
  const edgeSignIn = await req(env, "/v1/auth/email", "POST", { email: "edge@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.100" });
  assert.equal(edgeSignIn.status, 200);
  const edgeSnapshot = (await edgeSignIn.json() as { snapshot: string }).snapshot;
  const edgePayload = await readSnapshot(edgeSnapshot, env);
  assert.equal(edgePayload?.authTime, futureTombstone + 1, "same-second sign-in bumps past the tombstone epoch");
  assert.equal((await req(env, "/v1/me", "GET", undefined, edgeSnapshot)).status, 200, "fresh snapshot is not self-rejected");

  // A snapshot stamped exactly at the tombstone epoch is still rejected.
  const atTombstone = await issueSnapshot(claims({
    sub: "email:edge@example.com", email: "edge@example.com", role: "USER",
    authTime: futureTombstone, sessionVersion: edgeCredential.sessionVersion,
  }), env);
  const rejected = await req(env, "/v1/me", "GET", undefined, atTombstone, { "CF-Connecting-IP": "203.0.113.100" });
  assert.equal(rejected.status, 401);
  assert.equal((await rejected.json() as { error: string }).error, "account_deleted");
});

test("credential sessionVersion stays monotonic across account deletion and re-provisioning", async () => {
  const { kv } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  await setCredential(kv, "tech@example.com", "password1234", "USER");

  const signIn1 = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.96" });
  assert.equal(signIn1.status, 200);
  const snapshot1 = (await signIn1.json() as { snapshot: string }).snapshot;
  assert.equal((await readSnapshot(snapshot1, env))?.sessionVersion, 1);

  assert.equal((await req(env, "/v1/account", "DELETE", undefined, snapshot1, { "CF-Connecting-IP": "203.0.113.96" })).status, 200);
  const reprovision = await req(env, "/v1/admin/credential", "POST", {
    email: "tech@example.com", password: "new-password-1234", role: "USER",
  }, ownerTok);
  assert.equal(reprovision.status, 200);

  // The re-provisioned credential has version 2, so the old v1 email token is rejected by the
  // credential-version check (it precedes the tombstone check) before anyone signs in again.
  const staleBefore = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot1);
  assert.equal(staleBefore.status, 401);
  assert.match((await staleBefore.json() as { message: string }).message, /Session revoked/);

  const signIn2 = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "new-password-1234" }, undefined, { "CF-Connecting-IP": "203.0.113.96" });
  assert.equal(signIn2.status, 200);
  const snapshot2 = (await signIn2.json() as { snapshot: string }).snapshot;
  assert.equal((await readSnapshot(snapshot2, env))?.sessionVersion, 2, "re-provisioned credential does not restart at 1");

  // The pre-deletion token stays rejected on read and refresh routes after the fresh sign-in.
  const staleMe = await req(env, "/v1/me", "GET", undefined, snapshot1, { "CF-Connecting-IP": "203.0.113.96" });
  assert.equal(staleMe.status, 401);
  assert.match((await staleMe.json() as { message: string }).message, /Session revoked/);
  const staleAfter = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot1);
  assert.equal(staleAfter.status, 401);
  assert.match((await staleAfter.json() as { message: string }).message, /Session revoked/);
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, snapshot2)).status, 200);

  // A token landed after the tombstone but carrying the old credential version is rejected too.
  const snapshot2Claims = await readSnapshot(snapshot2, env);
  const oldVersionNewToken = await issueSnapshot(claims({
    sub: "email:tech@example.com", email: "tech@example.com", role: "USER",
    authTime: snapshot2Claims?.authTime, sessionVersion: 1,
  }), env);
  const versionRejected = await req(env, "/v1/me", "GET", undefined, oldVersionNewToken, { "CF-Connecting-IP": "203.0.113.96" });
  assert.equal(versionRejected.status, 401);
  assert.match((await versionRejected.json() as { message: string }).message, /Session revoked/);

  // A second cycle increments again.
  assert.equal((await req(env, "/v1/account", "DELETE", undefined, snapshot2, { "CF-Connecting-IP": "203.0.113.96" })).status, 200);
  await req(env, "/v1/admin/credential", "POST", { email: "tech@example.com", password: "third-password-1234", role: "USER" }, ownerTok);
  const signIn3 = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "third-password-1234" }, undefined, { "CF-Connecting-IP": "203.0.113.96" });
  assert.equal((await readSnapshot((await signIn3.json() as { snapshot: string }).snapshot, env))?.sessionVersion, 3);
});

test("login failure lockout ladder reaches the 10- and 15-failure tiers and does not re-lock on a single post-expiry failure", async () => {
  const { kv } = storeKv();
  const env: Env = {
    ...makeEnv(kv, "owner@example.com"),
    AUTH_RATE_LIMIT_MAX: "1000",
    AUTH_RATE_LIMIT_WINDOW_SECONDS: "3600",
  };
  await setCredential(kv, "victim@example.com", "password1234", "USER");
  const failureKey = `login_fail:${await digestHex("victim@example.com")}`;
  const now = Math.floor(Date.now() / 1000);
  const attempt = (password: string) =>
    req(env, "/v1/auth/email", "POST", { email: "victim@example.com", password }, undefined, { "CF-Connecting-IP": "203.0.113.97" });
  const readRecord = async () =>
    JSON.parse((await kv.get(failureKey)) ?? "null") as { failures: number; lockedUntil: number } | null;
  const expireLock = async (failures: number) => {
    await kv.put(failureKey, JSON.stringify({ failures, lockedUntil: Math.floor(Date.now() / 1000) - 1 }));
  };

  // 5 failures arm the 30s lock.
  for (let i = 0; i < 5; i += 1) assert.equal((await attempt("wrong-password")).status, 401);
  const tier5 = await readRecord();
  assert.equal(tier5?.failures, 5);
  assert.ok((tier5?.lockedUntil ?? 0) > now);
  const lock5 = await attempt("password1234");
  assert.equal(lock5.status, 429);
  assert.ok(Number(lock5.headers.get("Retry-After")) <= 30);

  // After the lock expires, one more failure accumulates (6) without re-locking (between tiers).
  await expireLock(5);
  assert.equal((await attempt("wrong-password")).status, 401);
  const afterSix = await readRecord();
  assert.equal(afterSix?.failures, 6);
  assert.equal(afterSix?.lockedUntil, 0, "a single failure after an expired lock does not re-lock");
  for (let failures = 7; failures <= 9; failures += 1) {
    assert.equal((await attempt("wrong-password")).status, 401);
    assert.equal((await readRecord())?.lockedUntil, 0);
  }

  // The 10th failure arms the 2m lock.
  assert.equal((await attempt("wrong-password")).status, 401);
  const tier10 = await readRecord();
  assert.equal(tier10?.failures, 10);
  assert.ok((tier10?.lockedUntil ?? 0) > Math.floor(Date.now() / 1000) + 30, "10 failures lock for 2m");
  const lock10 = await attempt("password1234");
  assert.equal(lock10.status, 429);
  const retry10 = Number(lock10.headers.get("Retry-After"));
  assert.ok(retry10 > 30 && retry10 <= 120, `expected 2m-tier Retry-After, got ${retry10}`);

  // After expiry, failures 11..14 do not lock; the 15th arms the 15m lock.
  await expireLock(10);
  for (let failures = 11; failures <= 14; failures += 1) {
    assert.equal((await attempt("wrong-password")).status, 401);
    assert.equal((await readRecord())?.lockedUntil, 0);
  }
  assert.equal((await attempt("wrong-password")).status, 401);
  const tier15 = await readRecord();
  assert.equal(tier15?.failures, 15);
  const lock15 = await attempt("password1234");
  assert.equal(lock15.status, 429);
  const retry15 = Number(lock15.headers.get("Retry-After"));
  assert.ok(retry15 > 120 && retry15 <= 900, `expected 15m-tier Retry-After, got ${retry15}`);

  // A successful sign-in (within the failure TTL) clears the counter.
  await expireLock(15);
  assert.equal((await attempt("password1234")).status, 200);
  assert.equal(await kv.get(failureKey), null);
});

test("/v1/auth/refresh keeps the credential role when no role KV entry exists", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  await setCredential(kv, "legacy@example.com", "password1234", "MANAGER");

  const signIn = await req(env, "/v1/auth/email", "POST", { email: "legacy@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.98" });
  assert.equal(signIn.status, 200);
  const snapshot = (await signIn.json() as { snapshot: string; role: string }).snapshot;
  assert.equal((await readSnapshot(snapshot, env))?.role, "MANAGER");

  const refreshed = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot);
  assert.equal(refreshed.status, 200);
  assert.equal((await refreshed.json() as { role: string }).role, "MANAGER", "refresh does not downgrade a credential-only role");

  // Once a role KV entry exists it takes precedence, matching email sign-in.
  const registry = new Registry(kv, ["owner@example.com"]);
  await registry.setRole("legacy@example.com", "USER", "owner@example.com");
  const afterKv = await req(env, "/v1/auth/refresh", "POST", undefined, snapshot);
  assert.equal(afterKv.status, 200);
  assert.equal((await afterKv.json() as { role: string }).role, "USER");
});

test("/v1/admin/team rejects duplicate emails and non-boolean isActive", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const put = (members: unknown[]) => req(env, "/v1/admin/team", "PUT", { members }, ownerTok);
  const base = { id: "m1", email: "member@example.com", name: "Member", role: "USER", isActive: true };

  const dupCase = await put([
    { ...base, email: "Admin@Example.com", role: "USER" },
    { ...base, email: "admin@example.com", role: "ACCOUNT_ADMIN" },
  ]);
  assert.equal(dupCase.status, 400);
  assert.deepEqual(await dupCase.json(), { error: "invalid_members" });

  for (const bad of ["true", 1, null, {}]) {
    const res = await put([{ ...base, isActive: bad }]);
    assert.equal(res.status, 400, `isActive ${JSON.stringify(bad)}`);
    assert.deepEqual(await res.json(), { error: "invalid_members" });
  }
  assert.equal((await put([base])).status, 200);
  assert.equal((await put([{ ...base, isActive: false }])).status, 200);
  assert.equal((await put([{ id: "m1", email: "member@example.com", name: "Member", role: "USER" }])).status, 200);
});

test("DELETE /v1/account rejects a snapshot whose credential sessionVersion was rotated", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const registry = new Registry(kv, ["owner@example.com"]);
  await setCredential(kv, "tech@example.com", "password1234", "MANAGER");
  await registry.setEntitlement("tech@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2 }, "owner");

  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.110" });
  assert.equal(signIn.status, 200);
  const oldToken = (await signIn.json() as { snapshot: string }).snapshot;
  assert.equal((await readSnapshot(oldToken, env))?.sessionVersion, 1);

  const rotated = await req(env, "/v1/admin/credential", "POST", {
    email: "tech@example.com", password: "new-password-1234", role: "MANAGER",
  }, ownerTok);
  assert.equal(rotated.status, 200);

  // The rotated (old) snapshot must not be able to delete the re-provisioned credential/state.
  const del = await req(env, "/v1/account", "DELETE", undefined, oldToken, { "CF-Connecting-IP": "203.0.113.110" });
  assert.equal(del.status, 401);
  assert.match((await del.json() as { message: string }).message, /Session revoked/);
  assert.equal((await getCredential(kv, "tech@example.com"))?.sessionVersion, 2);
  assert.deepEqual(await registry.entitlementFor("tech@example.com"), {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2,
  });
  assert.equal(store.has(`deleted:${await digestHex("tech@example.com")}`), false);
});

test("a repeat DELETE from a pre-deletion Google snapshot is a no-op that never touches a re-created account", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await registry.setRole("buyer@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("buyer@example.com", { tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 2, hasAdFree: true }, "play_store");
  await registry.setTeam([{ id: "b", email: "buyer@example.com", name: "Buyer", role: "MANAGER", isActive: true }]);
  const buyerHash = await digestHex("buyer@example.com");
  const tombstoneKey = `deleted:${buyerHash}`;

  const buyerSnapshot = await issueSnapshot(claims({
    sub: "google-buyer", email: "buyer@example.com", role: "MANAGER", tier: "AD_FREE",
    effectiveTier: "AD_FREE", authTime: Math.floor(Date.now() / 1000) - 60,
  }), env);
  const deleted = await req(env, "/v1/account", "DELETE", undefined, buyerSnapshot, { "CF-Connecting-IP": "203.0.113.111" });
  assert.equal(deleted.status, 200);
  assert.deepEqual(await deleted.json(), {
    ok: true,
    deleted: { credential: false, role: true, entitlement: true, rosterMember: true, bindings: 0 },
  });
  const tombstoneEpoch = Number(store.get(tombstoneKey));
  assert.ok(Number.isFinite(tombstoneEpoch) && tombstoneEpoch > 0);

  // Fresh sign-in re-creates a clean account; the OWNER then grants fresh state.
  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  try {
    const nonce = "nonce-repeat-guard";
    const exchange = await req(env, "/v1/auth/exchange", "POST", {
      idToken: await fixture.sign({
        iss: "https://accounts.google.com", aud: "web-client-id", sub: "google-buyer",
        email: "buyer@example.com", email_verified: true, iat: now - 5, exp: now + 600, nonce,
      }),
      nonce,
    });
    assert.equal(exchange.status, 200);
    const freshSnapshot = (await exchange.json() as { snapshot: string }).snapshot;
    assert.ok((await readSnapshot(freshSnapshot, env))?.authTime! > tombstoneEpoch);
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }
  await registry.setRole("buyer@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("buyer@example.com", { tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 7 }, "owner");

  // The OLD pre-deletion token calling DELETE again must not wipe the fresh state.
  const repeat = await req(env, "/v1/account", "DELETE", undefined, buyerSnapshot, { "CF-Connecting-IP": "203.0.113.111" });
  assert.equal(repeat.status, 200);
  assert.deepEqual(await repeat.json(), {
    ok: true,
    deleted: { credential: false, role: false, entitlement: false, rosterMember: false, bindings: 0 },
  });
  assert.equal(store.get(tombstoneKey), String(tombstoneEpoch), "tombstone is unchanged by the idempotent repeat");
  assert.equal(await registry.hasRoleEntry("buyer@example.com"), true);
  assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 7,
  });
});

test("a same-second re-login after a tombstone is invalidated by a new deletion and the next login works", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  await setCredential(kv, "edge@example.com", "password1234", "USER");
  const edgeHash = await digestHex("edge@example.com");
  const tombstoneKey = `deleted:${edgeHash}`;
  const futureTombstone = Math.floor(Date.now() / 1000) + 50;
  // Seed a completed deletion tombstone (completion matches) so the fresh sign-in does not
  // treat it as an interrupted sweep.
  await kv.put(tombstoneKey, String(futureTombstone));
  await kv.put(`deleted_done:${edgeHash}`, String(futureTombstone));

  // A fresh sign-in in the same second lands at tombstone + 1.
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "edge@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.112" });
  assert.equal(signIn.status, 200);
  const snapshot = (await signIn.json() as { snapshot: string }).snapshot;
  assert.equal((await readSnapshot(snapshot, env))?.authTime, futureTombstone + 1);
  assert.equal((await req(env, "/v1/me", "GET", undefined, snapshot)).status, 200);

  // Deleting with that snapshot advances the tombstone to cover it (never leaves it valid).
  const del = await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.112" });
  assert.equal(del.status, 200);
  assert.equal((await del.json() as { deleted: { credential: boolean } }).deleted.credential, true);
  assert.equal(store.get(tombstoneKey), String(futureTombstone + 1), "tombstone is monotonic past the deleted snapshot");
  const afterDel = await req(env, "/v1/me", "GET", undefined, snapshot);
  assert.equal(afterDel.status, 401);
  assert.equal((await afterDel.json() as { error: string }).error, "account_deleted");

  // The next re-provisioned sign-in lands strictly after the new tombstone.
  await req(env, "/v1/admin/credential", "POST", { email: "edge@example.com", password: "new-password-1234", role: "USER" }, ownerTok);
  const again = await req(env, "/v1/auth/email", "POST", { email: "edge@example.com", password: "new-password-1234" }, undefined, { "CF-Connecting-IP": "203.0.113.112" });
  assert.equal(again.status, 200);
  const againSnapshot = (await again.json() as { snapshot: string }).snapshot;
  assert.ok((await readSnapshot(againSnapshot, env))?.authTime! > futureTombstone + 1);
  assert.equal((await req(env, "/v1/me", "GET", undefined, againSnapshot)).status, 200);
});

test("binding deletion uses the per-account index with pagination and never reads binding values", async () => {
  const store = new Map<string, string>();
  const stats = { gets: [] as string[], lists: 0, deletes: 0, puts: 0 };
  const PAGE_CAP = 2;
  const kv = {
    get: async (key: string) => { stats.gets.push(key); return store.get(key) ?? null; },
    put: async (key: string, value: string) => { stats.puts += 1; store.set(key, value); },
    delete: async (key: string) => { stats.deletes += 1; store.delete(key); },
    list: async (options?: { prefix?: string | null; limit?: number; cursor?: string | null }) => {
      stats.lists += 1;
      const prefix = options?.prefix ?? "";
      const all = [...store.keys()].filter((key) => key.startsWith(prefix)).sort();
      const start = options?.cursor ? Number(options.cursor) : 0;
      const limit = Math.min(PAGE_CAP, options?.limit ?? PAGE_CAP);
      const page = all.slice(start, start + limit);
      const next = start + page.length;
      const keys = page.map((name) => ({ name }));
      if (next < all.length) return { list_complete: false, keys, cursor: String(next), cacheStatus: null };
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  const env = makeEnv(kv, "owner@example.com");
  const buyerHash = await digestHex("buyer@example.com");
  const otherHash = await digestHex("other@example.com");
  for (let i = 0; i < 5; i += 1) {
    const tokenHash = await digestHex(`tok-${i}`);
    await kv.put(`purchase_token:${tokenHash}`, JSON.stringify({ email: "buyer@example.com", productId: "safetylog_pro_monthly_99" }));
    await kv.put(`purchase_token_by_email:${buyerHash}:${tokenHash}`, "safetylog_pro_monthly_99");
  }
  for (let i = 0; i < 2; i += 1) {
    const tokenHash = await digestHex(`other-${i}`);
    await kv.put(`purchase_token:${tokenHash}`, JSON.stringify({ email: "other@example.com", productId: "safetylog_adfree_299" }));
    await kv.put(`purchase_token_by_email:${otherHash}:${tokenHash}`, "safetylog_adfree_299");
  }
  const buyerSnapshot = await issueSnapshot(claims({
    sub: "google-buyer", email: "buyer@example.com", role: "USER", authTime: Math.floor(Date.now() / 1000) - 30,
  }), env);
  stats.gets.length = 0;
  stats.lists = 0;
  stats.deletes = 0;

  const res = await req(env, "/v1/account", "DELETE", undefined, buyerSnapshot, { "CF-Connecting-IP": "203.0.113.113" });
  assert.equal(res.status, 200);
  assert.equal((await res.json() as { deleted: { bindings: number } }).deleted.bindings, 5);
  // The 5 buyer bindings + 5 index keys are gone; the other account's bindings and indexes remain.
  assert.equal([...store.keys()].filter((key) => key.startsWith(`purchase_token_by_email:${buyerHash}:`)).length, 0);
  assert.equal([...store.keys()].filter((key) => key.startsWith("purchase_token:")).length, 2);
  assert.equal([...store.keys()].filter((key) => key.startsWith(`purchase_token_by_email:${otherHash}:`)).length, 2);
  // Binding values were never read and the index paginated (5 keys / page cap 2 => 3 pages).
  assert.equal(stats.gets.filter((key) => key.startsWith("purchase_token:")).length, 0, "binding values are never read");
  assert.ok(stats.lists >= 3 && stats.lists <= 20, `bounded list calls, got ${stats.lists}`);
  assert.ok(stats.deletes <= 20, `bounded deletes, got ${stats.deletes}`);
});

test("a deletion that fails mid-sweep keeps its tombstone and a retry completes under the same epoch", async () => {
  const store = new Map<string, string>();
  let failEntitlementDelete = true;
  const kv = {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => {
      if (failEntitlementDelete && key.startsWith("entitlement:")) {
        failEntitlementDelete = false;
        throw new Error("transient KV failure");
      }
      store.delete(key);
    },
    list: async (options?: { prefix?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const keys = [...store.keys()].filter((key) => key.startsWith(prefix)).sort().map((name) => ({ name }));
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  await registry.setRole("tech@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("tech@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2 }, "owner");
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.114" });
  assert.equal(signIn.status, 200);
  const snapshot = (await signIn.json() as { snapshot: string }).snapshot;

  const first = await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.114" });
  assert.equal(first.status, 500);
  const tombstoneKey = `deleted:${await digestHex("tech@example.com")}`;
  assert.ok(store.has(tombstoneKey), "tombstone was written before the sweeps");
  const completionKey = `deleted_done:${await digestHex("tech@example.com")}`;
  assert.equal(store.has(completionKey), false);
  const pendingKey = `deleted_pending:${await digestHex("tech@example.com")}`;
  assert.ok(store.has(pendingKey), "pending marker records the in-flight deletion");

  const retry = await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.114" });
  assert.equal(retry.status, 200);
  const retryBody = await retry.json() as { ok: boolean; deleted: { credential: boolean; role: boolean; entitlement: boolean; bindings: number } };
  assert.equal(retryBody.ok, true);
  assert.equal(retryBody.deleted.entitlement, true, "the retry finishes the remaining sweep");
  assert.equal(retryBody.deleted.credential, false, "already deleted by the first attempt");
  assert.equal(await store.get(completionKey), store.get(tombstoneKey), "completion marks that tombstone epoch");
  assert.equal(store.has(pendingKey), false, "completion clears the pending marker");

  const repeat = await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.114" });
  assert.equal(repeat.status, 200);
  assert.deepEqual((await repeat.json() as { deleted: unknown }).deleted, {
    credential: false, role: false, entitlement: false, rosterMember: false, bindings: 0,
  });
});

test("deleting an inspector credential also invalidates Google snapshots for that email", async () => {
  const { kv } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  const googleSnapshot = await issueSnapshot(claims({
    sub: "google-tech", email: "tech@example.com", role: "USER", authTime: Math.floor(Date.now() / 1000) - 10,
  }), env);
  assert.equal((await req(env, "/v1/me", "GET", undefined, googleSnapshot)).status, 200);

  const removed = await req(env, "/v1/admin/credential", "DELETE", { email: "tech@example.com" }, ownerTok);
  assert.equal(removed.status, 200);
  for (const [path, method] of [["/v1/me", "GET"], ["/v1/auth/refresh", "POST"]] as const) {
    const res = await req(env, path, method, undefined, googleSnapshot, { "CF-Connecting-IP": "203.0.113.115" });
    assert.equal(res.status, 401, `${method} ${path}`);
    assert.equal((await res.json() as { error: string }).error, "account_deleted");
  }
});

test("a same-second credential delete advances its revocation marker past a tombstone+1 fresh sign-in", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const edgeHash = await digestHex("edge@example.com");
  const tombstoneKey = `deleted:${edgeHash}`;
  const revocationKey = `revoked:${edgeHash}`;
  const futureTombstone = Math.floor(Date.now() / 1000) + 50;
  await kv.put(tombstoneKey, String(futureTombstone));
  await kv.put(`deleted_done:${edgeHash}`, String(futureTombstone));
  await setCredential(kv, "edge@example.com", "password1234", "USER");

  // Fresh sign-in lands at tombstone + 1 and is valid.
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "edge@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.116" });
  assert.equal(signIn.status, 200);
  const freshToken = (await signIn.json() as { snapshot: string }).snapshot;
  assert.equal((await readSnapshot(freshToken, env))?.authTime, futureTombstone + 1);
  assert.equal((await req(env, "/v1/me", "GET", undefined, freshToken)).status, 200);
  const googleToken = await issueSnapshot(claims({
    sub: "google-edge", email: "edge@example.com", role: "USER", authTime: futureTombstone + 1,
  }), env);

  // Same-second credential revoke writes its own revocation marker >= tombstone+1 (monotonic),
  // never a lower 'now' and without touching the account-deletion tombstone.
  const removed = await req(env, "/v1/admin/credential", "DELETE", { email: "edge@example.com" }, ownerTok);
  assert.equal(removed.status, 200);
  assert.equal(store.get(revocationKey), String(futureTombstone + 1), "revocation marker advances monotonically past the fresh authTime");
  assert.equal(store.get(tombstoneKey), String(futureTombstone), "deletion tombstone untouched by credential removal");

  for (const [token, path, method] of [
    [freshToken, "/v1/me", "GET"],
    [freshToken, "/v1/auth/refresh", "POST"],
    [googleToken, "/v1/me", "GET"],
  ] as const) {
    const res = await req(env, path, method, undefined, token, { "CF-Connecting-IP": "203.0.113.116" });
    assert.equal(res.status, 401, `${method} ${path}`);
    assert.equal((await res.json() as { error: string }).error, "account_deleted");
  }
});

test("a fresh sign-in completes a pending partial deletion before issuing the new account", async () => {
  const store = new Map<string, string>();
  let failEntitlementDelete = true;
  const kv = {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => {
      if (failEntitlementDelete && key.startsWith("entitlement:")) {
        failEntitlementDelete = false;
        throw new Error("transient KV failure");
      }
      store.delete(key);
    },
    list: async (options?: { prefix?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const keys = [...store.keys()].filter((key) => key.startsWith(prefix)).sort().map((name) => ({ name }));
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  const emailHash = await digestHex("tech@example.com");
  const tokenHash = await digestHex("tok-tech");
  const bindingKey = `purchase_token:${tokenHash}`;
  const indexKey = `purchase_token_by_email:${emailHash}:${tokenHash}`;
  const loginFailKey = `login_fail:${emailHash}`;
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  await registry.setRole("tech@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("tech@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2 }, "owner");
  await registry.setTeam([{ id: "t1", email: "tech@example.com", name: "Tech", role: "MANAGER", isActive: true }]);
  await kv.put(bindingKey, JSON.stringify({ email: "tech@example.com", productId: "safetylog_pro_monthly_99" }));
  await kv.put(indexKey, "safetylog_pro_monthly_99");
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.117" });
  assert.equal(signIn.status, 200);
  const oldSnapshot = (await signIn.json() as { snapshot: string }).snapshot;
  // Seed a login-failure counter after the sign-in so it is present when the sweep fails.
  await kv.put(loginFailKey, JSON.stringify({ failures: 2, lockedUntil: 0 }));

  const first = await req(env, "/v1/account", "DELETE", undefined, oldSnapshot, { "CF-Connecting-IP": "203.0.113.117" });
  assert.equal(first.status, 500);
  const tombstoneKey = `deleted:${emailHash}`;
  const pendingKey = `deleted_pending:${emailHash}`;
  const completionKey = `deleted_done:${emailHash}`;
  const tombstoneEpoch = store.get(tombstoneKey);
  assert.ok(tombstoneEpoch !== undefined && store.has(pendingKey));
  // The failed sweep left entitlement, roster row, binding and login counter behind.
  assert.deepEqual(await registry.entitlementFor("tech@example.com"), {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2,
  });
  assert.ok(store.has(bindingKey) && store.has(indexKey) && store.has(loginFailKey));

  // A fresh Google sign-in COMPLETES the interrupted sweep before building claims, so the new
  // account starts clean instead of inheriting the partially deleted role/entitlement/roster.
  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  try {
    const nonce = "nonce-pending-cleanup";
    const exchange = await req(env, "/v1/auth/exchange", "POST", {
      idToken: await fixture.sign({
        iss: "https://accounts.google.com", aud: "web-client-id", sub: "google-tech",
        email: "tech@example.com", email_verified: true, iat: now - 5, exp: now + 600, nonce,
      }),
      nonce,
    });
    assert.equal(exchange.status, 200);
    const fresh = await readSnapshot((await exchange.json() as { snapshot: string }).snapshot, env);
    assert.equal(fresh?.role, "USER");
    assert.equal(fresh?.tier, "FREE");
    assert.equal(fresh?.effectiveTier, "FREE");
    assert.deepEqual(fresh?.team, []);
    assert.ok(typeof fresh?.authTime === "number" && Number(store.get(tombstoneKey)) < fresh.authTime);
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }
  assert.equal(store.has(pendingKey), false, "fresh sign-in clears the pending marker");
  assert.equal(store.get(completionKey), tombstoneEpoch, "completion marks the finished sweep");
  assert.equal(await registry.hasRoleEntry("tech@example.com"), false);
  assert.deepEqual(await registry.entitlementFor("tech@example.com"), {
    tier: "FREE", paymentStatus: "ACTIVE", seats: 1,
  });
  assert.deepEqual(await registry.getTeam(), []);
  assert.equal(store.has(bindingKey), false);
  assert.equal(store.has(indexKey), false);
  assert.equal(store.has(loginFailKey), false);

  // The OWNER grants fresh state to the re-created account.
  await registry.setRole("tech@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("tech@example.com", { tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 9 }, "owner");

  // The old pre-deletion snapshot retrying DELETE is a no-op and never wipes the fresh state.
  const repeat = await req(env, "/v1/account", "DELETE", undefined, oldSnapshot, { "CF-Connecting-IP": "203.0.113.117" });
  assert.equal(repeat.status, 200);
  assert.deepEqual((await repeat.json() as { deleted: unknown }).deleted, {
    credential: false, role: false, entitlement: false, rosterMember: false, bindings: 0,
  });
  assert.equal(store.get(tombstoneKey), tombstoneEpoch, "tombstone unchanged");
  assert.equal(await registry.hasRoleEntry("tech@example.com"), true);
  assert.deepEqual(await registry.entitlementFor("tech@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 9,
  });
});

test("a deletion whose pending-marker write fails leaves no tombstone so the retry still deletes the data", async () => {
  const store = new Map<string, string>();
  let failPendingPut = true;
  const kv = {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => {
      if (failPendingPut && key.startsWith("deleted_pending:")) {
        failPendingPut = false;
        throw new Error("transient KV failure");
      }
      store.set(key, value);
    },
    delete: async (key: string) => { store.delete(key); },
    list: async (options?: { prefix?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const keys = [...store.keys()].filter((key) => key.startsWith(prefix)).sort().map((name) => ({ name }));
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  await registry.setRole("tech@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("tech@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2 }, "owner");
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.121" });
  assert.equal(signIn.status, 200);
  const snapshot = (await signIn.json() as { snapshot: string }).snapshot;

  const first = await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.121" });
  assert.equal(first.status, 500);
  const emailHash = await digestHex("tech@example.com");
  assert.equal(store.has(`deleted:${emailHash}`), false, "no tombstone when the pending marker failed");
  assert.equal(store.has(`deleted_pending:${emailHash}`), false);
  assert.ok((await getCredential(kv, "tech@example.com")) !== null, "no destructive write happened yet");
  assert.deepEqual(await registry.entitlementFor("tech@example.com"), {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2,
  });

  // The retry takes the normal deletion path and actually deletes the data.
  const retry = await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.121" });
  assert.equal(retry.status, 200);
  assert.deepEqual((await retry.json() as { deleted: unknown }).deleted, {
    credential: true, role: true, entitlement: true, rosterMember: false, bindings: 0,
  });
  assert.ok(store.has(`deleted:${emailHash}`));
  assert.equal(store.get(`deleted_done:${emailHash}`), store.get(`deleted:${emailHash}`));
  assert.equal(await getCredential(kv, "tech@example.com"), null);
  assert.equal(await registry.hasRoleEntry("tech@example.com"), false);
  assert.deepEqual(await registry.entitlementFor("tech@example.com"), {
    tier: "FREE", paymentStatus: "ACTIVE", seats: 1,
  });
});

test("a credential-revocation marker rejects DELETE /v1/account for old snapshots instead of a 200 no-op", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  const registry = new Registry(kv, ["owner@example.com"]);
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  await registry.setRole("tech@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("tech@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2 }, "owner");
  await registry.setTeam([{ id: "t1", email: "tech@example.com", name: "Tech", role: "MANAGER", isActive: true }]);
  const oldGoogleToken = await issueSnapshot(claims({
    sub: "google-tech", email: "tech@example.com", role: "MANAGER", tier: "INDIVIDUAL_PRO",
    effectiveTier: "INDIVIDUAL_PRO", authTime: Math.floor(Date.now() / 1000) - 10,
  }), env);

  const removed = await req(env, "/v1/admin/credential", "DELETE", { email: "tech@example.com" }, ownerTok);
  assert.equal(removed.status, 200);
  assert.equal(store.has(`deleted:${await digestHex("tech@example.com")}`), false, "no account-deletion tombstone");

  // The old snapshot must be rejected, not treated as an account-deletion repeat no-op.
  const del = await req(env, "/v1/account", "DELETE", undefined, oldGoogleToken, { "CF-Connecting-IP": "203.0.113.122" });
  assert.equal(del.status, 401);
  assert.equal((await del.json() as { error: string }).error, "account_deleted");
  // Nothing was deleted or modified.
  assert.equal(await registry.hasRoleEntry("tech@example.com"), true);
  assert.deepEqual(await registry.entitlementFor("tech@example.com"), {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2,
  });
  assert.deepEqual((await registry.getTeam()).map((member) => member.email), ["tech@example.com"]);

  // A re-provisioned credential signs in cleanly: authTime lands past the revocation marker.
  await req(env, "/v1/admin/credential", "POST", {
    email: "tech@example.com", password: "new-password-1234", role: "USER",
  }, ownerTok);
  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "new-password-1234" }, undefined, { "CF-Connecting-IP": "203.0.113.122" });
  assert.equal(signIn.status, 200);
  const fresh = (await signIn.json() as { snapshot: string }).snapshot;
  assert.equal((await req(env, "/v1/me", "GET", undefined, fresh)).status, 200);
});

test("credential delete writes its tombstone before the destructive writes so a partial failure stays closed", async () => {
  const store = new Map<string, string>();
  let failRolePut = true;
  const kv = {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => {
      if (failRolePut && key.startsWith("role:")) {
        failRolePut = false;
        throw new Error("transient KV failure");
      }
      store.set(key, value);
    },
    delete: async (key: string) => { store.delete(key); },
    list: async (options?: { prefix?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const keys = [...store.keys()].filter((key) => key.startsWith(prefix)).sort().map((name) => ({ name }));
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  const env = makeEnv(kv, "owner@example.com");
  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  const googleSnapshot = await issueSnapshot(claims({
    sub: "google-tech", email: "tech@example.com", role: "USER", authTime: Math.floor(Date.now() / 1000) - 10,
  }), env);
  assert.equal((await req(env, "/v1/me", "GET", undefined, googleSnapshot)).status, 200);

  const failed = await req(env, "/v1/admin/credential", "DELETE", { email: "tech@example.com" }, ownerTok);
  assert.equal(failed.status, 500);
  const techHash = await digestHex("tech@example.com");
  assert.ok(store.has(`revoked:${techHash}`), "revocation marker written before the destructive writes");
  assert.equal(store.has(`deleted:${techHash}`), false, "credential removal never writes the account-deletion tombstone");
  assert.equal(await getCredential(kv, "tech@example.com"), null);
  const stale = await req(env, "/v1/me", "GET", undefined, googleSnapshot, { "CF-Connecting-IP": "203.0.113.118" });
  assert.equal(stale.status, 401);
  assert.equal((await stale.json() as { error: string }).error, "account_deleted");

  const retried = await req(env, "/v1/admin/credential", "DELETE", { email: "tech@example.com" }, ownerTok);
  assert.equal(retried.status, 200);
  assert.equal(await new Registry(kv, ["owner@example.com"]).roleFor("tech@example.com"), "USER");
  assert.ok(store.has(`revoked:${techHash}`));
});

test("sensitive KV reads use the documented minimum 30s cacheTtl", async () => {
  const store = new Map<string, string>();
  const seen: Array<{ key: string; options: unknown }> = [];
  const kv = {
    get: async (key: string, options?: unknown) => {
      seen.push({ key, options });
      return store.get(key) ?? null;
    },
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => { store.delete(key); },
    list: async (options?: { prefix?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const keys = [...store.keys()].filter((key) => key.startsWith(prefix)).sort().map((name) => ({ name }));
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await setCredential(kv, "tech@example.com", "password1234", "MANAGER");
  await registry.setRole("tech@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("tech@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2 }, "owner");
  await registry.setTeam([{ id: "m1", email: "tech@example.com", name: "Tech", role: "MANAGER", isActive: true }]);
  seen.length = 0;

  const signIn = await req(env, "/v1/auth/email", "POST", { email: "tech@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.119" });
  assert.equal(signIn.status, 200);
  const snapshot = (await signIn.json() as { snapshot: string }).snapshot;
  assert.equal((await req(env, "/v1/me", "GET", undefined, snapshot)).status, 200);
  assert.equal((await req(env, "/v1/auth/refresh", "POST", undefined, snapshot)).status, 200);
  assert.equal((await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.119" })).status, 200);
  // Remove the completion marker so the repeat reads tombstone + completion + pending.
  store.delete(`deleted_done:${await digestHex("tech@example.com")}`);
  assert.equal((await req(env, "/v1/account", "DELETE", undefined, snapshot, { "CF-Connecting-IP": "203.0.113.119" })).status, 200);

  assert.ok(seen.length > 0);
  for (const read of seen) {
    assert.deepEqual(read.options, { cacheTtl: 30 }, read.key);
  }
  const prefixes = new Set(seen.map((read) => read.key.split(":")[0]));
  for (const expected of [
    "auth_rate", "login_fail", "cred", "role", "entitlement", "team",
    "deleted", "deleted_done", "deleted_pending", "revoked",
  ]) {
    assert.ok(prefixes.has(expected), `expected a cached read of ${expected}:*`);
  }
});

test("purchase-token binding reads use the documented minimum 30s cacheTtl", async () => {
  const store = new Map<string, string>();
  const seen: Array<{ key: string; options: unknown }> = [];
  const kv = {
    get: async (key: string, options?: unknown) => {
      seen.push({ key, options });
      return store.get(key) ?? null;
    },
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => { store.delete(key); },
    list: async (options?: { prefix?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const keys = [...store.keys()].filter((key) => key.startsWith(prefix)).sort().map((name) => ({ name }));
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-22", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify({
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    }), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  seen.length = 0;
  try {
    const res = await req(env, "/v1/purchases/verify", "POST", {
      purchaseToken: "tok-cache", productId: "safetylog_pro_monthly_99",
    }, userToken, { "CF-Connecting-IP": "203.0.113.123" });
    assert.equal(res.status, 200);
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
  const bindingReads = seen.filter((read) => read.key.startsWith("purchase_token:"));
  assert.ok(bindingReads.length >= 2, "pre- and post-verify binding reads both recorded");
  for (const read of seen) {
    assert.deepEqual(read.options, { cacheTtl: 30 }, read.key);
  }
});

test("role and entitlement changes take effect on the next snapshot, not on already-issued ones", async () => {
  const kv = fakeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  await registry.setTeam([{ id: "m1", email: "member@example.com", name: "Member", role: "MANAGER", isActive: true }]);
  await registry.setEntitlement("member@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2 }, "owner");
  const now = Math.floor(Date.now() / 1000);
  const issued = await issueSnapshot(claims({
    sub: "google-member", email: "member@example.com", role: "MANAGER", tier: "INDIVIDUAL_PRO",
    effectiveTier: "INDIVIDUAL_PRO", authTime: now - 10,
  }), env);

  // Demote the roster role and revoke the entitlement server-side.
  await registry.setTeam([{ id: "m1", email: "member@example.com", name: "Member", role: "USER", isActive: true }]);
  await registry.deleteEntitlement("member@example.com");

  // The already-issued snapshot keeps its signed claims until its own exp (documented design).
  const me = await req(env, "/v1/me", "GET", undefined, issued);
  assert.equal(me.status, 200);
  const meBody = await me.json() as { role: string; tier: string };
  assert.equal(meBody.role, "MANAGER");
  assert.equal(meBody.tier, "INDIVIDUAL_PRO");

  // A refresh rebuilds from the registry and applies both changes.
  const refreshed = await req(env, "/v1/auth/refresh", "POST", undefined, issued);
  assert.equal(refreshed.status, 200);
  const body = await refreshed.json() as { role: string; tier: string; snapshot: string };
  assert.equal(body.role, "USER");
  assert.equal(body.tier, "FREE");
  assert.equal((await readSnapshot(body.snapshot, env))?.effectiveTier, "FREE");
});

test("/v1/purchases/verify returns 503 and writes nothing when Play omits the subscription expiry", async () => {
  const { kv, store } = storeKv();
  const env: Env = { ...makeEnv(kv, "owner@example.com"), GOOGLE_SERVICE_ACCOUNT_JSON: serviceAccountJson() };
  const registry = new Registry(kv, ["owner@example.com"]);
  await registry.setEntitlement("buyer@example.com", { tier: "FREE", paymentStatus: "ACTIVE", seats: 3 }, "owner");
  const userToken = await issueSnapshot(claims({
    sub: "google-sub-21", email: "buyer@example.com", role: "USER", tier: "FREE", effectiveTier: "FREE",
  }), env);
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    if (String(input).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify({
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99" }],
    }), { status: 200 });
  }) as typeof fetch;
  resetPlayAccessTokenCache();
  try {
    const res = await req(env, "/v1/purchases/verify", "POST", {
      purchaseToken: "tok-no-expiry", productId: "safetylog_pro_monthly_99",
    }, userToken, { "CF-Connecting-IP": "203.0.113.120" });
    assert.equal(res.status, 503);
    assert.deepEqual(await res.json(), { error: "verification_unavailable", reason: "Subscription expiry missing" });
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "FREE", paymentStatus: "ACTIVE", seats: 3,
    });
    assert.equal([...store.keys()].filter((key) => key.startsWith("purchase_token")).length, 0, "no binding written");
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("deletion and revocation marker TTLs outlive a long configured session ceiling plus refresh grace", async () => {
  const store = new Map<string, string>();
  const putOptions: Array<{ key: string; options: unknown }> = [];
  const kv = {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string, options?: unknown) => {
      putOptions.push({ key, options });
      store.set(key, value);
    },
    delete: async (key: string) => { store.delete(key); },
    list: async (options?: { prefix?: string | null }) => {
      const prefix = options?.prefix ?? "";
      const keys = [...store.keys()].filter((key) => key.startsWith(prefix)).sort().map((name) => ({ name }));
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
  const env: Env = {
    ...makeEnv(kv, "owner@example.com"),
    MAX_SESSION_SECONDS: "31536000",
    REFRESH_GRACE_SECONDS: "604800",
  };

  // Default config keeps the 90-day floor.
  assert.equal(markerTtlSeconds(makeEnv()), 90 * 86400);
  assert.equal(markerTtlSeconds(env), maxSessionSeconds(env) + refreshGraceSeconds(env) + 60);
  const floor = maxSessionSeconds(env) + refreshGraceSeconds(env) + 60;

  const ownerTok = await issueSnapshot(claims({ email: "owner@example.com", role: "OWNER" }), env);
  await setCredential(kv, "tech@example.com", "password1234", "USER");
  putOptions.length = 0;
  assert.equal((await req(env, "/v1/admin/credential", "DELETE", { email: "tech@example.com" }, ownerTok)).status, 200);
  const revocationPut = putOptions.find((put) => put.key.startsWith("revoked:"));
  assert.ok(revocationPut, "revocation marker written");
  assert.ok(
    (revocationPut.options as { expirationTtl?: number }).expirationTtl! >= floor,
    "revocation marker TTL must cover the session ceiling plus grace"
  );

  const buyerSnapshot = await issueSnapshot(claims({
    sub: "google-buyer", email: "buyer@example.com", role: "USER", authTime: Math.floor(Date.now() / 1000) - 10,
  }), env);
  putOptions.length = 0;
  assert.equal((await req(env, "/v1/account", "DELETE", undefined, buyerSnapshot, { "CF-Connecting-IP": "203.0.113.130" })).status, 200);
  for (const prefix of ["deleted_pending:", "deleted:", "deleted_done:"]) {
    const put = putOptions.find((entry) => entry.key.startsWith(prefix));
    assert.ok(put, `${prefix} marker written`);
    assert.ok(
      (put.options as { expirationTtl?: number }).expirationTtl! >= floor,
      `${prefix} marker TTL must cover the session ceiling plus grace`
    );
  }
});

test("a legacy deletion tombstone without a pending marker never triggers a destructive sweep on fresh sign-in", async () => {
  const { kv, store } = storeKv();
  const env = makeEnv(kv, "owner@example.com");
  const registry = new Registry(kv, ["owner@example.com"]);
  const buyerHash = await digestHex("buyer@example.com");
  const oldDeletion = Math.floor(Date.now() / 1000) - 100;
  // Legacy tombstone: no deleted_pending / deleted_done markers (pre-pending build).
  await kv.put(`deleted:${buyerHash}`, String(oldDeletion));

  // The account was re-created since (fresh state granted by the OWNER).
  await registry.setRole("buyer@example.com", "MANAGER", "owner@example.com");
  await registry.setEntitlement("buyer@example.com", { tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 5 }, "owner");
  await registry.setTeam([{ id: "b1", email: "buyer@example.com", name: "Buyer", role: "MANAGER", isActive: true }]);

  resetGoogleJwksCache();
  const fixture = await googleExchangeFixture();
  const now = Math.floor(Date.now() / 1000);
  try {
    const nonce = "nonce-legacy-tombstone";
    const exchange = await req(env, "/v1/auth/exchange", "POST", {
      idToken: await fixture.sign({
        iss: "https://accounts.google.com", aud: "web-client-id", sub: "google-buyer",
        email: "buyer@example.com", email_verified: true, iat: now - 5, exp: now + 600, nonce,
      }),
      nonce,
    });
    assert.equal(exchange.status, 200);
    const snapshot = await readSnapshot((await exchange.json() as { snapshot: string }).snapshot, env);
    assert.equal(snapshot?.role, "MANAGER", "re-created account state is not wiped");
    assert.equal(snapshot?.tier, "ENTERPRISE");
    assert.ok(typeof snapshot?.authTime === "number" && snapshot.authTime > oldDeletion);
  } finally {
    fixture.restore();
    resetGoogleJwksCache();
  }
  // The fresh state survived intact and no completion marker was fabricated.
  assert.equal(await registry.hasRoleEntry("buyer@example.com"), true);
  assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 5,
  });
  assert.deepEqual((await registry.getTeam()).map((member) => member.email), ["buyer@example.com"]);
  assert.equal(store.has(`deleted_done:${buyerHash}`), false);
  assert.equal(store.get(`deleted:${buyerHash}`), String(oldDeletion), "legacy tombstone stays in place");

  // The old tombstone still rejects snapshots issued before it.
  const preDeletion = await issueSnapshot(claims({
    sub: "google-buyer", email: "buyer@example.com", role: "USER", authTime: oldDeletion - 10,
  }), env);
  const stale = await req(env, "/v1/me", "GET", undefined, preDeletion);
  assert.equal(stale.status, 401);
  assert.equal((await stale.json() as { error: string }).error, "account_deleted");
});
