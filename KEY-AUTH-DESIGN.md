# Key-based login (passkey-style bearer tokens) — design proposal

Status: **proposal, not started.** Nothing here is built.

## What this is

A way to sign in with a **private/public key pair** instead of a user id and
password, and get a short-lived **bearer token** back. The server only ever
stores the public key, so there is no shared secret to leak or phish.

It serves two separate audiences with the same mechanism:

1. **Ignition itself** — the console and its API (people, CI, scripts).
2. **Apps hosted in Ignition** — a team's app can require a bearer token on
   chosen URL paths, issued to callers the team has registered keys for.

The two are different *realms*: a token minted for one is useless at the other
(the audience is checked), but both come from one token endpoint, one key
format and one set of checks.

## What exists today

- Humans sign in with a form (email and password) and get a session.
- The only bearer auth is the static per-zone `deploy-token`, accepted by
  `DeployTokenFilter` on `POST /deploy` and `/undeploy` only. It is compared
  to a stored secret and never expires.
- A deployed app's URL is public; there is no edge auth for apps. Published
  routes (platform admin) can use a CIDR allow-list or basic auth.
- There is no JWT or JOSE library on the classpath, and no audit events table.

## The flow

The standard OAuth pattern, the **JWT bearer grant (RFC 7523)**, so ordinary
libraries and tools work on the client side.

1. Register a public key (Ed25519; ES256 also allowed). The key's id is the
   SHA-256 fingerprint of the public key.
2. To sign in, the client signs a short **assertion** JWT with its private key:
   `iss` = key fingerprint, `aud` = the token endpoint URL, `exp` at most 60
   seconds after `iat`, a unique `jti`. Header `kid` = the fingerprint.
3. `POST /auth/token` with `grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer`,
   `assertion=<jwt>` and optionally `audience=` (which realm) and `scope=`.
4. The controller verifies the signature, the time window, the audience and
   that the `jti` has not been seen, checks the key is active, and returns
   `{access_token, token_type: "Bearer", expires_in}`.
5. The client sends `Authorization: Bearer <access_token>`.

The access token is a JWT signed by the **controller's own signing key**
(asymmetric, so apps can verify it without a secret). Claims: `iss`, `sub`,
`aud`, `exp` (default 15 minutes), `iat`, `jti`, `scope`, plus `kid_client`
(the registering key's id). The public half is published at
`/.well-known/jwks.json`.

Revocation: a token is checked for signature **and** that its `kid_client` key
is not revoked. The check is an in-process lookup, so revoking a key takes
effect on the next request, not after the 15 minutes.

## The two realms

| | Ignition | Hosted app |
|---|---|---|
| Audience (`aud`) | the Ignition apex URL | the app's host, e.g. `api.apps.<slug>.<BASE_DOMAIN>` |
| Key belongs to | a user account, or a team *service identity* | one app (and optionally one environment) |
| Registered by | the user, or a team admin for service identities | a team admin on the app page |
| Verified by | a new bearer filter beside `DeployTokenFilter` | Traefik `forwardAuth` calling the controller |
| Authority | the user's existing roles, or the identity's scopes | allowed path prefixes and methods per key |

An app token can't be replayed against Ignition, and an Ignition token can't be
used at an app, because the audience is checked on both sides. An app that
*receives* a token also learns nothing it can use elsewhere.

Apps that want to do their own authorisation can verify the same token with the
JWKS and read `sub` / `scope`; the `forwardAuth` check also passes the key name
to the app in a response header.

## Ignition realm

- **User keys** — a "Keys" page on the user's profile, like SSH keys on GitHub.
  A token carries that user's roles as they were at issue time. Platform-admin
  authority is **off by default** for a key; the key must be flagged to allow
  it. Role changes take effect within the token lifetime.
- **Service identities** — a team admin creates a named identity for a zone
  (for CI, a partner, a script) with explicit scopes such as
  `deploy` (what `deploy-token` allows today). It cannot reach the console.
- **First use:** let a service identity with scope `deploy` replace the static
  `deploy-token` for `POST /deploy` and `/undeploy`. Keep `deploy-token` working
  during the move, then retire it.
- Bearer requests have no cookie, so they skip CSRF; the filter must apply that
  only to requests actually authenticated by a bearer token.
- Browser login with a **passkey (WebAuthn)** is a later phase and is a
  different thing: it ends in a normal session cookie, not a bearer token. It
  shares the key table's owner model but not the token path.

## Hosted-app realm

- A team admin opens an app and adds an **access key**: a name, the public key,
  the path rules (prefix plus optional methods, e.g. `/api/ingest` POST), the
  environments it applies to (release, dev, previews — as the secrets are
  scoped) and an optional expiry.
- When an app has at least one rule, its routers get a `forwardAuth` middleware
  pointing at an internal controller endpoint. **Paths with no rule answer 200
  immediately**, so the rules live in the database and changing one needs no
  redeploy. Adding the first rule needs one redeploy, to add the middleware.
- Rename: the new table must be added to `RenameService`'s list of tables moved
  with the name.
- Apps with no rules see no change and no extra hop.

## Data model (migration V21, or the next free number)

`auth_key`: `id`, `owner_kind` (USER / SERVICE / APP), `owner_id`, `zone`,
`app`, `name`, `algorithm`, `public_key`, `fingerprint` (unique), `scopes`,
`path_rules`, `envs`, `allow_admin`, `created_by`, `created_at`, `expires_at`,
`revoked_at`, `last_used_at`.

The `jti` replay cache is in memory with a TTL a little over the assertion
lifetime. That is correct for one controller instance; running more than one
would need it in the database.

The token signing key is held like the other platform secrets and rotated with
a `kid`; JWKS publishes the current and the previous key. See
`secrets-rotation-steps.md`.

## Security checks

- **Algorithm allow-list:** EdDSA and ES256 only. Reject `none`, any HMAC
  algorithm, and a `kid` that doesn't match a registered key. This is the
  classic algorithm-confusion hole, so it gets its own tests.
- **Audience** must equal the realm's expected value, on both the assertion and
  the access token.
- **Time:** assertion lifetime at most 60 seconds, ±30 seconds of clock skew.
- **Replay:** unique `jti` per key within the window.
- **Uniform errors:** `invalid_grant` for every failure, so the endpoint doesn't
  reveal whether a key exists.
- **Rate limiting** per key id and per source address on `/auth/token`.
- **The `forwardAuth` endpoint must not be reachable from outside.** The apex
  router would otherwise expose it. Spike how to bind it (separate internal
  port or network address).
- **Use a vetted library** (nimbus-jose-jwt, the one Spring Security's JOSE
  support uses) and don't hand-roll JWT parsing, even though Java 21 can verify
  Ed25519 natively.
- **A private key is a file.** Say so in the UI. Hardware-backed storage is
  possible via ssh-agent or a TPM but is not provided here; WebAuthn is the
  hardware-backed route for browsers.
- A key is as strong as the password it replaces for a user; hence admin
  authority being opt-in per key.

## Open decisions

1. **Which environments a key covers by default** — all, or must it be chosen.
2. **Default token lifetime** (15 minutes proposed) and a shorter cap for keys
   that allow admin authority.
3. **Whether a user key may be limited** (e.g. read-only console) as well as
   full.
4. **Node routing:** a node reached over an `edge_address` has plain-HTTP
   routers on the node, so the `forwardAuth` call to the controller may need to
   sit in the edge snippet instead of in the app's container labels. Decide
   after the spike.
5. **A small client helper** (one script that signs and fetches a token) so
   teams aren't left to write their own; or just documented `openssl` and `curl`
   steps.

## Phases

0. **Spike.** nimbus-jose-jwt on the classpath; a real Traefik `forwardAuth`
   with a path-scoped rule and an Ed25519 assertion; the node-routing question;
   latency of a verify call.
1. **Core.** `auth_key` migration, signing key and JWKS, `/auth/token`, bearer
   filter for the Ignition realm, service identities replacing `deploy-token`.
2. **Ignition UI.** User "Keys" page; team service-identity card.
3. **Apps.** App access keys and path rules, `forwardAuth` endpoint, router
   labels, rename integration, environment scoping.
4. **WebAuthn passkeys** for browser login (verify what the project's Spring
   Security version provides first).
5. **Audit events** (who got a token, with which key, what was refused), a
   key-last-used display and expiry warnings.

## Testing

- Unit: an assertion matrix — valid, expired, too long-lived, wrong audience,
  `none`, HS256, unknown `kid`, wrong key, revoked key, replayed `jti`, clock
  skew — and the path/method rule matching.
- A real run, as for the mirror: Postgres, the controller and a Traefik, with a
  curl-and-openssl script that signs an assertion, gets a token and calls a
  protected and an unprotected path.
