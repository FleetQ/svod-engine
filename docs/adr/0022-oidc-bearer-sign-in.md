# ADR-0022 — OIDC ID token as an App API bearer credential

- Status: **Accepted**
- Depends on: ADR-0019 (App API principals), ADR-0020 (team sharing, users and roles).
- Supersedes: the "OAuth/OIDC now" rejection in ADR-0020, for the App API only.

## Context

ADR-0019 left room for a second way to authenticate a person: an OIDC resolver next to the personal
key lookup. Companies that already run an identity provider asked for people to sign in with it
instead of handing out long-lived keys.

## Decision

1. **The engine is a resource server only.** When `oidc` is set in the config, a bearer credential
   that is not a personal key but has the shape of a compact JWS is verified as an OIDC ID token.
   The engine does not redirect, does not run a login flow and does not refresh tokens; the client
   gets the ID token from the identity provider itself.
2. **Verification.** RS256 only, with a `kid`, against the provider's JWKS (discovered from the
   issuer unless `oidc.jwksUri` is set). The issuer must match, the audience must contain
   `oidc.clientId`, `exp` and `nbf` are checked with 60 s of skew, and `email_verified` must be true
   unless `oidc.requireEmailVerified` is false. Keys are cached for 10 minutes; an unknown `kid`
   causes at most one refetch every 30 s. The fetch is HTTPS only (HTTP for a loopback issuer), has
   a 5 s timeout and follows no redirects.
3. **Mapping.** The verified email is matched, case-insensitively, to the explicitly configured
   `users[].email` of an existing person. That person's admin flag and per-vault grants apply
   unchanged. A token whose email matches nobody is a 401. When `oidc` is set, the config check at
   startup refuses emails that are not unique (case-insensitive). Users changed at runtime are not
   checked yet: an email configured for more than one person matches nobody, so its OIDC sign-in
   is a 401 rather than going to one of them.
4. **Not included.** No automatic user creation, no SAML, no SCIM, no group-to-grant mapping, and
   MCP agent tokens are unchanged. Personal keys and keyless loopback behave exactly as before.
5. **Off by default.** Without `oidc` nothing changes and no connection to an identity provider
   is made.

## Consequences

- Revoking a person means removing them from `users[]` (or changing their email); the token itself
  stays valid at the provider until it expires.
- Matching on email trusts the provider to keep emails unique and verified. Matching on the stable
  `sub` claim instead is an open question for providers whose email can change.
- ADR-0020 put OIDC off until a later hosted phase; the timing is for the owner to confirm.
