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
| Open across teams | Teams walled off; admin adds members; one Forgejo per team | Org-wide project catalogue, self-service join, default read on other teams; shared Forgejo (below) |
| Corporate SSO | Email and password only; no OIDC in the code, only a design | Build the OIDC edge against the corporate IdP |
| Per-app visibility (`corp`/`public`/`private`) | Design only; only *repo* visibility exists, and app URLs are public | Build it, default to corp-only, add approval, vanity domains, revocation |
| Isolation from corporate systems | Nodes designed with no inbound; edge and WireGuard wiring unfinished | Confirm with network security; no route to internal networks |
| Standing platform | Built for events | Owners, expiry, renewal |

## Access model

1. **Sign in with corporate SSO.** That is the only account.
2. **Browse** the catalogue of teams and running apps (read-only for everyone signed in).
3. **Request to join a team**, or **ask for a new team**. A team admin approves joins; a platform admin approves new teams.
4. **Team admins run their team's apps:** create apps, deploy, redeploy, release, configure, stop and delete, and manage members. Members can use and read; ordinary members can't change what runs.

**Platform admins are set by hand**, as a flag on a specific SSO identity (the IdP's stable subject id, not just an email). They are never derived from IdP groups or claims and can't be self-assigned. The first one or two are seeded in deployment config; after that an existing platform admin grants or revokes the flag in the console, and each change is logged.

Today: the platform-admin flag already lives on the user record and an admin can grant or revoke it in the console (`UsersController.setAdmin`). The first admin is made through a one-time setup code printed in the log, with an email and password. With SSO the seed must become config-listed subject ids, and the flag must bind to the SSO identity. Self-signup", with email verification exists, and the roles (platform admin, team admin, member, viewer) are in place. There is no join-request or new-team-request flow; an admin adds people. Also, **the console does not enforce item 4**: any team member can create apps, release, redeploy and delete. Only member management and a few settings check for admin. This needs a real role check on those actions (the same gap `ENVIRONMENTS-DESIGN.md` records for production deploys).

## Git model: one shared Forgejo, an org per team

Today each team gets its own Forgejo at `git.<team>.<domain>`. For this concept a single shared instance with one org per team fits better:

- **Openness comes free.** One login, org-wide browse and search, cross-team forks and PRs; org and repo visibility set who can read what. No per-team git visibility toggle.
- **One SSO integration** instead of one per team, and one instance to upgrade and back up (today each team's upgrade takes its own restore point).
- **A team becomes cheap.** Creating one is an org and a database row, not a container stack that must start and pass its health checks before the runner can register (today's two-phase provisioning). That removes both the per-team Forgejo cost and the slow, failure-prone provision step, so many more teams fit. Combined with pooled builds (see Capacity), a team costs almost nothing until it runs an app.
- **Part-built already.** Provisioning creates an org named after the team inside each Forgejo, and registry images are namespaced by owner.

What has to change:

- `ForgejoClient` reaches a per-team container by slug; it must target the one instance, with org-scoped tokens in place of per-team admin credentials.
- The registry rule ("only images from `git.<team>.<domain>/…`") becomes a namespace rule on one host.
- Runners: keep a runner and private build engine per team, registered at org scope (confirm Forgejo's org-level runners on the chosen version), so builds stay isolated.
- `REQUIRE_SIGNIN_VIEW` is instance-wide and replaces the per-team public switch; set it on, so only signed-in staff read anything.
- The upgrade flow goes from per-team to platform-wide, with a larger blast radius.

Costs: a shared failure and abuse surface, and a Forgejo bug or misconfigured org could cross teams. The deploy path (compose, `.env`, releases, previews) is unchanged, since it only needs the Forgejo API.

## Capacity

Every team is given a fixed CPU and memory allocation, and a standing sandbox will outgrow one machine quickly. Today a team's base stack is capped at about 4 CPU and 7 GB before it runs any app (Forgejo 1 / 1 GB, build engine 2 / 4 GB, runner 1 / 2 GB); each app adds 1 CPU and 1 GB, and each dependent service 0.5 CPU and 512 MB. These are limits, not reservations, so real use is lower, but the scheduler places by the limits. It also sums CPU only; memory is checked per team against the node, not totalled across teams.

The idle sweep stops apps, not the team's stack, so an idle team still holds its Forgejo, build engine and runner. Ways to claw capacity back, biggest first:

1. **Pool the build capacity.** The build engine and runner are about three quarters of the base cost. Share a pool of ephemeral, per-job build sandboxes across teams (isolation then comes from one throwaway sandbox per job, not one per team).
2. **One shared Forgejo** (above) removes a Forgejo per team and the slow provisioning step.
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
- Delete wipes app data; `move` rebuilds a zone empty.

## Decisions up front

1. **Code ownership.** The repo is personal and public. Agree fork, inner-source or contribution, and check employer IP and open-source policy. Not legal advice.
2. **Data rule.** No real customer or production data, enforced by policy (sandbox API proxies are only a proposal).
3. Who approves external exposure, and on what criteria.
4. Who runs the pilot hosts.

## Path

1. Agree ownership, data rule, hosting.
2. Security walkthrough of the readiness list; produce a must-fix list.
3. Build SSO edge, per-workload network isolation, project catalogue.
4. Pilot at one internal event: corporate-only, a few teams.
5. Add external-exposure approval and vanity URLs.
6. Open as a standing sandbox.

**The ask:** a small pilot (one or two hosts, a few teams, corporate-only) and a security review.
