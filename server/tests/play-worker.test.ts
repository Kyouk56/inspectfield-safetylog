import { test } from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync } from "node:crypto";
import { resetPlayAccessTokenCache, verifyPlayPurchase } from "../src/play";

function makeServiceAccount(): string {
  const pair = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    privateKeyEncoding: { type: "pkcs8", format: "pem" },
    publicKeyEncoding: { type: "spki", format: "pem" },
  });
  return JSON.stringify({ client_email: "svc@example.com", private_key: pair.privateKey });
}

test("Play verification rejects invalid service account configuration", async () => {
  const result = await verifyPlayPurchase(JSON.stringify({ client_email: "", private_key: "" }), "com.safetylog.inspection.app", "token", "safetylog_pro_monthly_99");
  assert.equal(result.entitled, false);
  assert.match(result.reason ?? "", /Invalid service account/);
  assert.equal(result.code, undefined, "misconfiguration is unavailable, not a purchase verdict");
});

test("Play verification treats a blank or malformed Android package as unavailable, not a verdict", async () => {
  for (const androidPackage of ["", "   ", "pkg", "com..app", "1com.app", ".com.app", "com.app."]) {
    const result = await verifyPlayPurchase(
      makeServiceAccount(),
      androidPackage,
      "token",
      "safetylog_pro_monthly_99"
    );
    assert.equal(result.entitled, false, JSON.stringify(androidPackage));
    assert.equal(result.code, undefined, `${JSON.stringify(androidPackage)} must stay a 503, not not_found`);
    assert.match(result.reason ?? "", /Android package/);
  }
});

test("Play verification rejects unknown product ids", async () => {
  const result = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "token", "not_a_sku");
  assert.equal(result.entitled, false);
  assert.match(result.reason ?? "", /Unknown product/);
  assert.equal(result.code, undefined);
});

test("Play verification treats missing configuration and malformed JSON as unavailable, not a verdict", async () => {
  const unconfigured = await verifyPlayPurchase(undefined, "com.safetylog.inspection.app", "token", "safetylog_pro_monthly_99");
  assert.equal(unconfigured.entitled, false);
  assert.match(unconfigured.reason ?? "", /not configured/);
  assert.equal(unconfigured.code, undefined);

  const malformed = await verifyPlayPurchase("{not json", "com.safetylog.inspection.app", "token", "safetylog_pro_monthly_99");
  assert.equal(malformed.entitled, false);
  assert.match(malformed.reason ?? "", /Malformed service account/);
  assert.equal(malformed.code, undefined);
});

test("Play subscriptionsv2 requires expected productId in lineItems", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    const url = String(input);
    if (url.includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }
    return new Response(JSON.stringify({
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "some_other_sku" }],
    }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  }) as typeof fetch;

  try {
    const result = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-1", "safetylog_pro_monthly_99");
    assert.equal(result.entitled, false);
    assert.match(result.reason ?? "", /product mismatch/i);
    assert.equal(result.code, "product_mismatch");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("Play subscriptionsv2 accepts matching productId in lineItems", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    const url = String(input);
    if (url.includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "tok", expires_in: 3600 }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }
    return new Response(JSON.stringify({
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  }) as typeof fetch;

  try {
    const result = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-2", "safetylog_pro_monthly_99");
    assert.equal(result.entitled, true);
    assert.equal(result.tier, "INDIVIDUAL_PRO");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

interface PlayMockOptions {
  purchase: Record<string, unknown>;
  /** Optional per-call Play API response override (index = 0-based Play API call number). */
  playResponses?: Array<{ status: number; body?: unknown }>;
  tokens?: string[];
}

function mockPlay(options: PlayMockOptions): { tokenCalls: number; playAuth: string[]; restore: () => void } {
  const originalFetch = globalThis.fetch;
  const tokens = options.tokens ?? ["tok-a"];
  const state = { tokenCalls: 0, playAuth: [] as string[] };
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url.includes("oauth2.googleapis.com/token")) {
      const token = tokens[Math.min(state.tokenCalls, tokens.length - 1)]!;
      state.tokenCalls += 1;
      return new Response(JSON.stringify({ access_token: token, expires_in: 3600 }), { status: 200 });
    }
    const headers = (init?.headers ?? {}) as Record<string, string>;
    state.playAuth.push(headers["Authorization"] ?? "");
    const override = options.playResponses?.[state.playAuth.length - 1];
    if (override) {
      const body = override.body ?? (override.status === 200 ? options.purchase : {});
      return new Response(JSON.stringify(body), { status: override.status });
    }
    return new Response(JSON.stringify(options.purchase), { status: 200 });
  }) as typeof fetch;
  return {
    get tokenCalls() { return state.tokenCalls; },
    get playAuth() { return state.playAuth; },
    restore: () => { globalThis.fetch = originalFetch; },
  };
}

test("Play subscriptionsv2 maps ACTIVE and IN_GRACE_PERIOD and reads the matching line item expiry", async () => {
  resetPlayAccessTokenCache();
  const expiryActive = "2030-03-01T12:00:00.000Z";
  const mock = mockPlay({
    purchase: {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [
        { productId: "some_other_sku", expiryTime: "2099-01-01T00:00:00.000Z" },
        { productId: "safetylog_pro_monthly_99", expiryTime: expiryActive },
        { productId: "safetylog_pro_monthly_99", expiryTime: "2026-01-01T00:00:00.000Z" },
        { productId: "safetylog_pro_monthly_99", expiryTime: "not-a-date" },
      ],
    },
  });
  try {
    const active = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-active", "safetylog_pro_monthly_99");
    assert.equal(active.entitled, true);
    assert.equal(active.tier, "INDIVIDUAL_PRO");
    assert.equal(active.paymentStatus, "ACTIVE");
    assert.equal(active.expiresAtMs, Date.parse(expiryActive));

    const graceMock = mockPlay({
      purchase: {
        subscriptionState: "SUBSCRIPTION_STATE_IN_GRACE_PERIOD",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: expiryActive }],
      },
    });
    try {
      const grace = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-grace", "safetylog_pro_monthly_99");
      assert.equal(grace.entitled, true);
      assert.equal(grace.paymentStatus, "GRACE_PERIOD");
      assert.equal(grace.expiresAtMs, Date.parse(expiryActive));
    } finally {
      graceMock.restore();
    }

    const endedMock = mockPlay({
      purchase: {
        subscriptionState: "SUBSCRIPTION_STATE_EXPIRED",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2020-01-01T00:00:00.000Z" }],
      },
    });
    try {
      const ended = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-ended", "safetylog_pro_monthly_99");
      assert.equal(ended.entitled, false);
      assert.match(ended.reason ?? "", /not active/i);
      assert.equal(ended.code, "not_entitled");
    } finally {
      endedMock.restore();
    }

    // A recurring Play grant without a usable expiryTime is fail-closed (never a perpetual tier):
    // unavailable-style result with no verdict code so the server reports 503 and writes nothing.
    for (const lineItem of [
      { productId: "safetylog_pro_monthly_99" },
      { productId: "safetylog_pro_monthly_99", expiryTime: "not-a-date" },
    ]) {
      const noExpiryMock = mockPlay({
        purchase: { subscriptionState: "SUBSCRIPTION_STATE_ACTIVE", lineItems: [lineItem] },
      });
      try {
        const noExpiry = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-no-expiry", "safetylog_pro_monthly_99");
        assert.equal(noExpiry.entitled, false, JSON.stringify(lineItem));
        assert.equal(noExpiry.code, undefined, "missing expiry is unavailable, not a lapse verdict");
        assert.match(noExpiry.reason ?? "", /expiry/i);
        assert.equal(noExpiry.expiresAtMs, undefined);
      } finally {
        noExpiryMock.restore();
      }
    }

    // An ACTIVE state whose expiryTime is already in the past is a lapsed verdict.
    const pastActiveMock = mockPlay({
      purchase: {
        subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2020-01-01T00:00:00.000Z" }],
      },
    });
    try {
      const pastActive = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-past-active", "safetylog_pro_monthly_99");
      assert.equal(pastActive.entitled, false);
      assert.equal(pastActive.code, "not_entitled");
    } finally {
      pastActiveMock.restore();
    }
  } finally {
    mock.restore();
  }
});

test("Play subscriptionsv2 keeps a CANCELED subscription entitled until the line item expires", async () => {
  resetPlayAccessTokenCache();
  const futureExpiry = "2099-01-01T00:00:00.000Z";
  const mock = mockPlay({
    purchase: {
      subscriptionState: "SUBSCRIPTION_STATE_CANCELED",
      lineItems: [
        { productId: "some_other_sku", expiryTime: "2099-06-01T00:00:00.000Z" },
        { productId: "safetylog_pro_monthly_99", expiryTime: futureExpiry },
      ],
    },
  });
  try {
    // Auto-renew off but not expired: Play still entitles the user until expiryTime.
    const canceled = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-canceled", "safetylog_pro_monthly_99");
    assert.equal(canceled.entitled, true);
    assert.equal(canceled.tier, "INDIVIDUAL_PRO");
    assert.equal(canceled.paymentStatus, "ACTIVE");
    assert.equal(canceled.expiresAtMs, Date.parse(futureExpiry));

    const pastMock = mockPlay({
      purchase: {
        subscriptionState: "SUBSCRIPTION_STATE_CANCELED",
        lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2020-01-01T00:00:00.000Z" }],
      },
    });
    try {
      const lapsed = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-canceled-lapsed", "safetylog_pro_monthly_99");
      assert.equal(lapsed.entitled, false);
      assert.match(lapsed.reason ?? "", /not active/i);
    } finally {
      pastMock.restore();
    }

    // A CANCELED subscription whose line item carries no usable expiry cannot be shown entitled.
    const noExpiryMock = mockPlay({
      purchase: {
        subscriptionState: "SUBSCRIPTION_STATE_CANCELED",
        lineItems: [{ productId: "safetylog_pro_monthly_99" }],
      },
    });
    try {
      const noExpiry = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-canceled-no-expiry", "safetylog_pro_monthly_99");
      assert.equal(noExpiry.entitled, false);
    } finally {
      noExpiryMock.restore();
    }

    // ON_HOLD and PAUSED subscriptions stay non-entitled.
    for (const state of ["SUBSCRIPTION_STATE_ON_HOLD", "SUBSCRIPTION_STATE_PAUSED"]) {
      const holdMock = mockPlay({
        purchase: {
          subscriptionState: state,
          lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: futureExpiry }],
        },
      });
      try {
        const held = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-hold", "safetylog_pro_monthly_99");
        assert.equal(held.entitled, false, `${state} must not be entitled`);
        assert.equal(held.code, "not_entitled");
      } finally {
        holdMock.restore();
      }
    }
  } finally {
    mock.restore();
  }
});

test("Play verification rejects an obfuscatedAccountId that does not match the caller", async () => {
  resetPlayAccessTokenCache();
  const expected = "a".repeat(64);
  const mock = mockPlay({
    purchase: {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99" }],
      externalAccountIdentifiers: { obfuscatedExternalAccountId: "b".repeat(64) },
    },
  });
  try {
    const mismatch = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-1", "safetylog_pro_monthly_99", expected);
    assert.equal(mismatch.entitled, false);
    assert.equal(mismatch.reason, "Account mismatch");
    assert.equal(mismatch.code, "account_mismatch");
    assert.equal(mismatch.accountMismatch, true);
  } finally {
    mock.restore();
  }

  const matchMock = mockPlay({
    purchase: {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
      externalAccountIdentifiers: { obfuscatedExternalAccountId: expected },
    },
  });
  try {
    const matched = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-2", "safetylog_pro_monthly_99", expected);
    assert.equal(matched.entitled, true);
    assert.equal(matched.tier, "INDIVIDUAL_PRO");
  } finally {
    matchMock.restore();
  }

  // Legacy purchases without an account identifier are still accepted.
  const legacyMock = mockPlay({
    purchase: {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    },
  });
  try {
    const legacy = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-3", "safetylog_pro_monthly_99", expected);
    assert.equal(legacy.entitled, true);
  } finally {
    legacyMock.restore();
  }

  // One-time products read the top-level obfuscatedExternalAccountId.
  const productMock = mockPlay({
    purchase: { purchaseState: 0, obfuscatedExternalAccountId: "c".repeat(64) },
  });
  try {
    const mismatch = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-4", "safetylog_adfree_299", expected);
    assert.equal(mismatch.entitled, false);
    assert.equal(mismatch.reason, "Account mismatch");
    assert.equal(mismatch.code, "account_mismatch");
    const unbound = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-4", "safetylog_adfree_299");
    assert.equal(unbound.entitled, true, "no expected account id skips the check");
  } finally {
    productMock.restore();
  }
});

test("Play 401 on a cached access token clears it and retries once with a fresh token", async () => {
  resetPlayAccessTokenCache();
  const mock = mockPlay({
    purchase: {
      subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
      lineItems: [{ productId: "safetylog_pro_monthly_99", expiryTime: "2030-01-01T00:00:00.000Z" }],
    },
    playResponses: [
      { status: 200 },
      { status: 401 },
      { status: 200 },
    ],
    tokens: ["stale-token", "fresh-token"],
  });
  try {
    const first = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-1", "safetylog_pro_monthly_99");
    assert.equal(first.entitled, true);
    assert.equal(mock.tokenCalls, 1);

    const second = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-2", "safetylog_pro_monthly_99");
    assert.equal(second.entitled, true);
    assert.equal(mock.tokenCalls, 2, "401 on the cached token triggers one fresh token request");
    assert.deepEqual(mock.playAuth, ["Bearer stale-token", "Bearer stale-token", "Bearer fresh-token"]);
  } finally {
    mock.restore();
  }
});

test("Play 401 on a freshly issued token is not retried", async () => {
  resetPlayAccessTokenCache();
  const mock = mockPlay({
    purchase: {},
    playResponses: [{ status: 401 }, { status: 200 }],
    tokens: ["fresh-token"],
  });
  try {
    await assert.rejects(
      () => verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-1", "safetylog_pro_monthly_99"),
      /Play Developer API request failed \(401\)/
    );
    assert.equal(mock.tokenCalls, 1);
    assert.equal(mock.playAuth.length, 1);
  } finally {
    mock.restore();
  }
});

test("Play 404 and 410 report a not_found verdict instead of throwing", async () => {
  resetPlayAccessTokenCache();
  for (const status of [404, 410]) {
    const mock = mockPlay({ purchase: {}, playResponses: [{ status }] });
    try {
      const result = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-gone", "safetylog_pro_monthly_99");
      assert.equal(result.entitled, false, `Play ${status}`);
      assert.equal(result.reason, "Purchase not found");
      assert.equal(result.code, "not_found");
    } finally {
      mock.restore();
      resetPlayAccessTokenCache();
    }
  }
});

test("Play one-time products in any purchaseState other than 0 are not_entitled", async () => {
  resetPlayAccessTokenCache();
  const mock = mockPlay({ purchase: { purchaseState: 1 } });
  try {
    const result = await verifyPlayPurchase(makeServiceAccount(), "com.safetylog.inspection.app", "tok-canceled-product", "safetylog_adfree_299");
    assert.equal(result.entitled, false);
    assert.equal(result.reason, "Product was not purchased");
    assert.equal(result.code, "not_entitled");
  } finally {
    mock.restore();
    resetPlayAccessTokenCache();
  }
});