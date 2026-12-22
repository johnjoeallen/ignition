# Managed credentials for Ignition apps

**Status: proposal only, not started.**

**Goal:** an app asks for a database or service; Ignition creates the access, rotates its credentials and removes it. The app never holds a private key.

## PostgreSQL: proxy first
- One PgBouncer per app deployment, on the app's private network. It connects to Postgres with a client certificate.
- The app gets a plain `DATABASE_URL` with a generated password, so any language works unchanged.
- Direct certificate mounts come later, if needed: key ownership and file format vary with each app's user and driver.

## Common pattern
Every credential type follows the same shape:
- The app gets an endpoint and a local password on its private network; the real credential stays in a proxy beside it.
- Private keys are generated on the node by a short-lived helper container, inside a named volume. Only the signing request leaves.
- The team's `compose.yaml` never declares the mount; `AppComposeBuilder` adds it and still rejects team bind mounts.
- One CA per node; CA keys stay on the controller.
- Release, dev and each PR preview get separate accounts and data. A rename keeps them.
- A job in `ignition-control` rotates, alerts on failure, and records metadata but no app private keys.

PostgreSQL is the first type and the only one with decisions made. The later sections are outlines.

## Certificate authentication to Postgres
- One CA per node, so a certificate is useless against another node. CA keys are stored encrypted with Ignition's secret key.
- Postgres accepts network logins only as `hostssl sameuser all all cert`: TLS, a certificate signed by that CA, and nothing else.
- The certificate's common name is the role name, and each role can open only the database of the same name.
- PgBouncer verifies the server with `verify-full`; Postgres's own certificate renews on the same schedule, then reloads.
- Ignition administers Postgres through `docker exec` on the local socket, so there is no admin password to store.
- Renewal does not re-check open connections: PgBouncer retires them on a set lifetime.
- Removal disables the login and ends sessions, which blocks an unexpired certificate; a revocation list covers a leaked key.
- A `move` issues new certificates from the new node's CA.

## PostgreSQL phases
1. **Database and CA:** managed Postgres on each node, its CA, `verify-full` TLS, and a metadata table with no private keys.
2. **Provisioning:** an app opts in with a label in `compose.yaml`; Ignition creates the database and role.
3. **Proxy:** inject PgBouncer and the connection settings at deploy.
4. **Rotation:** a scheduled job in `ignition-control` renews early, replaces the files, reloads PgBouncer and alerts on failure.
5. **Removal:** Delete disables the login and ends sessions; dropping the data is a separate, confirmed action.
6. **Console:** show expiry and last rotation, with a Rotate now button.
7. **Move:** stop the team's apps, dump each database, restore it on the new node, verify, then start. The old copy stays until verified.
- `move` already carries git and app volumes; the node's shared Postgres is not one of them, so it needs this step.

## MySQL and MariaDB
- One managed server per node, a database and user per app deployment, and the user required to present a certificate with a given subject.
- A ProxySQL sidecar holds the certificate, since PgBouncer speaks only PostgreSQL.
- Rotation replaces the files and reloads TLS on both ends without a restart.
- `move` dumps and restores, as for PostgreSQL.

## Redis
- A Redis declared in an app's own `compose.yaml` stays as it is: private to that app, nothing to manage.
- For a managed Redis: one per node, TLS with client certificates, and an ACL user per app deployment limited to its own key prefix.
- A TLS sidecar holds the certificate. The ACL password rotates with no gap, because a user can have two passwords at once.
- Key prefixes need the app's cooperation; an app that cannot use one needs its own instance.

## HTTPS services with mutual TLS
- A sidecar proxy takes plain HTTP from the app and presents the client certificate to the service.
- The service's owner must trust the node's CA, or issue certificates from their own.

## API keys
- The organisation's key stays with a proxy that adds it to each request; the app holds only a revocable local token.
- This is the "credentialed proxy" of the services catalogue (likely next task 3 in `CLAUDE.md`), so build it once.
- Ignition cannot rotate a provider's key unless the provider has an API for it; otherwise it warns when one is due.

## SSH
- An SSH certificate authority signs keys valid for hours; hosts trust the authority instead of holding a list of keys.
- The app signs through an agent socket in a sidecar, so it never reads the private key.

## Object storage
- Temporary access credentials limited to the app's own bucket or prefix, from the store's token service.
- A signing proxy keeps them out of the app, so any client library works without refresh code.

## PostgreSQL decisions
- Decided: Postgres runs on each node, and `move` brings the data to the new node.
- Decided: certificates last 7 days and are renewed at day 4; a failed renewal retries and alerts.
- Decided: private keys are generated on the node and never leave it.

## To verify before building
- ProxySQL can present a client certificate per server and reload it without dropping clients.
- The chosen Redis version's ACL and TLS behaviour; whether it can tie a certificate to a user.
- The chosen object store offers temporary, prefix-limited credentials.
- Postgres picks up a new server certificate and revocation list on reload.
- PgBouncer picks up new certificates on reload without dropping clients.
- A dump and restore between two nodes, through the controller, keeps ownership and permissions.
