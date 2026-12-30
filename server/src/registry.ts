import {
  EntitlementClaim,
  MAX_ADDED_EPOCH_MS,
  MAX_TEAM_MEMBER_EMAIL_LENGTH,
  MAX_TEAM_MEMBER_ID_LENGTH,
  MAX_TEAM_MEMBER_NAME_LENGTH,
  MAX_TEAM_MEMBERS,
  MAX_TEAM_SNAPSHOT_BYTES,
  KV_MIN_CACHE_TTL_SECONDS,
  PAYMENT_STATUSES,
  SnapshotPayload,
  SUBSCRIPTION_TIERS,
  TeamMemberClaim,
  USER_ROLES,
  UserRole,
  boundTeamForSnapshot,
  hasUnsafeTextChars,
  isRecurringTier,
  realizedEntitlement,
  utf8ByteLength,
} from "./types";

const MAX_ENTITLEMENT_EXPIRY_MS = Date.UTC(2100, 0, 1);

/** Session facts carried unchanged across snapshot refreshes. */
export interface SessionClaims {
  authTime?: number;
  sessionVersion?: number;
}

/**
 * Lists KV key names under a prefix with bounded pagination, so a huge namespace cannot make a
 * request scan unbounded keys.
 */
export async function listKvKeys(
  kv: KVNamespace,
  prefix: string,
  maxPages = 10,
  pageSize = 1000
): Promise<string[]> {
  const names: string[] = [];
  let cursor: string | undefined;
  for (let page = 0; page < maxPages; page += 1) {
    const result = await kv.list({ prefix, limit: pageSize, cursor });
    for (const key of result.keys) names.push(key.name);
    if (result.list_complete) break;
    cursor = result.cursor;
  }
  return names;
}

/**
 * The role granted by active team roster membership, or null when the email is not an active
 * member. A poisoned OWNER row is clamped to USER: OWNER comes only from OWNER_EMAILS.
 */
function rosterRoleFor(team: TeamMemberClaim[], email: string): UserRole | null {
  for (const member of team) {
    if (!member.isActive) continue;
    if (member.email.trim().toLowerCase() !== email) continue;
    return member.role === "OWNER" ? "USER" : member.role;
  }
  return null;
}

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
    const raw = await this.kv.get(await this.key("role", email), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
    return raw !== null;
  }

  /**
   * Default roster key is stable (`team:default`, independent of OWNER_EMAILS) so editing the
   * owner allowlist can never switch to an empty roster and silently drop roster-derived roles.
   * An explicit per-owner scope keeps its hashed key.
   */
  private async teamScopeKey(ownerEmail?: string): Promise<string> {
    const explicit = (ownerEmail ?? "").trim().toLowerCase();
    if (explicit) return `team:${await this.sha256Hex(explicit)}`;
    return "team:default";
  }

  /** Pre-stable key (hash of sorted OWNER_EMAILS); read only as a fallback when no stable roster exists. */
  private async legacyTeamScopeKey(): Promise<string> {
    const scope = [...this.ownerEmails].sort().join(",") || "default";
    return `team:${await this.sha256Hex(scope)}`;
  }

  async roleFor(email: string): Promise<UserRole> {
    if (this.isOwner(email)) return "OWNER";
    const raw = await this.kv.get(await this.key("role", email), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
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
    const raw = await this.kv.get(await this.key("entitlement", email), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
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
    let raw = await this.kv.get(await this.teamScopeKey(ownerEmail), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
    if (raw === null && (ownerEmail ?? "").trim() === "") {
      // Legacy roster written under the old owner-set-hashed key.
      raw = await this.kv.get(await this.legacyTeamScopeKey(), { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
    }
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
    roleOverride: UserRole | null = null,
    session: SessionClaims = {}
  ): Promise<SnapshotPayload> {
    const email = identity.email.trim().toLowerCase();
    const team = await this.getTeam();
    // Effective role precedence: OWNER_EMAILS, then active roster membership, then the caller's
    // role override (an inspector credential role), then the role KV.
    let role: UserRole;
    if (this.isOwner(email)) {
      role = "OWNER";
    } else {
      const requestedRole = rosterRoleFor(team, email) ?? roleOverride ?? await this.roleFor(email);
      role = requestedRole === "OWNER" ? "USER" : requestedRole;
    }
    const entitlement = await this.entitlementFor(email);
    const now = Math.floor(Date.now() / 1000);
    const realized = realizedEntitlement(entitlement);
    const payload: SnapshotPayload = {
      v: 1,
      sub: identity.subject,
      email,
      name: identity.name,
      role,
      tier: realized.tier,
      effectiveTier: realized.effectiveTier,
      paymentStatus: realized.paymentStatus,
      seats: entitlement.seats,
      team: boundTeamForSnapshot(team),
      iat: now,
      exp: now + ttlSeconds,
      jti: crypto.randomUUID(),
    };
    if (session.authTime !== undefined) payload.authTime = session.authTime;
    if (session.sessionVersion !== undefined) payload.sessionVersion = session.sessionVersion;
    return payload;
  }

  /** Deletes the role KV entry for an account; returns true when one existed. */
  async deleteRoleEntry(email: string): Promise<boolean> {
    const key = await this.key("role", email);
    if ((await this.kv.get(key, { cacheTtl: KV_MIN_CACHE_TTL_SECONDS })) === null) return false;
    await this.kv.delete(key);
    return true;
  }

  /** Deletes the entitlement record (tier, seats, expiry and lifetime AD_FREE marker). */
  async deleteEntitlement(email: string): Promise<boolean> {
    const key = await this.key("entitlement", email);
    if ((await this.kv.get(key, { cacheTtl: KV_MIN_CACHE_TTL_SECONDS })) === null) return false;
    await this.kv.delete(key);
    return true;
  }

  /**
   * Removes every roster row for the email across team scopes (preserving other members).
   * Rows whose role is OWNER are never removed: OWNER is configuration-backed.
   */
  async removeFromTeam(email: string): Promise<boolean> {
    const target = email.trim().toLowerCase();
    let removed = false;
    for (const key of await listKvKeys(this.kv, "team:", 10)) {
      const raw = await this.kv.get(key, { cacheTtl: KV_MIN_CACHE_TTL_SECONDS });
      if (!raw) continue;
      let parsed: unknown;
      try {
        parsed = JSON.parse(raw);
      } catch {
        continue;
      }
      if (!Array.isArray(parsed)) continue;
      const kept = parsed.filter((item) => {
        if (!item || typeof item !== "object" || Array.isArray(item)) return true;
        const entry = item as Record<string, unknown>;
        if (typeof entry.email !== "string" || entry.email.trim().toLowerCase() !== target) return true;
        return entry.role === "OWNER";
      });
      if (kept.length !== parsed.length) {
        await this.kv.put(key, JSON.stringify(kept));
        removed = true;
      }
    }
    return removed;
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
      if (o.id !== undefined && o.id !== null && typeof o.id !== "string") throw new Error("invalid_team_member");
      const id = typeof o.id === "string" ? o.id : "";
      if (id.length > MAX_TEAM_MEMBER_ID_LENGTH || hasUnsafeTextChars(id)) throw new Error("invalid_team_member");
      if (o.name !== undefined && o.name !== null && typeof o.name !== "string") throw new Error("invalid_team_member");
      const name = typeof o.name === "string" ? o.name : "";
      if (name.length > MAX_TEAM_MEMBER_NAME_LENGTH || hasUnsafeTextChars(name)) throw new Error("invalid_team_member");
      if (o.isActive !== undefined && typeof o.isActive !== "boolean") throw new Error("invalid_team_member");
      // Out-of-range, non-numeric or missing addedEpochMs falls back to now instead of being stored.
      const addedEpochMs = sanitizeAddedEpochMs(o.addedEpochMs) ?? Date.now();
      return {
        id,
        email: o.email.trim(),
        name,
        role: o.role as UserRole,
        isActive: o.isActive === undefined ? true : o.isActive,
        addedEpochMs,
      };
    });

    // One row per email: duplicate rows would let the first active match shadow a later role.
    const seenEmails = new Set<string>();
    for (const member of normalized) {
      const key = member.email.toLowerCase();
      if (seenEmails.has(key)) throw new Error("invalid_team_member");
      seenEmails.add(key);
    }
    // OWNER role is never assignable through team roster.
    if (normalized.some((m) => m.role === "OWNER")) throw new Error("owner_role_unassignable");
    // The whole roster is baked into every signed snapshot (and bearer header), so cap its
    // serialized size instead of letting long fields blow the header budget.
    if (utf8ByteLength(JSON.stringify(normalized)) > MAX_TEAM_SNAPSHOT_BYTES) throw new Error("team_too_large");

    await this.kv.put(await this.teamScopeKey(ownerEmail), JSON.stringify(normalized));
  }
}