# Forgejo upgrade plan

Status: **built (0.122.0), not yet run against a real team.** Written 2026-12-10.
The "As built" section at the end lists where the code differs from the design.

## Decisions

- **LTS lines only.** Ignition never moves a team onto a non-LTS Forgejo release.
- **Never automatic.** A team changes version only when a platform admin clicks
  the button. Nothing upgrades on a control-plane restart or a compose re-render.
- **The button is on the platform admin's teams page**, and is enabled only
  when an upgrade is available for that team.
- **Ignition takes the backup and does the rollback.** It restores the backup
  itself if the upgrade fails. The admin does not run anything by hand.
- New teams start on the current LTS.

## Why

`ignition-control/src/main/resources/compose/zone-compose.yml.tmpl` hardcodes
the zone images:

- Forgejo `codeberg.org/forgejo/forgejo:11`
- runner `code.forgejo.org/forgejo/runner:13`

The README and `deploy-iris.md` repeat the same pins.

Forgejo v11 reached end of life on 16 July 2026 (last patch v11.0.16), so every
team on `:11` gets no security fixes.

**Confirmed bug on v11 (reproduced 2026-12-10):** `PATCH /api/v1/orgs/{org}` with
`{"visibility":"public"}` returns HTTP 200 but changes nothing on Forgejo 11.0.16,
so "Public git" could not make a team's org public. Forgejo 15.0.12 honours it.
Ignition works around it on v11 by setting `user.visibility` in the org's sqlite
database (`ZoneService.forceOrgVisibilityInDb`); that fallback can be removed
once every team is on 15.0.

## Which version

State of Forgejo on 2026-12-10, from forgejo.org:

| line | status |
|---|---|
| v11 | end of life since 16 July 2026 |
| **v15.0 (LTS)** | latest v15.0.12 (18 Nov 2026), supported until 15 July 2027 |
| v17.0 | newest (17.0.2), **not LTS**, supported only until 28 Jan 2027 |
| v19.0 (LTS) | scheduled 15 April 2027 |

Sources: <https://forgejo.org/releases/15.x/>, <https://forgejo.org/download/>,
<https://forgejo.org/2026-04-release-v15-0/>.

**Target today: `codeberg.org/forgejo/forgejo:15.0`.** The `15.0` tag follows
the latest `15.0.Y` patch automatically. The next LTS is v19 (April 2027);
adding it to the allowed list is how that upgrade is offered. Forgejo's own
guide says to jump to the newest release, but that is deliberately not followed
(see "LTS only").

No floating `latest` or `15` tag: their existence and behaviour were not
verified.

The runner stays at `:13`, recorded per team the same way as the server image,
and changes only by an explicit decision. The v15 docs still use runner 13 and
no server/runner compatibility table was found.

## Design

### 1. The image is pinned per team, in the database

Today every team renders the same image from the template, so any re-render
(the limits form, the git visibility form, `IGN_RECREATE_ZONES_ON_START`) would
silently upgrade a team. That has to stop before anything else.

- Migration: `zone.forgejo_image` and `zone.runner_image` (text, not null).
  Backfill existing rows with the images they run today
  (`codeberg.org/forgejo/forgejo:11`, `code.forgejo.org/forgejo/runner:13`).
- `ProvisioningService` sets them on a new zone from config.
- `RenderService.zoneCompose` passes `FORGEJO_IMAGE` / `RUNNER_IMAGE` from the
  zone row (add both to `ComposeTemplate.ZONE_VARS`; the template uses
  `${FORGEJO_IMAGE}` / `${RUNNER_IMAGE}`).
- The only code path that changes the column is a successful upgrade.

### 2. Config: what counts as an LTS target

- `ignition.forgejo.lts-lines`: ordered list of allowed LTS image refs, newest
  last. Today `codeberg.org/forgejo/forgejo:15.0`. The **target** is the last
  entry. New teams start on it.
- Validation: a team's image may only be set to an entry in this list, so a
  non-LTS tag cannot be reached from the UI or the API.
- Adding v19 later is a one-line config change plus a release.

### 3. "Upgrade available"

A team has an upgrade available when either:

- its running version (from `GET /api/v1/version`, cached) is on an older line
  than the target; or
- it is on the target line but behind its latest patch (the target tag
  resolves to a newer image than the one its container runs; checked with
  `docker pull` or a manifest lookup on the node).

If the version cannot be read (Forgejo down), the button is disabled with
"version unknown", not guessed.

### 4. The button

On the platform admin's teams page (`teams.html`, next to **Resources**):

- a **Git version** column showing the running version;
- an **Upgrade** button, **disabled unless an upgrade is available**, with a
  tooltip saying why (for example "running 11.0.16, target 15.0" or "up to
  date");
- a confirm dialog that says what will happen: git and CI for that team are
  unavailable for a few minutes, everyone is signed out once, a restore point
  is taken first and used automatically if anything fails.

Platform admin only. There is no "upgrade all": each team is a separate click,
which also staggers the load. One upgrade runs at a time across the platform.

### 5. The upgrade run (Ignition does all of it)

A persisted `forgejo_upgrade` row per attempt, so a control-plane restart
mid-upgrade is recoverable: zone, from image, to image, state, restore point,
started/finished, message.

States: `PRECHECK` → `BACKING_UP` → `UPGRADING` → `VERIFYING` → `DONE`, or
`ROLLING_BACK` → `ROLLED_BACK` / `ROLLBACK_FAILED`.

1. **Precheck.** Refuse if another upgrade or a provision/move/destroy of this
   team is running, if the target is not in `lts-lines`, or if the node lacks
   free space for the restore point (about the size of the Forgejo data volume).
   Pull the target image first, so a bad pull fails before anything is touched.
2. **Back up.** `forgejo manager flush-queues`, then stop `forgejo` and take a
   cold, exact copy of its data volume to a restore point
   (`docker run --rm -v zone-<slug>-forgejo-data:/data:ro -v <backup volume>:/backup … tar`).
   A volume copy is used because it restores byte for byte, including the
   database, repos, keys and `app.ini`. A `forgejo dump` is taken too, as
   Forgejo's own recommended backup, kept next to it.
3. **Upgrade.** Write the new image to the zone row, re-render the compose,
   `up -d forgejo`. Forgejo migrates its database on start.
4. **Verify.** Wait for the health check, then smoke-test with the bot token:
   `GET /api/v1/version` reports the target line, `GET /api/v1/user` works,
   the team's org is readable, and anonymous access matches the team's
   public/private setting. Any failure counts as a failed upgrade.
5. **Roll back on failure** (any step after the backup begins, a timeout, or a
   restart that finds a half-finished run): stop and remove the `forgejo`
   container, empty the data volume, restore the volume from the restore point,
   put the **old image back in the zone row**, re-render, `up -d`, wait
   healthy and re-verify. Forgejo cannot be downgraded in place, so restoring
   the copy is the only rollback. The run ends `ROLLED_BACK` with the reason
   shown in the console. If the rollback itself fails the run is
   `ROLLBACK_FAILED`: the team is flagged, the restore point is kept, and
   nothing else is attempted automatically.
6. **After success.** Mark `DONE`, keep the restore point for a grace period
   (default 7 days) so a problem found later can still be undone by a platform
   admin, then delete it. Keep only the latest restore point per team.

Apps are not affected: they run on the node outside the zone stack. Git, the
registry and CI for that team are down for the duration. A release or deploy
that is mid-flight will fail, so the precheck should warn if the team's runner
has a job running.

### 6. Other places that touch the compose

- `recreateZonesOnStart` and the limits / git visibility forms keep working;
  they now re-render with the team's stored image and so never change version.
- Move and destroy must refuse while an upgrade is running.

## Risks

- **Everyone is signed out.** v15 changed the default cookie names. Setting
  `COOKIE_REMEMBER_NAME` to `gitea_incredible` avoids it. Accepting a one-time
  sign-out is simpler.
- **Token behaviour changed in v15** (repository-scoped tokens, public-only
  tokens). This could affect the bot token and the personal access tokens we
  mint. The verify step covers the bot token; PATs need the canary.
- **Not verified.** The release notes for v12 to v15 could not be read (the
  Codeberg pages served an anti-bot page). Not confirmed against v15: the
  `FORGEJO__service__REQUIRE_SIGNIN_VIEW` env var, org visibility, the admin API
  calls we use (`PATCH /admin/users`, `POST /orgs`, repo create),
  `forgejo forgejo-cli actions register --secret` (documented for v15), and
  `/api/healthz`. Read the release notes directly before the canary.
- **Disk.** A restore point plus a dump roughly doubles the team's Forgejo
  storage on the node while it exists. The precheck must check free space.
- **A direct v11 to v15 jump** is supported by the docs, but still has to be
  proven on a copy of a real team's volume before the button ships.

## Implementation order

1. Per-team image columns + template variables + backfill (changes nothing yet;
   new teams get the current LTS). Release on its own.
2. Restore-point backup and restore as a service with tests, using a fake
   `DockerCli`: backup, restore and a forced failure at each step.
3. The upgrade state machine, the `forgejo_upgrade` table, recovery on restart,
   the version lookup and the "upgrade available" rule.
4. The teams-page column, button and confirm dialog.
5. Canary on one real team: upgrade, then create app, release, deploy, PR
   preview and a `git push` with a personal access token. Also force a
   failure on a copy and confirm the rollback.
6. Update the pins in `README.md` and `deploy-iris.md`, and add an upgrade note
   under `docs/`.

## As built

Code: `net.dublinux.ignition.upgrade` (`ForgejoUpgradeService`, `ForgejoUpgrade`,
`ForgejoUpgradeRepository`), migration `V16__forgejo_images_and_upgrades.sql`,
`Zone.forgejoImage()/runnerImage()`, the teams page (`teams.html`) and
`PlatformConsoleController` (`POST /teams/{slug}/git-upgrade`,
`GET /teams/{slug}/git-version`). Config: `ignition.forgejo.lts-lines`,
`runner-image`, `restore-point-days`.

Verified:

- Unit tests drive the whole state machine with a fake Docker: success, and a
  forced failure at the pull, the free-space check, the backup, the start, the
  version check and the admin-API check; a rollback that itself fails; recovery
  after a restart.
- The real backup / restore shell commands and a real **v11.0.16 → 15.0.12**
  migration were run against Forgejo containers on a scratch volume: repos and
  the admin token survived the upgrade, and restoring the copy brought v11 back
  with a repo created after the upgrade gone.
- The migration chain V1–V16 applies cleanly to an empty Postgres.

Where it differs from the design above:

- **No `forgejo dump`.** The restore point is the cold volume copy only. It
  restores byte for byte, which a dump does not, and a dump would double the
  disk use. Forgejo's own advice to take a dump is not followed.
- **"Upgrade available" covers a newer LTS line and a newer patch.** A newer
  line is decided from the team's pinned image against the newest entry in
  `lts-lines`. A newer patch (`15.0.12` → `15.0.13`, same `15.0` tag) is found
  by a background check (every 6 hours, and on the **Check for git updates**
  button): it pulls each LTS tag once per node and compares the image behind it
  with the image each team's Forgejo container runs. The result is cached, so
  the teams page makes no Docker or registry call. A patch upgrade runs the same
  backup / upgrade / verify / rollback. Because the tag has moved by then, the
  run records the exact previous image id first, and a rollback re-tags that id
  and starts without pulling.
- **Progress panel.** Clicking **Upgrade git** (after the confirm) opens a
  modal that lists every step and updates once a second: pulling the image,
  waiting for CI jobs (with how many are running), checking free space, stopping
  git and CI, snapshotting the volume, starting the new version, waiting for
  health, verifying. Each shows pending / running / done / failed / skipped with
  a detail line. If the run fails, the failed step is marked and the rollback
  steps (restore the snapshot, start the previous version, check it works) are
  appended. **Cancel upgrade** shows while it waits for jobs. **OK** is enabled
  only when the run has finished, and records that the result was seen
  (`forgejo_upgrade.acknowledged`); until then the teams page reopens the panel
  on load, so a result is never missed. Steps are persisted
  (`forgejo_upgrade_step`), so the panel survives a reload or restart. The
  teams table keeps a **Progress** button for an active or unseen run.
- **Running CI jobs.** The upgrade does not interrupt them: it waits. A run
  first sits in `WAITING_FOR_JOBS` until the team's Docker-in-Docker sandbox
  (where every CI step runs, and nothing else) has had no running containers
  for 3 polls in a row (10 s apart), checks again under the platform lock, and
  only then stops git. It gives up after `ignition.forgejo.idle-wait` (default
  30 minutes) and changes nothing, and can be cancelled while it waits. Several
  teams may wait at once; only one runs its backup/upgrade/verify at a time.
  New jobs are **not** blocked while it waits (Forgejo has no way to pause the
  runner without killing a running job), and a job that is only *queued* (no
  container yet) is invisible to the check, so a job that starts in the gap, or
  was queued, is cancelled when git stops. The settle window keeps that gap
  small.
- **The version column** shows the pinned tag at once and swaps in the live
  `GET /api/v1/version` result from the browser, so the page never waits on 80
  Forgejos.
- **The runner image is pinned per team** (`zone.runner_image`) but nothing
  upgrades it yet; it stays at `:13`.
- **Not done:** a manual "restore the last restore point" action for a problem
  found after a successful upgrade. The restore volume is kept for
  `restore-point-days` (default 7) so an operator can do it by hand
  (`docker run … tar -xpf /restore/data.tar`), but there is no button.
- `ZoneService.forceOrgVisibilityInDb` (the Forgejo 11 org-visibility
  workaround) can be removed once no team is on v11.

## Found by testing 15.0: reserved secret names

Run against a real 15.0 (and 11) with a real runner: **Forgejo 15 refuses to store a repo secret named
`FORGEJO_TOKEN`** (HTTP 400 "invalid secret name"; the same rule as `GITEA_` / `GITHUB_`; 11 accepted it). A secret
stored before the upgrade survives it, is still listed, and is still passed to jobs (push and pull_request events) —
but it can't be re-set. Ignition seeded its CI registry token under that name, so repos seeded after an upgrade had no
token, fell back to `github.token`, and `docker push` failed with `unauthorized: reqPackageAccess`. The seeded secret is
now `IGNITION_FORGE_TOKEN` (see `CLAUDE.md`); the zone-wide **Refresh workflows** repairs the rest. Also verified on
15.0: the automatic Actions token still cannot start a package upload (401), and the bot's token still can (202).
