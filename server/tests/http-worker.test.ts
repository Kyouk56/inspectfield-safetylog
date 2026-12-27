import { test } from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync } from "node:crypto";
import worker, { Env } from "../src/index";
import { deleteCredential, setCredential } from "../src/credentials";
import { issueSnapshot, readSnapshot } from "../src/snapshot";
import { SnapshotPayload } from "../src/types";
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
      lineItems: [{ productId: "safetylog_pro_monthly_99" }],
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

  const env: Env = { ...makeEnv(), ALLOWED_ORIGINS: "https://app.example.com, https://ops.example.com " };
  const allowed = await req(env, "/health", "GET", undefined, undefined, { Origin: "https://app.example.com" });
  assert.equal(allowed.headers.get("Access-Control-Allow-Origin"), "https://app.example.com");
  assert.equal(allowed.headers.get("Vary"), "Origin");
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
  const env: Env = { ...makeEnv(), AUTH_RATE_LIMIT_MAX: "2", AUTH_RATE_LIMIT_WINDOW_SECONDS: "3600" };
  const headers = { "CF-Connecting-IP": "203.0.113.7" };
  const attempt = () => req(env, "/v1/auth/email", "POST", { email: "nobody@example.com", password: "password1234" }, undefined, headers);

  assert.equal((await attempt()).status, 401);
  assert.equal((await attempt()).status, 401);
  const limited = await attempt();
  assert.equal(limited.status, 429);
  assert.deepEqual(await limited.json(), { error: "rate_limited" });
  const retryAfter = Number(limited.headers.get("Retry-After"));
  assert.ok(Number.isFinite(retryAfter) && retryAfter >= 1 && retryAfter <= 3600);

  const otherIp = await req(env, "/v1/auth/email", "POST", { email: "nobody@example.com", password: "password1234" }, undefined, { "CF-Connecting-IP": "203.0.113.8" });
  assert.equal(otherIp.status, 401);

  const exchangeEnv: Env = { ...makeEnv(), AUTH_RATE_LIMIT_MAX: "1", AUTH_RATE_LIMIT_WINDOW_SECONDS: "3600" };
  const exchangeHeaders = { "CF-Connecting-IP": "203.0.113.9" };
  assert.equal((await req(exchangeEnv, "/v1/auth/exchange", "POST", {}, undefined, exchangeHeaders)).status, 400);
  assert.equal((await req(exchangeEnv, "/v1/auth/exchange", "POST", {}, undefined, exchangeHeaders)).status, 429);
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

  const oversized = await req(env, "/v1/auth/email", "POST", JSON.stringify({ email: "a@b.com", password: "p".repeat(70_000) }));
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
    assert.equal((await mismatch.json() as { reason: string }).reason, "Account mismatch");
    assert.equal((await registry.entitlementFor("buyer@example.com")).tier, "INDIVIDUAL_PRO");
    accountId = undefined;

    // Misconfiguration reasons never downgrade a paying subscriber.
    const unknownSku = await verify("tok-3", "not_a_real_product");
    assert.equal(unknownSku.status, 402);
    assert.equal((await unknownSku.json() as { reason: string }).reason, "Unknown product id");
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.parse("2030-01-01T00:00:00.000Z"),
    });

    // Re-verifying the bound token after the stored subscription expiry has passed revokes paid access.
    await registry.setEntitlement("buyer@example.com", {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.now() - 1000,
    }, "play_store");
    playState = "SUBSCRIPTION_STATE_EXPIRED";
    const lapsed = await verify("tok-1");
    assert.equal(lapsed.status, 402);
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
      tier: "FREE", paymentStatus: "CANCELLED", seats: 5,
    });
  } finally {
    globalThis.fetch = originalFetch;
    resetPlayAccessTokenCache();
  }
});

test("/v1/purchases/verify does not downgrade a bound entitlement whose stored expiry is still in the future", async () => {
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
    const stored = {
      tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 5, expiresAtMs: Date.parse(futureExpiry),
    };
    assert.deepEqual(await registry.entitlementFor("buyer@example.com"), stored);

    // Play reporting a non-entitled state must not wipe an entitlement that has not expired yet.
    for (const state of ["SUBSCRIPTION_STATE_EXPIRED", "SUBSCRIPTION_STATE_ON_HOLD", "SUBSCRIPTION_STATE_PAUSED"]) {
      playState = state;
      const res = await verify("tok-keep");
      assert.equal(res.status, 402, `${state} still reports purchase_not_entitled`);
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
      lineItems: [{ productId: "safetylog_pro_monthly_99" }],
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
