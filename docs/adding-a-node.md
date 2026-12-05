# Adding a node

A **node** is a host that runs team stacks (zones) and their apps. The
controller (`ignition-control`) drives the node's Docker daemon over SSH, and —
in the target design — reaches its containers over a private WireGuard link.
This page takes a bare Linux box to a registered node.

`scripts/init-node.sh` does the host work; this page explains what it does, what
you do on the controller, and what is not built yet.

## What you end up with

```
 controller (iris)                                  node (e.g. spitfire)
 ┌─────────────────────────┐   WireGuard 10.44.0.0/24   ┌──────────────────────────┐
 │ ignition-control        │◄──────────────────────────►│ wg0  10.44.0.12         │
 │   key: <work>/control/  │   SSH :22   (docker -H …)  │ sshd                     │
 │        ssh/id_ed25519   │ ─────────────────────────► │ user ign-mgr  (docker    │
 │ wg0   10.44.0.11        │                            │   group, no sudo)        │
 └─────────────────────────┘                            │ Docker + compose plugin  │
                                                        │ traefik-public network   │
                                                        │ zone-<slug> / app-… stacks│
                                                        └──────────────────────────┘
```

Two independent paths, both over the tunnel:

| path | used for | needs |
|---|---|---|
| **SSH** `ssh://ign-mgr@<node>` | provisioning, deploys, stop/start — every `docker` / `docker compose` command | sshd, the controller's SSH key authorized, Docker access |
| **HTTP** edge → node Traefik `:80` | user traffic to the zone's Forgejo and apps | the WireGuard link and an internal-only node Traefik (**not built yet** — see [Current limits](#current-limits)) |

## Prerequisites

- A Linux host, systemd, a normal user with `sudo`. The script's `--install`
  option supports Debian/Ubuntu (apt); elsewhere install Docker Engine
  (`docker-ce` + `docker-compose-plugin`), `openssh-server` and `wireguard-tools`
  yourself.
- A way for the controller and node to reach each other: a LAN, an existing
  tunnel, or a public address on one side (see [Choosing the link](#choosing-the-link)).
- On the controller: root/sudo, to add a WireGuard peer.
- The controller running a build that generates its SSH key
  (`NodeSshKey`) — its public key appears on the console's **Nodes** page.

## 1. Get the controller's two public keys

**SSH key** — in the console, sign in as a platform admin and open **Nodes**
(or **Register a node**). The *Controller SSH public key* box shows a line like
`ssh-ed25519 AAAA… ignition-control`. It is generated on first start under the
controller's work volume and kept; copy it.

**WireGuard key** — on the controller host:

```bash
sudo wg show wg0 public-key
sudo wg show wg0 listen-port          # only matters if the node must dial in
```

## 2. Choosing the link

Pick a node tunnel address in the existing tunnel network (e.g. `10.44.0.12/24`)
and decide who dials whom:

| situation | who dials | node setting | controller setting |
|---|---|---|---|
| Controller can reach the node (same LAN, or node has a reachable address) | controller | node listens (`--wg-listen-port`, default 51820) | peer gets `endpoint <node-addr>:51820` |
| Node is behind NAT and the controller has a reachable address/port | node | `--wg-peer-endpoint <controller>:<port>` | peer needs no endpoint; set a fixed `ListenPort` on the controller |

Two things worth knowing about the controller's `wg0`:

- If it currently only *dials out* to a hub (as `iris` does to `hetzner`), it
  has a random listen port. Dial-from-the-node needs a fixed `ListenPort` there
  and a firewall rule for it; dial-from-the-controller needs nothing new.
- The node's `AllowedIPs` for the controller must be the controller's tunnel
  address alone (e.g. `10.44.0.11/32`). Do not give the node `10.44.0.0/24` —
  that would send hub traffic (`10.44.0.1`) to the controller. On the controller
  the node is a `/32`; WireGuard picks the most specific route, so this coexists
  with a `/24` toward a hub.

## 3. Run the script on the node

Copy or clone the repo to the node, then as your sudo user. `--pubkey` is
required — the script refuses to run without the controller's SSH public key.

```bash
scripts/init-node.sh --install \
  --pubkey "ssh-ed25519 AAAA… ignition-control" \
  --wg-address 10.44.0.12/24 \
  --wg-peer-pubkey "<controller wireguard public key>" \
  --wg-peer-allowed 10.44.0.11/32
```

Add `--wg-peer-endpoint host:port` if the node should dial the controller.
Omit all `--wg-*` options if the link already exists (LAN, Tailscale, an existing
WireGuard).

What it does, in order — each step is skipped if already done:

1. **Docker + compose plugin.** Checks both. With `--install`, adds Docker's apt
   repo and installs `docker-ce` and `docker-compose-plugin`.
2. **Daemon.** `systemctl enable --now docker`.
3. **sshd.** Makes sure an SSH server is installed (with `--install`) and running.
4. **Service account.** Creates `ign-mgr` (home, locked password, no sudo), adds
   it to the `docker` group. Use `--user NAME` for another name, or `--self` to
   use the invoking user.
5. **SSH key.** Appends the controller's public key to
   `~ign-mgr/.ssh/authorized_keys` (mode 600, dir 700).
6. **Shared Docker objects.** The `traefik-public` network and the
   `ignition-dynamic` and `ignition-docker-config` volumes — the names
   `ignition-control` and the core stack expect.
7. **WireGuard** (when `--wg-*` are given). Installs `wireguard-tools` (with
   `--install`), generates a key pair, writes `/etc/wireguard/wg0.conf` (mode
   600) with the controller as the only peer, enables `wg-quick@wg0`. An existing
   config is never overwritten.
8. **Core stack** (only with `--core`; read [Current limits](#current-limits)).

It finishes by printing the node's WireGuard public key and the exact commands
to run on the controller.

!!! warning "docker group = root"
    Membership in the `docker` group is effectively root on the node. `ign-mgr`
    has no sudo, but anyone holding the controller's SSH key can get root through
    Docker. Keep that key private, and keep the node itself out of reach of the
    teams — they must never get an account on it.

## 4. Finish the WireGuard link on the controller

Use the script's printed commands. For a controller that dials the node:

```bash
# live
sudo wg set wg0 peer <NODE_PUBKEY> allowed-ips 10.44.0.12/32 \
     endpoint <node-address>:51820 persistent-keepalive 25

# persist in /etc/wireguard/wg0.conf
[Peer]   # spitfire
PublicKey  = <NODE_PUBKEY>
AllowedIPs = 10.44.0.12/32
Endpoint   = <node-address>:51820
PersistentKeepalive = 25
```

Firewall — the controller and node each need the UDP port open toward the other
(node: its listen port if the controller dials it; controller: its listen port if
the node dials it). A default-drop `forward` chain also needs
`iifname "wg0" oifname { "docker0", "br-*" } accept` for traffic that arrives
through the tunnel **to containers** on that host (this is what broke
`hetzner → iris` in [`deploy-iris.md`](https://github.com/johnjoeallen/ignition/blob/main/deploy-iris.md#6-firewall--allow-the-inbound-tunnel-iris-specific)).
The node needs the same rule once the edge starts proxying to its Traefik.

Verify from the controller:

```bash
sudo wg show                 # latest handshake: a few seconds ago, on the node's peer
ping -c3 10.44.0.12
```

## 5. Verify SSH, then register

From the controller's **container** — this is the path that matters, because it
uses the controller's generated key and trust-on-first-use host keys:

```bash
docker exec ignition-control ssh ign-mgr@10.44.0.12 docker ps
docker exec ignition-control docker -H ssh://ign-mgr@10.44.0.12 compose version
```

Both must succeed without a prompt. Then in the console: **Nodes → Register a
node**:

| field | value |
|---|---|
| Name | `spitfire` |
| Docker host | `ssh://ign-mgr@10.44.0.12` |
| CPUs / Mem (GB) | the capacity the scheduler should count |
| Labels | optional, comma-separated |

The node starts `active`. The scheduler places a new team on the active node with
the most free CPU; **pin** the node in the provision form to put a test team on
it first. **Drain** stops new placements while existing zones keep running.

## Current limits

Read these before putting real teams on a second node.

- **Traffic routing to a remote node is not built.** Registration, provisioning,
  deploys and the whole SSH path work. What does not exist yet is the controller's
  edge proxying `git.<slug>.…` / `<app>.apps.<slug>.…` to the node over
  WireGuard (CLAUDE.md, task 4). Today every `*.<BASE_DOMAIN>` name reaches
  the one host whose Traefik terminates TLS, and the SNI proxy in front of it
  (`hetzner` → `iris`) only knows that host. A zone placed on a second node comes
  up healthy but is not reachable by its hostnames until the edge work lands.
  Until then, keep teams on the controller's own node, and use a second node for
  capacity tests you drive through the console.
- **`--core` is the old model.** `templates/traefik-core-compose.yml` still
  runs the node's Traefik with its own ACME/TLS on `:80`/`:443`. In the target
  design it is internal-only, `:80`, no TLS. Don't start it on a node you have
  not given a public name and DNS-01 credentials; skip `--core` and add the
  internal-only Traefik when task 4 lands. (The script still creates the
  `traefik-public` network and volumes it will need.)
- **No automatic WireGuard peering.** `ignition-control` doesn't add the node as
  a peer at registration — you do it in step 4.
- **`traefik-public` is one flat network** on the node, so an app container can
  reach other zones' Forgejo containers on that node by IP.
- **`move` rebuilds the zone empty** — the Forgejo data volume doesn't follow it
  to another node.

## Troubleshooting

| symptom | check |
|---|---|
| `docker ps` fails as `ign-mgr` | `id ign-mgr` shows `docker`? the daemon is running? |
| SSH from the container asks for a password / "Permission denied (publickey)" | the exact key line from the Nodes page is in `~ign-mgr/.ssh/authorized_keys`; mode 600; home dir not group/world-writable |
| "Host key verification failed" | a stale entry in the controller's `/work/control/ssh/known_hosts` (node rebuilt) — delete that line; first contact is otherwise trusted automatically |
| register works, deploys time out | `docker exec ignition-control docker -H ssh://… info` — compose pulls need outbound internet on the node |
| no WireGuard handshake | the UDP port is open in both directions; the public keys are swapped the right way round; `AllowedIPs` on each side match the other's tunnel address; clocks are sane |
| ping works, SSH doesn't | `ss -ltn sport = :22` on the node; a default-drop firewall input rule for `wg0` |
| script stops after "added … to the docker group" | only with `--self`: log out and back in, re-run |

## Removing a node

**Drain** it, move or destroy its zones in the console, then **Remove** the node.
Afterwards delete its `[Peer]` from the controller's `wg0`
(`sudo wg set wg0 peer <NODE_PUBKEY> remove`, and the config file) and remove the
controller's key from `ign-mgr`'s `authorized_keys` — or delete the user
(`sudo userdel -r ign-mgr`).
