import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

// The Worker `OWNER_EMAILS` variable is the server authority for the OWNER role. The
// Android client mirrors that allowlist in AuthorizationConfig.AUTHORIZED_OWNER_EMAILS for
// the documented verified-owner offline/default fallback only. Keep the two lists in sync
// (deploy checklist: update Worker OWNER_EMAILS and client AUTHORIZED_OWNER_EMAILS together;
// this test enforces that the documentation lists every client allowlist email).
const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const authModelsPath = path.join(
  repoRoot,
  "app",
  "src",
  "main",
  "java",
  "com",
  "safetylog",
  "app",
  "data",
  "auth",
  "AuthModels.kt"
);
const serverAuthDocPath = path.join(repoRoot, "docs-internal", "SERVER_AUTHORIZATION.md");
const serverReadmePath = path.join(repoRoot, "server", "README.md");

function clientOwnerEmails(): string[] {
  const source = readFileSync(authModelsPath, "utf8");
  const match = /AUTHORIZED_OWNER_EMAILS\s*=\s*setOf\(([\s\S]*?)\)/.exec(source);
  if (!match) return [];
  const block = match[1] ?? "";
  return [...block.matchAll(/"([^"]+)"/g)].map((m) => (m[1] ?? "").trim().toLowerCase());
}

test("client AUTHORIZED_OWNER_EMAILS is a normalized, unique, well-formed allowlist", () => {
  const owners = clientOwnerEmails();
  assert.ok(owners.length > 0, "client owner allowlist must not be empty");
  for (const email of owners) {
    assert.match(email, /^[^\s@]+@[^\s@]+\.[^\s@]+$/, `invalid owner email: ${email}`);
    assert.equal(email, email.trim().toLowerCase());
  }
  assert.equal(new Set(owners).size, owners.length, "duplicate owner email in client allowlist");
});

test("SERVER_AUTHORIZATION.md and server/README.md document every allowlisted owner and the OWNER_EMAILS sync rule", () => {
  const owners = clientOwnerEmails();
  for (const [label, filePath] of [
    ["docs-internal/SERVER_AUTHORIZATION.md", serverAuthDocPath],
    ["server/README.md", serverReadmePath],
  ] as const) {
    const doc = readFileSync(filePath, "utf8").toLowerCase();
    for (const email of owners) {
      assert.ok(
        doc.includes(email),
        `${label} must list owner allowlist email ${email}; keep Worker OWNER_EMAILS and client AUTHORIZED_OWNER_EMAILS in sync`
      );
    }
    assert.match(doc, /owner_emails/, `${label} must mention the Worker OWNER_EMAILS variable`);
  }
});
