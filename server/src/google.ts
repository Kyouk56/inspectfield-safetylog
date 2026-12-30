import { importJwk, parseJwt } from "./crypto";

/** Verifies Google-issued OpenID Connect ID tokens against Google's published JWKS. */

const GOOGLE_JWKS_URL = "https://www.googleapis.com/oauth2/v3/certs";
const ISSUERS = new Set(["https://accounts.google.com", "accounts.google.com"]);
const CLOCK_SKEW_SECONDS = 60;
// Google publishes max-age=~21600; clamp and fall back defensively.
const DEFAULT_JWKS_TTL_SECONDS = 3600;
const MIN_JWKS_TTL_SECONDS = 300;
const MAX_JWKS_TTL_SECONDS = 86400;
// An unknown kid triggers at most one forced JWKS refresh per window.
const FORCED_REFRESH_THROTTLE_MS = 60_000;

interface GoogleIdClaims {
  iss?: string;
  aud?: string | string[];
  exp?: number;
  iat?: number;
  nbf?: number;
  sub?: string;
  email?: string;
  email_verified?: boolean;
  nonce?: string;
  azp?: string;
  name?: string;
}

export interface VerifiedIdentity {
  email: string;
  subject: string;
  name: string | null;
}

export class UnauthorizedError extends Error {}
/** Google's JWKS could not be fetched or parsed: retryable, never a token rejection. */
export class UnavailableError extends Error {}

type Jwk = JsonWebKey & { kid?: string; alg?: string; use?: string };

let jwksCache: { keys: Map<string, Jwk>; expiresAt: number } | null = null;
let lastFetchAt = 0;
// Clamped max-age observed on the last JWKS response; sizes the edge cache on later fetches.
// Until a response has been seen, the default under-caches relative to Google's real max-age.
let jwksEdgeCacheTtlSeconds = DEFAULT_JWKS_TTL_SECONDS;

/** Test hook: drop cached JWKS state so cases can run against fresh keys. */
export function resetGoogleJwksCache(): void {
  jwksCache = null;
  lastFetchAt = 0;
  jwksEdgeCacheTtlSeconds = DEFAULT_JWKS_TTL_SECONDS;
}

function jwksTtlSeconds(response: Response): number {
  const header = response.headers.get("Cache-Control") ?? "";
  const match = /(?:^|,)\s*max-age\s*=\s*(\d+)/i.exec(header);
  if (!match) return DEFAULT_JWKS_TTL_SECONDS;
  const seconds = Number(match[1]);
  if (!Number.isFinite(seconds)) return DEFAULT_JWKS_TTL_SECONDS;
  return Math.min(MAX_JWKS_TTL_SECONDS, Math.max(MIN_JWKS_TTL_SECONDS, Math.floor(seconds)));
}

async function googleKeys(force = false): Promise<Map<string, Jwk>> {
  const now = Date.now();
  if (jwksCache && jwksCache.expiresAt > now) {
    // Forced refresh (unknown kid) is throttled so unverified kids cannot drive unbounded fetches.
    if (!force || now - lastFetchAt < FORCED_REFRESH_THROTTLE_MS) return jwksCache.keys;
  }

  const init: RequestInit & { cf?: { cacheTtl: number } } = {
    headers: { "User-Agent": "safetylog-auth-worker/1.0" },
  };
  if (force) {
    // Bypass the edge cache so a key rotation is visible immediately. cf.cacheTtl's documented
    // minimum is 30s (0 is out of range); cache: "no-store" is what bypasses the cache.
    init.cache = "no-store";
    init.cf = { cacheTtl: 30 };
  } else {
    init.cf = { cacheTtl: jwksEdgeCacheTtlSeconds };
  }
  // Recorded before the request so a failing refresh also consumes the throttle window.
  lastFetchAt = now;
  let response: Response;
  try {
    response = await fetch(GOOGLE_JWKS_URL, init as RequestInit);
  } catch (error) {
    throw new UnavailableError(`Unable to fetch Google JWKS: ${error instanceof Error ? error.message : "network error"}`);
  }
  if (!response.ok) throw new UnavailableError(`Unable to fetch Google JWKS (${response.status})`);

  const document = (await response.json().catch(() => null)) as { keys?: Jwk[] } | null;
  const keys = new Map<string, Jwk>();
  for (const key of Array.isArray(document?.keys) ? document.keys : []) {
    if (key && typeof key === "object" && typeof key.kid === "string" && key.kid) keys.set(key.kid, key);
  }
  if (keys.size === 0) throw new UnavailableError("Google JWKS contained no usable keys");

  const jwksTtl = jwksTtlSeconds(response);
  jwksEdgeCacheTtlSeconds = jwksTtl;
  jwksCache = { keys, expiresAt: now + jwksTtl * 1000 };
  return keys;
}

async function sha256Hex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest)).map((byte) => byte.toString(16).padStart(2, "0")).join("");
}

async function nonceMatches(claimNonce: unknown, expectedNonce: string): Promise<boolean> {
  if (typeof claimNonce !== "string" || claimNonce.length === 0) return false;
  if (claimNonce === expectedNonce) return true;
  // Google Sign-In may hash the nonce into the claim instead of echoing it.
  return claimNonce.toLowerCase() === (await sha256Hex(expectedNonce)).toLowerCase();
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value) &&
    (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null);
}

/**
 * Verify signature, issuer, audience, expiry and (when supplied) nonce.
 * Throws UnauthorizedError for any authentication failure.
 */
export async function verifyGoogleIdToken(
  idToken: string,
  audience: string,
  expectedNonce?: string
): Promise<VerifiedIdentity> {
  if (typeof idToken !== "string" || idToken.length === 0) throw new UnauthorizedError("Malformed ID token");
  let parsed: ReturnType<typeof parseJwt<GoogleIdClaims>>;
  try {
    parsed = parseJwt<GoogleIdClaims>(idToken);
  } catch {
    throw new UnauthorizedError("Malformed ID token");
  }
  if (!isPlainObject(parsed.header) || !isPlainObject(parsed.payload)) {
    throw new UnauthorizedError("Malformed ID token");
  }
  if (parsed.header.alg !== "RS256" || typeof parsed.header.kid !== "string" || !parsed.header.kid) {
    throw new UnauthorizedError("Unsupported ID token algorithm");
  }

  const kid = parsed.header.kid;
  let jwk = (await googleKeys()).get(kid);
  if (!jwk) {
    jwk = (await googleKeys(true)).get(kid);
  }
  if (!jwk) throw new UnauthorizedError("Unknown ID token key id");

  let valid = false;
  try {
    const key = await importJwk(jwk);
    valid = await crypto.subtle.verify(
      "RSASSA-PKCS1-v1_5",
      key,
      parsed.signature,
      new TextEncoder().encode(parsed.signingInput)
    );
  } catch {
    valid = false;
  }
  if (!valid) throw new UnauthorizedError("Invalid ID token signature");

  const claims = parsed.payload as GoogleIdClaims;
  const now = Math.floor(Date.now() / 1000);
  if (typeof claims.iss !== "string" || !ISSUERS.has(claims.iss)) throw new UnauthorizedError("Invalid token issuer");

  const audiences = Array.isArray(claims.aud) ? claims.aud : claims.aud ? [claims.aud] : [];
  if (!audiences.includes(audience)) throw new UnauthorizedError("Token audience mismatch");
  // Google rule: a multi-audience (array) aud claim must name our client as azp.
  if (Array.isArray(claims.aud) && claims.azp !== audience) throw new UnauthorizedError("Token authorized party mismatch");

  if (typeof claims.exp !== "number" || !claims.exp || claims.exp + CLOCK_SKEW_SECONDS <= now) throw new UnauthorizedError("Token expired");
  if (typeof claims.iat === "number" && claims.iat - CLOCK_SKEW_SECONDS > now) throw new UnauthorizedError("Token issued in the future");
  if (typeof claims.nbf === "number" && claims.nbf > now + CLOCK_SKEW_SECONDS) throw new UnauthorizedError("Token not yet valid");
  if (claims.email_verified !== true || typeof claims.email !== "string" || claims.email.trim().length === 0) {
    throw new UnauthorizedError("Email not verified");
  }
  const email = claims.email.trim().toLowerCase();
  const subject = typeof claims.sub === "string" && claims.sub.trim().length > 0 ? claims.sub : email;
  if (expectedNonce && !(await nonceMatches(claims.nonce, expectedNonce))) {
    throw new UnauthorizedError("Nonce mismatch");
  }

  return {
    email,
    subject,
    name: typeof claims.name === "string" ? claims.name : null,
  };
}
