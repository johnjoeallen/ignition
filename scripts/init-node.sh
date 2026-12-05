#!/usr/bin/env bash
# Prepare a host to be an Ignition node. Run ON THE NODE as the normal user
# that ignition-control will SSH in as (needs sudo only for the docker group
# and enabling the daemon).
#
#   scripts/init-node.sh [--user NAME | --self] [--pubkey "ssh-ed25519 AAAA… ignition"] [--core]
#
#   --user    service account to create (if missing) and set up: key-only login,
#             docker access, no sudo. Default: ign-mgr. Run this script as a
#             sudo-capable admin.
#   --self    skip the service account; set up the invoking user instead
#   --pubkey  append this controller public key to ~/.ssh/authorized_keys
#   --core    also start Traefik + Watchtower (templates/traefik-core-compose.yml);
#             needs BASE_DOMAIN, ACME_EMAIL, ACME_DNS_PROVIDER in the environment
#             and DNS creds in ./acme.env (see the header of that file)
#
# Idempotent: safe to re-run. Then register the node in the console with
# Docker host  ssh://<user>@<this-host>.
set -euo pipefail

PUBKEY="" CORE=0 NODEUSER="ign-mgr"
while [ $# -gt 0 ]; do
  case "$1" in
    --user)   NODEUSER="${2:?--user needs a name}"; shift 2 ;;
    --self)   NODEUSER=""; shift ;;
    --pubkey) PUBKEY="${2:?--pubkey needs a value}"; shift 2 ;;
    --core)   CORE=1; shift ;;
    -h|--help) sed -n '2,21p' "$0"; exit 0 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

ok()   { printf '  ok   %s\n' "$*"; }
step() { printf '\n== %s\n' "$*"; }
die()  { printf '  FAIL %s\n' "$*" >&2; exit 1; }

step "docker + compose plugin"
command -v docker >/dev/null || die "docker not installed (use Docker's apt repo: docker-ce + docker-compose-plugin)"
ok "$(docker --version)"
docker compose version >/dev/null 2>&1 || die "compose v2 plugin missing (docker-compose-plugin)"
ok "$(docker compose version)"

step "daemon enabled and running"
sudo systemctl enable --now docker
ok "docker service active"

if [ -n "$NODEUSER" ]; then
  step "service account $NODEUSER"
  if id "$NODEUSER" >/dev/null 2>&1; then ok "user exists"
  else sudo useradd --create-home --shell /bin/bash --comment "Ignition node manager" "$NODEUSER"
       sudo passwd -l "$NODEUSER" >/dev/null; ok "created (password login locked)"; fi
  sudo usermod -aG docker "$NODEUSER"; ok "in docker group (no sudo)"
  TARGET="$NODEUSER"
  D() { sudo -u "$NODEUSER" -H docker "$@"; }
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
  D() { docker "$@"; }
  AS() { "$@"; }
fi
D ps >/dev/null 2>&1 || die "'docker ps' fails as $TARGET"
ok "docker ps works as $TARGET"

step "controller SSH key"
if [ -n "$PUBKEY" ]; then
  AS bash -c 'mkdir -p ~/.ssh && chmod 700 ~/.ssh && touch ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys
              grep -qxF "$1" ~/.ssh/authorized_keys || echo "$1" >> ~/.ssh/authorized_keys' _ "$PUBKEY"
  ok "key authorized for $TARGET"
else
  echo "  skipped (no --pubkey); add the controller's key yourself or use ssh-copy-id"
fi

step "shared network + volumes (what the core stack and ignition-control expect)"
D network inspect traefik-public >/dev/null 2>&1 || D network create traefik-public >/dev/null
ok "network traefik-public"
for v in ignition-dynamic ignition-docker-config; do
  D volume inspect "$v" >/dev/null 2>&1 || D volume create "$v" >/dev/null
  ok "volume $v"
done

if [ "$CORE" = 1 ]; then
  step "core stack (Traefik + Watchtower)"
  : "${BASE_DOMAIN:?set BASE_DOMAIN}" "${ACME_EMAIL:?set ACME_EMAIL}" "${ACME_DNS_PROVIDER:?set ACME_DNS_PROVIDER}"
  ROOT="$(cd "$(dirname "$0")/.." && pwd)"
  AS env BASE_DOMAIN="$BASE_DOMAIN" ACME_EMAIL="$ACME_EMAIL" ACME_DNS_PROVIDER="$ACME_DNS_PROVIDER" \
    docker compose --project-directory "$ROOT" -f "$ROOT/templates/traefik-core-compose.yml" up -d
  ok "core stack up"
fi

step "done"
echo "  Register in the console: Docker host  ssh://$TARGET@$(hostname -f 2>/dev/null || hostname)"
