#!/usr/bin/env bash
# Prepare a host to be an Ignition node. Run ON THE NODE as a sudo-capable
# admin (not as the service account). Full walkthrough: docs/adding-a-node.md
#
#   scripts/init-node.sh --pubkey "<controller ssh public key>" [options]
#
# Run again with no options to update a node: the account, the node Traefik's addresses and the
# trusted controller come from the node Traefik already there, and the key is already authorised.
# An option given on the command line wins.
#
# Service account / SSH
#   --user NAME         service account to create and set up: key-only login,
#                       docker access, no sudo.            (default: ign-mgr)
#   --self              skip the service account; set up the invoking user
#   --pubkey KEY        Required the first time. The controller's SSH public key (Nodes page in the
#                       console) -> appended to the account's authorized_keys
#   --install           apt-install what is missing (docker-ce + compose plugin,
#                       openssh-server, wireguard-tools). Debian/Ubuntu only.
#
# WireGuard (--wg-address, --wg-peer-pubkey and --wg-peer-allowed enable it)
#   --wg-address CIDR   this node's tunnel address, e.g. 10.44.0.12/24
#   --wg-peer-pubkey K  the controller's WireGuard public key (wg show wg0 on it)
#   --wg-peer-allowed C what to send to the controller, e.g. 10.44.0.11/32
#   --wg-peer-endpoint HOST:PORT
#                       the controller's WireGuard endpoint, if THIS node should dial
#                       it (also enables keepalive). Omit when the controller dials
#                       the node; the node then listens on --wg-listen-port.
#   --wg-listen-port N  listen port on the node (default 51820 when no endpoint)
#   --wg-iface NAME     interface name (default wg0)
#
# Shared services
#   --node-traefik      start the node's INTERNAL-ONLY Traefik + Watchtower
#                       (templates/traefik-node-compose.yml): plain HTTP on :80,
#                       bound to --wg-address (or --bind-addr), no TLS/ACME. This is
#                       what the controller's edge proxies to. Trusts X-Forwarded-*
#                       from --wg-peer-allowed (or --trusted-ip) only.
#   --bind-addr IP[,IP] address(es) for the node Traefik's :80 (default: --wg-address;
#                       give your LAN address if there is no WireGuard link).
#                       Several are bound at once — use both the old and new address
#                       while moving a node from LAN to WireGuard (docs/adding-a-node.md)
#   --trusted-ip CIDR[,CIDR]
#                       the controller as this node sees it, e.g. 10.0.0.1/32
#                       (default: --wg-peer-allowed); list every path while migrating
#   --core              also start Traefik + Watchtower from
#                       templates/traefik-core-compose.yml. Needs BASE_DOMAIN,
#                       ACME_EMAIL, ACME_DNS_PROVIDER exported and DNS creds in
#                       ./acme.env. NOTE: that file still does per-node TLS/ACME —
#                       Only for a node that is its own public edge — NOT for a node
#                       behind the controller (use --node-traefik).
#
# Idempotent: safe to re-run. Existing users, keys and WireGuard configs are kept.
set -euo pipefail

NODEUSER="ign-mgr" USER_SET=0 PUBKEY="" CORE=0 INSTALL=0 NODE_TRAEFIK=0 BIND_ADDR="" TRUSTED_IP=""
WG_ADDR="" WG_PEER_PUB="" WG_PEER_ALLOWED="" WG_PEER_ENDPOINT="" WG_PORT="" WG_IF="wg0"
while [ $# -gt 0 ]; do
  case "$1" in
    --user)             NODEUSER="${2:?--user needs a name}"; USER_SET=1; shift 2 ;;
    --self)             NODEUSER=""; USER_SET=1; shift ;;
    --pubkey)           PUBKEY="${2:?--pubkey needs a value}"; shift 2 ;;
    --install)          INSTALL=1; shift ;;
    --core)             CORE=1; shift ;;
    --node-traefik)     NODE_TRAEFIK=1; shift ;;
    --bind-addr)        BIND_ADDR="${2:?}"; shift 2 ;;
    --trusted-ip)       TRUSTED_IP="${2:?}"; shift 2 ;;
    --wg-address)       WG_ADDR="${2:?}"; shift 2 ;;
    --wg-peer-pubkey)   WG_PEER_PUB="${2:?}"; shift 2 ;;
    --wg-peer-allowed)  WG_PEER_ALLOWED="${2:?}"; shift 2 ;;
    --wg-peer-endpoint) WG_PEER_ENDPOINT="${2:?}"; shift 2 ;;
    --wg-listen-port)   WG_PORT="${2:?}"; shift 2 ;;
    --wg-iface)         WG_IF="${2:?}"; shift 2 ;;
    -h|--help)          sed -n '2,51p' "$0"; exit 0 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

ok()   { printf '  ok   %s\n' "$*"; }
note() { printf '       %s\n' "$*"; }
step() { printf '\n== %s\n' "$*"; }
die()  { printf '  FAIL %s\n' "$*" >&2; exit 1; }

case "$PUBKEY" in
  ""|ssh-ed25519\ *|ssh-rsa\ *|ecdsa-sha2-*\ *|sk-*\ *) ;;
  *) die "--pubkey doesn't look like an SSH public key (expected 'ssh-ed25519 AAAA… comment')" ;;
esac

WG_WANTED=0
if [ -n "$WG_ADDR$WG_PEER_PUB$WG_PEER_ALLOWED" ]; then
  [ -n "$WG_ADDR" ] && [ -n "$WG_PEER_PUB" ] && [ -n "$WG_PEER_ALLOWED" ] \
    || die "WireGuard needs all of --wg-address, --wg-peer-pubkey and --wg-peer-allowed"
  WG_WANTED=1
fi

[ "$(id -u)" -ne 0 ] || die "run as a normal sudo-capable user, not root (the service account is created for you)"
sudo -n true 2>/dev/null || sudo -v || die "sudo is required"   # -v alone prompts when any sudoers entry needs a password

# ---------------------------------------------------------------- previous run
# The node Traefik started by an earlier run holds the settings it was given.
OLD=""
if [ "$CORE" = 0 ] && command -v docker >/dev/null; then
  OLD="$(sudo docker ps -aq --filter label=com.docker.compose.project=ignition-core \
           --filter label=com.docker.compose.service=traefik | head -1 || true)"
fi
OLD_DIR=""
[ -z "$OLD" ] || OLD_DIR="$(sudo docker inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$OLD")"
# only the node Traefik runs from <home>/ignition-node; a --core one is left alone
case "$OLD_DIR" in */ignition-node) NODE_TRAEFIK=1 ;; *) OLD="" ;; esac

if [ -n "$OLD" ] && [ "$USER_SET" = 0 ]; then
  owner="$(sudo stat -c %U "$OLD_DIR" 2>/dev/null || true)"
  [ -z "$owner" ] || [ "$owner" = root ] || NODEUSER="$owner"
  [ "$NODEUSER" != "$USER" ] || NODEUSER=""
fi

if [ "$NODE_TRAEFIK" = 1 ]; then
  [ -n "$BIND_ADDR" ] || BIND_ADDR="${WG_ADDR%%/*}"
  [ -n "$TRUSTED_IP" ] || TRUSTED_IP="$WG_PEER_ALLOWED"
  if [ -n "$OLD" ]; then
    [ -n "$BIND_ADDR" ] || BIND_ADDR="$(sudo docker inspect -f '{{range index .HostConfig.PortBindings "80/tcp"}}{{println .HostIp}}{{end}}' "$OLD" | grep . | paste -sd, - || true)"
    [ -n "$TRUSTED_IP" ] || TRUSTED_IP="$(sudo docker inspect -f '{{range .Args}}{{println .}}{{end}}' "$OLD" | sed -n 's/.*forwardedheaders\.trustedips=//Ip')"
  fi
  BIND_ADDR="${BIND_ADDR// /}"; TRUSTED_IP="${TRUSTED_IP// /}"
  [ -n "$BIND_ADDR" ] && [ -n "$TRUSTED_IP" ] \
    || die "--node-traefik needs an address to bind and a controller to trust: --wg-address/--wg-peer-allowed, or --bind-addr and --trusted-ip"
fi
[ "$NODE_TRAEFIK" = 0 ] || [ "$CORE" = 0 ] || die "--node-traefik and --core are alternatives (both define the ignition-core project)"

if [ -z "$PUBKEY" ]; then
  home="$(getent passwd "${NODEUSER:-$USER}" | cut -d: -f6 || true)"   # no such account yet on a first run
  [ -n "$home" ] && sudo test -s "$home/.ssh/authorized_keys" || die "--pubkey is required the first time: the controller's SSH public key (console -> Nodes)"
fi
[ -z "$OLD" ] || printf '  using the existing node settings: account %s, bind %s, trust %s\n' "${NODEUSER:-$USER}" "$BIND_ADDR" "$TRUSTED_IP"

APT=0; command -v apt-get >/dev/null && APT=1
pkg_install() {
  [ "$INSTALL" = 1 ] || die "missing: $* (re-run with --install, or install it yourself)"
  [ "$APT" = 1 ] || die "--install only supports apt (Debian/Ubuntu); install $* yourself"
  sudo apt-get update -qq
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y "$@"
}

install_docker() {
  [ "$INSTALL" = 1 ] || die "docker + compose plugin missing (re-run with --install, or install docker-ce and docker-compose-plugin)"
  [ "$APT" = 1 ] || die "--install only supports apt; install docker-ce + docker-compose-plugin yourself"
  . /etc/os-release
  case "${ID:-}" in
    debian|ubuntu) repo="$ID" ;;
    *) case "${ID_LIKE:-}" in
         *ubuntu*) repo=ubuntu ;;
         *debian*) repo=debian ;;
         *) die "unsupported distro ${ID:-?}; install docker-ce yourself" ;;
       esac ;;
  esac
  codename="${UBUNTU_CODENAME:-${VERSION_CODENAME:-}}"
  [ -n "$codename" ] || die "cannot work out the distro codename"
  sudo apt-get update -qq
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y ca-certificates curl
  sudo install -m 0755 -d /etc/apt/keyrings
  sudo curl -fsSL "https://download.docker.com/linux/$repo/gpg" -o /etc/apt/keyrings/docker.asc
  sudo chmod a+r /etc/apt/keyrings/docker.asc
  echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/$repo $codename stable" \
    | sudo tee /etc/apt/sources.list.d/docker.list >/dev/null
  sudo apt-get update -qq
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y \
    docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
}

# ---------------------------------------------------------------- docker
step "docker + compose plugin"
if ! command -v docker >/dev/null || ! docker compose version >/dev/null 2>&1; then
  install_docker
fi
ok "$(docker --version)"
ok "$(docker compose version)"

step "daemon enabled and running"
sudo systemctl enable --now docker
ok "docker service active"

# ---------------------------------------------------------------- sshd
step "ssh server (the controller connects with ssh://)"
if ! command -v sshd >/dev/null && [ ! -x /usr/sbin/sshd ]; then
  pkg_install openssh-server
fi
# the unit is ssh (Debian/Ubuntu) or sshd (RHEL); newer releases may be socket-activated
for u in ssh sshd ssh.socket; do
  if sudo systemctl enable --now "$u" >/dev/null 2>&1; then ok "sshd active ($u)"; break; fi
done
ss -ltn 2>/dev/null | grep -qE '[:.]22[[:space:]]' || note "warning: nothing listening on :22 (sshd on another port is fine if you register ssh://user@host:PORT)"

# ---------------------------------------------------------------- account
if [ -n "$NODEUSER" ]; then
  step "service account $NODEUSER"
  if id "$NODEUSER" >/dev/null 2>&1; then ok "user exists"
  else
    sudo useradd --create-home --shell /bin/bash --comment "Ignition node manager" "$NODEUSER"
    sudo passwd -l "$NODEUSER" >/dev/null
    ok "created (password login locked)"
  fi
  sudo usermod -aG docker "$NODEUSER"; ok "in docker group (no sudo)"
  TARGET="$NODEUSER"
  D()  { sudo -u "$NODEUSER" -H docker "$@"; }
  AS() { sudo -u "$NODEUSER" -H "$@"; }
else
  step "docker group for $USER"
  if ! id -nG "$USER" | tr ' ' '\n' | grep -qx docker; then
    sudo usermod -aG docker "$USER"
    echo "  added $USER to the docker group — log out and back in, then re-run this script" >&2
    exit 0
  fi
  ok "$USER is in the docker group"
  TARGET="$USER"
  D()  { docker "$@"; }
  AS() { "$@"; }
fi
D ps >/dev/null 2>&1 || die "'docker ps' fails as $TARGET"
ok "docker ps works as $TARGET"

step "controller SSH key"
if [ -z "$PUBKEY" ]; then
  ok "no --pubkey given: the keys already authorised for $TARGET are kept"
else
AS bash -c 'mkdir -p ~/.ssh && chmod 700 ~/.ssh && touch ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys
            grep -qxF "$1" ~/.ssh/authorized_keys || echo "$1" >> ~/.ssh/authorized_keys' _ "$PUBKEY"
ok "key authorized for $TARGET"
fi

step "shared network + volumes (what the core stack and ignition-control expect)"
D network inspect traefik-public >/dev/null 2>&1 || D network create traefik-public >/dev/null
ok "network traefik-public"
for v in ignition-dynamic ignition-docker-config; do
  D volume inspect "$v" >/dev/null 2>&1 || D volume create "$v" >/dev/null
  ok "volume $v"
done

# ---------------------------------------------------------------- wireguard
NODE_WG_PUB=""
if [ "$WG_WANTED" = 1 ]; then
  step "WireGuard ($WG_IF)"
  command -v wg >/dev/null || pkg_install wireguard-tools
  CONF="/etc/wireguard/$WG_IF.conf"
  sudo install -d -m 700 /etc/wireguard
  if sudo test -f "$CONF"; then
    ok "$CONF exists — left alone"
  else
    priv="$(wg genkey)"
    [ -n "$WG_PEER_ENDPOINT" ] || : "${WG_PORT:=51820}"
    {
      echo "[Interface]"
      echo "Address    = $WG_ADDR"
      echo "PrivateKey = $priv"
      [ -z "$WG_PORT" ] || echo "ListenPort = $WG_PORT"
      echo
      echo "[Peer]   # controller"
      echo "PublicKey  = $WG_PEER_PUB"
      echo "AllowedIPs = $WG_PEER_ALLOWED"
      if [ -n "$WG_PEER_ENDPOINT" ]; then
        echo "Endpoint   = $WG_PEER_ENDPOINT"
        echo "PersistentKeepalive = 25"
      fi
    } | sudo tee "$CONF" >/dev/null
    sudo chmod 600 "$CONF"
    ok "wrote $CONF"
  fi
  sudo systemctl enable "wg-quick@$WG_IF" >/dev/null 2>&1
  sudo systemctl is-active --quiet "wg-quick@$WG_IF" || sudo systemctl start "wg-quick@$WG_IF"
  ok "wg-quick@$WG_IF active"
  NODE_WG_PUB="$(sudo awk '/^PrivateKey/{print $3}' "$CONF" | wg pubkey)"
  ok "node WireGuard public key: $NODE_WG_PUB"
fi

# ---------------------------------------------------------------- core stack
if [ "$CORE" = 1 ]; then
  step "core stack (Traefik + Watchtower)"
  : "${BASE_DOMAIN:?set BASE_DOMAIN}" "${ACME_EMAIL:?set ACME_EMAIL}" "${ACME_DNS_PROVIDER:?set ACME_DNS_PROVIDER}"
  ROOT="$(cd "$(dirname "$0")/.." && pwd)"
  AS env BASE_DOMAIN="$BASE_DOMAIN" ACME_EMAIL="$ACME_EMAIL" ACME_DNS_PROVIDER="$ACME_DNS_PROVIDER" \
    docker compose --project-directory "$ROOT" -f "$ROOT/templates/traefik-core-compose.yml" up -d
  ok "core stack up"
fi

if [ "$NODE_TRAEFIK" = 1 ]; then
  step "node Traefik (internal-only, behind the controller's edge)"
  ROOT="$(cd "$(dirname "$0")/.." && pwd)"
  IFS=',' read -r -a binds <<< "$BIND_ADDR"
  first="${binds[0]}"
  # run from a copy in the service account's own home: it must not read the admin's
  # checkout (which can hold a .env with the controller's secrets)
  TH="$(getent passwd "$TARGET" | cut -d: -f6)"
  sudo install -d -o "$TARGET" -m 755 "$TH/ignition-node"
  sudo install -o "$TARGET" -m 644 "$ROOT/templates/traefik-node-compose.yml" "$TH/ignition-node/compose.yml"
  files=(-f "$TH/ignition-node/compose.yml")
  if [ "${#binds[@]}" -gt 1 ]; then
    # the compose file publishes the first address; extra addresses are appended by an override
    # (compose appends `ports:` lists across files)
    {
      echo "services:"; echo "  traefik:"; echo "    ports:"
      for extra in "${binds[@]:1}"; do echo "      - \"$extra:80:80\""; done
    } | sudo tee "$TH/ignition-node/compose.override.yml" >/dev/null
    sudo chown "$TARGET" "$TH/ignition-node/compose.override.yml"
    files+=(-f "$TH/ignition-node/compose.override.yml")
  else
    sudo rm -f "$TH/ignition-node/compose.override.yml"   # a stale override would keep an old address bound
  fi
  AS env NODE_BIND_ADDR="$first" EDGE_TRUSTED_IP="$TRUSTED_IP" \
    docker compose --project-directory "$TH/ignition-node" --env-file /dev/null "${files[@]}" up -d
  ok "Traefik listening on ${BIND_ADDR//,/:80, }:80 (trusts X-Forwarded-* from $TRUSTED_IP)"
fi

# ---------------------------------------------------------------- summary
step "done — next, on the controller"
HOSTREF="$(hostname -f 2>/dev/null || hostname)"
[ "$WG_WANTED" = 1 ] && HOSTREF="${WG_ADDR%%/*}"
if [ "$WG_WANTED" = 1 ]; then
  node_ip="${WG_ADDR%%/*}"
  note "1. add this node as a WireGuard peer:"
  if [ -n "$WG_PEER_ENDPOINT" ]; then
    note "     sudo wg set <iface> peer $NODE_WG_PUB allowed-ips $node_ip/32"
  else
    note "     sudo wg set <iface> peer $NODE_WG_PUB allowed-ips $node_ip/32 \\"
    note "          endpoint <this-node's-reachable-address>:${WG_PORT:-51820} persistent-keepalive 25"
  fi
  note "   and persist it in the controller's /etc/wireguard/<iface>.conf:"
  note "     [Peer]   # $HOSTREF"
  note "     PublicKey  = $NODE_WG_PUB"
  note "     AllowedIPs = $node_ip/32"
  [ -n "$WG_PEER_ENDPOINT" ] || note "     Endpoint   = <this-node's-reachable-address>:${WG_PORT:-51820}"
  note "   check:  sudo wg show   (a recent handshake)   &&   ping $node_ip"
fi
note "2. test SSH from the controller's container:"
note "     docker exec ignition-control ssh $TARGET@$HOSTREF docker ps"
note "3. register in the console (Nodes -> Register a node):"
note "     Docker host   ssh://$TARGET@$HOSTREF"
if [ "$NODE_TRAEFIK" = 1 ]; then
  note "     Edge address  ${BIND_ADDR%%,*}      (any one address this node binds; with several, pick the one"
  note "                   the controller should use now — you can change it later without re-provisioning)"
  note "4. let the controller's containers reach each address (nftables forward chain on the controller;"
  note "   <oif> is wg0 for a tunnel address, lan0 for a LAN address):"
  IFS=',' read -r -a _b <<< "$BIND_ADDR"
  for a in "${_b[@]}"; do
    note "     sudo nft add rule inet filter forward iifname { \"docker0\", \"br-*\" } oifname \"<oif>\" ip daddr $a tcp dport 80 accept"
  done
fi
