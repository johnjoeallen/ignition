#!/usr/bin/env bash
# Open a psql session in the Ignition PostgreSQL container.
# Run from anywhere; arguments are passed through to psql.
set -euo pipefail

container=ignition-postgres
docker_args=(-i)

# Allocate a terminal for an interactive shell, but remain usable in pipes and
# scripts where stdin/stdout are not terminals.
if [ -t 0 ] && [ -t 1 ]; then
    docker_args+=(-t)
fi

exec docker exec "${docker_args[@]}" "$container" \
    psql -U ignition -d ignition "$@"
