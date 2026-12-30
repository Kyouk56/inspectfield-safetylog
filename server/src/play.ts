import { pemPrivateKeyToDer } from "./base64";
import { signJwt } from "./crypto";
import { SubscriptionTier } from "./types";

/** Verifies Play Store purchases server-side via the Google Play Developer API. */

const TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
const PLAY_API = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications";
const PUBLISHER_SCOPE = "https://www.googleapis.com/auth/androidpublisher";
const USER_AGENT = "safetylog-auth-worker/1.0";

// Keep in sync with BillingRepository.SKU_* constants.
const SUBSCRIPTION_SKUS: Record<string, SubscriptionTier> = {
  safetylog_pro_monthly_99: "INDIVIDUAL_PRO",
  safetylog_enterprise_monthly_seat: "ENTERPRISE",
};
export const AD_FREE_PRODUCT_ID = "safetylog_adfree_299";
const PRODUCT_SKUS: Record<string, SubscriptionTier> = {
  [AD_FREE_PRODUCT_ID]: "AD_FREE",
};
// Play package name shape; a blank or malformed ANDROID_PACKAGE is our misconfiguration, not a
// missing purchase, so it must never make Play's 404 look like a not_found verdict.
const ANDROID_PACKAGE_PATTERN = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;

export type PlayPaymentStatus = "ACTIVE" | "GRACE_PERIOD";

/**
 * Authoritative per-purchase refusal codes. Only set on genuine purchase verdicts; misconfiguration
 * (unconfigured/malformed service account, unknown SKU) returns no code and is reported as unavailable.
 */
export type PurchaseVerdictCode = "not_entitled" | "not_found" | "product_mismatch" | "account_mismatch";

interface ServiceAccount {
  client_email: string;
  private_key: string;
}

export interface PurchaseVerification {
  entitled: boolean;
  tier: SubscriptionTier | null;
  reason?: string;
  /** Set only when Play gave a definitive verdict about this purchase; unset means verification was unavailable. */
  code?: PurchaseVerdictCode;
  /** Mapped Play subscription state ("ACTIVE" or "GRACE_PERIOD"); unset for one-time products. */
  paymentStatus?: PlayPaymentStatus;
  /** Epoch ms from the matching line item's expiryTime; unset when Play did not supply a valid one. */
  expiresAtMs?: number;
  accountMismatch?: boolean;
}

let cachedAccessToken: { email: string; token: string; expiresAt: number } | null = null;

/** Test hook: drop the cached service-account access token. */
export function resetPlayAccessTokenCache(): void {
  cachedAccessToken = null;
}

async function serviceAccountAccessToken(sa: ServiceAccount): Promise<{ token: string; cached: boolean }> {
  if (!sa || typeof sa.client_email !== "string" || !sa.client_email.trim() ||
      typeof sa.private_key !== "string" || !sa.private_key.trim()) {
    throw new Error("Invalid service account configuration");
  }
  const email = sa.client_email.trim().toLowerCase();
  if (cachedAccessToken && cachedAccessToken.email === email && cachedAccessToken.expiresAt > Date.now() + 60_000) {
    return { token: cachedAccessToken.token, cached: true };
  }

  const key = await crypto.subtle.importKey(
    "pkcs8",
    pemPrivateKeyToDer(sa.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const now = Math.floor(Date.now() / 1000);
  const assertion = await signJwt(
    {
      iss: sa.client_email,
      scope: PUBLISHER_SCOPE,
      aud: TOKEN_ENDPOINT,
      iat: now,
      exp: now + 3600,
    },
    key
  );

  const response = await fetch(TOKEN_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }),
  });
  if (!response.ok) throw new Error(`Google OAuth token request failed (${response.status})`);
  const data = (await response.json()) as { access_token?: string; expires_in?: number };
  if (!data.access_token) throw new Error("Google OAuth response contained no access token");

  cachedAccessToken = {
    email,
    token: data.access_token,
    expiresAt: Date.now() + (data.expires_in ?? 3600) * 1000,
  };
  return { token: cachedAccessToken.token, cached: false };
}

async function playGet(url: string, sa: ServiceAccount): Promise<Response> {
  const first = await serviceAccountAccessToken(sa);
  let response = await fetch(url, {
    headers: { Authorization: `Bearer ${first.token}`, "User-Agent": USER_AGENT },
  });
  if (response.status === 401 && first.cached) {
    // A cached token can be revoked before its local expiry; drop it and retry once.
    cachedAccessToken = null;
    const refreshed = await serviceAccountAccessToken(sa);
    response = await fetch(url, {
      headers: { Authorization: `Bearer ${refreshed.token}`, "User-Agent": USER_AGENT },
    });
  }
  return response;
}

/**
 * Maps a Play subscriptionsv2 state to our payment status. CANCELED only means auto-renew is off:
 * Play keeps the subscription entitled until the matching line item's expiryTime.
 */
function playPaymentStatus(
  subscriptionState: string | undefined,
  expiresAtMs: number | undefined
): PlayPaymentStatus | undefined {
  if (subscriptionState === "SUBSCRIPTION_STATE_ACTIVE") return "ACTIVE";
  if (subscriptionState === "SUBSCRIPTION_STATE_IN_GRACE_PERIOD") return "GRACE_PERIOD";
  if (subscriptionState === "SUBSCRIPTION_STATE_CANCELED" && expiresAtMs !== undefined && expiresAtMs > Date.now()) {
    return "ACTIVE";
  }
  return undefined;
}

function accountIdMismatch(actual: unknown, expectedAccountId: string | undefined): boolean {
  if (typeof actual !== "string" || actual.trim().length === 0) return false; // legacy purchases carry no id
  if (!expectedAccountId) return false;
  return actual.trim().toLowerCase() !== expectedAccountId.trim().toLowerCase();
}

function latestExpiryMs(lineItems: Array<{ expiryTime?: string }>): number | undefined {
  let latest: number | undefined;
  for (const item of lineItems) {
    const parsed = typeof item.expiryTime === "string" ? Date.parse(item.expiryTime) : NaN;
    if (!Number.isFinite(parsed) || parsed <= 0) continue;
    if (latest === undefined || parsed > latest) latest = parsed;
  }
  return latest;
}

export async function verifyPlayPurchase(
  serviceAccountJson: string | undefined,
  androidPackage: string,
  purchaseToken: string,
  productId: string,
  expectedAccountId?: string
): Promise<PurchaseVerification> {
  if (!serviceAccountJson) return { entitled: false, tier: null, reason: "Play verification is not configured" };
  if (typeof androidPackage !== "string" || !ANDROID_PACKAGE_PATTERN.test(androidPackage.trim())) {
    return { entitled: false, tier: null, reason: "Invalid Android package configuration" };
  }

  const subscriptionTier = SUBSCRIPTION_SKUS[productId];
  const productTier = PRODUCT_SKUS[productId];
  if (!subscriptionTier && !productTier) return { entitled: false, tier: null, reason: "Unknown product id" };

  let sa: ServiceAccount;
  try {
    sa = JSON.parse(serviceAccountJson) as ServiceAccount;
  } catch {
    return { entitled: false, tier: null, reason: "Malformed service account configuration" };
  }

  if (!sa || typeof sa.client_email !== "string" || !sa.client_email.trim() ||
      typeof sa.private_key !== "string" || !sa.private_key.trim()) {
    return { entitled: false, tier: null, reason: "Invalid service account configuration" };
  }

  const encodedToken = encodeURIComponent(purchaseToken);
  const url = subscriptionTier
    ? `${PLAY_API}/${androidPackage}/purchases/subscriptionsv2/tokens/${encodedToken}`
    : `${PLAY_API}/${androidPackage}/purchases/products/${encodeURIComponent(productId)}/tokens/${encodedToken}`;

  const response = await playGet(url, sa);
  // 410 Gone is Play's other "this purchase token does not exist" status.
  if (response.status === 404 || response.status === 410) {
    return { entitled: false, tier: null, reason: "Purchase not found", code: "not_found" };
  }
  if (!response.ok) throw new Error(`Play Developer API request failed (${response.status})`);

  const purchase = (await response.json()) as {
    subscriptionState?: string;
    purchaseState?: number;
    lineItems?: Array<{ productId?: string; expiryTime?: string }>;
    externalAccountIdentifiers?: { obfuscatedExternalAccountId?: string };
    obfuscatedExternalAccountId?: string;
  };
  if (subscriptionTier) {
    const lineItems = Array.isArray(purchase.lineItems) ? purchase.lineItems : [];
    const matching = lineItems.filter((item) => item?.productId === productId);
    if (matching.length === 0) {
      return { entitled: false, tier: null, reason: "Subscription product mismatch", code: "product_mismatch" };
    }
    if (accountIdMismatch(purchase.externalAccountIdentifiers?.obfuscatedExternalAccountId, expectedAccountId)) {
      return { entitled: false, tier: null, reason: "Account mismatch", code: "account_mismatch", accountMismatch: true };
    }
    const expiresAtMs = latestExpiryMs(matching);
    // A Play recurring grant always needs a valid expiry: without one it would look like an
    // admin-granted perpetual tier. Missing/unparseable expiry is our inability to read the
    // purchase (503, no writes); a past expiry is a lapsed verdict (not_entitled).
    if (expiresAtMs === undefined) {
      return { entitled: false, tier: null, reason: "Subscription expiry missing" };
    }
    if (expiresAtMs <= Date.now()) {
      return { entitled: false, tier: null, reason: "Subscription is not active", code: "not_entitled" };
    }
    const paymentStatus = playPaymentStatus(purchase.subscriptionState, expiresAtMs);
    if (!paymentStatus) {
      return { entitled: false, tier: null, reason: "Subscription is not active", code: "not_entitled" };
    }
    return {
      entitled: true,
      tier: subscriptionTier,
      paymentStatus,
      expiresAtMs,
    };
  }
  if (purchase.purchaseState !== 0) {
    return { entitled: false, tier: null, reason: "Product was not purchased", code: "not_entitled" };
  }
  if (accountIdMismatch(purchase.obfuscatedExternalAccountId, expectedAccountId)) {
    return { entitled: false, tier: null, reason: "Account mismatch", code: "account_mismatch", accountMismatch: true };
  }
  return { entitled: true, tier: productTier ?? null, paymentStatus: "ACTIVE" };
}
