# Ignition: an internal innovation sandbox

## The idea

Give every engineer a place to try an idea for real, with no provisioning process and no path into normal code, deployment or production systems.

- **Isolated from corporate systems.** Own hosts, git, CI and registry. No route to production networks or data. Because an experiment can't reach anything that matters, it doesn't need the approvals that protect things that do.
- **Open across the organisation.** Sign in with corporate identity, browse what is running, try it, join in. Cross-team work takes a click, not a ticket.
- **Visible by default, external by permission.** Everything is reachable on the corporate network. An app goes external, on a vanity URL, only when someone with authority approves it. Source never leaves.

The aim is to make working demos, not slides, the normal way to show an idea.

**Not:** production or a path to it (ideas that prove out are rebuilt on normal platforms); a place for real customer or production data or credentials.

**Guardrails are "contain by design":** no production data, no route to production, quotas, idle teardown. This depends on the data rule and on network separation holding.

## The prototype

Ignition is a working prototype (Apache-2.0, one Java service, Postgres, no Kubernetes). Verified in code:

- Per-team isolated stack: Forgejo (git, PRs, CI, registry) plus a private Docker-in-Docker build engine, placed on nodes by CPU headroom.
- Release-driven deploys of multi-service apps from a team's own `compose.yaml`, a `dev` environment deployed by button, PR previews.
- Per-team quotas, idle-app sweep, full teardown (`compose down -v`).
- Credentials encrypted at rest (AES-GCM) in the database.
- Roles: platform admin, team admin, team member, plus a read-only viewer.

## Gaps against the concept

| Need | Today | Work |
|---|---|---|
| Join and new-team requests; admin-only app control | Admin adds people; any member can deploy and delete | Request and approval flows; admin check on app actions |
| Open across teams | Teams walled off; admin adds members; one Forgejo per team | Org-wide project catalogue, self-service join, default read on other teams; an org-level Forgejo (below) |
| Corporate SSO | Email and password only; no OIDC in the code, only a design | Build the OIDC edge against the corporate IdP, per-org providers, and Forgejo as an OIDC client (see Single sign-on) |
| Per-app visibility (`corp`/`public`/`private`) | Design only; only *repo* visibility exists, and app URLs are public | Build it, default to corp-only, add approval, vanity domains, revocation |
| Isolation from corporate systems | Nodes designed with no inbound; edge and WireGuard wiring unfinished | Confirm with network security; no route to internal networks |
| Standing platform | Built for events | Owners, expiry, renewal |
| Business units with different identity, proxy and artifact settings | One flat platform; no tier above the team | Top-level orgs: global identity, per-org membership, one Forgejo and one ArtiFuse each (see Orgs) |
| Share libraries, not only apps | Apps only, published as images | ArtiFuse per org as the Maven publish and proxy target; Forgejo packages for other formats (see Artifacts and libraries) |
| Existing installations | Per-team Forgejo, global approval | Additive, optional migration (`ORGS-PLAN.md` section 10) |

## Access model

1. **Sign in with corporate SSO.** That is the only account. Identity is global (one account per person); membership and admission are per org (see Orgs).
2. **Browse** the catalogue of teams and running apps (read-only for everyone signed in).
3. **Request to join a team**, or **ask for a new team**. A team admin approves joins; a platform admin approves new teams.
4. **Team admins run their team's apps:** create apps, deploy, redeploy, release, configure, stop and delete, and manage members. Members can use and read; ordinary members can't change what runs.

**Platform admins are set by hand**, as a flag on a specific SSO identity (the IdP's stable subject id, not just an email). They are never derived from IdP groups or claims and can't be self-assigned. The first one or two are seeded in deployment config; after that an existing platform admin grants or revokes the flag in the console, and each change is logged.

Today: the platform-admin flag already lives on the user record and an admin can grant or revoke it in the console (`UsersController.setAdmin`). The first admin is made through a one-time setup code printed in the log, with an email and password. With SSO the seed must become config-listed subject ids, and the flag must bind to the SSO identity. Self-signup", with email verification exists, and the roles (platform admin, team admin, member, viewer) are in place. There is no join-request or new-team-request flow; an admin adds people. Also, **the console does not enforce item 4**: any team member can create apps, release, redeploy and delete. Only member management and a few settings check for admin. This needs a real role check on those actions (the same gap `ENVIRONMENTS-DESIGN.md` records for production deploys).

## Orgs: a tier above the team

Today each team gets its own Forgejo at `git.<team>.<domain>`. The proposal adds a top-level **org** (a business unit, a customer, an event) and a per-org setting, `git_mode`:

- **`SHARED`:** one Forgejo for the whole org, an organisation per team inside it. A single corporate sandbox is one org in this mode.
- **`PER_TEAM`:** today's model, kept as the default for existing installations.

A team's build engine, runner and apps stay per team in both modes. Each org gets its own Forgejo, its own identity providers, and its own ArtiFuse (below), because orgs differ in identity provider, outbound proxy and credential mechanisms and Ignition should not carry that logic.

**Identity and admission.** One global account per person. Each org keeps its own members and admins and decides how people get in: invite, request to join, auto-admit for a verified email domain, or a bulk roster for an event. An org admin sees only their own org. The team's admin can add existing org members to the team but cannot admit new people unless the org allows it.

Why a Forgejo per org rather than one global instance:

- **Openness comes free inside an org.** One login, org-wide browse and search, cross-team forks and PRs; a team's organisation can be `limited` (any signed-in member of the org).
- **One SSO integration per org** instead of one per team, and a few instances to upgrade and back up instead of one per team. The existing upgrade flow (restore point, rollback, progress panel) applies per instance.
- **A team becomes cheap in `SHARED` mode.** Creating one is a Forgejo organisation, a bot that owns only that organisation, and a runner token, not a container stack that must pass health checks first. Combined with pooled builds (see Capacity), a team costs almost nothing until it runs an app.
- **Moving a team gets simpler:** git data does not live on the team's node.
- **Blast radius is one org**, not every team, for the admin token Ignition holds.
- **Part-built already.** Provisioning creates an org named after the team inside each Forgejo, and registry images are namespaced by owner.

**Public git** (anonymous browsing) moves from the team to the org: it is that Forgejo's `REQUIRE_SIGNIN_VIEW`. A corporate org keeps it on, so only signed-in staff read anything. The per-repo public setting and the team's default for new repos stay as built, with the database as the truth and Forgejo healed to it.

What has to change:

- `ForgejoClient` finds the instance through the team's org, with org-scoped bot tokens in place of per-team admin credentials.
- The registry rule ("only images from `git.<team>.<domain>/…`") becomes a namespace rule on the org's host.
- Runners: a runner and private build engine per team, registered at org scope. **Not yet confirmed** for the chosen Forgejo version.
- Webhook and migration allow-lists (currently `*`) must be restricted on a shared instance.
- `git.<org>.<domain>` shares a namespace with team slugs, so org and team slugs must be unique across both.

Costs: inside an org the boundary between teams is Forgejo permissions, so a bug or a misconfigured organisation could cross teams. An org-owner bot must not see another team's repos or packages; that is a spike item, not yet tested. Existing teams stay as they are until an admin explicitly moves them.

The full design, data model, sequence and migration are in `ORGS-PLAN.md`.

## Single sign-on

Design only; none of it is built. The sign-in flow is described in `ORGS-PLAN.md`; the points that matter here:

- **One callback at the apex console for every provider** (Google and GitHub need exact redirect addresses, so no per-team or per-org host). Providers: generic OIDC (covers Okta, Auth0, Keycloak, GitLab), Google, GitHub, Microsoft Entra ID; SAML only through an optional broker. Each org can have its own providers and rules (for example, Entra only).
- **Linking:** an external identity links to an account by verified email only; a new account has no access until an org admits it. Platform admins stay a flag on a specific identity, never derived from IdP claims.
- **Forgejo is an OIDC client of Ignition**, not a header-forwarding target. Header login was tested on Forgejo 15: it works, but the trusted-proxy setting is not enforced for it, and the header with an existing site admin's name opened `/admin`. With `traefik-public` as one flat network, any app on a node could do it.
- **Private apps and git hosts** use a gateway with short-lived, host-only cookies. The domain-wide session cookie in `AUTH-DESIGN.md` must not be built as written: apps run untrusted team code and would receive the visitor's console session.
- **`git` and `docker` pushes** keep personal access tokens, with the bypass scoped to the git router only.

## Artifacts and libraries

The concept so far publishes apps as images. A corporate sandbox also needs to share **libraries**, and needs builds to reach the internet through an enterprise proxy with org-specific credentials.

- **ArtiFuse per org** (a Maven-compatible proxy that fuses several upstream repositories, in `~/git/artifuse`) is each org's artifact edge. It owns outbound proxying, upstream credentials and credential mechanisms, and hosted storage. Ignition only deploys it, mints per-team tokens, assigns a namespace per team, and injects the mirror and publish URLs into CI.
- **Maven** is published to and read from the org's ArtiFuse. A team's namespace is never looked up on Maven Central, which closes the dependency-confusion gap.
- **Other ecosystems** use Forgejo's package registry for now. Tested on Forgejo 15: Maven publish, immutable releases, timestamped snapshots, and read access by org visibility (`limited` lets any signed-in user read) all work, and 21 package types exist. Forgejo has no proxy or group repository, which is ArtiFuse's role.
- **ArtiFuse needs work first:** today it is read-only, has no sign-in, no upstream credentials, no outbound proxy configuration and a cache that is safe to delete. `ORGS-PLAN.md` lists the changes in order.

## Capacity

Every team is given a fixed CPU and memory allocation, and a standing sandbox will outgrow one machine quickly. Today a team's base stack is capped at about 4 CPU and 7 GB before it runs any app (Forgejo 1 / 1 GB, build engine 2 / 4 GB, runner 1 / 2 GB); each app adds 1 CPU and 1 GB, and each dependent service 0.5 CPU and 512 MB. These are limits, not reservations, so real use is lower, but the scheduler places by the limits. It also sums CPU only; memory is checked per team against the node, not totalled across teams.

The idle sweep stops apps, not the team's stack, so an idle team still holds its Forgejo, build engine and runner. Ways to claw capacity back, biggest first:

1. **Pool the build capacity.** The build engine and runner are about three quarters of the base cost. Share a pool of ephemeral, per-job build sandboxes across teams (isolation then comes from one throwaway sandbox per job, not one per team).
2. **A shared Forgejo per org** (above) removes a Forgejo per team and the slow provisioning step.
3. **Hibernate idle teams.** Stop the whole stack, not just apps, and wake it on the next visit or push. Apps already have a wake page.
4. **Smaller defaults, with a request-more flow.** Start small; a team asks for more and a platform admin approves.
5. **Add nodes.** The control plane should not also host teams. Keep it for control only and register separate nodes for workloads.

**Placement rule: least loaded, never blocked.** The controller should always put a new team on the least-used node and never refuse because every node looks full. Limits are caps, most teams sit idle, and a refused team is worse than a busy node. Today's `Scheduler` ranks by allocated CPU headroom (limits, not measured use), and it fails with "no active node can fit" if none qualifies. In practice it also skips a node oversubscribed by more than one CPU, because the best-free search starts at -1. Change it to:

- rank by measured load (CPU and memory in use, plus the allocated limits as a tie-break), not CPU limits alone;
- always return the best node, even when it is over capacity, and show a warning to the platform admin;
- keep the hard filters that are about correctness, not capacity: node active, required label, and a team's own limits not larger than the node.

Admins still see per-node load and can pin a team or move it later.

## Readiness before a pilot

- Cross-team isolation on a node: `traefik-public` is one flat network.
- The controller holds every token and drives every node's Docker daemon; harden it and manage its master key.
- Build engines run `privileged`; needs an isolation review.
- Git and registry pushes use personal access tokens outside SSO; set a token policy.
- Team compose files can pull any image except a blocklist; no CVE scanning.
- Single control instance, no HA (acceptable for a sandbox if stated).
- Dev and PR-preview hosts are public today; default them to corporate-only.
- Delete wipes app data; moving a team between nodes takes it down while its data is copied.
- Inside a shared org, team separation is Forgejo permissions; an org-owner bot's reach is untested.
- Forgejo header login is spoofable (tested on 15); SSO into Forgejo must use OIDC.
- The designed domain-wide session cookie would be sent to team apps; use host-only gateway cookies.
- ArtiFuse has no sign-in, publish path or durable storage yet; it cannot be a publish target until it does.

## Decisions up front

1. **Code ownership.** The repo is personal and public. Agree fork, inner-source or contribution, and check employer IP and open-source policy. Not legal advice.
2. **Data rule.** No real customer or production data, enforced by policy (sandbox API proxies are only a proposal).
3. Who approves external exposure, and on what criteria.
4. Who runs the pilot hosts.
5. **ArtiFuse ownership and support.** It is also a personal project, so the code-ownership question in item 1 applies to it too.
6. How many orgs at launch: one for the whole company, or one per business unit.

## Path

1. Agree ownership, data rule, hosting.
2. Security walkthrough of the readiness list; produce a must-fix list.
3. Build the org tier (a default org first, then a `SHARED` org), the SSO edge, per-workload network isolation and the project catalogue; ArtiFuse per org in parallel.
4. Pilot at one internal event: corporate-only, a few teams.
5. Add external-exposure approval and vanity URLs.
6. Open as a standing sandbox.
7. Move existing installations into the new model only on request, per team (`ORGS-PLAN.md` section 10).

**The ask:** a small pilot (one or two hosts, a few teams, corporate-only) and a security review.
