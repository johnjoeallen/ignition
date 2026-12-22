# Backup and restore

Ignition saves each team, and its own database, to a folder on another machine, and puts them back. Platform admins
do this on the **Backups** page. Restoring Ignition's own database is the one job done from the command line.

## The idea

- **Two kinds of backup.** A *team backup* holds everything that is the team's. A *platform backup* holds Ignition's own
  database. They are restored separately, by different means.
- **Whole files, taken while nothing is writing.** Volumes are copied with the containers using them stopped, so a
  database or a git repository is never caught half-written. That costs a short outage per app.
- **A backup counts only once it has been proved.** It is unpacked again and compared with the original. Anything
  unfinished or different is thrown away.
- **A restore can be undone.** What is about to be replaced is backed up first.
- **The folder is the record.** The list of backups is read from the files themselves, not from Ignition's database, so
  it survives losing Ignition.

## What is in a backup

| In a team backup | Notes |
|---|---|
| Git | repositories, issues, pull requests, accounts, the container registry and its images |
| App volumes | every named volume of the team's apps, including dev and preview deployments, and volumes of stopped or deleted apps still on the node |
| CI runner registration | |
| Credentials | the team's saved tokens and passwords, still encrypted |
| Compose files | the rendered file of each deployment |

| Not in it | What happens instead |
|---|---|
| CI build cache | refills on the next builds |
| Unnamed volumes | name the volume in `compose.yaml` if it matters |
| Files an app writes inside its container, outside a volume | lost on any redeploy anyway |
| Extended file attributes | not copied |
| Ignition's records of the team (apps, members, settings) | in the platform backup |

An app with no volumes has nothing of its own to back up: its code and images are in git's data.

A **platform backup** is a `pg_dump` of Ignition's database: nodes, teams, apps, users, roles, settings and the
encrypted secrets. It does not hold `IGN_SECRET_KEY` or `IGN_USER_SECRET_PEPPER`. **Keep copies of both somewhere
else.** Without the first, saved team credentials can't be read; without the second, members' git passwords and tokens
can't.

## Where backups go

A folder on either:

- **a machine reached over SSH** — any machine with `sh`, `gzip` and the usual Unix tools. No Docker, no Ignition.
- **a registered node** — reached through its Docker.

Choose a disk that is **not** in the machines the teams run on. The page warns if it looks as though it is.

### Setting up over SSH

1. On the backup machine, make the folder, owned by the user Ignition will connect as:
   `sudo install -d -o backup -m 700 /srv/ignition-backups`
2. Copy the public key shown on the Backups page into that user's `~/.ssh/authorized_keys`.
3. On the page, give `user@host` (or `user@host:port`) and the folder, and **Save**.

Saving connects and checks the folder, so mistakes show at once. The first connection records the machine's host key;
if it later changes, Ignition refuses to connect. The key is in the controller's work volume: a controller rebuilt
without that volume has a new key, to be added again.

### Setting up on a node

`sudo mkdir -p /srv/ignition-backups` on the node, then choose the node and folder on the page.

### Rules for both

- Ignition never creates the folder. A disk that isn't mounted is then an error, not a backup written to the wrong
  place. The folder is marked with `.ignition-backups`, and nothing is read or written without the mark.
- The folder is set to `700` and files to `600`, owned by the SSH user, or `root` on a node.
- **Backups are not encrypted.** Team backups hold code, data and app settings readable by anyone who can read the
  files. Protect the folder, and any copy of it, accordingly.
- Network shares: NFS with `root_squash` is likely to refuse a node backup, and SMB often ignores file modes. Neither
  has been tested.

## Taking backups

**Back up now** takes one team, Ignition's database, or everything. A **nightly** time, in the server's time zone as
shown on the page, backs up everything. One backup or restore runs at a time; the rest wait their turn.

For each team, Ignition:

1. Checks the folder, then waits for running CI jobs to finish (up to an hour).
2. Checks there is room: in the folder for all the data, and in Docker's storage for the largest volume.
3. Takes the team's lock. Deploys, moves, upgrades and other changes to the team are refused while it is held.
4. One app at a time: stops it, copies its volumes, starts it again. Git is stopped only while its own data is copied.
5. Releases the lock. Everything is running again.
6. Unpacks each copy into a scratch volume and compares names, owners, modes, links and file contents with the original.
7. Writes the manifest and gives the folder its final name. Only now does the backup exist.

The unpack in step 6 happens on the backup node, or, for an SSH machine, on the team's node, in which case the data
crosses the network twice.

**Retention:** nightly backups beyond the number to keep are deleted once a newer one has succeeded, per team. Manual
and before-restore backups stay until you delete them.

**Failures:** platform admins are emailed about nightly problems. If Ignition was down at the set time by more than two
hours, that night is skipped and mailed, rather than stopping teams in the middle of the day.

## Restoring a team

On a stored backup, choose **Restore…**, tick what to bring back, and type the team's name.

| You want | Tick |
|---|---|
| One app's data | that app's volume |
| Repositories and issues | *Git and container images* |
| Everything | all of them |

Ignition then:

1. Checks the archives can be read, and that the backup is not from a newer Forgejo than the team runs.
2. Stops what uses the chosen volumes.
3. Takes a **before-restore** backup of what those volumes hold now, and proves it.
4. Unpacks the chosen volumes and compares each with the backup.
5. For git, restores the credentials that belong with it, and checks git answers.
6. Starts what it stopped, and creates anything missing (below).

If something fails, or Ignition restarts partway, the data from before is put back and the team started again. After a
successful restore, anything newer than the backup is only in the before-restore copy.

A restore is refused while the team has an unconfirmed move.

### A node that lost a team

Tick everything. Ignition recreates the git and CI containers, then every app that was running:

- an app with no volumes comes back once git is restored;
- an app with volumes comes back once they are all there, so it never starts on an empty database;
- an app that won't start is named in the result, with the restored data kept — redeploy it.

**If the machine itself is gone**, replace it and keep the node's name: set up the new machine as a node (Docker,
its Traefik and the `traefik-public` network — see [Adding a node](adding-a-node.md)), then on **Nodes → edit** change
the old node's Docker address (and edge address) to the new machine. Then restore each of its teams, ticking
everything. A restore goes to the node the team belongs to, so it can't be pointed at a different node name.

### Limits

- The team must exist in Ignition. Restoring into a team that was destroyed and created again has not been tested.
- A restore brings back data, not Ignition's records. An app deleted since the backup is not recreated: deploy it again.
  Its volume keeps the same name, so it should be picked up (not tested).

## Restoring Ignition itself

There is no button: Ignition can't replace the database it is running on. Use `scripts/restore-ignition.sh` on the
controller.

First copy the dump from the backup machine:

```sh
scp backup@nas:/srv/ignition-backups/_platform/<date>-<kind>/ignition.dump .
```

**On a running controller** (to go back to an earlier state):

```sh
scripts/restore-ignition.sh ignition.dump
```

**On a new controller:** set the same `IGN_SECRET_KEY` and `IGN_USER_SECRET_PEPPER` as before, and the other settings
and secret files described in the README. Start only the database, restore, then start Ignition at the same version as
the backup or newer:

```sh
docker compose --project-directory . -f templates/ignition-control-compose.yml up -d postgres
scripts/restore-ignition.sh ignition.dump
docker compose --project-directory . -f templates/ignition-control-compose.yml up -d
```

The script reads the whole dump, loads it into a new database, and swaps it in only if all of it loaded. The previous
database is renamed and kept; the script prints how to go back to it, and how to delete it.

**Afterwards, check:**

- **Teams that moved since the backup.** The restored database puts them back on their old node. Check each team's node
  before doing anything to it, and restore from a backup taken after the move where you can.
- **The SSH key.** A new controller has a new one: add it to `ssh://` nodes and the backup machine.
- **Lost teams.** Restore each from the Backups page.
- The platform backup's own run may show as *failed: the control plane restarted*. It was still running when the dump
  was taken; the backup is fine.

The script has been tested against the real application on one machine. A full rebuild of a controller from nothing has
not been rehearsed; do that once before you depend on it.

## Backups and moving teams

Moving a team between nodes is not a backup: it keeps the old copy only until you confirm. The move dialog warns when
there is no backup from the last 24 hours.

## When something goes wrong

| What you see | Meaning and fix |
|---|---|
| `Permission denied (publickey…)` | the public key isn't in that user's `authorized_keys`, or the user is wrong |
| `can't cd to …` / `bind source path does not exist` | the folder doesn't exist on that machine |
| *there but not marked as one* | the disk or share isn't mounted. Mount it; if the folder is right, **Save** again |
| *not enough space* | free space in the folder, or in Docker's storage on the node named |
| *CI jobs were still running* | a job ran for over an hour; back up again later |
| **attention** state | the team couldn't be started again. Fix the cause shown, then **Try again** |

A failed backup leaves no backup behind and the team running. Folders named `.partial-…` are unfinished and can be
deleted when nothing is running.

## Folder layout

```
<folder>/
  .ignition-backups
  <team>/<yyyyMMdd-HHmmss>-<nightly|manual|before-restore>/     (time is UTC)
    manifest.json          contents, with a fingerprint of each volume
    private.json           encrypted credentials and compose files
    <volume>.tar.gz
  _platform/<yyyyMMdd-HHmmss>-<kind>/
    ignition.dump          pg_dump, custom format
    manifest.json
    private.json
```

You can copy the folder elsewhere with any tool. Every folder not starting with `.partial-` is complete.

## Not built

Encryption, off-site copying, backing an app up while it runs, teams restoring their own data, and restoring a team
onto a differently named node.
