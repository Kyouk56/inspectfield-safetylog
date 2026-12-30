import { test } from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync } from "node:crypto";
import { bytesToBase64Url, base64UrlToBytes, encodeJsonSegment, decodeJsonSegment } from "../src/base64";
import { signJwt, verifyJwt, parseJwt } from "../src/crypto";
import { issueSnapshot, readSnapshot } from "../src/snapshot";
import { Registry } from "../src/registry";
import { burnPasswordVerification, getCredential, setCredential, verifyPassword, deleteCredential, updateCredentialRole } from "../src/credentials";
import { MAX_TEAM_MEMBERS, MAX_TEAM_SNAPSHOT_BYTES, SnapshotPayload, boundTeamForSnapshot } from "../src/types";

function fakeKv(): KVNamespace {
  const store = new Map<string, string>();
  return {
    get: async (key: string) => store.get(key) ?? null,
    put: async (key: string, value: string) => { store.set(key, value); },
    delete: async (key: string) => { store.delete(key); },
    list: async (options?: { prefix?: string | null; limit?: number }) => {
      const prefix = options?.prefix ?? "";
      const keys = [...store.keys()]
        .filter((key) => key.startsWith(prefix))
        .sort()
        .map((name) => ({ name }));
      return { list_complete: true, keys, cacheStatus: null };
    },
  } as unknown as KVNamespace;
}

const sampleClaims = (overrides: Partial<SnapshotPayload> = {}): SnapshotPayload => ({
  v: 1,
  sub: "google-123",
  email: "inspector@example.com",
  name: "Inspector",
  role: "USER",
  tier: "FREE",
  effectiveTier: "FREE",
  paymentStatus: "ACTIVE",
  seats: 1,
  team: [],
  iat: Math.floor(Date.now() / 1000),
  exp: Math.floor(Date.now() / 1000) + 900,
  jti: "test-jti",
  ...overrides,
});

test("base64url round-trips arbitrary bytes and JSON segments", () => {
  const bytes = new Uint8Array([0, 1, 2, 250, 251, 252, 253, 254, 255]);
  assert.deepEqual(Array.from(base64UrlToBytes(bytesToBase64Url(bytes))), Array.from(bytes));
  const value = { role: "OWNER", nested: { n: 42 } };
  assert.deepEqual(decodeJsonSegment(encodeJsonSegment(value)), value);
});

test("RS256 JWTs verify with the public key and reject tampering", async () => {
  const { privateKey, publicKey } = await crypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  ) as CryptoKeyPair;
  const token = await signJwt({ sub: "user", exp: 9999999999 }, privateKey);
  assert.equal((await verifyJwt<{ sub: string }>(token, publicKey))?.sub, "user");

  const tampered = token.slice(0, -2) + (token.endsWith("aa") ? "bb" : "aa");
  assert.equal(await verifyJwt(tampered, publicKey), null);
  assert.equal(parseJwt<{ sub: string }>(token).payload.sub, "user");
});

test("signed snapshots are accepted while valid and rejected when expired", async () => {
  // Use the same PEM -> base64 DER format the Worker secret uses.
  const pair = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    publicKeyEncoding: { type: "spki", format: "pem" },
    privateKeyEncoding: { type: "pkcs8", format: "pem" },
  });
  const strip = (pem: string) => pem.replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  const env = {
    SIGNING_KEY_PKCS8_BASE64: strip(pair.privateKey),
    SIGNING_KEY_SPKI_BASE64: strip(pair.publicKey),
  };
  const token = await issueSnapshot(sampleClaims(), env);
  const payload = await readSnapshot(token, env);
  assert.equal(payload?.role, "USER");
  assert.equal(payload?.email, "inspector@example.com");

  const expired = await issueSnapshot(sampleClaims({ exp: Math.floor(Date.now() / 1000) - 10 }), env);
  assert.equal(await readSnapshot(expired, env), null);
  assert.ok(await readSnapshot(expired, env, { expiredGraceSeconds: 3600 }));
});

test("registry is authoritative: owners come from env, roles cannot escalate to OWNER", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, [" OWNER@EXAMPLE.COM "]);
  assert.equal(await registry.roleFor("owner@example.com"), "OWNER");
  assert.equal(await registry.roleFor("user@example.com"), "USER");

  await registry.setRole("user@example.com", "MANAGER", "owner@example.com");
  assert.equal(await registry.roleFor("user@example.com"), "MANAGER");

  // Even a poisoned KV value cannot create an OWNER outside the configured allowlist.
  const digest = Array.from(
    new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode("user@example.com")))
  ).map((b) => b.toString(16).padStart(2, "0")).join("");
  await kv.put(`role:${digest}`, JSON.stringify({ role: "OWNER" }));
  assert.equal(await registry.roleFor("user@example.com"), "USER");
});

test("inspector credentials are salted, verifiable and removable", async () => {
  const kv = fakeKv();
  const record = await setCredential(kv, "inspector@example.com", "correct horse battery", "MANAGER");
  assert.equal(record.role, "MANAGER");
  assert.ok(record.salt.length > 10);
  assert.ok(record.hash.length > 10);

  const stored = await getCredential(kv, "inspector@example.com");
  assert.ok(stored);
  assert.equal(await verifyPassword(stored!, "correct horse battery"), true);
  assert.equal(await verifyPassword(stored!, "wrong password"), false);
  assert.equal(await verifyPassword(stored!, "correct horse battery2"), false);

  const other = await setCredential(kv, "other@example.com", "correct horse battery", "USER");
  assert.notEqual(other.salt, stored!.salt);
  assert.notEqual(other.hash, stored!.hash);

  await deleteCredential(kv, "inspector@example.com");
  assert.equal(await getCredential(kv, "inspector@example.com"), null);
});

test("OWNER can never be created through the credential endpoint", async () => {
  const kv = fakeKv();
  const record = await setCredential(kv, "user@example.com", "some-long-password", "OWNER");
  assert.equal(record.role, "USER");
});

test("registry entitlement defaults to FREE and honours stored values", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  assert.deepEqual(await registry.entitlementFor("user@example.com"), {
    tier: "FREE", paymentStatus: "ACTIVE", seats: 1,
  });
  await registry.setEntitlement("user@example.com", { tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 12 }, "owner");
  assert.deepEqual(await registry.entitlementFor("user@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 12,
  });
});

test("verifyPassword returns false on malformed stored hashes", async () => {
  const kv = fakeKv();
  const record = await setCredential(kv, "malformed@example.com", "correct horse battery", "USER");
  assert.equal(await verifyPassword({ ...record, salt: "!!!" }, "correct horse battery"), false);
  assert.equal(await verifyPassword({ ...record, hash: "!!!" }, "correct horse battery"), false);
});

test("default team roster uses a stable key independent of OWNER_EMAILS; explicit owner scopes stay isolated", async () => {
  const kv = fakeKv();
  const regA = new Registry(kv, ["ownerA@example.com"]);
  const regB = new Registry(kv, ["ownerB@example.com"]);
  await regA.setTeam([{ id: "1", email: "m@example.com", name: "M", role: "USER", isActive: true, addedEpochMs: 123 }]);
  // Changing OWNER_EMAILS must not switch to an empty roster: both registries see `team:default`.
  const stored = await regB.getTeam();
  assert.equal(stored.length, 1);
  assert.equal(stored[0]?.addedEpochMs, 123);
  assert.ok((await regA.getTeam()).every((member) => member.email === "m@example.com"));

  // Explicit per-owner scopes keep their own hashed keys.
  await regA.setTeam([{ id: "s1", email: "scoped@example.com", name: "S", role: "MANAGER" }], "ownerA@example.com");
  assert.equal((await regA.getTeam("ownerA@example.com")).length, 1);
  assert.equal((await regB.getTeam("ownerB@example.com")).length, 0);
  assert.equal((await regB.getTeam()).length, 1, "explicit scope does not touch the default roster");
});

test("a legacy owner-set-hashed roster is read as fallback until a stable roster is written", async () => {
  const kv = fakeKv();
  const reg = new Registry(kv, ["ownerA@example.com", "ownerB@example.com"]);
  const legacyKey = `team:${await reg.sha256Hex("ownera@example.com,ownerb@example.com")}`;
  await kv.put(legacyKey, JSON.stringify([
    { id: "l1", email: "legacy@example.com", name: "Legacy", role: "MANAGER", isActive: true, addedEpochMs: 5 },
  ]));
  const fallback = await reg.getTeam();
  assert.equal(fallback.length, 1);
  assert.equal(fallback[0]?.email, "legacy@example.com");

  await reg.setTeam([{ id: "n1", email: "new@example.com", name: "New", role: "USER" }]);
  assert.deepEqual((await reg.getTeam()).map((member) => member.email), ["new@example.com"], "stable key wins once written");
});

test("registry rejects malformed team members", async () => {
  const kv = fakeKv();
  const reg = new Registry(kv, []);
  await assert.rejects(() => reg.setTeam([null]));
  await assert.rejects(() => reg.setTeam([{ email: "", role: "USER" }]));
  await assert.rejects(() => reg.setTeam([{ email: "a@b.com", role: "NOT_A_ROLE" }]));
  await assert.rejects(() => reg.setTeam([{ email: "a@b.com", role: "OWNER" }]));
});

test("registry sanitizes non-finite seat counts", async () => {
  const kv = fakeKv();
  const reg = new Registry(kv, []);
  await reg.setEntitlement("user@example.com", { tier: "FREE", paymentStatus: "ACTIVE", seats: NaN }, "owner");
  assert.equal((await reg.entitlementFor("user@example.com")).seats, 1);
});

test("registry bounds addedEpochMs to 13 digits and falls back to now", async () => {
  const kv = fakeKv();
  const reg = new Registry(kv, []);
  const before = Date.now();
  await reg.setTeam([
    { id: "1", email: "a@example.com", name: "A", role: "USER", isActive: true, addedEpochMs: 9_999_999_999_999 },
    { id: "2", email: "b@example.com", name: "B", role: "USER", isActive: true, addedEpochMs: 10_000_000_000_000 },
    { id: "3", email: "c@example.com", name: "C", role: "USER", isActive: true, addedEpochMs: -5 },
    { id: "4", email: "d@example.com", name: "D", role: "USER", isActive: true, addedEpochMs: Number.POSITIVE_INFINITY },
    { id: "5", email: "e@example.com", name: "E", role: "USER", isActive: true, addedEpochMs: 1700000000123.9 },
  ]);
  const after = Date.now();
  const stored = await reg.getTeam();
  assert.equal(stored[0]?.addedEpochMs, 9_999_999_999_999);
  for (const member of stored.slice(1, 4)) {
    assert.ok(
      typeof member.addedEpochMs === "number" && member.addedEpochMs >= before && member.addedEpochMs <= after,
      `${member.id} should fall back to now, got ${String(member.addedEpochMs)}`
    );
  }
  assert.equal(stored[4]?.addedEpochMs, 1700000000123);

  // A poisoned stored record with an out-of-range value is dropped instead of echoed in the snapshot.
  await kv.put("team:default", JSON.stringify([
    { id: "1", email: "a@example.com", name: "A", role: "USER", isActive: true, addedEpochMs: 1e300 },
    { id: "2", email: "b@example.com", name: "B", role: "USER", isActive: true, addedEpochMs: 1700000000123 },
  ]));
  const poisoned = await reg.getTeam();
  assert.equal(poisoned.length, 2);
  assert.equal(poisoned[0]?.addedEpochMs, undefined);
  assert.equal(poisoned[1]?.addedEpochMs, 1700000000123);
});

test("registry getTeam aliases team and populates missing addedEpochMs", async () => {
  const kv = fakeKv();
  const reg = new Registry(kv, []);
  await reg.setTeam([{ id: "1", email: "m@example.com", name: "M", role: "USER", isActive: true }]);
  const stored = await reg.team();
  assert.equal(stored.length, 1);
  assert.ok(typeof stored[0]?.addedEpochMs === "number");
});

async function emailDigest(email: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(email.trim().toLowerCase()));
  return Array.from(new Uint8Array(digest)).map((b) => b.toString(16).padStart(2, "0")).join("");
}

test("registry entitlement ignores invalid stored paymentStatus and expiry values", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  await kv.put(`entitlement:${await emailDigest("pro@example.com")}`, JSON.stringify({
    tier: "INDIVIDUAL_PRO", paymentStatus: "BOGUS", seats: 3, expiresAtMs: "soon",
  }));
  assert.deepEqual(await registry.entitlementFor("pro@example.com"), {
    tier: "INDIVIDUAL_PRO", paymentStatus: "CANCELLED", seats: 3,
  });
  await kv.put(`entitlement:${await emailDigest("ad@example.com")}`, JSON.stringify({
    tier: "AD_FREE", paymentStatus: "NOPE", seats: 1, expiresAtMs: -5,
  }));
  assert.deepEqual(await registry.entitlementFor("ad@example.com"), {
    tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 1,
  });
  await kv.put(`entitlement:${await emailDigest("nan@example.com")}`, JSON.stringify({
    tier: "ENTERPRISE", paymentStatus: "GRACE_PERIOD", seats: 2, expiresAtMs: "NaN",
  }));
  assert.deepEqual(await registry.entitlementFor("nan@example.com"), {
    tier: "ENTERPRISE", paymentStatus: "GRACE_PERIOD", seats: 2,
  });
});

test("registry setEntitlement persists and clamps expiresAtMs", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  const future = Date.now() + 86_400_000;
  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: future + 0.9,
  }, "owner");
  const stored = await registry.entitlementFor("pro@example.com");
  assert.equal(stored.expiresAtMs, Math.floor(future));

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: Number.MAX_VALUE,
  }, "owner");
  assert.equal((await registry.entitlementFor("pro@example.com")).expiresAtMs, Date.UTC(2100, 0, 1));

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: Number.NaN,
  }, "owner");
  assert.equal((await registry.entitlementFor("pro@example.com")).expiresAtMs, undefined);

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: -1000,
  }, "owner");
  assert.equal((await registry.entitlementFor("pro@example.com")).expiresAtMs, undefined);
});

test("claimsFor stops claiming paid access once a recurring subscription expiry passes", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  const identity = { email: "pro@example.com", subject: "google-sub", name: null };

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: Date.now() - 1000,
  }, "owner");
  const expired = await registry.claimsFor(identity, 900);
  assert.equal(expired.tier, "INDIVIDUAL_PRO");
  assert.equal(expired.effectiveTier, "FREE");
  assert.equal(expired.paymentStatus, "CANCELLED");

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: Date.now() + 60_000,
  }, "owner");
  const active = await registry.claimsFor(identity, 900);
  assert.equal(active.effectiveTier, "INDIVIDUAL_PRO");
  assert.equal(active.paymentStatus, "ACTIVE");

  // Grace period counts as paid until its expiry, then demotes the same way.
  await registry.setEntitlement("grace@example.com", {
    tier: "ENTERPRISE", paymentStatus: "GRACE_PERIOD", seats: 5, expiresAtMs: Date.now() + 60_000,
  }, "owner");
  const graceIdentity = { email: "grace@example.com", subject: "google-sub", name: null };
  const inGrace = await registry.claimsFor(graceIdentity, 900);
  assert.equal(inGrace.effectiveTier, "ENTERPRISE");
  assert.equal(inGrace.paymentStatus, "GRACE_PERIOD");

  await registry.setEntitlement("grace@example.com", {
    tier: "ENTERPRISE", paymentStatus: "GRACE_PERIOD", seats: 5, expiresAtMs: Date.now() - 60_000,
  }, "owner");
  const graceExpired = await registry.claimsFor(graceIdentity, 900);
  assert.equal(graceExpired.effectiveTier, "FREE");
  assert.equal(graceExpired.paymentStatus, "CANCELLED");

  // One-time products are not affected by expiresAtMs.
  await registry.setEntitlement("ad@example.com", {
    tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 1, expiresAtMs: Date.now() - 1000,
  }, "owner");
  const adFree = await registry.claimsFor({ email: "ad@example.com", subject: "google-sub", name: null }, 900);
  assert.equal(adFree.effectiveTier, "AD_FREE");
  assert.equal(adFree.paymentStatus, "ACTIVE");
});

test("registry persists hasAdFree only when true and ignores invalid stored values", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  await registry.setEntitlement("ad@example.com", { tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 1, hasAdFree: true }, "play_store");
  assert.deepEqual(await registry.entitlementFor("ad@example.com"), {
    tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 1, hasAdFree: true,
  });

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: Date.now() + 60_000, hasAdFree: true,
  }, "play_store");
  assert.equal((await registry.entitlementFor("pro@example.com")).hasAdFree, true);

  await registry.setEntitlement("plain@example.com", { tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, hasAdFree: false }, "play_store");
  assert.equal((await registry.entitlementFor("plain@example.com")).hasAdFree, undefined);

  for (const bad of ["true", 1, {}, []]) {
    await kv.put(`entitlement:${await emailDigest("poison@example.com")}`, JSON.stringify({
      tier: "AD_FREE", paymentStatus: "ACTIVE", seats: 1, hasAdFree: bad,
    }));
    assert.equal((await registry.entitlementFor("poison@example.com")).hasAdFree, undefined);
  }
});

test("claimsFor demotes an expired Pro with lifetime AD_FREE to AD_FREE instead of FREE", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  const identity = { email: "pro@example.com", subject: "google-sub", name: null };

  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: Date.now() - 1000, hasAdFree: true,
  }, "owner");
  const expired = await registry.claimsFor(identity, 900);
  // The realized tier is AD_FREE, not the lapsed Pro (client banners key off `tier`).
  assert.equal(expired.tier, "AD_FREE");
  assert.equal(expired.effectiveTier, "AD_FREE");
  assert.equal(expired.paymentStatus, "CANCELLED");
  assert.equal("hasAdFree" in expired, false, "hasAdFree stays in the registry, not the snapshot");

  // While Pro is still in force the snapshot keeps Pro.
  await registry.setEntitlement("pro@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: Date.now() + 60_000, hasAdFree: true,
  }, "owner");
  const active = await registry.claimsFor(identity, 900);
  assert.equal(active.tier, "INDIVIDUAL_PRO");
  assert.equal(active.effectiveTier, "INDIVIDUAL_PRO");
  assert.equal(active.paymentStatus, "ACTIVE");
});

test("claimsFor keeps lifetime AD_FREE authoritative whatever the stored tier/status says", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  const identityFor = (email: string) => ({ email, subject: `google-${email}`, name: null });

  // The shape an admin rewrite writes: stored FREE/CANCELLED plus the lifetime marker.
  await registry.setEntitlement("freecancelled@example.com", {
    tier: "FREE", paymentStatus: "CANCELLED", seats: 1, hasAdFree: true,
  }, "owner");
  const adminShape = await registry.claimsFor(identityFor("freecancelled@example.com"), 900);
  assert.equal(adminShape.tier, "AD_FREE");
  assert.equal(adminShape.effectiveTier, "AD_FREE");
  assert.equal(adminShape.paymentStatus, "CANCELLED");

  // A legacy AD_FREE record whose stored status is CANCELLED still grants AD_FREE.
  await registry.setEntitlement("legacy@example.com", { tier: "AD_FREE", paymentStatus: "CANCELLED", seats: 1 }, "owner");
  const legacy = await registry.claimsFor(identityFor("legacy@example.com"), 900);
  assert.equal(legacy.tier, "AD_FREE");
  assert.equal(legacy.effectiveTier, "AD_FREE");
  assert.equal(legacy.paymentStatus, "CANCELLED");

  await registry.setEntitlement("failed@example.com", {
    tier: "FREE", paymentStatus: "PAYMENT_FAILED", seats: 1, hasAdFree: true,
  }, "owner");
  const failed = await registry.claimsFor(identityFor("failed@example.com"), 900);
  assert.equal(failed.effectiveTier, "AD_FREE");
  assert.equal(failed.paymentStatus, "PAYMENT_FAILED");

  // Without the lifetime product a cancelled FREE account is just FREE.
  await registry.setEntitlement("plain@example.com", { tier: "FREE", paymentStatus: "CANCELLED", seats: 1 }, "owner");
  const plain = await registry.claimsFor(identityFor("plain@example.com"), 900);
  assert.equal(plain.tier, "FREE");
  assert.equal(plain.effectiveTier, "FREE");
  assert.equal(plain.paymentStatus, "CANCELLED");

  // An expired recurring tier with the lifetime marker reports AD_FREE as both tier and effectiveTier.
  await registry.setEntitlement("expiredpro@example.com", {
    tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 2, expiresAtMs: Date.now() - 1000, hasAdFree: true,
  }, "owner");
  const expiredPro = await registry.claimsFor(identityFor("expiredpro@example.com"), 900);
  assert.equal(expiredPro.tier, "AD_FREE");
  assert.equal(expiredPro.effectiveTier, "AD_FREE");
  assert.equal(expiredPro.paymentStatus, "CANCELLED");
});

test("claimsFor masks only an entitled status to CANCELLED on expiry and keeps PAYMENT_FAILED", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  const identity = { email: "failed@example.com", subject: "google-sub", name: null };

  // An expiry reached while the stored status is PAYMENT_FAILED keeps that status (it is not masked
  // to CANCELLED), while ACTIVE/GRACE_PERIOD lapse to CANCELLED.
  await registry.setEntitlement("failed@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "PAYMENT_FAILED", seats: 2, expiresAtMs: Date.now() - 1000,
  }, "owner");
  const failedExpired = await registry.claimsFor(identity, 900);
  assert.equal(failedExpired.tier, "INDIVIDUAL_PRO");
  assert.equal(failedExpired.effectiveTier, "FREE");
  assert.equal(failedExpired.paymentStatus, "PAYMENT_FAILED");

  // Before the expiry passes, a stored PAYMENT_FAILED is still not an entitled status but its
  // stored paymentStatus is reported unchanged.
  await registry.setEntitlement("failed@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "PAYMENT_FAILED", seats: 2, expiresAtMs: Date.now() + 60_000,
  }, "owner");
  const failedActive = await registry.claimsFor(identity, 900);
  assert.equal(failedActive.effectiveTier, "FREE");
  assert.equal(failedActive.paymentStatus, "PAYMENT_FAILED");
});

test("registry rejects control characters and lone surrogates in team fields", async () => {
  const kv = fakeKv();
  const reg = new Registry(kv, []);
  const base = { id: "m1", email: "m@example.com", name: "Member", role: "USER", isActive: true };
  await assert.rejects(() => reg.setTeam([{ ...base, id: "m\u0000" }]), /invalid_team_member/);
  await assert.rejects(() => reg.setTeam([{ ...base, name: "line\nbreak" }]), /invalid_team_member/);
  await assert.rejects(() => reg.setTeam([{ ...base, email: "m\u007f@example.com" }]), /invalid_team_member/);
  await assert.rejects(() => reg.setTeam([{ ...base, name: "lone \ud800 high" }]), /invalid_team_member/);
  await assert.rejects(() => reg.setTeam([{ ...base, id: "lone \udc00 low" }]), /invalid_team_member/);
  // A valid surrogate pair (emoji) is still accepted.
  await reg.setTeam([{ ...base, name: "Member \u{1F9EF}" }]);
  assert.equal((await reg.getTeam())[0]?.name, "Member \u{1F9EF}");
});

test("registry caps the team roster size and member field lengths", async () => {
  const kv = fakeKv();
  const reg = new Registry(kv, []);
  const member = (index: number) => ({ id: `m-${index}`, email: `m${index}@example.com`, name: "M", role: "USER", isActive: true });
  await reg.setTeam(Array.from({ length: MAX_TEAM_MEMBERS }, (_, i) => member(i)));
  assert.equal((await reg.getTeam()).length, MAX_TEAM_MEMBERS);
  await assert.rejects(() => reg.setTeam(Array.from({ length: MAX_TEAM_MEMBERS + 1 }, (_, i) => member(i))));
  await assert.rejects(() => reg.setTeam([{ id: "i".repeat(129), email: "a@b.com", name: "A", role: "USER" }]));
  await assert.rejects(() => reg.setTeam([{ id: "1", email: `${"a".repeat(320)}@b.com`, name: "A", role: "USER" }]));
  await assert.rejects(() => reg.setTeam([{ id: "1", email: "a@b.com", name: "n".repeat(201), role: "USER" }]));
});

test("burnPasswordVerification performs the same work for unknown emails without throwing", async () => {
  await burnPasswordVerification("anything");
  await burnPasswordVerification("");
  const kv = fakeKv();
  const record = await setCredential(kv, "known@example.com", "correct horse battery", "USER");
  assert.equal(await verifyPassword(record, "wrong password"), false);
});

test("credential sessionVersion starts at 1, bumps on replacement, survives role updates and defaults to 0 for legacy records", async () => {
  const kv = fakeKv();
  const first = await setCredential(kv, "rotate@example.com", "first long password", "USER");
  assert.equal(first.sessionVersion, 1);
  assert.equal((await getCredential(kv, "rotate@example.com"))?.sessionVersion, 1);

  assert.equal(await updateCredentialRole(kv, "rotate@example.com", "MANAGER"), true);
  assert.equal((await getCredential(kv, "rotate@example.com"))?.sessionVersion, 1, "role change keeps the session");

  const rotated = await setCredential(kv, "rotate@example.com", "second long password", "USER");
  assert.equal(rotated.sessionVersion, 2);
  assert.equal((await getCredential(kv, "rotate@example.com"))?.sessionVersion, 2);

  // A legacy record written before sessionVersion existed reads as version 0.
  await kv.put(`cred:${await emailDigest("legacy@example.com")}`, JSON.stringify({
    salt: first.salt, hash: first.hash, role: "USER",
  }));
  assert.equal((await getCredential(kv, "legacy@example.com"))?.sessionVersion, 0);
  const bumped = await setCredential(kv, "legacy@example.com", "third long password", "USER");
  assert.equal(bumped.sessionVersion, 1);
});

test("readSnapshot rejects malformed authTime and sessionVersion claims", async () => {
  const pair = generateKeyPairSync("rsa", {
    modulusLength: 2048, publicKeyEncoding: { type: "spki", format: "pem" }, privateKeyEncoding: { type: "pkcs8", format: "pem" },
  });
  const strip = (pem: string) => pem.replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  const env = { SIGNING_KEY_PKCS8_BASE64: strip(pair.privateKey), SIGNING_KEY_SPKI_BASE64: strip(pair.publicKey) };
  for (const bad of [
    { authTime: "soon" as unknown as number },
    { authTime: 0 },
    { authTime: -5 },
    { authTime: Number.NaN },
    { sessionVersion: "1" as unknown as number },
    { sessionVersion: -1 },
    { sessionVersion: 1.5 },
  ]) {
    const token = await issueSnapshot(sampleClaims(bad), env);
    assert.equal(await readSnapshot(token, env), null, JSON.stringify(bad));
  }
  const good = await issueSnapshot(sampleClaims({ authTime: 1700000000, sessionVersion: 3 }), env);
  const payload = await readSnapshot(good, env);
  assert.equal(payload?.authTime, 1700000000);
  assert.equal(payload?.sessionVersion, 3);
});

test("claimsFor derives effective role from active roster membership, falling back to role KV", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, ["owner@example.com"]);
  const identity = (email: string) => ({ email, subject: `google-${email}`, name: null });
  const base = { id: "1", email: "member@example.com", name: "Member", isActive: true };

  // Roster promotion with no role KV entry: the roster is authoritative.
  await registry.setTeam([{ ...base, role: "MANAGER" }]);
  assert.equal((await registry.claimsFor(identity("member@example.com"), 900)).role, "MANAGER");

  // Roster promotion to ACCOUNT_ADMIN.
  await registry.setTeam([{ ...base, role: "ACCOUNT_ADMIN" }]);
  assert.equal((await registry.claimsFor(identity("member@example.com"), 900)).role, "ACCOUNT_ADMIN");

  // Roster demotion overrides a stale KV role.
  await registry.setRole("member@example.com", "MANAGER", "owner@example.com");
  await registry.setTeam([{ ...base, role: "USER" }]);
  assert.equal((await registry.claimsFor(identity("member@example.com"), 900)).role, "USER");

  // Deactivating the member drops the roster role and falls back to role KV.
  await registry.setRole("member@example.com", "MANAGER", "owner@example.com");
  await registry.setTeam([{ ...base, role: "ACCOUNT_ADMIN", isActive: false }]);
  assert.equal((await registry.claimsFor(identity("member@example.com"), 900)).role, "MANAGER");

  // OWNER_EMAILS always wins, even with a USER roster row.
  await registry.setTeam([{ id: "2", email: "owner@example.com", name: "Owner", role: "USER", isActive: true }]);
  assert.equal((await registry.claimsFor(identity("owner@example.com"), 900)).role, "OWNER");

  // A poisoned roster OWNER row for a non-owner is clamped, never granted.
  await kv.put("team:default", JSON.stringify([
    { id: "3", email: "sneaky@example.com", name: "S", role: "OWNER", isActive: true, addedEpochMs: 1 },
  ]));
  assert.equal((await registry.claimsFor(identity("sneaky@example.com"), 900)).role, "USER");
});

test("setTeam rejects rosters whose serialized JSON exceeds the snapshot budget", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  const member = (index: number, nameLength = 10) => ({
    id: `m-${index}`, email: `m${index}@example.com`, name: "n".repeat(nameLength), role: "USER", isActive: true,
  });
  // A normal roster fits.
  await registry.setTeam(Array.from({ length: 10 }, (_, i) => member(i)));
  assert.equal((await registry.getTeam()).length, 10);

  // 100 members with 200-char names is ~30 KiB of JSON: rejected and the stored roster untouched.
  await assert.rejects(
    () => registry.setTeam(Array.from({ length: MAX_TEAM_MEMBERS }, (_, i) => member(i, 200))),
    /team_too_large/
  );
  assert.equal((await registry.getTeam()).length, 10);
});

test("boundTeamForSnapshot truncates an oversized stored roster deterministically and keeps role derivation on the full roster", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, ["owner@example.com"]);
  const huge: SnapshotPayload["team"] = Array.from({ length: 500 }, (_, i) => ({
    id: `m${i}`.padEnd(128, "d"),
    email: `${`m${i}`.padEnd(309, "e")}@x.example`,
    name: "n".repeat(200),
    role: "USER",
    isActive: true,
    addedEpochMs: 1700000000000 + i,
  }));
  // The member beyond the snapshot cutoff is a roster MANAGER: role still derives from the full roster.
  huge.push({ id: "last", email: "manager@example.com", name: "Mgr", role: "MANAGER", isActive: true, addedEpochMs: 1 });
  await kv.put("team:default", JSON.stringify(huge));

  const claims = await registry.claimsFor({ email: "manager@example.com", subject: "google-mgr", name: null }, 900);
  assert.equal(claims.role, "MANAGER");
  assert.ok(claims.team.length > 0 && claims.team.length < huge.length);
  const serialized = JSON.stringify(claims.team);
  assert.ok(new TextEncoder().encode(serialized).length <= MAX_TEAM_SNAPSHOT_BYTES);
  // Deterministic prefix: a second build produces the same truncated roster.
  assert.deepEqual(boundTeamForSnapshot(huge), claims.team);
  assert.equal(claims.team[0]?.id, huge[0]?.id);
});

test("registry setTeam rejects duplicate emails and non-boolean/non-string member fields", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, []);
  const base = { id: "m1", email: "member@example.com", name: "Member", role: "USER", isActive: true };
  await assert.rejects(
    () => registry.setTeam([{ ...base, email: "Admin@Example.com", role: "USER" }, { ...base, email: "admin@example.com", role: "ACCOUNT_ADMIN" }]),
    /invalid_team_member/
  );
  assert.equal((await registry.getTeam()).length, 0, "duplicate roster is never stored");
  await assert.rejects(() => registry.setTeam([{ ...base, isActive: "true" }]), /invalid_team_member/);
  await assert.rejects(() => registry.setTeam([{ ...base, isActive: 1 }]), /invalid_team_member/);
  await assert.rejects(() => registry.setTeam([{ ...base, id: 7 }]), /invalid_team_member/);
  await assert.rejects(() => registry.setTeam([{ ...base, name: 42 }]), /invalid_team_member/);
  await registry.setTeam([{ ...base, isActive: false }]);
  assert.equal((await registry.getTeam())[0]?.isActive, false);
  await registry.setTeam([{ id: "m2", email: "a@example.com", role: "USER" }]);
  assert.equal((await registry.getTeam())[0]?.isActive, true, "omitted isActive defaults to true");
});

test("credential sessionVersion never repeats across delete and re-provision cycles", async () => {
  const kv = fakeKv();
  const first = await setCredential(kv, "cycle@example.com", "first password", "USER");
  assert.equal(first.sessionVersion, 1);
  await deleteCredential(kv, "cycle@example.com");
  const second = await setCredential(kv, "cycle@example.com", "second password", "USER");
  assert.equal(second.sessionVersion, 2, "sequence survives credential deletion");
  await deleteCredential(kv, "cycle@example.com");
  const third = await setCredential(kv, "cycle@example.com", "third password", "USER");
  assert.equal(third.sessionVersion, 3);
  // The monotonic sequence key is retained for the email while the credential itself is gone.
  const seqDigest = await emailDigest("cycle@example.com");
  assert.equal(await kv.get(`cred_seq:${seqDigest}`), "3");

  // A legacy credential with a high version but no sequence key still advances past it.
  await kv.put(`cred:${await emailDigest("legacy-seq@example.com")}`, JSON.stringify({
    salt: first.salt, hash: first.hash, role: "USER", sessionVersion: 10,
  }));
  const next = await setCredential(kv, "legacy-seq@example.com", "fourth password", "USER");
  assert.equal(next.sessionVersion, 11);
  assert.equal(await kv.get(`cred_seq:${await emailDigest("legacy-seq@example.com")}`), "11");
});

test("registry deletion helpers remove only the target account and preserve OWNER roster rows", async () => {
  const kv = fakeKv();
  const registry = new Registry(kv, ["owner@example.com"]);
  await registry.setRole("buyer@example.com", "MANAGER", "owner@example.com");
  await registry.setRole("other@example.com", "ACCOUNT_ADMIN", "owner@example.com");
  await registry.setEntitlement("buyer@example.com", {
    tier: "INDIVIDUAL_PRO", paymentStatus: "ACTIVE", seats: 3, hasAdFree: true,
  }, "play_store");
  await registry.setEntitlement("other@example.com", { tier: "ENTERPRISE", paymentStatus: "ACTIVE", seats: 5 }, "owner");
  await registry.setTeam([
    { id: "b", email: "buyer@example.com", name: "Buyer", role: "MANAGER", isActive: true },
    { id: "o", email: "other@example.com", name: "Other", role: "ACCOUNT_ADMIN", isActive: true },
    { id: "w", email: "owner@example.com", name: "Owner", role: "USER", isActive: true },
  ]);
  // Poison an OWNER-role roster row for another account; deletion must leave it alone.
  await kv.put("team:default", JSON.stringify([
    { id: "b", email: "buyer@example.com", name: "Buyer", role: "MANAGER", isActive: true },
    { id: "o", email: "other@example.com", name: "Other", role: "ACCOUNT_ADMIN", isActive: true },
    { id: "w", email: "owner@example.com", name: "Owner", role: "USER", isActive: true },
    { id: "poison", email: "root@example.com", name: "Root", role: "OWNER", isActive: true },
  ]));

  assert.equal(await registry.deleteRoleEntry("buyer@example.com"), true);
  assert.equal(await registry.deleteRoleEntry("buyer@example.com"), false);
  assert.equal(await registry.hasRoleEntry("buyer@example.com"), false);
  assert.equal(await registry.hasRoleEntry("other@example.com"), true);

  assert.equal(await registry.deleteEntitlement("buyer@example.com"), true);
  assert.equal(await registry.deleteEntitlement("buyer@example.com"), false);
  assert.deepEqual(await registry.entitlementFor("buyer@example.com"), {
    tier: "FREE", paymentStatus: "ACTIVE", seats: 1,
  });
  assert.equal((await registry.entitlementFor("other@example.com")).seats, 5);

  assert.equal(await registry.removeFromTeam("buyer@example.com"), true);
  assert.equal(await registry.removeFromTeam("buyer@example.com"), false);
  const team = await registry.getTeam();
  assert.deepEqual(
    team.map((member) => member.email).sort(),
    ["other@example.com", "owner@example.com", "root@example.com"]
  );
  assert.equal(team.find((member) => member.email === "root@example.com")?.role, "OWNER");

  // Removing the OWNER-allowlisted email removes its non-OWNER roster row only.
  assert.equal(await registry.removeFromTeam("owner@example.com"), true);
  const after = await registry.getTeam();
  assert.deepEqual(after.map((member) => member.email).sort(), ["other@example.com", "root@example.com"]);
});

test("changing OWNER_EMAILS keeps roster-derived roles (stable team key)", async () => {
  const kv = fakeKv();
  const before = new Registry(kv, ["ownerA@example.com"]);
  await before.setTeam([
    { id: "1", email: "manager@example.com", name: "Manager", role: "MANAGER", isActive: true },
    { id: "2", email: "admin@example.com", name: "Admin", role: "ACCOUNT_ADMIN", isActive: true },
  ]);
  // A deployment whose OWNER_EMAILS list changed (different set) still reads the same roster.
  const after = new Registry(kv, ["ownerA@example.com", "ownerB@example.com"]);
  const managerClaims = await after.claimsFor({ email: "manager@example.com", subject: "google-m", name: null }, 900);
  assert.equal(managerClaims.role, "MANAGER");
  const adminClaims = await after.claimsFor({ email: "admin@example.com", subject: "google-a", name: null }, 900);
  assert.equal(adminClaims.role, "ACCOUNT_ADMIN");
  // Removing the only owner from the list does not hide the roster either.
  const emptyOwners = new Registry(kv, []);
  assert.equal((await emptyOwners.claimsFor({ email: "manager@example.com", subject: "google-m", name: null }, 900)).role, "MANAGER");
});
