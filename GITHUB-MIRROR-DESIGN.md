# GitHub push mirror

Status: **proposed, not built.** Nothing here is in the code yet. The first use
is developing `up-periscope` on Ignition and pushing it to GitHub as it goes.

Written after reading `ZoneSecret`, `SecretCipher`, `AppSecret` and
`ForgejoClient` and the roles doc. The Forgejo behaviour described under
"Forgejo side" is from memory of its push-mirror API and **must be checked
against the Forgejo version Ignition runs** (see `FORGEJO-UPGRADE-PLAN.md`)
before building.

## What it is

A team's Forgejo repo can be mirrored, one way, to a GitHub repo. Forgejo stays
the source of truth. GitHub is a copy that nobody edits. Today a team's code
lives only in its own Forgejo, so it goes away with the team.

## Who controls it

Three switches, each narrowing the one above. A repo is mirrored only if all
three allow it.

| Level | Who | Setting |
|---|---|---|
| Platform | Platform admin | Master switch for the feature, then **allow mirroring** per team |
| Team | Team admin (`ZONE_ADMIN:<slug>`) | **Mirror every repo**, or choose repos individually |
| Repo | Team admin | Mirror this repo, and the GitHub repo to push to |

- A platform admin who turns the feature off stops every mirror and keeps the
  settings, so turning it back on resumes them.
- A platform admin never sees a team's PAT. That matches the roles doc: the
  platform admin never logs into a team's Forgejo and has no view of team
  secrets.
- A team admin cannot enable mirroring for a team the platform has not allowed.

## The GitHub PAT

The push needs a GitHub personal access token. It goes in the existing secret
store.

- **Storage.** A row in `zone_secret`, name `github-pat`, value encrypted by
  `SecretCipher` (AES-256-GCM, key `IGN_SECRET_KEY`). That is where the runner
  secret and deploy token already live. `AppSecret` is per app and per
  environment, so it is the wrong place.
- **Write-only.** The console shows that a token is set and when it changed,
  never the value. Same behaviour as app secrets.
- **Who sets it.** The team admin, because the GitHub account is theirs.
- **Scope.** One token per team to start. A per-repo token (`github-pat:<repo>`
  in the same table) can come later if teams need it.
- **Advice shown next to the field.** Use a fine-grained token limited to the
  target repo(s), with only "Contents: read and write". Do not use a classic
  token with `repo` scope across a whole account.
- **Expiry.** Record the expiry date if the team enters it, and show a warning
  in the console before it lapses. A mirror with an expired token fails
  silently otherwise.

## Forgejo side

Forgejo has push mirrors: per repo, with a remote URL, credentials, an interval
and a "sync on commit" option. The expected flow, to be verified:

1. Team admin enables mirroring for a repo and names the GitHub repo.
2. `ignition-control` decrypts `github-pat` and calls the Forgejo push-mirror
   API for that repo through `ForgejoClient`, with the zone-admin token.
3. Forgejo pushes on each commit, and on an interval as a fallback.
4. `ignition-control` reads the mirror's last-sync status back through the same
   API and shows it in the repo page.

Things to check in the Forgejo version we run:

- Push mirrors are enabled in the server config for zone Forgejos (they may be
  disabled by default).
- Where Forgejo keeps the credential once handed over, and whether it is
  encrypted at rest. If it keeps it in its own database, the PAT exists in two
  places and rotating it means updating every mirror, not only `zone_secret`.
- Which refs it pushes (branches, tags, all). Protected `main` and the release
  tag flow in `docs/architecture.md` should mirror as they are.

## Behaviour that has to hold

- **Push only.** GitHub never writes back. Nothing about the protected-`main`
  and release-tag deploy flow changes.
- **Private target by default.** The console asks the team to confirm the
  GitHub repo's visibility before the first push. A team repo can hold data the
  team did not mean to publish.
- **Outbound policy.** Apps are corporate-network-only by default and internet
  exposure is a per-app approval. Pushing source to GitHub is an outbound
  transfer of the same kind, which is why the platform admin gate exists.
- **Teardown.** Deleting a team deletes its mirror configuration and the
  `github-pat` row. It does not delete anything on GitHub.
- **Failure is visible.** A failed push shows on the repo page and as an event.
  It never looks like success.
- **Audit.** Record who enabled or disabled mirroring, who set or replaced the
  token (never its value), and the target repo.

## Console

- **Platform admin, team page.** One toggle: "GitHub mirroring allowed".
- **Team admin, team page.** Token field, "Mirror all repos" toggle, and a list
  of repos with a toggle and target each.
- **Repo page.** Mirror status: target, last push time, last error.

## Build order

1. Hand-configure one push mirror for `up-periscope` in its Forgejo. Learn how
   the token handling and cadence behave in practice.
2. Add the three switches and the `github-pat` secret, with the Forgejo mirror
   calls behind them.
3. Add status reporting and the expiry warning.
4. Per-repo tokens only if teams ask.

## Open questions

- Does the Forgejo version we run keep the PAT encrypted, and can it be updated
  in place, or must the mirror be recreated on rotation?
- Does the GitHub repo have to exist already? A fine-grained token cannot
  normally create repos, so the team would create it first. The console should
  say so.
- Should the platform admin be able to set one organisation-wide token, for
  deployments where the organisation owns the GitHub side? This design says no.
  Teams bring their own.
- GitHub Enterprise or other hosts: allow a configurable remote host, or
  github.com only at first?
- Should mirroring be refused for repos whose secret scan finds credentials?
  Ignition has no scanner today.

## Phase 0 findings (Forgejo 15.0.12, two throwaway instances, 2026-12-15)

Tested with one Forgejo pushing to a second Forgejo standing in for GitHub.
Not yet tested against github.com itself.

- **Push mirrors work out of the box** on the zone config. No `[mirror]`
  setting needed.
- **API:** `POST/GET/DELETE /repos/{o}/{r}/push_mirrors[/{name}]`,
  `POST /push_mirrors-sync`. The create body takes `remote_address`,
  `remote_username`, `remote_password` (the PAT), `interval`,
  `sync_on_commit`.
- **No update.** `PATCH` and `PUT` return 405. **Rotating the token means
  deleting and recreating the mirror.** The PAT therefore lives in Forgejo's
  database as well as `zone_secret`.
- **Refs:** all branches and tags are pushed, including ones made after the
  mirror was created.
- **Status:** `last_update` and `last_error` come back in the list. A wrong
  token gives `last_error: "push failed: ... Credentials are incorrect or have
  expired"`. The response never echoes the password.
- **Transient error:** three pushes in quick succession (commit, branch, tag)
  left a `reference already exists` error, which cleared on the next sync.
  Show `last_error` only if it persists past a retry, or after a manual sync.
- **Existing GitHub history:** the push is not forced, so a target that has
  commits Forgejo lacks will reject. Import first via `POST /repos/migrate`
  (`mirror: false`, token as `auth_token`), then create the push mirror.
  Migration is allowed already (`migrations__ALLOWED_DOMAINS: "*"`).
- **Import uses plain `git` migration**, not the `github` service: `service:
  git`, `auth_username`, `auth_token` (as the password) clones history,
  branches and tags and needs no API. A failed migration leaves a half-made
  repo behind, so the import deletes it on failure.

## End-to-end run (2026-12-15)

Real Postgres 16 and two Forgejo 15.0.12, driving the console endpoints with
platform-admin, team-admin and member identities. Passed: V18 applies and the
JPA mappings load; role checks (member 403, team admin cannot flip the platform
switch); token stored encrypted; mirror created and pushing; a wrong token shows
"GitHub rejected the token" on the repo page and a banner on the team page;
replacing the token recovers; a past expiry date removes the mirrors and shows
"token expired"; turning the platform switch off removes the mirrors and keeps
the settings; import from an existing repo, a repeat import refused, a failed
import leaves nothing behind. **Not run against github.com** — its error wording
is matched from memory (`MirrorState.classify`).
