#!/usr/bin/env bash
# Restore Ignition's OWN database from a backup's ignition.dump. Run on the controller.
# Teams are restored from the Backups page instead. See docs/backups.md.
#
#   scripts/restore-ignition.sh path/to/ignition.dump
#
# The dump is loaded into a new database beside the current one. Only when all of it has loaded are the two
# swapped, with ignition-control stopped; the old database is renamed and kept, never dropped.
#
#   --yes                     don't ask
#   IGN_POSTGRES_CONTAINER    default ignition-postgres
#   IGN_CONTROL_CONTAINER     default ignition-control
set -euo pipefail

pg=${IGN_POSTGRES_CONTAINER:-ignition-postgres}
ctl=${IGN_CONTROL_CONTAINER:-ignition-control}
yes=
dump=
for a in "$@"; do
  case $a in
    --yes) yes=1 ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    -*) echo "unknown option: $a" >&2; exit 2 ;;
    *) dump=$a ;;
  esac
done

die() { echo "restore-ignition: $*" >&2; exit 1; }
[ -n "$dump" ] || die "give the path to ignition.dump"
[ -r "$dump" ] || die "can't read $dump"
running() { [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = true ]; }
running "$pg" || die "$pg is not running. Start it first:
  docker compose --project-directory . -f templates/ignition-control-compose.yml up -d postgres"

user=$(docker exec "$pg" printenv POSTGRES_USER)
db=$(docker exec "$pg" printenv POSTGRES_DB)
stamp=$(date +%Y%m%d_%H%M%S)
new=${db}_restore_$stamp
old=${db}_before_$stamp
# statements run from the maintenance database: a database can't be renamed by its own sessions
admin() { docker exec "$pg" psql -v ON_ERROR_STOP=1 -q -At -U "$user" -d postgres -c "$1"; }

echo "Reading $dump ..."
docker exec -i "$pg" pg_restore -f /dev/null < "$dump" || die "the dump can't be read. Nothing was changed."

if [ -z "$yes" ]; then
  echo "This replaces Ignition's database ($db in $pg) with the dump. The current one is kept as $old."
  read -r -p "Type restore to go on: " answer
  [ "$answer" = restore ] || die "nothing was changed"
fi

stopped=
made=
finish() {
  code=$?
  [ -z "$made" ] || admin "drop database if exists \"$new\"" || true
  if [ -n "$stopped" ]; then docker start "$ctl" >/dev/null && echo "Started $ctl again." || echo "Start $ctl yourself." >&2; fi
  exit $code
}
trap finish EXIT

echo "Loading it into a new database ..."
admin "create database \"$new\""
made=1
docker exec -i "$pg" pg_restore -U "$user" -d "$new" --exit-on-error --no-owner < "$dump" \
  || die "loading failed. The current database was not touched."
[ "$(docker exec "$pg" psql -At -U "$user" -d "$new" -c "select to_regclass('public.zone') is not null")" = t ] \
  || die "this is not an Ignition database. The current one was not touched."

if running "$ctl"; then
  echo "Stopping $ctl ..."
  docker stop "$ctl" >/dev/null
  stopped=1
fi
echo "Swapping the databases ..."
admin "select pg_terminate_backend(pid) from pg_stat_activity where datname in ('$db','$new') and pid <> pg_backend_pid()" >/dev/null
# one transaction: either both renames happen or neither does
docker exec -i "$pg" psql -v ON_ERROR_STOP=1 -q -U "$user" -d postgres --single-transaction <<SQL
alter database "$db" rename to "$old";
alter database "$new" rename to "$db";
SQL
made=

cat <<MSG

Restored. The database from before is kept as $old.
  To go back:  docker stop $ctl
               docker exec $pg psql -U $user -d postgres -c 'alter database "$db" rename to "${db}_undone_$stamp"' -c 'alter database "$old" rename to "$db"'
               docker start $ctl
  Once you're happy, delete it:  docker exec $pg dropdb -U $user $old
MSG
docker inspect "$ctl" >/dev/null 2>&1 || echo "Now start Ignition: docker compose --project-directory . -f templates/ignition-control-compose.yml up -d"
