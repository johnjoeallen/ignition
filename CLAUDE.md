# CLAUDE.md

Context for Claude Code when working in this repo. Read this before making
changes — several design decisions here look "wrong" in isolation but were
made deliberately to work around real constraints. See the "Decisions and
why" section before refactoring any of them.

## What this is

Infrastructure for a private, short-lived, per-team hackathon environment.
Many teams (target ~80), a small pool of hosts ("nodes"). Each team gets a
fully isolated stack (a "zone").

The whole thing is **one Java (Spring Boot 4) service, `ignition-control`,
deployed as a container** on the **controller** — the only machine that accepts
inbound traffic and the only place TLS terminates (it can sit on the public
internet, a corp-routable private subnet, or both); nodes sit on a private network with no inbound,
reached over WireGuard. Every platform-admin and zone-admin operation is in its
web UI — there is no CLI. Design and the
port history are in **[DESIGN.md](DESIGN.md)**; the module is
[`ignition-control/`](ignition-control/).

`BASE_DOMAIN` is the apex where Ignition is hosted (e.g. `ignition.example`).
Each zone owns the whole `<slug>.<BASE_DOMAIN>` subtree; the **one console**
sits on the bare apex — every role signs in there, and what they see/do is by
role (platform admin / team admin / team member), not by hostname:

| host | what |
|---|---|
| `<BASE_DOMAIN>` | the console (`ignition-control`) — a team's own view is `/teams/<slug>` on this same host |
| `git.<slug>.<BASE_DOMAIN>` | that zone's Forgejo — git, PRs, Actions, registry |
| `<app>.apps.<slug>.<BASE_DOMAIN>` | a deployed app's release (name unique within the zone) |
| `<app>.dev.<slug>.<BASE_DOMAIN>` | that app's `dev` deployment — latest `main`, deployed on a button |

`ignition.example` in the docs is a placeholder; `BASE_DOMAIN` is whatever apex
the deploying org controls, provided its DNS can serve names two labels deep and
it can obtain `*.<slug>.<apex>` wildcard certs.

Per zone:

- **git hosting + PRs/issues + CI + container registry** — one Forgejo
  instance at `git.<slug>.<BASE_DOMAIN>` (no separate GitLab/Woodpecker/registry:2)
- **isolated build sandbox** — a rootless `docker:dind-rootless` sidecar, so one zone's CI can
  never see another zone's containers/images/network, or become root on the node
- **any number of live apps** — CI builds + pushes an image on a release, then
  POSTs the control plane, which runs it at `<app>.apps.<slug>.<BASE_DOMAIN>`

Three roles, a union — a user can be a platform admin **and** a team admin of
one specific zone, both at once (see AUTH-DESIGN.md):

- **Platform admin** — global. Registers **nodes**, provisions/moves/destroys
  **zones**, runs the roster, manages every Ignition account, sees everything.
  Implicitly a team admin of every zone too.
- **Team admin** — one or more per zone (the team lead(s)). Manages *their*
  zone only — add/remove team members and their roles, add/remove Forgejo
  users, create repos, **cut releases** (the console's three *Release* buttons —
  **major** / **minor** / **fix** — tag the next `vX.Y.Z` on `main` for that
  bump), restart the runner, stop apps, watch status.
- **Team member** — the rest of the team. Same zone console, everything but
  member/user management.

All three sign in at the one console (`/teams/<slug>` is a team's own view, on
the same host); access is enforced by role, not by which URL is hit.

## Repo layout

```
ignition-control/                # the control plane — one Spring Boot service
  pom.xml  mvnw  Dockerfile       # Java 21, Maven; multi-stage image (JRE + docker CLI)
  src/main/java/net/dublinux/ignition/
    config/        IgnitionProperties, SecurityConfig
    security/      token -> IgnitionPrincipal (platform / zone / deploy), auth filter
    state/         EnvFile — the KEY=value on-disk format
    node/ zone/ app/   records + file-tree repositories + services
    scheduler/     Scheduler — CPU-headroom node placement
    provisioning/  ProvisioningService — the two-phase Forgejo+DinD+runner apply
    forgejo/       ForgejoClient — per-zone REST wrapper (ignition-bot token)
    release/       ReleaseService — Conventional-Commits bump + cut via Forgejo
    docker/        DockerCli — docker -H <endpoint> compose ...
    traefik/       TraefikDynamicConfig — writes state/control/dynamic/*
    templates/     ComposeTemplate — explicit ${VAR} render (zone compose only)
    app/           AppService, AppComposeBuilder (app compose.yaml → transformed stack)
    sweep/         IdleSweeper (@Scheduled)
    web/           Platform / Zone / Roster / Login / Deploy controllers + Thymeleaf
  src/main/resources/compose/     zone-compose.yml.tmpl
templates/
  ignition-control-compose.yml   # run the control plane on the controller
  traefik-core-compose.yml       # per-node core: Traefik + Watchtower
examples/deploy.yml              # sample workflow to seed into a zone's repo
state/
  nodes/<name>.env               # node registry (DOCKER_HOST, CPUS, MEM_GB, LABELS, STATE)
  zones/<slug>/                   # per-zone: zone.env, docker-compose.yml, runner-secret,
                                  #   zone-admin.txt, zone-token, deploy-token, last-activity
  zones/<slug>/apps/<name>.env    # app registry (APP_NAME, ZONE, NODE, IMAGE, PORT, DEPLOY_ID)
  zones/<slug>/apps/<name>-compose.yml   # rendered per-app compose
  control/dynamic/*.yml           # Traefik file-provider snippet: <BASE_DOMAIN> -> ignition-control
```

`state/` is generated, never source; `nodes/`, `zones/`, `control/` are gitignored.

## Decisions and why (don't relitigate these without reading first)

**"Zone" = one team's isolated stack, assigned 1:1 to a node.** Every per-zone
Docker resource is prefixed `zone-<slug>` (containers, networks, volumes,
compose project) so `docker compose -p zone-<slug> down -v` is a complete,
safe teardown. A node is a host that runs zone stacks; the controller runs
`ignition-control`, which reaches each node's Docker daemon over the `docker`
CLI (`-H` local socket / `ssh://` / `tcp://`+TLS).

**One subtree per zone — `<slug>.<BASE_DOMAIN>` — not a flat `*.<BASE_DOMAIN>`.**
Docker hits `/v2/...` at the domain *root* for registry operations and ignores
path prefixes, so a forge at `<slug>.<domain>/git` would break `docker push`
against its own registry. Each Forgejo therefore owns a whole origin,
`git.<slug>.<BASE_DOMAIN>`. Everything else for the zone hangs off the same
subtree: `<app>.apps.<slug>.<BASE_DOMAIN>` (one per deployed app). The
console — every role — is the bare apex, `<BASE_DOMAIN>`; a team's own view is
`<BASE_DOMAIN>/teams/<slug>`, not a separate host.

**Ingress: the controller is the only front door.** All inbound `:443` terminates at the
controller's Traefik edge, which runs the SSO gateway and reverse-proxies by
`Host` over WireGuard to the node running the zone; nodes have **no inbound**
and their Traefik is internal-only (plain HTTP behind the edge). DNS is a
**pre-registered** wildcard `*.<BASE_DOMAIN>` → the controller (RFC 4592
matches at any depth, so no per-zone record — provisioning adds zero DNS). All
certs are at the edge: `*.<BASE_DOMAIN>` plus, per zone, `*.<slug>.<BASE_DOMAIN>`
+ `*.apps.<slug>.<BASE_DOMAIN>` via ACME DNS-01 (cert wildcards *are*
single-label). `ignition-control` writes the edge router + cert config per zone
(the `state/control/dynamic/<slug>.yml` mechanism, extended).

**App names are unique within a zone, not globally.** An app is
`state/zones/<slug>/apps/<name>.env` recording its zone, node, and image.
`ignition-control` only runs an image from the requesting zone's own registry
(`git.<slug>.<domain>/…`). Each app is its own compose project
`app-<slug>-<name>` on the zone's node.

**Apps are deployed from the controller onto the zone's node, not from inside
the zone's DinD sandbox.** A container built and run inside a nested Docker
engine is in that engine's private netns — Traefik can't route to it. So CI
builds + pushes an image, then `POST /deploy` (`{app, image, port, channel?,
ref?}`, per-zone deploy token).

**An app is one compose.** `AppService` fetches the app repo's own
`compose.yaml` (at the deploy's `ref`) and runs the whole stack — web plus any
DB/cache/queue it declares — as compose project `app-<slug>-<name>` on the
node's real daemon. `AppComposeBuilder` parses it (SnakeYAML, `SafeConstructor`)
and applies a transform that is the security boundary: exactly one service
(`labels: {ignition.web: "true"}`) gets its image replaced by the `/deploy`
image, joins `traefik-public`, and gets the Traefik router labels; every other
service is pinned to the project's private network with a resource limit and no
router. `ComposeRules` is an **allow-list**: any other key fails the deploy, as do bind mounts, external or named
networks and another team's registry; `${VAR}` is filled only from the app's `.env` and secrets; a team's own
routing labels are removed; and `docker` is run without the control plane's environment. Don't turn it back into a
deny-list. Host `ports:` / `container_name` are stripped (put them in `compose.override.yaml`,
which the platform never reads); images are open with a small
`ignition.services.blocked-images` blocklist. A repo with no `compose.yaml`
falls back to a synthesised single-service deploy (what `app-compose.tmpl` used
to render — now retired).

**The console's Stop/Start follows the app, not a flag.** `AppService.liveStates`
asks the node (`docker ps -a`, one call per node, cached ~4s) and then probes the
app's public URL (`AppHealthProbe`): an app is "live" only if its containers are
all running, none is `(unhealthy)`, **and** the URL answers. A web service can set
`ignition.health.path: /actuator/health` (a label in its `compose.yaml`) — that path
must answer 2xx/3xx; with no label it probes `/` and fails only on connect/TLS
errors, 5xx, or 404 (the edge's "no such route"). Not live → the console shows
**Start**, which revives stopped containers, `up -d`s if they're gone, and
`restart`s any that are running but failing. `app.running` is only the fallback if
the node can't be reached.

**The CI registry credential is a repo secret named `IGNITION_FORGE_TOKEN`, never `FORGEJO_TOKEN`.** Forgejo 15
refuses to store any secret whose name starts with `FORGEJO_` (HTTP 400 "invalid secret name", like `GITEA_`/`GITHUB_`);
11 accepted it. After the 11→15 upgrade a repo seeded with the old name got *no* secret, the workflow fell back to
`github.token`, and every `docker push` died with `unauthorized: reqPackageAccess` (reproduced on a real 15.0 + runner;
the per-run token can't even open an upload there). `seedDeployConfig` sets it and *reports* a refusal; the console's
**Refresh workflows** re-applies every repo's variables and secrets zone-wide and opens the workflow-update PRs; the
workflows read the new name first and the old one second, so repos seeded before the upgrade (their old secret survives
and is still passed to jobs) keep working until refreshed. A repo created after the upgrade needs the refresh PR merged
(and open PR branches updated from `main`) before its CI can push.

**The bot's token never reaches CI.** Anyone who can push a branch can read a repo's secrets. `TeamAccess` gives
each organisation a `ci-<slug>` account (packages write, issue comments) for `IGNITION_FORGE_TOKEN` and node
registry logins, and puts team admins in `Owners`, everyone else in a `members` write team. Never seed
`forgejo_token` into a repo, and fail rather than fall back to it. `secureTeam` (the console's **Refresh
workflows**) migrates an older team and rotates the bot's token.

**Runtime config is the repo's `.env`.** `AppService` also fetches `.env` at the
deploy's `ref` and `AppComposeBuilder` merges its `KEY=VALUE` lines into the web
service's `environment:` (`.env` wins over a `compose.yaml` default; `PORT` stays
platform-controlled). Read at the ref, so a PR preview gets that branch's `.env`
— no environment matrix. It's committed plaintext (fine for hackathon keys, not
real secrets); `.env.local` is gitignored and never read. `POST /undeploy` (or
the console's **Delete**, and zone destroy) runs
`docker compose -p <project> down -v` with **no** `-f` — compose reconstructs
the project from the running resources' labels, so a multi-service app's DB
volume is never left behind. The console's **Stop** / **Start** buttons are
lighter: `docker compose -p <project> -f <rendered compose> stop` / `start`
(`stop`/`start`, unlike `down`, can't rebuild a project from container labels, so
the last-deploy compose file is passed — it pins the images, so a **Start** whose
containers were removed since (node reboot, prune) recreates them with `up -d`
off that same file; if the file itself is gone, a label-filtered
`docker stop`/`start` is the fallback and a Start with nothing to act on tells
you to cut a release), keeping the networks and volumes and the `app` row
(`app.running` tracks the state). A stopped app restarts with no new release; a
redeploy (`app.update`) also clears the flag. Idempotent — Stop on a stopped app
is a no-op, not a 500.

**Deploys to the `.apps.` host come only from a release — never a plain push to
`main`.** A second host per app, `<name>.dev.<slug>.<BASE_DOMAIN>`, runs the
latest `main` HEAD, but *only* when someone clicks **Deploy from main** on the
app's page — a plain push still deploys nothing. The `dev` host is public (no
gate); the button is the only trigger. It's compose project
`app-<slug>-<name>-dev`, tracked in `app_dev`, built by `AppComposeBuilder` from
the same `compose.yaml` (channel decides the `.apps.` vs `.dev.` host and the
project suffix), torn down with the app and the zone. The repo page's dev block
carries the same **stop** / **start** / **delete** as the Apps table
(`repos/dev/{stop,start,delete}`, `app_dev.running`): stop/start are
`docker compose stop|start`, delete is `down -v` + row delete. `deploy.yml` gained an
`on: workflow_dispatch`
(`channel` input) that the button fires via the Forgejo API; CI builds
`:main-<sha>` and `POST /deploy`s with `channel=dev`. The CI tag-push path is
unchanged. The CI workflow (`examples/deploy.yml`) still triggers on a git tag
for releases. Tags are created
by the zone console's three **Release** buttons — **major** / **minor** /
**fix** — which POST `bump=major|minor|patch`; `ReleaseService` reads the last
tag and creates the next `vMAJOR.MINOR.PATCH` on `main` for that bump (first
release `v0.1.0`, or `v1.0.0` for major). The zone admin picks the bump but
never types a version. (`ReleaseService` still supports `bump=auto` —
Conventional-Commits classification from the commit messages, `feat!:` →
major, `feat:` → minor, else patch — for API callers; the console no longer
offers it.) Each run pushes `:<sha>` (immutable) + `:<tag>` and `POST /deploy`s
`:<tag>`, rolling the app forward immediately. Independently, a **per-node
Watchtower** (in `traefik-core-compose.yml`, `--label-enable`, 60s poll) pulls a
new digest for any container labelled
`com.centurylinklabs.watchtower.enable=true` — which `AppComposeBuilder` stamps
on every deployed web container, so teams get auto-reload without touching
their repo — and never touches Traefik/Forgejo/DinD/runners.

**Git visibility lives in the database, and Forgejo is healed to it.** Three layers:
`zone.git_public` (anonymous visitors may browse the team's Forgejo — rendered into the
zone compose as `REQUIRE_SIGNIN_VIEW`, so toggling it `up -d`s the zone), `zone.repo_default_public`
(where *new* repos start; `IGN_PRIVATE_REPOS` is only the initial value for a new team), and
`app_config.repo_public` per repo (null = not yet recorded). A repo is anonymously readable only if the
instance **and** the repo are public. `ZoneService.fixRepoVisibility` patches Forgejo to the recorded
value on every repo-list load; a repo with no recorded value (made by `git push`) is *adopted* — its
current Forgejo value is recorded. Never read `IGN_PRIVATE_REPOS` for an existing team. This is about the
**code repo**, not the app's runtime URL (task 4's per-app `visibility`).

**Passkeys replace the password once an account has them.** Anyone can add passkeys on `/account` (the email
in the top bar); one passkey turns password sign-in off, a platform admin needs two. The device must check the person
(user verification is `required`), so a security key needs a PIN set. A refused password fails like a
wrong one. Lost passkey: **Forgot password or lost passkey** emails a one-time sign-in link (15 min, 5 for a platform
admin; the owner is mailed when it is used); a platform admin can also **Clear** passkeys on the Users page. The site a
passkey belongs to is `IGN_PUBLIC_URL` or `https://<BASE_DOMAIN>`, so changing that host orphans passkeys.
`PasskeyRelyingParty` refuses non-ACTIVE accounts because Spring Security's passkey sign-in does not check, and
`DELETE /webauthn/register/{id}` is denied because it does not check ownership.

**One central control plane, not an agent per node.** `ignition-control`
orchestrates across nodes: platform-admin access is a real login (email +
password, `PLATFORM_ADMIN` role — not a static token), each zone's
`zone-token` (zone admin) and `deploy-token` (CI) still are; it reaches every node's Docker
daemon over the `docker` CLI, and reaches every zone's Forgejo over the public
`git.<slug>.<domain>` API with the admin token minted at provisioning. Zone
admins never get node or Docker access — every action is a proxied Forgejo API
call or a `docker compose` command scoped to a `zone-<slug>` /
`app-<slug>-<name>` project.

**Node placement is CPU-headroom first.** `Scheduler` picks the active node with
the most free CPU (capacity minus the sum of assigned zones' quota limits) that
can fit the zone and carries any required label. Quotas are limits, not
reservations, so nodes oversubscribe — but a zone whose limits alone exceed a
node is never placed there. Pinning a node in the provision form overrides it.

**Runner registration is a two-phase apply, and the runner config is pushed
in with `docker compose cp`.** Forgejo needs its DB (first-run init) before
`forgejo forgejo-cli actions register --secret <40 hex>` can run, so
`ProvisioningService` brings up `forgejo`+`dind`, waits for health, registers,
then brings up the `runner` and `docker compose cp`s the generated
`runner-config.yml` into its `/data` volume. `cp` (not a bind mount) so it
works whether the node is local or reached over SSH. The runner's UUID is
derived from the secret locally (`ProvisioningService.forgejoUuid`) — first 16
chars, as ASCII bytes, hex, `8-4-4-4-12` — so we don't parse the register
command's stdout.

## Conventions

- The **zone** compose is rendered by `ComposeTemplate` — explicit `${VAR}`
  substitution over a fixed allow-list (`ZONE_VARS`); anything not in the map
  (a stray `$x`, an unknown `${VAR}`) is left verbatim. Never a template engine.
  Things with dynamic structure — `runner-config.yml`, and now an app's
  compose (`AppComposeBuilder`, SnakeYAML) — are built in code, not templated.
- Per-zone resource limits are `ignition.quotas.*` (`cpu-forgejo`, `mem-dind`,
  `cpu-app`/`mem-app` for a web container, `cpu-svc`/`mem-svc` for a dependent
  service), overridable by env.
- The control plane is stdlib + Spring — no ORM, no SPA build step. State is a
  file tree under `state/` (repository interfaces wrap it); move to SQLite only
  if the UI outgrows it. Compose ops shell out to the `docker` CLI.
- `state/` is generated — never hand-edit; re-provision from the console.

## Known gaps (see README "rough edges" for the full list)

- **Edge → remote-node routing is built; SSO and automatic WireGuard peering are not.** A node with an
  `edge_address` (V13) is internal-only: its zone/app routers are plain HTTP on `web`, and `TraefikDynamicConfig.syncZone`
  writes `state/control/dynamic/<slug>.yml` on the controller (router + wildcard certs → `http://<edge_address>:80`);
  node side is `templates/traefik-node-compose.yml` (`scripts/init-node.sh --node-traefik`, `docs/adding-a-node.md`).
  A stopped app on such a node 404s instead of showing the wake page.
- **The rest of the edge / SSO / WireGuard wiring in the compose templates isn't finished.**
  The architecture is the controller-only front door (above, and
  `docs/exposure.md`): `traefik-core-compose.yml` should be internal-only on
  `:80` with no ACME, and `ignition-control-compose.yml` should carry the edge
  Traefik + `forward-auth` + WireGuard. `ignition-control` already writes the
  per-zone router snippet; it needs to write the edge cert config and add each
  node as a WG peer at registration. See task 4.
- **`traefik-public` is one flat network.** The app containers and the Forgejo
  instances on a node can reach each other by IP; the untrusted code is the app
  container. A Traefik-per-zone network or an L3 policy would close it.
- **`ignition-control` holds every token**, is the single public front door,
  and drives every node's Docker daemon — a concentrated blast radius that
  needs a locked-down deployment. **Multi-service apps widen it**: a team's
  `compose.yaml` can pull any image (minus a blocklist) onto the node's real
  daemon. `AppComposeBuilder`'s transform (no privileged/caps/host-ns/binds,
  forced limits, sidecars off `traefik-public`) is the only boundary; CVE
  scanning of those images is not done yet.
- **Delete wipes a stateful app's data** — `undeploy` is `compose down -v`, so a
  DB volume declared in `compose.yaml` goes with it. (**Stop** no longer does —
  it's `compose stop`.) No "keep volumes on Delete"
  yet.
- **No `pr-preview.yml` seeding / preview reaper** — Phase 2 of the
  multi-service work (per-PR environments). See task 3-adjacent notes.
- **Moving a team between nodes** (`net.dublinux.ignition.move`, V24) copies git and every app volume cold,
  compares them, and switches; the old node keeps the whole stopped stack until a platform admin confirms by typing
  the team's name (`TeamMoveService.confirm` is the only code that deletes it). Any failure before the switch, or a
  control-plane restart, puts the team back; after it, **Go back** returns to the old node's untouched copy. Never
  change `zone.node_name` any other way (the column is not updatable through JPA; `MoveStore.switchNode` does it), and
  run anything that touches a team's containers under `MoveLock`. Not copied: the CI build cache, unnamed volumes
  (warned about), extended attributes. The team is down for the whole copy.
- **Moving a project between teams** (`ProjectMoveService`, V27, `docs/moving-projects.md`): the source is only read and
  stopped until a platform admin confirms; everything made in the target is journalled before it is made, so a failure,
  restart or **Revert** removes exactly that. `confirm` is the only code that deletes the source. A moving app is frozen
  through `MoveLock.requireNotMoving`. The git import is Forgejo's own migration, so the target's Forgejo must reach the
  source's public URL with a trusted certificate (its PR patch fetch ignores skip-TLS-verify).
- **Backups** (`net.dublinux.ignition.backup`, V25, `docs/backups.md`): the Backups page writes each team (git, every app
  volume, encrypted credentials, app compose files) and Ignition's own `pg_dump` to a folder on any machine over SSH (V26,
  `NodeSshKey`, no Docker needed there; the test-unpack then runs on the team's node) or on a chosen node. The folder,
  not the database, is the list of backups. Volumes are read cold, one app at a time; a backup counts only after it was
  unpacked and compared; a restore first takes a `before-restore` backup and returns to it on failure. Shares
  `MoveLock` / `TeamStack` / `VolumeCopier` with moves. Not built: encryption, live (`pg_dump`-style) app backups, copying
  off the node, restore by a team itself.

## Likely next tasks

1. Provision and `/deploy` create the `git.<slug>` / `<app>.apps.<slug>` DNS
   records via the DNS-provider API, and provision seeds the starter repo
   (`deploy.yml` + repo vars/secrets) through the zone's Forgejo API — so a
   zone, and then an app, is usable end to end from one action.
2. Zone-level quota requests (zone admin asks, platform admin approves).
3. **A per-zone services catalogue** — a "Services" section in the console. An
   app's *own* infrastructure (Postgres, Redis, a cache) is declared in that
   app's `compose.yaml`, versioned and owned by the team, and deployed
   alongside it (`AppComposeBuilder`). The catalogue is for
   **org-standard shared services** a team would otherwise fake or beg for: a
   card-art lookup, a rewards/points engine, a payments sandbox, an internal
   data API, an LLM gateway. One click adds one to the zone. Two kinds:
   - **Standard mocks** — a canned, org-blessed implementation of an internal
     service. Rendered from `catalogue/<name>.compose.tmpl` (same
     `ComposeTemplate` discipline) onto a per-zone `svc-<slug>` network the
     zone's apps also join, with **no Traefik router** — reachable only by that
     zone's apps, by DNS name.
   - **Credentialed proxies** — a small proxy in front of the *real* internal or
     external service, injecting an org-held key `ignition-control` stores (same
     model as `deploy-token` / `zone-admin.txt`). The team gets an endpoint on
     `svc-<slug>`; the real key never reaches their repo or laptop, and the
     platform can meter / rotate / revoke it per zone.
   Compose project `svc-<slug>-<name>`, torn down with the zone. Catalogue
   entries: compose template + a manifest (ports, env, secrets it needs, mock
   vs proxy).

   **Controller-hosted variant.** A stateless catalogue entry (a sandbox API
   proxy, a standing mock) doesn't need a per-zone instance — run it **once on
   the controller** and expose it to every zone's apps (by name, reachable over
   the same WireGuard path as the edge, no Traefik router). One org-held key,
   one process, metered per zone at the proxy. Per-zone rendering stays for
   entries that hold state or must be isolated. The manifest flag is
   `scope: shared | per-zone`.
4. **Wire up the single front door** (the architecture — `docs/exposure.md` and
   the Ingress section above; this task is the implementation). **The controller
   is the only machine that accepts inbound traffic and the only place TLS
   terminates (public-facing, corp-network-only, or both).** It runs the
   Traefik **edge**, an **SSO gateway**, and
   `ignition-control`; it owns `:443` and reverse-proxies by `Host` over
   **WireGuard** to nodes on a private network with **no inbound**
   (`ignition-control` adds each node as a WG peer at registration). Behind the
   edge everything is **plain HTTP** — the private link is the boundary. The
   per-node Traefik stays, internal-only (`web` entrypoint, no TLS labels), for
   the final `Host` → container hop.

   - **DNS is pre-registered once**: `<BASE_DOMAIN>` delegated (NS) to a tiny
     authoritative DNS the controller runs, answering `*.<BASE_DOMAIN> →
     controller` at any depth (RFC 4592) — or a plain `*.<BASE_DOMAIN>` A-record
     + a DNS API token for ACME. Provisioning a zone adds **zero** DNS records.
   - **Certs**: the edge does DNS-01 for `*.<BASE_DOMAIN>` + per-zone
     `*.<slug>.<BASE_DOMAIN>` / `*.apps.<slug>.<BASE_DOMAIN>` /
     `*.dev.<slug>.<BASE_DOMAIN>` (cert wildcards are single-label). CA is
     Let's Encrypt or a self-hosted `step-ca`
     (`ACME_CA_SERVER`). `ignition-control` writes the edge router + cert config
     per zone, like it already writes `state/control/dynamic/<slug>.yml`.
     `http-only` (no cert, SSO refused) only for an offline demo.
   - **SSO**: one `forward-auth` (`oauth2-proxy` / Authelia) in front of **all
     browser traffic** — platform console, zone console, Forgejo web UI, apps —
     to a self-hosted Keycloak or corp OIDC. **Zero software on the dev
     machine.** "Managed devices only" is an IdP Conditional Access policy.
     `git push` / `docker push` can't do OIDC, so the gateway **bypasses**
     HTTP-Basic / git-user-agent requests and Forgejo authenticates them with a
     personal access token the dev mints after their first SSO'd login (like a
     GitHub PAT, HTTPS). Forgejo SSH stays disabled. Contractors get an IdP
     guest account.
   - **Per-app `visibility`** (`corp` default / `public` / `private`) — a field
     in the `/deploy` payload and the zone console; decides whether the
     `forward-auth` (and an `ip-allowlist`) middleware is on that app's edge
     router.
5. **Per-team presentation, with speaker notes.** Each team gets a
   generated slide deck (e.g. for an end-of-event demo/pitch) editable
   from the team console, speaker notes included. Not yet scoped — needs a
   decision on format/export (reveal.js-style HTML deck rendered per team,
   vs. a PPTX/PDF export) and where the content lives (Forgejo-backed like
   an app, or its own console-managed model).
6. **`dev` channel — follow-ups.** The `dev` channel itself is **built** (see
   the deploy decision above): `<name>.dev.<slug>.<BASE_DOMAIN>`, deployed only
   by the app page's **Deploy from main** button, torn down with the app/zone,
   `app_dev` table, `Channel` enum, `deploy.yml` `workflow_dispatch`. What's
   left:
   - **Existing apps need re-seeding.** `workflow_dispatch` only works once the
     new `deploy.yml` is on the repo's `main`. Re-running **Create app** on an
     existing app re-puts the workflow; a first-run **Deploy from main** on an
     old app fails until then. A migration that re-seeds every repo's workflow
     would close this.
   - **No idle handling for `-dev`.** `IdleSweeper` uses one TTL for every app, so a
     `-dev` container runs until it has had no traffic or logs for `IGN_SWEEP_TTL` (then `compose stop`). Give `-dev` projects a
     short independent TTL (~30 min, cold-start on next hit).
   - **`noindex` / gate.** The `dev` host is public by design. If that changes,
     the `dev` router is where the front-door `forward-auth` (task 4) and an
     `X-Robots-Tag: noindex` would go — scoped to the team, unlike `.apps.`
     which honours the app's `visibility`.
   - **Quota.** `dev` currently counts against the zone quota like any app;
     a smaller `ignition.quotas.*-dev` set would let it oversubscribe less.
7. **PR-preview environments — built.** Add the `deploy-preview` label to a PR
   → `scaffold/pr-preview.yml` builds `:pr-<n>` and `POST /deploy`s it as
   `<repo>-pr-<n>` (`{repo}` in the payload so the compose/`.env` still come
   from `<repo>` at the PR head sha) → `<repo>-pr-<n>.apps.<slug>.<BASE_DOMAIN>`,
   with that branch's `compose.yaml` + `.env`. Closing the PR / removing the
   label tears it down + drops the `:pr-<n>` tag. Per-PR concurrency,
   `cancel-in-progress`. `PreviewReaper` (`@Scheduled`,
   `ignition.preview.reap-interval`, default 1h) is the backstop: for each
   `<repo>-pr-<n>` `app` row, if the PR isn't open, `undeploy` + delete the
   tag. Previews are headless (no repo of their own → not in the zone Apps
   table; listed on the source repo's page). Left: preview hosts are public
   (front-door `forward-auth` unbuilt); no max-open cap; existing apps need
   **Create app** re-run to get `pr-preview.yml`; `<repo>-pr-<n>` must fit the
   40-char app-name limit.
8. **Pluggable compute nodes — DinD (today), Docker Swarm, or Kubernetes,
   proposal only.** See
   [NODE-BACKENDS-DESIGN.md](NODE-BACKENDS-DESIGN.md): a `NodeBackend` seam
   behind which today's `DockerCli`/`ComposeTemplate`/`AppComposeBuilder`
   path becomes `DindNodeBackend` (unchanged behavior) alongside new
   `SwarmNodeBackend` (reuses the existing compose renderer, no new tooling
   — the cheaper of the two to actually build) and `KubernetesNodeBackend`
   (needs a new manifest builder + `kubectl`) implementations, selected by a
   `kind` field on `Node`. Not started — no `NodeBackend` interface, no
   `kind` column, neither new backend exists yet.
9. **Environment ladders — gated promotion beyond dev/apps, proposal
   only.** See [ENVIRONMENTS-DESIGN.md](ENVIRONMENTS-DESIGN.md): generalize
   the two-value `Channel` (`DEV`/`RELEASE`) into an ordered list of named
   environments (`dev`/`stg`/`apps`), each with an entry gate and a
   promotion gate, plus a real role-based check on who can promote —
   confirmed today's `release()`/deploy-from-main endpoints have **no**
   `requireZoneAdmin()` call at all, so any team member can already ship to
   `.apps.` production. Not started.
10. **`develop` → `main` release flow — proposal only.** See
   [RELEASE-FLOW-DESIGN.md](RELEASE-FLOW-DESIGN.md): all merges go to
   `develop` (`X.Y.Z-SNAPSHOT`); a release is a PR `develop` → `main` that
   sets the version to the chosen bump, then a tag and a back-merge branch
   from `main` that moves `develop` to the next SNAPSHOT; **Deploy from
   develop** replaces Deploy from main. Persisted `release_run` state machine
   so a half-finished release can be resumed. Not started.
11. **Forgejo upgrade (v11 is end of life) — built.** See
   [FORGEJO-UPGRADE-PLAN.md](FORGEJO-UPGRADE-PLAN.md): the Forgejo/runner image
   is a per-team column (`zone.forgejo_image`, so a compose re-render never
   upgrades anyone), only LTS lines (`ignition.forgejo.lts-lines`, today `15.0`)
   are allowed, and a platform-admin **Upgrade git** button on the teams page —
   enabled only when a newer LTS line is available, never automatic — has
   Ignition take a restore point (cold copy of the data volume), upgrade,
   verify, and restore itself if anything fails. Code:
   `net.dublinux.ignition.upgrade`, migration V16. Left: a manual "restore the
   last restore point" button, and holding back *new* CI jobs while an upgrade
   waits (it waits for running ones; a queued job can still be cut off).
   Patch updates within a line are offered too (background check + re-tag
   rollback). Starting one opens a live progress panel
   (`static/js/git-upgrade.js`, steps persisted in `forgejo_upgrade_step`) with
   an OK that must be pressed once it finishes or fails.

13. **Orgs, SSO and ArtiFuse — proposal only.** See [ORGS-PLAN.md](ORGS-PLAN.md): a top-level **org**
   tenant (global identity, per-org membership and admission), one Forgejo per org with a
   per-org `git_mode` (`PER_TEAM` = today, `SHARED` = a Forgejo organisation per team), SSO at the
   apex with Forgejo as an OIDC client (header forwarding was tested and rejected), and a per-org
   **ArtiFuse** as the artifact edge so proxy and credential handling stay out of Ignition. Not started.

14. **Published routes — built (0.123.0).** A platform-admin **Routes** page publishes any `host:port` at
   `<name>.proxy.<BASE_DOMAIN>` with no team behind it, using the edge's existing wildcard DNS and ACME. A route is a
   `proxy_route` row (migration V17); `TraefikDynamicConfig.syncRoute` writes `_route-<name>.yml` from it and
   `rebuild()` rewrites every file on startup, so the database stays the truth. One shared `*.proxy.<BASE_DOMAIN>`
   certificate covers every route. Access is a CIDR allow-list (default), basic auth (bcrypt) or public — an allow-list
   sees the proxy, not the visitor, when something in front hides client addresses (nginx), so pass the real IP
   through or use basic auth. `TargetGuard` is the SSRF boundary: loopback, link-local (cloud metadata), bare container
   names are always refused, `ignition.proxy.deny-cidrs` / `allow-cidrs` add more; a hostname target is checked when the
   route is saved but resolved again by Traefik per request (rebinding not caught). Verified on a real Traefik 3.5 (routing,
   allow-list 403, basic auth, https target, Host handling); the ACME order for the proxy wildcard is untested.
   Left: custom hostnames outside `<BASE_DOMAIN>` (needs an HTTP-01 resolver), routes owned by an org (ORGS-PLAN.md),
   the `corp` SSO access mode, targets reachable only through a node, non-HTTP routes.

**Potential requirements (recorded, not scoped or decided).** A corporate
deployment may need a single shared Forgejo or an external Git service
(GitLab, GitHub, Bitbucket) instead of one Forgejo per zone. See [POTENTIAL-REQUIREMENTS.md](POTENTIAL-REQUIREMENTS.md);
don't treat them as planned work until they are moved into this list or the
roadmap.
