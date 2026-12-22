# Backups

**Backups** in the console (platform admin) saves teams, and Ignition's own database, to a folder on one of the nodes,
and restores teams from there.

## Setting up

1. Make a folder on a registered node, on a disk that is **not** in the machine the teams run on (a mounted disk or
   network share is fine): `mkdir -p /srv/ignition-backups`. Ignition never creates it, so a disk that isn't mounted is
   an error rather than a backup in the wrong place.
2. On the Backups page choose the node and folder, and a time if you want nightly backups. The time is the server's.
3. Keep copies of `IGN_SECRET_KEY` and `IGN_USER_SECRET_PEPPER` somewhere else. Without them the saved credentials
   can't be read. They are deliberately not in the backups.

Backups are **not encrypted**, and hold the teams' code, data and app settings. Files are readable by root only. Copy the
folder elsewhere with whatever you already use; every folder not starting with `.partial-` is complete.

## What a team's backup is

Its Forgejo data (repos, issues, accounts, container images), its runner registration, every named app volume including
those of stopped or deleted apps, its encrypted credentials and its apps' compose files. Not the CI build cache, and not
unnamed volumes.

Ignition waits for CI jobs, then stops one app at a time while its volumes are read. Git is down while its own data is read.
Deploys are refused meanwhile. Each copy is then unpacked into a scratch volume and compared with the original; only then
does the backup count. The backup node needs room for that scratch volume in Docker's own storage.

Nightly backups beyond the number to keep are deleted once a newer one succeeds. Manual and before-restore ones are never
deleted by themselves. Problems at night are mailed to the platform admins. If Ignition was down at the set time by
more than two hours, that night is skipped, and mailed.

## Restoring a team

**Restore…** on a backup, tick what to restore, type the team's name. What is there now is backed up first
(`before-restore`). If the restore fails, or Ignition restarts during it, that is put back and the team started again.
Restoring git also restores the credentials that belong to it. Anything newer than the backup is only in the
`before-restore` copy afterwards.

If a node lost the team entirely, tick everything: Ignition recreates the containers too. The team must exist in
Ignition; a backup from a newer Forgejo than the team runs is refused.

## Restoring Ignition itself

On a new controller, with the same `IGN_SECRET_KEY` and `IGN_USER_SECRET_PEPPER`, start only PostgreSQL, load the dump into
the empty database, then start `ignition-control` at the same version or newer:

```sh
docker compose --project-directory . -f templates/ignition-control-compose.yml up -d postgres
docker exec -i ignition-postgres pg_restore -U ignition -d ignition --exit-on-error < _platform/<date>/ignition.dump
docker compose --project-directory . -f templates/ignition-control-compose.yml up -d
```

Then check each node's address on the Nodes page, and restore each lost team from its backup.
