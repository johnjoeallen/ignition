# LAN-only apps — design proposal

Status: **proposal, not started.** The enforcement behaviour in "Spike results"
was tested on a real Traefik; nothing in Ignition is built.

## What this is

Some apps (an elastic token allocator, say) must be reachable **only from the
local network**, and must not be reachable from the internet. LAN users still
need real TLS, and the LAN names should follow the same hierarchy as the public
ones, so every app can also be opened locally.

## Decisions

1. **A second, real domain for the LAN names**, e.g. `dublinux.net` or
   `lan.classesarecode.net`, set as `ignition.lan.domain`. Not a `.lan` name:
   a public CA cannot issue for a name outside the public DNS root, and a
   private CA would need its root installed on every device (phones, docker
   daemons, runners).
2. **A wildcard record in that domain's public DNS pointing at the controller's
   LAN address** (`*.dublinux.net -> 192.168.x.x`). LAN clients resolve it with
   their normal DNS, so **no internal DNS changes**. A public record that
   points at a private address is harmless: nobody outside can reach it.
3. **Certificates through the same ACME DNS-01 flow as today**, as wildcards per
   zone (`*.apps.<slug>.<lan>`, `*.dev.<slug>.<lan>`, `*.<slug>.<lan>`), so no
   CA to run and individual hostnames stay out of certificate logs.
   **The LAN domain must sit in a DNS zone the ACME DNS login can edit.** Traefik's
   `le` resolver has one DNS provider login (`acme.env`), and Joker's credentials are
   per zone. A LAN domain in a different zone (e.g. `.org` when the login covers the
   `.net`) fails every order with `joker: 401: badauth`, and Traefik quietly serves its
   default certificate for the LAN names. Put the LAN domain under the same zone as
   `BASE_DOMAIN`'s credentials, but not under `BASE_DOMAIN` itself (a wildcard at
   `*.<BASE_DOMAIN>` would otherwise also match it).
4. **The block is at the controller's Traefik**, in two layers (see below).
5. **Each app has two ticks, Remote and Local/LAN** (at least one), not a set of named networks. (An earlier
   draft proposed named networks; this replaces it.)

## Chosen setup (iris)

- `IGN_LAN_DOMAIN=lan.classesarecode.net`, so the names are
  `<app>.apps.<slug>.lan.classesarecode.net` (and `.dev.`). It is in the same Joker zone as
  `BASE_DOMAIN` (`ignition.classesarecode.net`), so the existing credentials issue its
  certificates. (First tried `ignition.classesarecode.org`: a different zone, so `badauth`.)
- One wildcard record at Joker: `*.lan.classesarecode.net  A  10.0.0.1`. It matches
  every depth, so zones need no records of their own. Certificates use the existing
  `le` resolver (Joker DNS-01).
- `IGN_LAN_BIND_ADDR=10.0.0.1`, `IGN_LAN_PORT=443`: the core Traefik publishes the `lan`
  entrypoint there. Nothing else on iris listens on `10.0.0.1:443` (Apache is on `:80`).

## The hierarchy

For app `tokens` in zone `z`:

| host | who can reach it |
|---|---|
| `tokens.apps.z.<BASE_DOMAIN>` | anyone — **absent** for a LAN-only app (Remote unticked) |
| `tokens.apps.z.<LAN_DOMAIN>` | clients inside the LAN ranges only |
| `tokens.dev.z.<LAN_DOMAIN>`, `<repo>-pr-<n>.apps.z.<LAN_DOMAIN>` | same rule as the release host |

Every app gets the LAN host unless **Local/LAN** is unticked. An app set to
**LAN only** has no public host at all. A PR preview follows its source repo's setting, so a preview can't expose
what the release hides.

## What the real deployment looks like (surveyed on iris and spitfire)

- **iris** (controller) has several addresses: `lan0` `10.0.0.1/24` (the LAN
  gateway), `wg0` `10.44.0.11/24`, a tailnet address, and an upstream link. Its
  Traefik publishes **only `10.44.0.11:80/443`**; nothing in Traefik listens on the
  LAN address. Public traffic arrives from a WireGuard hub on a public host.
- **Every request in iris's Traefik access log comes from `10.44.0.1`**, the hub's
  tunnel address. So at the public listener the real client address is
  **not visible at all**: a LAN user and an internet user look identical there. A
  source check on that listener cannot tell them apart.
- **Apache** owns `10.0.0.1:80`, so a LAN listener on port 80 is not available;
  the LAN gets HTTPS only.
- **LAN DNS** is dnsmasq on `10.0.0.1` forwarding to `dnscrypt-proxy`; dnsmasq has
  no `stop-dns-rebind`, so a public wildcard record that points at `10.0.0.1`
  resolves on the LAN as it is (the upstream resolvers should be checked; see
  below). dnsmasq already serves a local `dublinux.lan` zone.
- **spitfire** (a node on the LAN, `10.0.0.138`) runs Traefik on plain `:80`,
  trusting forwarded headers only from `10.0.0.1/32` (iris). Zone traffic reaches it
  from iris's edge.
- **Certificates** come from Let's Encrypt with the `joker` DNS provider
  (`disablepropagationcheck`) for `*.ignition.classesarecode.net`.

## Where the block happens

Because the public listener cannot see the client, **the boundary is the
listener, not a source address.**

1. **A dedicated `lan` entrypoint on the controller, bound to the LAN address**
   (iris: `10.0.0.1:443`, mapped to a new container port, e.g. `8443`). LAN-host
   routers are attached to `entryPoints: ["lan"]` **only**. The public listener
   (`websecure`, reached through the hub) has no router for those hosts, so a
   request for `tokens.apps.z.<lan-domain>` through the internet path gets a 404,
   whatever `Host` it carries.
2. **No public router.** A LAN-only app has no router for its public name either.
3. **Defence in depth on the `lan` entrypoint:** an `ipAllowList` for the LAN
   ranges (`10.0.0.0/24`). On that listener the source address is the real LAN
   client, so the check is meaningful there. It is not applied on `websecure`.

The `lan` listener is reachable by whatever can route to `10.0.0.1:443`: LAN
devices, and a tailnet or WireGuard peer if its routes include the LAN subnet.
The host firewall is the outer layer.

For a node behind the edge (spitfire) the edge's `lan` router forwards to the
node's Traefik over the LAN link, as it does today for public hosts; the node
keeps trusting forwarded headers from the edge only.

**WireGuard peers.** `10.44.0.11` carries both the hub's internet traffic
(`10.44.0.1`) and any other peer. Peers can only be told apart from the internet
path if their traffic arrives from their own tunnel address and not the hub's.
That is unverified; if it doesn't hold, WireGuard-only apps need their own
listener (a second tunnel address or interface), the same mechanism as `lan`.

When a deployment does have a single address with the real client visible (no hub
in front), the source-address check below also works on the main listener.

## Spike results (real Traefik v3.5)

These show the source-address check, which is the defence-in-depth layer on the
`lan` entrypoint, and the whole control on a deployment where the client address
is visible. They do **not** apply to the `websecure` listener behind the
WireGuard hub, where every client appears as `10.44.0.1`.

Two networks: a "LAN" range allowed, an "outside" range not.

| request | result |
|---|---|
| LAN client, LAN host | 200 |
| outside client, LAN host | **403** |
| outside client, LAN host, forged `X-Forwarded-For` | **403** |
| outside client, LAN host, forged `X-Real-IP` and `Forwarded` | **403** |
| LAN client, public name of a LAN-only app | 404 |
| outside client, ordinary public app | 200 |
| outside client, unknown host | 404 |

Through an edge to a node (node trusts only the edge, `depth: 1`):

| request | result |
|---|---|
| LAN client | 200 |
| outside client | **403** |
| outside client, forged `X-Forwarded-For` (one or two entries) | **403** |

Not tested: a dedicated `lan` entrypoint on a second address (the deployment
design above). The survey shows the hub case directly: a source check on the
public listener cannot work there.

## Known limit

A node trusts anything on the edge-to-node network to set `X-Forwarded-For`.
Anything that can reach the node's Traefik directly on that link can forge a
LAN address. Nodes have no inbound and sit on a private link by design, so this
is the existing trust boundary, but it should be kept that way.

## What changes in Ignition

- **Controller compose (`templates/ignition-control-compose.yml`):** a `lan`
  entrypoint (`--entrypoints.lan.address=:8443`, TLS on) and a port mapping
  `${LAN_BIND_ADDRESS}:443:8443`; unset means no LAN listener and no LAN hosts.
- **Settings:** `ignition.lan.domain`, `ignition.lan.cidrs` (the allow-list on the
  `lan` entrypoint), and the certificate resolver name if the LAN domain's DNS
  host differs from the main one.
- **Migration (V21, or the next free number):** `app_config.lan_only boolean`
  (null = follow the default, false).
- **`AppComposeBuilder`:** the router rule becomes
  `Host(public) || Host(lan)` for an ordinary app and `Host(lan)` only for a
  LAN-only one. The LAN router is split from the public one so it can sit on
  `entryPoints: lan`, with `lan-only@file` on it. Changing the setting
  recreates the app's containers.
- **Edge config (`TraefikDynamicConfig`):** a `_lan.yml` with the `lan-only`
  middleware, and the per-zone LAN certificate domains and host match in each
  zone's edge snippet.
- **Wake path (`WakeService`):** a stopped LAN-only app must not be woken by an
  outside request, so the wake router enforces the same check.
- **Health probe (`AppHealthProbe`):** probes the LAN host for a LAN-only app.
  The controller must be inside the LAN ranges, or the probe treats a 403 as
  "answers", which it already does. Test that a LAN-only app is not shown as
  stopped and restarted.
- **Rename:** the LAN host changes with the name, like the public one.
- **App page:** a "Who can reach this app" card — Remote and Local/LAN checkboxes — showing
  both URLs, and the same on each preview.
- **README/docs:** the DNS record, the rebinding-protection note, and the WG
  routing note.

## What to document for operators

- **DNS rebinding protection:** LAN resolvers such as Pi-hole, dnsmasq with
  `stop-dns-rebind`, some routers and OpenDNS drop public names that answer with
  a private address. On iris dnsmasq has no such setting, but check that the
  upstream resolvers `dnscrypt-proxy` uses don't filter private answers
  (`dig +short x.dublinux.net @10.0.0.1`). If a resolver does, whitelist the
  domain (dnsmasq: `rebind-domain-ok=/dublinux.net/`).
- **DNS host:** the LAN domain's DNS needs API access for DNS-01. The same
  provider and account as the main domain means the same resolver. Otherwise add
  a second resolver, or a CNAME for `_acme-challenge` into the zone Traefik
  controls.
- **WireGuard clients** resolve the same public record and reach the LAN address
  through the tunnel, provided the tunnel routes the LAN subnet.
- **Machine clients** (CI, docker) keep using the public names, so nothing needs
  a private CA.

## Out of scope for the first release

- The console and each team's Forgejo on the LAN domain. Forgejo builds links
  from one root URL, so it needs its own handling.
- Named networks and per-path rules; combining this with the key login in
  `KEY-AUTH-DESIGN.md` (e.g. "LAN without a key, anyone else with one").
- Moving to a dedicated LAN entrypoint automatically.

## Testing

- Unit: the router-rule and label output for ordinary, LAN-only and preview
  apps; the edge snippet and `_lan.yml` output.
- A real run, as for the mirror: Postgres, the controller and a Traefik across
  two networks, repeating the spike's table against a deployed LAN-only app,
  including a stopped app and the health probe.
