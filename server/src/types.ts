/** Wire contract shared by the Worker and the Android client. Keep in sync with the client models. */

export const USER_ROLES = ["OWNER", "ACCOUNT_ADMIN", "MANAGER", "USER"] as const;
export type UserRole = (typeof USER_ROLES)[number];

export const SUBSCRIPTION_TIERS = ["FREE", "AD_FREE", "INDIVIDUAL_PRO", "ENTERPRISE"] as const;
export type SubscriptionTier = (typeof SUBSCRIPTION_TIERS)[number];

export const PAYMENT_STATUSES = ["ACTIVE", "PAYMENT_FAILED", "CANCELLED", "GRACE_PERIOD"] as const;
export type PaymentStatus = (typeof PAYMENT_STATUSES)[number];

export interface TeamMemberClaim {
  id: string;
  email: string;
  name: string;
  role: UserRole;
  isActive: boolean;
  addedEpochMs?: number;
}

export interface EntitlementClaim {
  tier: SubscriptionTier;
  paymentStatus: PaymentStatus;
  seats: number;
  /** Epoch ms after which a recurring subscription no longer grants paid access. */
  expiresAtMs?: number;
  /** True once the account has bought the lifetime AD_FREE product; survives Pro lapses and expiry. */
  hasAdFree?: boolean;
}

/**
 * True when the account owns the lifetime AD_FREE product: the explicit marker, or a legacy record
 * written as `tier: "AD_FREE"` before the marker existed.
 */
export function ownsAdFree(entitlement: EntitlementClaim): boolean {
  return entitlement.hasAdFree === true || entitlement.tier === "AD_FREE";
}

/** Recurring tiers carry a Play expiry; one-time products (FREE, AD_FREE) never expire. */
export function isRecurringTier(tier: SubscriptionTier): boolean {
  return tier === "INDIVIDUAL_PRO" || tier === "ENTERPRISE";
}

export interface RealizedEntitlement {
  /** Realized tier reported to clients (stored tier, or AD_FREE when lifetime ownership applies). */
  tier: SubscriptionTier;
  effectiveTier: SubscriptionTier;
  paymentStatus: PaymentStatus;
}

/**
 * Resolves the tier/status a stored entitlement actually grants right now. Shared by `claimsFor`
 * and the admin entitlement response so both report the same realized values.
 */
export function realizedEntitlement(entitlement: EntitlementClaim, nowMs: number = Date.now()): RealizedEntitlement {
  const statusEntitled = entitlement.paymentStatus === "ACTIVE" || entitlement.paymentStatus === "GRACE_PERIOD";
  // Never claim paid access past a stored subscription expiry, even if a renewal was missed.
  const expired = isRecurringTier(entitlement.tier) &&
    entitlement.expiresAtMs !== undefined && entitlement.expiresAtMs <= nowMs;
  // Lifetime AD_FREE ownership is authoritative unless a recurring tier is in force.
  const adFree = ownsAdFree(entitlement);
  const effectiveTier: SubscriptionTier = statusEntitled && !expired
    ? (entitlement.tier === "FREE" && adFree ? "AD_FREE" : entitlement.tier)
    : (adFree ? "AD_FREE" : "FREE");
  return {
    // `tier` reports the realized tier (client banners key off it), so a lapsed recurring
    // subscription that falls back to AD_FREE never reads as a FREE account; a lapsed recurring
    // tier without the lifetime product keeps its stored tier for display.
    tier: effectiveTier === "AD_FREE" ? "AD_FREE" : entitlement.tier,
    effectiveTier,
    // A lapsed ACTIVE/GRACE_PERIOD expiry reports CANCELLED; a stored PAYMENT_FAILED is kept.
    paymentStatus: expired && statusEntitled ? "CANCELLED" : entitlement.paymentStatus,
  };
}

const CONTROL_OR_DEL = /[\u0000-\u001F\u007F]/;
// A high surrogate not followed by a low one, or a low surrogate not preceded by a high one.
const LONE_SURROGATE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/;

/**
 * True for C0 control characters (including NUL) and lone UTF-16 surrogates. Team fields reject
 * these so JSON escaping can never expand a max-length roster past the 1 MiB body cap
 * (each rejected unit would otherwise serialize as a 6-byte `\uXXXX` escape).
 */
export function hasUnsafeTextChars(value: string): boolean {
  return CONTROL_OR_DEL.test(value) || LONE_SURROGATE.test(value);
}

/** Input caps enforced on the team roster endpoint and registry. */
export const MAX_TEAM_MEMBERS = 100;
export const MAX_TEAM_MEMBER_ID_LENGTH = 128;
export const MAX_TEAM_MEMBER_EMAIL_LENGTH = 320;
export const MAX_TEAM_MEMBER_NAME_LENGTH = 200;
/** Largest accepted team addedEpochMs (13 digits): keeps the field bounded in the roster JSON. */
export const MAX_ADDED_EPOCH_MS = 9_999_999_999_999;
/**
 * Byte ceiling for the roster JSON carried inside the signed snapshot. The snapshot JWT is
 * base64url-expanded (~4/3) and sent as a bearer header, so a roster baked into every token must
 * stay far below Cloudflare's ~32 KiB header limit; 16 KiB keeps the worst-case token under
 * ~24 KiB while leaving room for the fixed claims.
 */
export const MAX_TEAM_SNAPSHOT_BYTES = 16 * 1024;

/**
 * Cloudflare Workers KV get() minimum cacheTtl (caching cannot be disabled). Used on sensitive
 * reads to keep the cross-colo staleness window as small as the platform allows; KV is still
 * eventually consistent (strong consistency would need a Durable Object).
 */
export const KV_MIN_CACHE_TTL_SECONDS = 30;

const textEncoder = new TextEncoder();

export function utf8ByteLength(value: string): number {
  return textEncoder.encode(value).length;
}

/**
 * Deterministically keeps a roster prefix whose serialized JSON stays within `maxBytes`, so an
 * oversized legacy roster can never produce a token above the header budget.
 */
export function boundTeamForSnapshot(team: TeamMemberClaim[], maxBytes: number = MAX_TEAM_SNAPSHOT_BYTES): TeamMemberClaim[] {
  const bounded: TeamMemberClaim[] = [];
  let bytes = 2; // "[" + "]"
  for (const member of team) {
    const entry = utf8ByteLength(JSON.stringify(member)) + (bounded.length > 0 ? 1 : 0); // comma separator
    if (bytes + entry > maxBytes) break;
    bounded.push(member);
    bytes += entry;
  }
  return bounded;
}

/** Claims carried inside the signed RS256 snapshot JWT. */
export interface SnapshotPayload {
  v: 1;
  sub: string;
  email: string;
  name: string | null;
  role: UserRole;
  tier: SubscriptionTier;
  effectiveTier: SubscriptionTier;
  paymentStatus: PaymentStatus;
  seats: number;
  team: TeamMemberClaim[];
  iat: number;
  exp: number;
  jti: string;
  /** Epoch seconds of the original authentication; carried unchanged across refresh. */
  authTime?: number;
  /** Credential session version at sign-in; present only for email/credential subjects. */
  sessionVersion?: number;
}

export function canManageBilling(role: UserRole): boolean {
  return role === "OWNER" || role === "ACCOUNT_ADMIN";
}

export function canManageTeam(role: UserRole): boolean {
  return role === "OWNER" || role === "ACCOUNT_ADMIN" || role === "MANAGER";
}
