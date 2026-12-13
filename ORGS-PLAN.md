# Orgs plan — top-level orgs, one Forgejo per org, SSO, and ArtiFuse as each org's artifact edge

Status: **proposal. Nothing here is built or decided beyond the decisions marked
"Decided".** It replaces the earlier "one shared Forgejo" and "`GitHost` seam"
ideas (see PR-1 in `POTENTIAL-REQUIREMENTS.md`) and gives the "org" concept in
`ROADMAP.md` a concrete first cut.

Written from `CLAUDE.md`, `AUTH-DESIGN.md`, `ROADMAP.md`, `docs/exposure.md`, the
code on `main` at 0.122.10, the ArtiFuse repository (`~/git/artifuse`, README, sample config and
a grep of its source), and checks run on local Forgejo 11 and 15 containers.
[Evidence](#11-evidence) lists what was tested and what was not.

## 1. Why

The platform is one Forgejo, one build engine and one runner **per team**. That
is the right isolation for a hackathon and the wrong shape for a corporate
deployment, where:

- teams need to see and consume each other's code and libraries;
- there are a handful of business units or customers, not 80 unrelated
  strangers, and each has its own identity provider, outbound proxy and
  artifact-repository credentials;
- the platform must not grow proxy, credential-mechanism or artifact-storage
  code of its own. That belongs in ArtiFuse, which an org configures.

## 2. The model

```
Ignition                      (platform admin)
 └─ Org  "acme"               (org admin)   identity providers, admission, git mode
     ├─ Forgejo instance      git.acme.<BASE_DOMAIN>          (git_mode = SHARED)
     ├─ ArtiFuse instance     artifacts.acme.<BASE_DOMAIN>    outbound proxy + credentials live here
     └─ Team (zone) "qb"      build engine + runner + apps; a Forgejo organisation "qb" in acme's Forgejo
         └─ Repo / App
```

- **`git_mode`** is a per-org setting: `PER_TEAM` (today: each team has its own
  Forgejo) or `SHARED` (one Forgejo for the org, a Forgejo organisation per
  team). A migration puts every existing team in one **default org** set to
  `PER_TEAM`, so nothing changes for current deployments.
- The build engine, runner and apps stay **per team** in both modes. They are
  what isolates CI and runtime between teams.
- Org and team slugs share **one namespace**, because `git.<org>.<BASE_DOMAIN>`
  would clash with `git.<slug>.<BASE_DOMAIN>`.

## 3. Identity and admission

**Decided:** one global identity per person; membership and admission are per org.

- Global: `app_user` (email, status = verified/disabled), plus a new
  `app_user_identity(provider, subject, user_id)` for external sign-in.
- Per org: `org_member(org, user, role ORG_ADMIN|MEMBER, status PENDING|ACTIVE|DISABLED)`.
- Per team: `zone_member` stays. Rule: a team member must be an active member of
  the team's org.
- Platform admin stays global and implicitly an admin everywhere.
- A new account can sign in but sees nothing until an org admits it.

Admission methods, chosen per org (default: invite only):

1. invite by email (identical response whether or not the account exists);
2. request to join, approved by the org admin;
3. auto-admit for a verified email on a listed domain;
4. bulk roster upload for an event.

Isolation rules: an org admin sees only their own org's members and queue,
never the global user list. Removing someone from an org disables their Forgejo
account there and drops their team memberships there; the global account stays.
Disabling a person everywhere is a platform-admin action. A team admin can add
existing org members to their team but cannot admit new people to the org unless
the org allows it.

Migration: existing `PENDING_APPROVAL` users become `PENDING` in the default
org; current zone members become active members of it.

## 4. SSO

### Sign-in
1. The user opens `https://<BASE_DOMAIN>/orgs/<org>/login`; the page lists only
   the methods that org allows.
2. They go to the provider. **Every provider returns to one apex callback**
   (`/login/oauth2/code/<registration>`), because Google and GitHub need exact
   redirect addresses. The org travels in the login state.
3. Check state, nonce, signature and audience; trust the email only if the
   provider says it is verified.
4. Resolve the person: identity link, else link to an existing account by
   verified email, else create a global account with no password and no access.
5. Admission check against the org's policy, including which providers the org
   requires. The server enforces this; hiding a button is not the control.
6. Create a normal console session. MFA happens at the provider.

Providers: generic OIDC (covers Okta, Auth0, Keycloak, Ping, GitLab), Google,
GitHub (OAuth2, no ID token: use `user:email` and the primary verified address),
Microsoft Entra ID (key on tenant and object ID, not the `email` claim).
Google and GitHub can be platform-provided and shared by all orgs for a proof of
concept; per-org providers need a database-backed client registration (stored
secrets reuse the existing AES-GCM `zone_secret` mechanism). SAML only through
an optional Keycloak broker.

### Private apps and git hosts
`AUTH-DESIGN.md` has Traefik ask `/authz/zone/{slug}` and reads the console session cookie set
for `Domain=.<BASE_DOMAIN>`. **That must not be built as written:** apps run
untrusted team code, and a cookie scoped to the whole domain is sent to every
app's server, so an app could take a visitor's console session, including a
platform admin's. Instead:

- the console session cookie is **host-only** on the apex;
- a failed check redirects to the apex, which (with a session) issues a one-time
  code and returns the user to that host, where a **short-lived, host-only
  cookie** is set and validated by the gateway;
- each gateway request re-checks current membership, so removal takes effect fast.

### Into Forgejo
**Decided: Forgejo is an OIDC client of Ignition.** Ignition acts as an OIDC
provider (Spring Authorization Server, or Keycloak in front) and registers each
org's Forgejo as a client at provisioning, via the Forgejo admin CLI's OAuth
source. Forgejo's password login is turned off for normal users, with one
break-glass admin.

**Rejected: header forwarding** (`ENABLE_REVERSE_PROXY_AUTHENTICATION`). It works,
but on Forgejo 15 the trusted-proxy list is not enforced for the header, and the
header with an existing site admin's name opens `/admin`. With `traefik-public`
being one flat network, any app on a node could do it. See [Evidence](#11-evidence).

`git` and `docker` pushes cannot do browser SSO; they keep personal access
tokens. The bypass for them applies **only to the git router**, never to apps
(`ROADMAP.md` finding F10). Sessions are short (about 8 hours).

## 5. Git

- **Public git** (anonymous browsing) moves from the team to the org: it is the
  org Forgejo's `REQUIRE_SIGNIN_VIEW`. The per-repo setting and the team's
  default for new repos stay as built (0.121.x): database is the truth,
  Forgejo is healed to it.
- In `SHARED` mode a team's Forgejo organisation can be `limited` (visible to any
  signed-in user of the org), which gives cross-team reading.
- **Upgrade:** the subject of `Upgrade git` becomes the Forgejo instance (an org's, or
  a team's in `PER_TEAM`). The restore points, the LTS-only rule and the progress
  panel carry over unchanged.
- **Move:** in `SHARED` mode a team move carries only the apps, build engine and
  runner; git data does not live on the node. This makes the work on the
  `move-team-between-nodes` branch much smaller; its Forgejo-volume copy stays
  for `PER_TEAM` only.
- **Provisioning (SHARED)** splits in two. Per org, once: start Forgejo (on
  Postgres) and ArtiFuse. Per team: create the Forgejo organisation and a bot
  that **owns only that organisation**, get a runner token, start the build
  engine and runner.
- Lock down `ALLOWED_HOST_LIST` and `ALLOWED_DOMAINS` (currently `*` in the
  zone compose) on a shared instance, so webhooks and migrations can't reach
  internal addresses.

## 6. Artifacts: ArtiFuse is the org's artifact edge

**Decided:** every org has its own ArtiFuse. Ignition does not implement outbound
proxying, upstream credentials or artifact storage; each org's requirements
differ, so that logic belongs in ArtiFuse and in the org's own configuration.

### Division of labour

| Concern | Owner |
|---|---|
| Deploy, restart, upgrade the org's ArtiFuse; hostname and certificate | Ignition |
| Namespace per team (Maven group prefix); publish and read tokens | Ignition mints, ArtiFuse enforces |
| Mirror URL and publish URL injected into every team's CI | Ignition (platform variables and seeded `settings.xml`) |
| Enterprise proxy (including its login), upstream list, upstream credentials and credential mechanisms, group routing rules | **ArtiFuse**, configured by the org admin |
| Hosted artifact storage, release immutability, snapshots, metadata | **ArtiFuse** |
| Console listing of published versions | Ignition, through an ArtiFuse listing API |

Ignition keeps only: where the org's ArtiFuse is, and its own admin credential.
**Open decision (A or B):** the org's ArtiFuse configuration is either
(A) managed in ArtiFuse's own admin interface, which Ignition only links to, or
(B) stored by Ignition as an opaque encrypted blob and mounted into the
container. B is quicker for a proof of concept; A keeps Ignition out of it.

### Publish and read
- Teams **publish** Maven artifacts to the org's ArtiFuse (hosted, per team
  namespace) and **read** through the same URL. Nothing is published to Forgejo
  for Maven.
- A team's namespace is never looked up on Central or any other upstream. That
  closes the dependency-confusion gap: today ArtiFuse tries Central first and
  merges metadata across upstreams.
- **Other ecosystems** (npm, PyPI, NuGet, containers, Helm) use **Forgejo
  packages** for now, direct. Forgejo has 21 package types. Their outbound proxy
  settings come from org-level CI variables set by the org admin; Ignition only
  passes them through. ArtiFuse can adopt a format later.
- Builds in the team's build engine must reach the org's ArtiFuse over the
  network; the host is `artifacts.<org>.<BASE_DOMAIN>` through the edge.

### Required ArtiFuse changes (in its own repository)
Today ArtiFuse is a read-only Maven proxy with one controller
(`GET /repository/maven/**`), no security dependency, no upstream credentials,
no proxy configuration and a cache the README says is safe to delete. In order:

1. **Authentication and authorization:** token validation (Ignition-minted),
   write only to your own namespace, read per visibility.
2. **Hosted repositories:** accept Maven `PUT` (jar, pom, checksums, metadata);
   release versions immutable (Forgejo returns 409 on re-publish; match it);
   timestamped snapshots with generated `maven-metadata.xml`.
3. **Durable storage:** the hosted store is the source of truth, not a cache;
   move the authoritative index to Postgres and define backup and restore.
4. **Group routing rules:** per-upstream include and exclude patterns, so owned
   groups never go to Central.
5. **Upstream credentials:** pluggable mechanisms (basic, bearer or API key, OAuth2
   client credentials, mutual TLS) per upstream.
6. **Outbound proxy:** configurable, with proxy authentication.
7. **Listing and search API** for Ignition's console.
8. **Snapshot freshness:** a short metadata lifetime for hosted snapshots, so a
   build sees another team's new snapshot quickly. Not yet checked in its code.

## 7. Data model sketch
`org`, `org_member`, `org_idp`, `app_user_identity`, `org.git_mode`,
`zone.org_id`, `org_artifuse` (URL, admin credential reference), and a
`forgejo_instance` concept so `ForgejoClient` resolves the instance through the
team's org. Migration numbers: `V17` is proxy_route, and the `move-team-between-nodes` branch uses
`V18`; take the next free number at implementation time (Flyway runs in order, out-of-order off).

## 8. Code impact

| Area | Change |
|---|---|
| `ForgejoClient` | resolve URL, token and organisation name through the team's org instead of per-team secrets |
| `ProvisioningService` | split into per-org and per-team steps in `SHARED` mode |
| `zone-compose.yml.tmpl` | the `forgejo` service becomes optional |
| `ZoneService` git visibility, `ForgejoUpgradeService` | subject becomes the Forgejo instance |
| `AccountService`, `SecurityConfig` | `org_member`, admission, OAuth2 login, OIDC provider |
| `TraefikDynamicConfig` | org hosts (`git.<org>`, `artifacts.<org>`), per-org wildcard certificates, gateway |
| Scaffold workflows | seeded `settings.xml` mirror, `publish.yml` for Maven |
| Console | org pages, org-admin role, ArtiFuse link, published-versions list |

## 9. Sequence

0. **Spike** on real Forgejo 15 (and a local ArtiFuse change):
   - org-scoped runner registration;
   - a bot that owns one organisation cannot see another's repos or packages;
   - a runner on a different node can reach the org's Forgejo;
   - Forgejo accepts Ignition-style OIDC as a login source (add via the admin CLI);
   - ArtiFuse accepts an authenticated `PUT` and serves it back.
1. **Org entity** and default org (`PER_TEAM`), with the Forgejo lookup going through it. No behaviour change. (Migration stage M1, section 10.)
2. **Identity:** `org_member`, admission, SSO console login. (M2.)
3. **`SHARED` git mode.**
4. **SSO into Forgejo** via OIDC, plus the narrow-cookie gateway for private apps.
5. **ArtiFuse integration:** per-org instance, namespaces, tokens, CI injection, and the ArtiFuse changes above in parallel. (M3.)
6. **Per-org identity providers**, then Keycloak only if an org needs SAML.
7. **Optional:** the per-team move into a `SHARED` org (M4), after the spike confirms what the migrate API carries.

## 10. Migration of existing installations

**Decided:** nothing changes for an existing installation when it upgrades, and no
team is ever moved automatically. Existing teams stay as they are (`PER_TEAM`, in
the default org) for as long as their admins like. Moving a team into a shared
org is a separate, optional, per-team action (M4).

### Principles
- **Additive and flag-gated.** `ignition.orgs.enabled` defaults to `false`; with it off the
  console and behaviour are identical to today. Schema changes only add (expand, then
  contract in a later release), so the **previous release still runs on the new schema** and
  the application can be rolled back through M2.
- **Each stage is its own release**, with its own acceptance check.
- **Nothing is deleted** until a retention period after a cutover.
- Teams that are running an event are never touched.

### What exists today (from the code and docs)
A Forgejo per team at `git.<slug>.<BASE_DOMAIN>` (image pinned per team, 11 or 15), Postgres at
V1-V16, a `state/` tree, accounts with a global `status` (including `PENDING_APPROVAL`), `zone_member`
and `zone_viewer`, encrypted zone secrets (bot, deploy and zone tokens), app images that
reference the team's own registry, and repos seeded with workflows that read
`IGNITION_FORGE_TOKEN`. There is **no SSO gateway, no `/authz` endpoint and no cookie
configuration** in the code, so there are no sessions or cookies to migrate.

### M0 - before any stage (per installation)
1. `pg_dump` the database and keep a separate copy of `IGN_SECRET_KEY` (without it the encrypted
   secrets are unreadable).
2. A restore point for each team's Forgejo data volume. Restore points are only taken by the
   Forgejo upgrade today; exposing the same volume copy as a standalone "snapshot" action is a
   small addition and is recommended before M4. (A general backup mechanism is PR-2 and is not built.)
3. **Dry run:** restore the dump into a scratch Postgres, start the new release against it and
   run the invariant checks below.

### M1 - schema and default org (no behaviour change)
1. Create the org tables and one **default org** with `git_mode = PER_TEAM`. Its slug must be free
   in the shared org/team namespace and not a reserved host label; choose `default`, else
   `default-1`, and so on. A `PER_TEAM` org with no ArtiFuse gets no hosts of its own.
2. Add `zone.org_id`, backfill it with the default org, then make it required.
3. Create one active `org_member` per distinct `zone_member` user. Platform admins stay implicit.
   `PENDING_APPROVAL` accounts become `PENDING` org members. Keep the old `status` column for one
   release and write both (expand, then contract).
4. Sign-up, approval and login still work as before; the platform admin approves for the default org.

**Invariants** (a migration test and a startup check): every zone has an org; every `zone_member`
has an active `org_member` in the zone's org; slugs are unique across orgs and zones; at least one
org exists.
**Rollback:** the previous release runs unchanged, because it ignores the new tables.

### M2 - turn orgs on
Org admins and new orgs are available behind the flag. New teams are created inside an org, and a new
org chooses its `git_mode`. Sign-up approval moves from the platform admin to each org's admin; the
default org's admin is the platform admin until someone is made `ORG_ADMIN`. Per-org identity providers
are optional; password login stays. **No data moves.**
Acceptance for the existing teams: git, deploys, the console and the Forgejo upgrade behave exactly as
before.

### M3 - ArtiFuse, opt-in per org
An org's ArtiFuse is new infrastructure and needs no data migration. Existing teams adopt it when the org
admin enables the mirror and runs **Refresh workflows**, which already re-applies variables and secrets zone-wide and
opens the workflow PRs. Builds keep pulling straight from the internet until a team merges that PR. Deployed
apps are unaffected. If a team has already published Maven packages to its own Forgejo, copy them into its
ArtiFuse namespace with a one-off script.

### M4 - optional: move a team into a `SHARED` org
Per team, explicit, started by a platform admin (proposed), never automatic.

**Preconditions:** the target org is `SHARED` and its Forgejo is 15 or later; the team has no upgrade or
move running; a maintenance window is agreed; there is capacity; a restore point of the old Forgejo exists.
**For a team on Forgejo 11 this move is also the upgrade path:** it copies into a 15 instance, so no in-place
upgrade is needed first.

Steps, shown in a progress panel like the Forgejo upgrade (persisted steps, one run per instance at a time,
resumable, guarded against concurrent upgrade or move):
1. **Freeze:** archive every repo in the old Forgejo (read-only). Rollback is un-archiving.
2. **Provision** in the shared Forgejo: the team's organisation, a bot that owns only it, a runner token;
   create accounts for the team's members through org admission.
3. **Copy each repo** through Forgejo's migrate-from-URL API using the old instance's admin token: history,
   issues, pull requests, labels, milestones, releases and wiki. Ignition re-applies Actions variables
   and secrets and re-creates webhooks, because Forgejo does not migrate them. **Container images** are copied tag by tag
   from the old registry to the new namespace. Other package types are copied through their APIs.
4. **Verify** and show a report per repo (default branch SHA, tags, issue, PR and release counts, image tags);
   a team admin confirms.
5. **Cut over:** point the team at the org's Forgejo, **Refresh workflows** (new registry host,
   `IGNITION_FORGE_TOKEN`, workflow files), re-register the runner against the new organisation and
   remove the old one, then redeploy each app from its latest release so image references use the new
   registry. The team's build-engine volume (image cache) is kept.
6. **Redirect:** the old `git.<slug>` host answers with a notice and redirect to the new host for a grace
   period. Users change their remotes and create new personal access tokens; Forgejo carries over neither
   users nor tokens.
7. **Retention:** the old Forgejo stays stopped but intact (volume plus restore point) for N days
   (proposed 14), then it is removed after a final restore point.

**Failure before cutover:** un-archive the old repos, delete what the run created in the new Forgejo, report.
**Rollback after cutover (before step 7's removal):** un-archive the old repos, point the team back, refresh
workflows and redeploy. Commits made in the new instance since the cutover must be pushed back by hand,
which is why the freeze and the window are short.

Teams are moved pilot first, then a small batch, then the rest, and many installations will stay `PER_TEAM`
indefinitely. That is fully supported; a migration is a choice, not a deadline.

### Tests
- **M1:** a fixture database at the current schema with zones in each state, users in every status (including
  `PENDING_APPROVAL` and disabled), viewers, both member roles, and a platform admin who is also a team admin;
  run Flyway, assert the invariants, and check the previous release still starts against it. Also run the
  dry run on a restored copy of each real installation's dump.
- **M4:** an integration test with two real Forgejo containers (11 to 15, and 15 to 15) moving a repo with
  issues, a PR, a release, a wiki and a container image, asserting the verify report and the rollback.

### Not yet known
Which items Forgejo 15's migrate API really carries, especially from an 11 source; whether archived repos can
still be migrated; whether the old registry can be read with a bot token for the image copy; how long a large
team's copy takes. All are spike items.

## 11. Evidence

Run on local containers; scratch containers and files removed afterwards.

**Forgejo 15.0.12, Maven package registry (real Maven 3, `deploy-file` and `dependency:get`):**
- release and snapshot publish worked; re-publishing a release returned 409; a snapshot re-publish created build 2 with timestamped files and generated metadata;
- read access: private org refused anonymous and non-members (401); `limited` allowed any signed-in user and refused anonymous; `public` allowed everyone; a non-member write was refused (401) even in a public org;
- a signed-in non-member resolved a library from a `limited` org with plain Maven;
- a request for a Maven Central artifact through an org URL returned 404, so there is no proxy or group repository;
- the API lists 21 package types (alpine, cargo, chef, composer, conan, conda, container, cran, debian, generic, go, helm, maven, npm, nuget, pub, pypi, rpm, rubygems, swift, vagrant).

**Forgejo 15.0.12, reverse-proxy header login:**
- works for the web UI; unknown users are auto-registered even with `DISABLE_REGISTRATION=true`; the header alone gets a 403 from the API; tokens are unaffected;
- **`REVERSE_PROXY_TRUSTED_PROXIES` did not gate it:** with that list set to an unrelated address, a request from another container still created a user, and the header with an existing site admin's username returned 200 for `/admin` where the same request without it was redirected (303).

**Earlier in this work:** Forgejo 15 refuses secrets named `FORGEJO_*`; Forgejo 11 ignores an org visibility `PATCH`.

**Not tested:** org-scoped runner registration; cross-organisation isolation of an org-owner bot; a runner on another node reaching the org Forgejo; Forgejo's OIDC login source against an Ignition provider; npm, PyPI and the other 19 package formats; Actions build artifacts; package cleanup and storage growth; any ArtiFuse change; ArtiFuse's snapshot metadata timing.

## 12. Open decisions
- ArtiFuse configuration: A (its own admin interface) or B (Ignition-held blob)?
- Is `PER_TEAM` the right default for existing deployments? (Proposed: yes.)
- May a person belong to several orgs with one login? (Proposed: yes, one Forgejo account per org.)
- Where does an org's Forgejo and ArtiFuse run: a chosen node or the controller?
- Which ecosystems besides Maven need hosting through ArtiFuse soon?
- Is ArtiFuse expected to meet corporate support and security-review standards, or stay an internal project?
- Migration: who may start M4 (proposed: platform admin only), the retention period (proposed 14 days), and how long the old `git.<slug>` host redirects.
- Should the standalone "snapshot Forgejo volume" action ship before or with M1?
