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

/** Input caps enforced on the team roster endpoint and registry. */
export const MAX_TEAM_MEMBERS = 500;
export const MAX_TEAM_MEMBER_ID_LENGTH = 128;
export const MAX_TEAM_MEMBER_EMAIL_LENGTH = 320;
export const MAX_TEAM_MEMBER_NAME_LENGTH = 200;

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
}

export function canManageBilling(role: UserRole): boolean {
  return role === "OWNER" || role === "ACCOUNT_ADMIN";
}

export function canManageTeam(role: UserRole): boolean {
  return role === "OWNER" || role === "ACCOUNT_ADMIN" || role === "MANAGER";
}
