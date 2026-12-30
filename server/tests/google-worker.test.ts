import { test } from "node:test";
import assert from "node:assert/strict";
import { bytesToBase64Url, encodeJsonSegment, utf8 } from "../src/base64";
import { UnauthorizedError, UnavailableError, resetGoogleJwksCache, verifyGoogleIdToken } from "../src/google";

/** Shared state for the mocked Google JWKS endpoint (globalThis.fetch is the injection point). */
interface JwksMock {
  calls: Array<{ url: string; init: (RequestInit & { cf?: { cacheTtl?: number } }) | undefined }>;
  serving: { keys: Array<Record<string, unknown>> };
  cacheControl: string | null;
  restore: () => void;
}

function mockGoogleJwks(cacheControl: string | null = "public, max-age=600"): JwksMock {
  const original = globalThis.fetch;
  const mock: JwksMock = {
    calls: [],
    serving: { keys: [] },
    cacheControl,
    restore: () => { globalThis.fetch = original; },
  };
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    mock.calls.push({ url: String(input), init: init as JwksMock["calls"][number]["init"] });
    const headers: Record<string, string> = { "Content-Type": "application/json" };
    if (mock.cacheControl !== null) headers["Cache-Control"] = mock.cacheControl;
    return new Response(JSON.stringify(mock.serving), { status: 200, headers });
  }) as typeof fetch;
  return mock;
}

async function makeKey(kid: string): Promise<{ privateKey: CryptoKey; jwk: Record<string, unknown> }> {
  const pair = await crypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  ) as CryptoKeyPair;
  const jwk = await crypto.subtle.exportKey("jwk", pair.publicKey) as unknown as Record<string, unknown>;
  jwk.kid = kid;
  jwk.alg = "RS256";
  jwk.use = "sig";
  return { privateKey: pair.privateKey, jwk };
}

async function signToken(privateKey: CryptoKey, header: Record<string, unknown>, payload: unknown): Promise<string> {
  const signingInput = `${encodeJsonSegment(header)}.${encodeJsonSegment(payload)}`;
  const signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", privateKey, utf8(signingInput));
  return `${signingInput}.${bytesToBase64Url(new Uint8Array(signature))}`;
}

function googleClaims(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  const now = Math.floor(Date.now() / 1000);
  return {
    iss: "https://accounts.google.com",
    aud: "web-client-id",
    sub: "google-sub-123",
    email: "Inspector@Example.com",
    email_verified: true,
    iat: now - 10,
    exp: now + 600,
    name: "Inspector",
    ...overrides,
  };
}

const RS256 = (kid: string) => ({ alg: "RS256", kid, typ: "JWT" });

test("valid Google ID token verifies against mocked JWKS", async () => {
  resetGoogleJwksCache();
  const key = await makeKey("kid-a");
  const mock = mockGoogleJwks();
  mock.serving.keys = [key.jwk];
  try {
    const token = await signToken(key.privateKey, RS256("kid-a"), googleClaims());
    const identity = await verifyGoogleIdToken(token, "web-client-id");
    assert.deepEqual(identity, { email: "inspector@example.com", subject: "google-sub-123", name: "Inspector" });
    assert.equal(mock.calls.length, 1);
    assert.equal(mock.calls[0]?.url, "https://www.googleapis.com/oauth2/v3/certs");
  } finally {
    mock.restore();
    resetGoogleJwksCache();
  }
});

test("alg none, wrong key id, audience, issuer, expiry and unverified email are rejected", async () => {
  resetGoogleJwksCache();
  const key = await makeKey("kid-a");
  const other = await makeKey("kid-other");
  const mock = mockGoogleJwks();
  mock.serving.keys = [key.jwk];
  const now = Math.floor(Date.now() / 1000);
  try {
    const algNone = await signToken(key.privateKey, { alg: "none", kid: "kid-a" }, googleClaims());
    await assert.rejects(() => verifyGoogleIdToken(algNone, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError && /algorithm/i.test((e as Error).message));

    const wrongKid = await signToken(other.privateKey, RS256("kid-missing"), googleClaims());
    await assert.rejects(() => verifyGoogleIdToken(wrongKid, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError && /key id/i.test((e as Error).message));

    const wrongAud = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ aud: "other-client" }));
    await assert.rejects(() => verifyGoogleIdToken(wrongAud, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError && /audience/i.test((e as Error).message));

    const wrongIss = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ iss: "https://evil.example.com" }));
    await assert.rejects(() => verifyGoogleIdToken(wrongIss, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError && /issuer/i.test((e as Error).message));

    const expired = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ exp: now - 3600 }));
    await assert.rejects(() => verifyGoogleIdToken(expired, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError && /expired/i.test((e as Error).message));

    const unverified = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ email_verified: false }));
    await assert.rejects(() => verifyGoogleIdToken(unverified, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError && /not verified/i.test((e as Error).message));

    const tampered = (await signToken(key.privateKey, RS256("kid-a"), googleClaims())).slice(0, -4) + "AAAA";
    await assert.rejects(() => verifyGoogleIdToken(tampered, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError && /signature/i.test((e as Error).message));
  } finally {
    mock.restore();
    resetGoogleJwksCache();
  }
});

test("malformed tokens and non-object payloads throw UnauthorizedError (never a 500)", async () => {
  resetGoogleJwksCache();
  const key = await makeKey("kid-a");
  const mock = mockGoogleJwks();
  mock.serving.keys = [key.jwk];
  const nullPayload = `${encodeJsonSegment({ alg: "RS256", kid: "kid-a" })}.${encodeJsonSegment(null)}.AAAA`;
  const nullHeader = `${encodeJsonSegment(null)}.${encodeJsonSegment(googleClaims())}.AAAA`;
  const arrayPayload = `${encodeJsonSegment({ alg: "RS256", kid: "kid-a" })}.${encodeJsonSegment([1, 2, 3])}.AAAA`;
  const badSegments = [
    "",
    "not-a-jwt",
    "a.b.c",
    "!!!.@@@.###",
    nullPayload,
    nullHeader,
    arrayPayload,
  ];
  try {
    for (const token of badSegments) {
      await assert.rejects(
        () => verifyGoogleIdToken(token, "web-client-id"),
        (e: unknown) => e instanceof UnauthorizedError,
        `expected UnauthorizedError for ${JSON.stringify(token)}`
      );
    }
    // A valid signature over a null payload must also fail as malformed, not crash.
    const signedNull = await signToken(key.privateKey, RS256("kid-a"), null);
    await assert.rejects(() => verifyGoogleIdToken(signedNull, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError);
    // Non-string email claim must be rejected as unverified, not throw a TypeError.
    const numericEmail = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ email: 42 }));
    await assert.rejects(() => verifyGoogleIdToken(numericEmail, "web-client-id"), (e: unknown) => e instanceof UnauthorizedError);
  } finally {
    mock.restore();
    resetGoogleJwksCache();
  }
});

test("an array aud claim requires azp to equal the client id", async () => {
  resetGoogleJwksCache();
  const key = await makeKey("kid-a");
  const mock = mockGoogleJwks();
  mock.serving.keys = [key.jwk];
  try {
    const withAzp = await signToken(key.privateKey, RS256("kid-a"), googleClaims({
      aud: ["web-client-id", "other-client"], azp: "web-client-id",
    }));
    assert.equal((await verifyGoogleIdToken(withAzp, "web-client-id")).email, "inspector@example.com");

    const wrongAzp = await signToken(key.privateKey, RS256("kid-a"), googleClaims({
      aud: ["web-client-id", "other-client"], azp: "other-client",
    }));
    await assert.rejects(
      () => verifyGoogleIdToken(wrongAzp, "web-client-id"),
      (e: unknown) => e instanceof UnauthorizedError && /authorized party/i.test((e as Error).message)
    );

    const missingAzp = await signToken(key.privateKey, RS256("kid-a"), googleClaims({
      aud: ["web-client-id", "other-client"],
    }));
    await assert.rejects(
      () => verifyGoogleIdToken(missingAzp, "web-client-id"),
      (e: unknown) => e instanceof UnauthorizedError && /authorized party/i.test((e as Error).message)
    );
  } finally {
    mock.restore();
    resetGoogleJwksCache();
  }
});

test("JWKS fetch failures surface as UnavailableError instead of a token rejection", async () => {
  resetGoogleJwksCache();
  const key = await makeKey("kid-a");
  const original = globalThis.fetch;
  const token = await signToken(key.privateKey, RS256("kid-a"), googleClaims());
  try {
    globalThis.fetch = (async () => { throw new TypeError("fetch failed"); }) as typeof fetch;
    await assert.rejects(() => verifyGoogleIdToken(token, "web-client-id"), (e: unknown) => e instanceof UnavailableError);

    resetGoogleJwksCache();
    globalThis.fetch = (async () => new Response("{}", { status: 503 })) as typeof fetch;
    await assert.rejects(
      () => verifyGoogleIdToken(token, "web-client-id"),
      (e: unknown) => e instanceof UnavailableError && /503/.test((e as Error).message)
    );

    resetGoogleJwksCache();
    globalThis.fetch = (async () => new Response(JSON.stringify({ keys: [] }), { status: 200 })) as typeof fetch;
    await assert.rejects(() => verifyGoogleIdToken(token, "web-client-id"), (e: unknown) => e instanceof UnavailableError);
  } finally {
    globalThis.fetch = original;
    resetGoogleJwksCache();
  }
});

test("nonce accepts the raw value and its SHA-256 hash, and rejects anything else", async () => {
  resetGoogleJwksCache();
  const key = await makeKey("kid-a");
  const mock = mockGoogleJwks();
  mock.serving.keys = [key.jwk];
  const nonce = "nonce-abc-123";
  const digest = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(nonce))))
    .map((b) => b.toString(16).padStart(2, "0")).join("");
  try {
    const raw = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ nonce }));
    assert.equal((await verifyGoogleIdToken(raw, "web-client-id", nonce)).email, "inspector@example.com");

    const hashed = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ nonce: digest }));
    assert.equal((await verifyGoogleIdToken(hashed, "web-client-id", nonce)).email, "inspector@example.com");

    const hashedUpper = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ nonce: digest.toUpperCase() }));
    assert.equal((await verifyGoogleIdToken(hashedUpper, "web-client-id", nonce)).email, "inspector@example.com");

    const wrong = await signToken(key.privateKey, RS256("kid-a"), googleClaims({ nonce: "other-nonce" }));
    await assert.rejects(() => verifyGoogleIdToken(wrong, "web-client-id", nonce), (e: unknown) => e instanceof UnauthorizedError && /nonce/i.test((e as Error).message));

    const missing = await signToken(key.privateKey, RS256("kid-a"), googleClaims());
    await assert.rejects(() => verifyGoogleIdToken(missing, "web-client-id", nonce), (e: unknown) => e instanceof UnauthorizedError && /nonce/i.test((e as Error).message));
  } finally {
    mock.restore();
    resetGoogleJwksCache();
  }
});

test("JWKS cache honours Cache-Control max-age and throttles forced refreshes", async () => {
  resetGoogleJwksCache();
  const keyA = await makeKey("kid-a");
  const keyB = await makeKey("kid-b");
  const mock = mockGoogleJwks("public, max-age=600");
  mock.serving.keys = [keyA.jwk];
  const realNow = Date.now;
  let clock = 1_800_000_000_000;
  Date.now = () => clock;
  try {
    const tokenA = await signToken(keyA.privateKey, RS256("kid-a"), googleClaims());
    await verifyGoogleIdToken(tokenA, "web-client-id");
    assert.equal(mock.calls.length, 1);
    // First fetch has no observed max-age yet, so the edge cache uses the conservative default.
    assert.equal(mock.calls[0]?.init?.cf?.cacheTtl, 3600);
    assert.equal(mock.calls[0]?.init?.cache, undefined);

    // Unknown kid while the cache is still fresh: one forced refresh that bypasses the edge cache.
    mock.serving.keys = [keyB.jwk];
    clock += 61_000;
    const tokenB = await signToken(keyB.privateKey, RS256("kid-b"), googleClaims());
    assert.equal((await verifyGoogleIdToken(tokenB, "web-client-id")).subject, "google-sub-123");
    assert.equal(mock.calls.length, 2);
    assert.equal(mock.calls[1]?.init?.cache, "no-store");
    assert.equal(mock.calls[1]?.init?.cf?.cacheTtl, 30);

    // Second unknown kid inside the 60s throttle window reuses the cache instead of refetching.
    const tokenC = await signToken(keyB.privateKey, RS256("kid-c"), googleClaims());
    await assert.rejects(() => verifyGoogleIdToken(tokenC, "web-client-id"), /Unknown ID token key id/);
    assert.equal(mock.calls.length, 2);

    // Past max-age=600 the normal (edge-cached) fetch path runs again, now with the parsed max-age as
    // the edge cache TTL instead of the fixed default.
    clock += 601_000;
    const freshTokenB = await signToken(keyB.privateKey, RS256("kid-b"), googleClaims());
    await verifyGoogleIdToken(freshTokenB, "web-client-id");
    assert.equal(mock.calls.length, 3);
    assert.equal(mock.calls[2]?.init?.cache, undefined);
    assert.equal(mock.calls[2]?.init?.cf?.cacheTtl, 600);
  } finally {
    Date.now = realNow;
    mock.restore();
    resetGoogleJwksCache();
  }
});

test("JWKS Cache-Control max-age is clamped to 300..86400 seconds with a 3600s fallback", async () => {
  resetGoogleJwksCache();
  const key = await makeKey("kid-a");
  const realNow = Date.now;
  let clock = 1_800_000_000_000;
  Date.now = () => clock;
  try {
    const verifyAt = async () => {
      const token = await signToken(key.privateKey, RS256("kid-a"), googleClaims());
      return verifyGoogleIdToken(token, "web-client-id");
    };

    const mock = mockGoogleJwks("max-age=60");
    mock.serving.keys = [key.jwk];
    try {
      await verifyAt();
      clock += 299_000;
      await verifyAt();
      assert.equal(mock.calls.length, 1, "clamped to 300s: still cached at +299s");
      clock += 2_000;
      await verifyAt();
      assert.equal(mock.calls.length, 2, "refetched once past the 300s floor");
    } finally {
      mock.restore();
    }

    resetGoogleJwksCache();
    const longMock = mockGoogleJwks("max-age=999999");
    longMock.serving.keys = [key.jwk];
    try {
      clock += 1_000_000;
      await verifyAt();
      clock += 86_000_000;
      await verifyAt();
      assert.equal(longMock.calls.length, 1, "clamped to 86400s: still cached just under the cap");
      clock += 1_000_000;
      await verifyAt();
      assert.equal(longMock.calls.length, 2, "refetched once past 86400s");
    } finally {
      longMock.restore();
    }

    resetGoogleJwksCache();
    const headerless = mockGoogleJwks(null);
    headerless.serving.keys = [key.jwk];
    try {
      await verifyAt();
      clock += 3_599_000;
      await verifyAt();
      assert.equal(headerless.calls.length, 1, "no Cache-Control falls back to 3600s");
      clock += 2_000;
      await verifyAt();
      assert.equal(headerless.calls.length, 2);
    } finally {
      headerless.restore();
    }
  } finally {
    Date.now = realNow;
    resetGoogleJwksCache();
  }
});
