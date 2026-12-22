# Managed database credentials for Ignition apps

**Status: proposal only, not started.**

**Goal:** an app asks for a database; Ignition creates it, rotates its credentials and removes it. The app never holds a private key.

## Recommendation: proxy first
- One PgBouncer per app deployment, on the app's private network. It connects to Postgres with a client certificate.
- The app gets a plain `DATABASE_URL` with a generated password, so any language works unchanged.
- Direct certificate mounts come later, if needed: key ownership and file format vary with each app's user and driver.

## Changes to your proposal
- No host bind mounts: nodes are driven over remote Docker. A short-lived helper container creates each key inside a named volume on the node; only the signing request leaves, and the signed certificate is copied back with `docker cp`.
- Keep the mount out of the team's `compose.yaml`; `AppComposeBuilder` adds it and still rejects team bind mounts.
- One managed Postgres per node, never Ignition's own database. CA keys stay on the controller.
- Release, dev and each PR preview get separate databases and roles. A rename keeps them.

## Certificate authentication to Postgres
- One CA per node, so a certificate is useless against another node. CA keys are stored encrypted with Ignition's secret key.
- Postgres accepts network logins only as `hostssl sameuser all all cert`: TLS, a certificate signed by that CA, and nothing else.
- The certificate's common name is the role name, and each role can open only the database of the same name.
- PgBouncer verifies the server with `verify-full`; Postgres's own certificate renews on the same schedule, then reloads.
- Ignition administers Postgres through `docker exec` on the local socket, so there is no admin password to store.
- Renewal does not re-check open connections: PgBouncer retires them on a set lifetime.
- Removal disables the login and ends sessions, which blocks an unexpired certificate; a revocation list covers a leaked key.
- A `move` issues new certificates from the new node's CA.

## Phases
1. **Database and CA:** managed Postgres on each node, its CA, `verify-full` TLS, and a metadata table with no private keys.
2. **Provisioning:** an app opts in with a label in `compose.yaml`; Ignition creates the database and role.
3. **Proxy:** inject PgBouncer and the connection settings at deploy.
4. **Rotation:** a scheduled job in `ignition-control` renews early, replaces the files, reloads PgBouncer and alerts on failure.
5. **Removal:** Delete disables the login and ends sessions; dropping the data is a separate, confirmed action.
6. **Console:** show expiry and last rotation, with a Rotate now button.
7. **Move:** stop the team's apps, dump each database, restore it on the new node, verify, then start. The old copy stays until verified.
- Today `move` rebuilds the zone empty; this carries app databases only, not Forgejo or other app volumes.

## Deferred
- A standalone credential manager or per-node agent: it leaves at least 3 days to recover from a control-plane outage or failed renewal.
- MySQL, Redis, API keys and SSH certificates.

## Decisions
- Decided: Postgres runs on each node, and `move` brings the data to the new node.
- Decided: certificates last 7 days and are renewed at day 4; a failed renewal retries and alerts.
- Decided: private keys are generated on the node and never leave it.

## To verify before building
- Postgres picks up a new server certificate and revocation list on reload.
- PgBouncer picks up new certificates on reload without dropping clients.
- A dump and restore between two nodes, through the controller, keeps ownership and permissions.
