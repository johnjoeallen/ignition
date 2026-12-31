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
| **HTTP** edge → node Traefik `:80` | user traffic to the zone's Forgejo and apps | the WireGuard link, an internal-only node Traefik (`--node-traefik`) and the node's **Edge address** set when you register it |

How a request reaches a zone on a node: the controller's Traefik (the edge) terminates
TLS — it holds every certificate — and, for a zone on a node that has an edge address,
proxies plain HTTP over the tunnel to `http://<edge address>:80`. The node's Traefik
(bound to its tunnel address only) matches the `Host` against container labels and
forwards to the container. The routers on such a node carry no TLS labels; `ignition-control`
writes the edge router and asks for the zone's wildcard certs
(`*.<slug>`, `*.apps.<slug>`, `*.dev.<slug>`) on the controller.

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
  --wg-peer-allowed 10.44.0.11/32 \
  --node-traefik
```

To update a node later (new Traefik or Watchtower version), pull and run it with no options:

```bash
git pull --ff-only && scripts/init-node.sh
```

It reuses the account, addresses and trusted controller of the node Traefik already there, and keeps the
authorised key. An option you give wins.

`--node-traefik` starts the node's internal-only Traefik and Watchtower
(`templates/traefik-node-compose.yml`), bound to the `--wg-address` IP on `:80`, trusting
`X-Forwarded-*` only from `--wg-peer-allowed` (the controller).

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
8. **Node Traefik** (with `--node-traefik`): the internal-only Traefik + Watchtower
   described above. `--core` is the older alternative that gives the node its *own*
   public TLS/ACME Traefik — only for a host that is its own edge, never for a node
   behind the controller.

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
**The controller's own containers need a rule too.** The edge Traefik is a container on
the controller; its traffic to the node leaves through `wg0`, which a default-drop
`forward` chain blocks — as with SSH over the LAN. Allow only the node's Traefik port:

```bash
sudo nft add rule inet filter forward iifname { "docker0", "br-*" } oifname "wg0" \
     ip daddr 10.44.0.12 tcp dport 80 accept
```

(and the same line, `add rule … \` form, in `/etc/nftables.d/20-forward-rules.nft`).
On the node, a default-drop input policy must allow `tcp/80` and `tcp/22` from `wg0`.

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
| Edge address | the node's tunnel address, `10.44.0.12` — **required for the controller's edge to route to this node's zones**. Blank = the node is its own edge (the local node). |

The node starts `active`. The scheduler places a new team on the active node with
the most free CPU; **pin** the node in the provision form to put a test team on
it first. **Drain** stops new placements while existing zones keep running.

## Upgrading a LAN node to WireGuard (no rebuild)

A node registered with a LAN **Edge address** and Docker host can move to a WireGuard
address without touching any zone, app or volume. A zone's labels are plain HTTP on the
node Traefik's `web` entrypoint either way; the address lives in only four places: the
node's **Edge address**, its **Docker host**, the node Traefik's bind/trust settings, and
the controller's firewall. Overlap the two paths, flip, then remove the old one — rolling
back is a one-field edit until the last step. The example moves `spitfire`
(LAN `10.0.0.138`) onto tunnel address `10.44.0.12`, with the controller `iris`
(LAN `10.0.0.1`, tunnel `10.44.0.11`).

**1. Add WireGuard next to the LAN path.** Re-run the script on the node with the WireGuard
options, binding **both** addresses and trusting **both** paths, so nothing changes yet:

```bash
scripts/init-node.sh --pubkey "ssh-ed25519 AAAA… ignition-control" --node-traefik \
  --wg-address 10.44.0.12/24 --wg-peer-pubkey "<controller wg public key>" \
  --wg-peer-allowed 10.44.0.11/32 \
  --bind-addr 10.0.0.138,10.44.0.12 --trusted-ip 10.0.0.1/32,10.44.0.11/32
```

The node Traefik is recreated with both addresses (a few seconds' blip if its bind set changed).
Then add the peer on the controller as printed — with `endpoint 10.0.0.138:51820`, so the tunnel
rides the LAN underneath for now — and check `sudo wg show` (a handshake) and `ping 10.44.0.12`.

**2. Open the tunnel path on the controller** (and the node's own input rules for `wg0`, if it
has a default-drop policy: `tcp/22` and `tcp/80` from `wg0`):

```bash
sudo nft add rule inet filter forward iifname { "docker0", "br-*" } oifname "wg0" ip daddr 10.44.0.12 tcp dport 22 accept
sudo nft add rule inet filter forward iifname { "docker0", "br-*" } oifname "wg0" ip daddr 10.44.0.12 tcp dport 80 accept
```

Check before flipping — both over the tunnel, from the controller:

```bash
docker exec ignition-control ssh ign-mgr@10.44.0.12 docker ps
docker exec ignition-control wget -q -S -O /dev/null http://10.44.0.12/     # a Traefik 404 = reachable
```

**3. Flip, in the console** (**Nodes →** the node → edit): set **Edge address** to `10.44.0.12`
and **Docker host** to `ssh://ign-mgr@10.44.0.12`, then save. Saving rewrites the edge route of
every zone on the node immediately. Verify a zone: `curl -sk https://git.<slug>.<base>/api/healthz`,
and watch the controller's log for Forgejo calls to `http://10.44.0.12:80`. To roll back, put the
two old values back.

**4. Remove the LAN path.** Re-run the script with only the tunnel address
(`--bind-addr 10.44.0.12 --trusted-ip 10.44.0.11/32` — the script deletes its extra-address override
so the old address stops being bound), then delete the old LAN nft rules on the controller and, if you
like, the stale `known_hosts` line for the LAN address in the controller's `/work/control/ssh/known_hosts`.

If the node later leaves the LAN, only the WireGuard endpoint changes (set it on the node with
`--wg-peer-endpoint` and a keepalive, or edit the peer's `Endpoint` on the controller) — the node's
identity is its tunnel address, and nothing in Ignition has to change.

## Current limits

Read these before putting real teams on a second node.

- **Set the Edge address *before* provisioning a zone on the node.** A zone's labels
  are rendered for the node as it is at the time: with an edge address they are plain
  HTTP on `web`; without, they request TLS on `websecure`. A zone provisioned before
  you set it (or on a node that has no Traefik yet) is unreachable until you set the
  address, start the node Traefik and re-provision / move the zone (`move` rebuilds the
  zone empty today). Deployed apps pick the right labels up on their next deploy.
- **A stopped app on a remote node shows a 404, not the wake page.** The edge route
  for a remote zone covers all of its `*.apps|dev` hosts and outranks the
  platform's wake catch-all, so a stopped app's name reaches the node's Traefik and
  gets its 404 instead of the "stopped / starting" page. Start it from the console.
- **The "updating" page covers a bad gateway, not the gap before it.** An app that is
  routed but not answering (starting after a deploy) shows it on any node. While a
  remote node has no container at all for the app, the visitor still gets the node's 404.
- **No SSO / visibility gate on the edge yet** — same as the local node (task 4).
- **`--core` is the old model**: per-node TLS/ACME. Don't use it on a node behind the
  controller.
- **No automatic WireGuard peering.** `ignition-control` doesn't add the node as
  a peer at registration — you do it in step 4.
- **`traefik-public` is one flat network** on the node, so an app container can
  reach other zones' Forgejo containers on that node by IP.
- **Moving a team takes it down** while its volumes are copied and compared. See below.

## Moving a team to another node

Take a [backup](backups.md) first; the check warns if there is none from the last 24 hours.

**Teams → Move…**, pick the node. Ignition first shows what it would copy and anything in the way; nothing changes
until you press **Move team**. Then it waits for running CI jobs, stops the team, copies git and every app volume,
compares every file, starts the team on the new node and checks it answers. You can close the progress panel at any time.

**To finish**, open the team's page. **Finish the move** checks, there and then, that nothing of the team is running on
the old node, that git and CI are running on the new one, and that git and each app answer. Look at the team yourself,
for as long as you like, then confirm.

- **If anything fails before the switch**, the team is started again on the old node, untouched.
- **After the move the old node still holds everything**, stopped. It stays stopped across a reboot, and the node can
  be powered off meanwhile.
- **Go back** (on the team's page, or in the move's panel) runs the old copy again. Anything pushed or saved since the move stays only in the
  copy on the new node, which is kept.
- **Confirm move** deletes the copy that isn't live, after you type the team's name. It can't be pressed while anything
  of the team runs on that node. An app that doesn't answer is shown but doesn't stop you. The node holding it must be on. The
  team can't be moved again, or that node removed, until you confirm.

Not copied: the CI build cache (it refills) and unnamed volumes (you're warned; name them in `compose.yaml`).

## Troubleshooting

| symptom | check |
|---|---|
| `docker ps` fails as `ign-mgr` | `id ign-mgr` shows `docker`? the daemon is running? |
| SSH from the container asks for a password / "Permission denied (publickey)" | the exact key line from the Nodes page is in `~ign-mgr/.ssh/authorized_keys`; mode 600; home dir not group/world-writable |
| "Host key verification failed" | a stale entry in the controller's `/work/control/ssh/known_hosts` (node rebuilt) — delete that line; first contact is otherwise trusted automatically |
| register works, deploys time out | `docker exec ignition-control docker -H ssh://… info` — compose pulls need outbound internet on the node |
| no WireGuard handshake | the UDP port is open in both directions; the public keys are swapped the right way round; `AllowedIPs` on each side match the other's tunnel address; clocks are sane |
| registered, zone created, but `https://git.<slug>…` is a 404 / 502 | node has an Edge address? `curl -s -o /dev/null -w '%{http_code}' -H 'Host: git.<slug>.<base>' http://<edge address>/api/healthz` from the controller **host** should be 200; from the edge container it needs the `wg0` forward rule; `ls state/control/dynamic/<slug>.yml` in the controller's work volume |
| ping works, SSH doesn't | `ss -ltn sport = :22` on the node; a default-drop firewall input rule for `wg0` |
| script stops after "added … to the docker group" | only with `--self`: log out and back in, re-run |

## Removing a node

**Drain** it, move or destroy its zones in the console, then **Remove** the node.
Afterwards delete its `[Peer]` from the controller's `wg0`
(`sudo wg set wg0 peer <NODE_PUBKEY> remove`, and the config file) and remove the
controller's key from `ign-mgr`'s `authorized_keys` — or delete the user
(`sudo userdel -r ign-mgr`).
