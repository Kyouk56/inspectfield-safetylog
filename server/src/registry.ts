import {
  EntitlementClaim,
  MAX_ADDED_EPOCH_MS,
  MAX_TEAM_MEMBER_EMAIL_LENGTH,
  MAX_TEAM_MEMBER_ID_LENGTH,
  MAX_TEAM_MEMBER_NAME_LENGTH,
  MAX_TEAM_MEMBERS,
  PAYMENT_STATUSES,
  SnapshotPayload,
  SUBSCRIPTION_TIERS,
  SubscriptionTier,
  TeamMemberClaim,
  USER_ROLES,
  UserRole,
  hasUnsafeTextChars,
  isRecurringTier,
  ownsAdFree,
} from "./types";

const MAX_ENTITLEMENT_EXPIRY_MS = Date.UTC(2100, 0, 1);

/** Accept only finite positive epoch-ms values and clamp them into a sane range. */
function sanitizeExpiryMs(value: unknown): number | undefined {
  if (typeof value !== "number" || !Number.isFinite(value) || value <= 0) return undefined;
  return Math.min(MAX_ENTITLEMENT_EXPIRY_MS, Math.max(1, Math.floor(value)));
}

/** Accept only finite 13-digit epoch-ms values (0..9_999_999_999_999); anything else is invalid. */
function sanitizeAddedEpochMs(value: unknown): number | undefined {
  if (typeof value !== "number" || !Number.isFinite(value) || value < 0 || value > MAX_ADDED_EPOCH_MS) return undefined;
  return Math.floor(value);
}

/**
 * Authoritative role / entitlement / team registry backed by Workers KV.
 * Client-side values are never consulted: the snapshot is built from this store.
 */
export class Registry {
  private readonly ownerEmails: Set<string>;

  constructor(private readonly kv: KVNamespace, ownerEmails: string[]) {
    this.ownerEmails = new Set(ownerEmails.map((email) => email.trim().toLowerCase()).filter(Boolean));
  }

  private async key(prefix: string, email: string): Promise<string> {
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(email.trim().toLowerCase()));
    const hex = Array.from(new Uint8Array(digest)).map((byte) => byte.toString(16).padStart(2, "0")).join("");
    return `${prefix}:${hex}`;
  }

  async sha256Hex(value: string): Promise<string> {
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
    return Array.from(new Uint8Array(digest)).map((byte) => byte.toString(16).padStart(2, "0")).join("");
  }

  isOwner(email: string): boolean {
    return this.ownerEmails.has(email.trim().toLowerCase());
  }

  async hasRoleEntry(email: string): Promise<boolean> {
    const raw = await this.kv.get(await this.key("role", email));
    return raw !== null;
  }

  private async teamScopeKey(ownerEmail?: string): Promise<string> {
    const scope = (ownerEmail ?? "").trim().toLowerCase() || [...this.ownerEmails].sort().join(",");
    const digest = await this.sha256Hex(scope || "default");
    return `team:${digest}`;
  }

  async roleFor(email: string): Promise<UserRole> {
    if (this.isOwner(email)) return "OWNER";
    const raw = await this.kv.get(await this.key("role", email));
    if (!raw) return "USER";
    try {
      const parsed = JSON.parse(raw) as { role?: string };
      return USER_ROLES.includes(parsed.role as UserRole) && parsed.role !== "OWNER"
        ? (parsed.role as UserRole)
        : "USER";
    } catch {
      return "USER";
    }
  }

  async entitlementFor(email: string): Promise<EntitlementClaim> {
    const raw = await this.kv.get(await this.key("entitlement", email));
    if (!raw) return { tier: "FREE", paymentStatus: "ACTIVE", seats: 1 };
    try {
      const parsed = JSON.parse(raw) as Partial<EntitlementClaim>;
      const tier = SUBSCRIPTION_TIERS.includes(parsed.tier as never) ? (parsed.tier as EntitlementClaim["tier"]) : "FREE";
      const recurring = isRecurringTier(tier);
      const defaultStatus: EntitlementClaim["paymentStatus"] = recurring ? "CANCELLED" : "ACTIVE";
      const paymentStatus = PAYMENT_STATUSES.includes(parsed.paymentStatus as never)
        ? (parsed.paymentStatus as EntitlementClaim["paymentStatus"])
        : defaultStatus;
      const claim: EntitlementClaim = {
        tier,
        paymentStatus,
        seats: typeof parsed.seats === "number" && Number.isFinite(parsed.seats) && parsed.seats > 0
          ? Math.min(100000, Math.max(1, Math.floor(parsed.seats)))
          : 1,
      };
      const expiresAtMs = sanitizeExpiryMs(parsed.expiresAtMs);
      if (expiresAtMs !== undefined) claim.expiresAtMs = expiresAtMs;
      // Only a literal true counts; anything else in a poisoned record is ignored.
      if (parsed.hasAdFree === true) claim.hasAdFree = true;
      return claim;
    } catch {
      return { tier: "FREE", paymentStatus: "ACTIVE", seats: 1 };
    }
  }

  async getTeam(ownerEmail?: string): Promise<TeamMemberClaim[]> {
    const raw = await this.kv.get(await this.teamScopeKey(ownerEmail));
    if (!raw) return [];
    try {
      const parsed = JSON.parse(raw);
      if (!Array.isArray(parsed)) return [];
      const out: TeamMemberClaim[] = [];
      for (const item of parsed) {
        if (!item || typeof item !== "object" || Array.isArray(item)) continue;
        const o = item as Record<string, unknown>;
        if (typeof o.email !== "string" || o.email.trim().length === 0) continue;
        if (typeof o.role !== "string" || !USER_ROLES.includes(o.role as UserRole)) continue;
        out.push({
          id: typeof o.id === "string" ? o.id : String(o.id ?? ""),
          email: String(o.email).trim(),
          name: typeof o.name === "string" ? o.name : String(o.name ?? ""),
          role: o.role as UserRole,
          isActive: typeof o.isActive === "boolean" ? o.isActive : true,
          addedEpochMs: sanitizeAddedEpochMs(o.addedEpochMs),
        });
      }
      return out;
    } catch {
      return [];
    }
  }

  async team(ownerEmail?: string): Promise<TeamMemberClaim[]> {
    return this.getTeam(ownerEmail);
  }

  async claimsFor(
    identity: { email: string; subject: string; name: string | null },
    ttlSeconds: number,
    roleOverride: UserRole | null = null
  ): Promise<SnapshotPayload> {
    const email = identity.email.trim().toLowerCase();
    const requestedRole = roleOverride ?? await this.roleFor(email);
    const role = requestedRole === "OWNER" && !this.isOwner(email) ? "USER" : requestedRole;
    const entitlement = await this.entitlementFor(email);
    const team = await this.getTeam();
    const now = Math.floor(Date.now() / 1000);
    const statusEntitled = entitlement.paymentStatus === "ACTIVE" || entitlement.paymentStatus === "GRACE_PERIOD";
    // Never claim paid access past a stored subscription expiry, even if a renewal was missed.
    const expired = isRecurringTier(entitlement.tier) &&
      entitlement.expiresAtMs !== undefined && entitlement.expiresAtMs <= Date.now();
    // Lifetime AD_FREE ownership is authoritative: it grants AD_FREE whatever the stored status is.
    const adFree = ownsAdFree(entitlement);
    const effectiveTier: SubscriptionTier = statusEntitled && !expired
      ? (entitlement.tier === "FREE" && adFree ? "AD_FREE" : entitlement.tier)
      : (adFree ? "AD_FREE" : "FREE");
    return {
      v: 1,
      sub: identity.subject,
      email,
      name: identity.name,
      role,
      // `tier` reports the realized tier (client banners key off it), so a lapsed recurring
      // subscription that falls back to AD_FREE never reads as a FREE account; a lapsed recurring
      // tier without the lifetime product keeps its stored tier for display.
      tier: effectiveTier === "AD_FREE" ? "AD_FREE" : entitlement.tier,
      effectiveTier,
      // A lapsed ACTIVE/GRACE_PERIOD expiry reports CANCELLED; a stored PAYMENT_FAILED is kept.
      paymentStatus: expired && statusEntitled ? "CANCELLED" : entitlement.paymentStatus,
      seats: entitlement.seats,
      team,
      iat: now,
      exp: now + ttlSeconds,
      jti: crypto.randomUUID(),
    };
  }

  async setRole(email: string, role: UserRole, assignedBy: string): Promise<void> {
    await this.kv.put(await this.key("role", email), JSON.stringify({ role, assignedBy, assignedAt: Date.now() }));
  }

  async setEntitlement(email: string, entitlement: EntitlementClaim, updatedBy: string): Promise<void> {
    const seats = Number.isFinite(entitlement.seats) && entitlement.seats > 0
      ? Math.min(100000, Math.max(1, Math.floor(entitlement.seats)))
      : 1;
    const expiresAtMs = sanitizeExpiryMs(entitlement.expiresAtMs);
    const record: Record<string, unknown> = {
      tier: entitlement.tier,
      paymentStatus: entitlement.paymentStatus,
      seats,
      updatedBy,
      updatedAt: Date.now(),
    };
    if (expiresAtMs !== undefined) record.expiresAtMs = expiresAtMs;
    if (entitlement.hasAdFree === true) record.hasAdFree = true;
    await this.kv.put(await this.key("entitlement", email), JSON.stringify(record));
  }

  async setTeam(...args: unknown[]): Promise<void> {
    let ownerEmail: string | undefined;
    let members: unknown;
    if (Array.isArray(args[0])) {
      members = args[0];
      if (typeof args[1] === "string") ownerEmail = args[1];
    } else if (typeof args[0] === "string") {
      ownerEmail = args[0];
      members = args[1];
    } else if (args[0] && typeof args[0] === "object" && !Array.isArray(args[0]) && "members" in (args[0] as Record<string, unknown>)) {
      members = (args[0] as Record<string, unknown>).members;
      if (typeof (args[0] as Record<string, unknown>).ownerEmail === "string") ownerEmail = (args[0] as Record<string, unknown>).ownerEmail as string;
    } else {
      members = args[0];
    }

    if (!Array.isArray(members)) throw new Error("invalid_members");
    if (members.length > MAX_TEAM_MEMBERS) throw new Error("invalid_team_members");

    const normalized: TeamMemberClaim[] = members.map((member) => {
      if (!member || typeof member !== "object" || Array.isArray(member)) throw new Error("invalid_team_member");
      const o = member as Record<string, unknown>;
      if (typeof o.email !== "string" || o.email.trim().length === 0) throw new Error("invalid_team_member_email");
      if (o.email.trim().length > MAX_TEAM_MEMBER_EMAIL_LENGTH) throw new Error("invalid_team_member_email");
      if (hasUnsafeTextChars(o.email)) throw new Error("invalid_team_member");
      if (typeof o.role !== "string" || !USER_ROLES.includes(o.role as UserRole)) throw new Error("invalid_team_member_role");
      const id = typeof o.id === "string" ? o.id : String(o.id ?? "");
      if (id.length > MAX_TEAM_MEMBER_ID_LENGTH || hasUnsafeTextChars(id)) throw new Error("invalid_team_member");
      const name = typeof o.name === "string" ? o.name : String(o.name ?? "");
      if (name.length > MAX_TEAM_MEMBER_NAME_LENGTH || hasUnsafeTextChars(name)) throw new Error("invalid_team_member");
      // Out-of-range, non-numeric or missing addedEpochMs falls back to now instead of being stored.
      const addedEpochMs = sanitizeAddedEpochMs(o.addedEpochMs) ?? Date.now();
      return {
        id,
        email: o.email.trim(),
        name,
        role: o.role as UserRole,
        isActive: typeof o.isActive === "boolean" ? o.isActive : true,
        addedEpochMs,
      };
    });

    // OWNER role is never assignable through team roster.
    if (normalized.some((m) => m.role === "OWNER")) throw new Error("owner_role_unassignable");

    await this.kv.put(await this.teamScopeKey(ownerEmail), JSON.stringify(normalized));
  }
}