# Release flow: `develop` → `main` with SNAPSHOT versions

Status: **proposal — not started**. No code changes in this doc.

## Why

Today an app repo has one long-lived branch. Every issue branch and PR targets
`main` (`ZoneService` hardcodes `"main"` in about ten places), **Deploy from
main** builds `main` HEAD for the `dev` host, and a release is just
`ReleaseService.cut` creating the next `vX.Y.Z` tag on `main` through the
Forgejo API. That has three problems:

- **`main` is both "integration" and "released".** Unreleased work sits on the
  same branch the tag is cut from, so a release ships whatever happens to be
  there, and a hotfix has nowhere to come from.
- **The version is nowhere in the repo.** It exists only as a tag, so a build
  of `main` can't say what it is, and `dev` builds have no version at all
  beyond `:main-<sha>`.
- **The release is one unreviewable API call** (tag and done). Nothing records
  *what* went out, and nothing stops two people cutting at once.

The ask: **all merges go to `develop`; a release is a PR `develop` → `main`
that carries the version change; `main` then only ever moves by release; the
`dev` channel deploys from `develop`.**

## The model

Two long-lived branches, both protected (no direct push, PRs only — the
existing `branch_protections/main` call, applied to both):

| branch | holds | moves by | deploys to |
|---|---|---|---|
| `develop` | the next release in progress; version is always `X.Y.Z-SNAPSHOT` | issue/PR merges, and the post-release back-merge | `<app>.dev.<slug>.<BASE_DOMAIN>` (**Deploy from develop**) |
| `main` | released code only; version is always a release `X.Y.Z` | the release PR, nothing else | tagged `vX.Y.Z` → `<app>.apps.<slug>.<BASE_DOMAIN>` |

Issue branches (`<n>-<slug>`) are cut from `develop`, and their PRs target
`develop`. The per-issue **PR** and **merge** buttons work as they do now, with
a different base.

## The release, step by step

The three console **Release** buttons (major / minor / fix, plus `bump=auto`
for API callers) stay. The admin still picks the bump and never types a version.

Let `last` be the latest `vX.Y.Z` tag (none → `0.0.0`), `R = bump(last, kind)`
(first release `0.1.0`, or `1.0.0` for major — the existing rule), and
`N = R` with its patch + 1, as `-SNAPSHOT`.

1. **Preflight.** `develop` must have commits `main` lacks (`compare main...develop`),
   no other release run may be in flight for the repo, and `develop`'s version
   file must be a `-SNAPSHOT`. Record `develop`'s head SHA in the run.
2. **Set the release version on `develop`.** The bot commits the version file
   change `…-SNAPSHOT` → `R` on `develop` (bot is on the push whitelist; this is
   the one direct commit the platform makes to `develop`).
3. **Open the PR `develop` → `main`**, titled `Release vR`, body listing the PRs
   and commits it carries (the data `pending()` already computes).
4. **Merge it** with a **merge commit** — never squash or rebase, or `develop`
   and `main` diverge and every back-merge conflicts. Merging is either the bot
   straight away or a human on the Forgejo PR, per a per-zone setting (see
   [Open questions](#open-questions)). If `develop`'s head is no longer the SHA
   recorded in step 1, abort: the PR would ship commits the admin never saw.
5. **Tag** `vR` on the resulting `main` commit. The existing tag-triggered
   `deploy.yml` builds `:<sha>` + `:vR` and `POST /deploy`s it to `.apps.` —
   unchanged.
6. **Back-merge for the next cycle.** Branch `post-release/vR` from the new
   `main`; commit version `R` → `N` (`…-SNAPSHOT`); open a PR into `develop`;
   merge it with a merge commit. This brings `main`'s merge commit into
   `develop`'s history, so the two never drift, and puts `develop` on the next
   SNAPSHOT.

```mermaid
sequenceDiagram
    autonumber
    participant Admin
    participant Ctl as ignition-control
    participant FJ as zone Forgejo
    participant CI as runner (deploy.yml)

    Admin->>Ctl: POST release { bump }
    Ctl->>FJ: compare main...develop, read version file on develop
    Ctl->>FJ: commit develop: 1.3.1-SNAPSHOT to 1.4.0
    Ctl->>FJ: open PR develop to main "Release v1.4.0"
    Ctl->>FJ: merge PR (merge commit)
    Ctl->>FJ: tag v1.4.0 on main
    FJ->>CI: tag push triggers deploy.yml
    CI->>Ctl: POST /deploy :v1.4.0 (live at .apps.)
    Ctl->>FJ: branch post-release/v1.4.0 off main, commit 1.4.0 to 1.4.1-SNAPSHOT
    Ctl->>FJ: open PR post-release/v1.4.0 to develop, merge (merge commit)
    Ctl-->>Admin: released v1.4.0; develop is 1.4.1-SNAPSHOT
```

Why the next SNAPSHOT is `R`'s patch + 1: the SNAPSHOT is only "something
after `R`". The *real* number is chosen at the next release by the admin's
bump button, computed from the last tag, not from the SNAPSHOT — so a
`1.4.1-SNAPSHOT` develop that turns out to be a breaking change ships as
`2.0.0`, and the snapshot is simply rewritten in step 2.

## Release as a persisted run

Six Forgejo calls across two branches fail halfway sometimes (tag created, back-merge
conflicts; network drop after the PR merged). Modelled as a row, not a request:

`release_run(id, zone, repo, kind, version, state, develop_sha, release_pr, backmerge_pr, started_by, started_at, error)`

States, in order: `OPENING → AWAITING_MERGE → TAGGING → BACKMERGE →
DONE`, plus `NEEDS_ATTENTION` (a human has to act; the run says what and links
the PR) and `ABORTED`. Every step checks Forgejo's actual state before acting
(is the PR already merged? does the tag exist? does the branch?), so **re-running a run
is safe at any state** — same discipline as `createApp` being idempotent. A
partial unique index allows one non-terminal run per `(zone, repo)`.
The console shows the run's progress on the repo page and a **Retry** on
`NEEDS_ATTENTION`.

## The version file

The platform edits a version in the repo, so it has to know where. A small
`VersionFile` seam with these readers/writers, tried in order and stored per
repo once detected:

| file | what's read/written |
|---|---|
| `VERSION` (scaffold default) | whole file is `X.Y.Z[-SNAPSHOT]` |
| `pom.xml` | the project's own `<version>` (first one outside `<parent>`) |
| `package.json` | `"version"` |
| `gradle.properties` | `version=` |

`create app` seeds `VERSION` = `0.1.0-SNAPSHOT` on `develop`. A repo with none
of these is rejected at preflight ("add a VERSION file"), not guessed at.
Edits go through the Forgejo contents API, so no local git.

CI stamps the version into the image as an OCI label and an `APP_VERSION`
build-arg, so the console can show what each channel is actually running.

## What changes in the platform

- **Default branch is per repo, not `"main"`.** Read Forgejo's `default_branch`
  (set to `develop`) once and thread it through `ZoneService`: issue branch
  creation, PR base, `refreshWorkflows`, the compose/`.env` fetch for a `dev`
  deploy. The `main` references that remain are the release path, on purpose.
- **`ReleaseService.cut` becomes the run above.** `pending()` compares
  `main...develop` instead of "commits since the last tag", and keeps its
  Conventional-Commits bump suggestion.
- **Deploy from develop.** The button dispatches `deploy.yml` at `ref=develop`
  with `channel=dev`; CI tags the image `:develop-<sha>`. Same `app_dev`
  table and `<app>.dev.` host; only the label and the ref change.
- **PR previews** (`pr-preview.yml`) are unchanged except they trigger on PRs
  against `develop`.
- **`deploy.yml` / `pr-preview.yml`** pick up the new branch names; they reach
  existing repos through the existing refresh-PR mechanism.
- **Permissions.** `release()` and Deploy-from-develop gain `requireZoneAdmin()`
  (the gap [ENVIRONMENTS-DESIGN.md](ENVIRONMENTS-DESIGN.md) already found: today
  any member can cut a release). Releasing is the promotion action, so it
  should not be open to every member.
- **Branch protection.** `main`: no push, merge only by the bot (and
  platform/zone admins if the release PR is human-merged). `develop`: PRs only,
  bot on the push whitelist for the step-2 version commit.

## Migrating existing repos

A per-repo `flow` column, `trunk` (today) or `gitflow`, so nothing changes
until a team opts in. **Migrate to gitflow** (zone admin, one button): create
`develop` from `main`, add a `VERSION` of `<last tag>+patch-SNAPSHOT` if there
is no version file, set `develop` as default, protect both branches, and push
the workflow updates through the refresh PR. In-flight issue branches off
`main` still merge to `develop` with a normal PR. New repos are `gitflow`.

## Failure modes

| what goes wrong | outcome |
|---|---|
| `develop` moved after the run started | abort before merge; "develop changed, run the release again" |
| release PR has conflicts (shouldn't: `develop` is ahead of `main`) | `NEEDS_ATTENTION` with the PR link |
| tag created, CI deploy fails | run is `DONE` for git purposes; the failure is a CI failure, visible as today; re-run the tag's workflow |
| back-merge PR conflicts (develop edited the version file) | `NEEDS_ATTENTION`; `main` and the tag are already correct, only the SNAPSHOT is behind |
| two admins click Release | second gets "release vR already in progress" (partial unique index) |
| bot token lacks push/merge rights | preflight fails early with the missing permission named |

## Open questions

1. **Who merges the release PR?** Bot-immediately is fast and matches today's
   one-click release. Human-merge (the PR sits `AWAITING_MERGE`) gives an
   approval gate for free and is the natural first rung of the environment
   ladder. Proposal: a per-zone setting, default bot-immediately.
2. **Hotfixes.** With unreleased work on `develop`, **fix** now releases that
   work too. A real hotfix is `hotfix/*` off `main` → PR to `main` → tag →
   back-merge to `develop`. Reuses steps 4–6; not in the first version, but
   the run table has room for `kind=hotfix`.
3. **Merge style into `develop`.** Squash is fine and keeps Conventional-Commit
   bump suggestions readable; only the `develop` → `main` and back-merge PRs
   must be merge commits.
4. **Should the platform's own repo follow this?** `ignition` itself releases by
   hand-bumping `pom.xml` and tagging. It could adopt the same shape (its
   `pom.xml` is already a version file), but that is separate from app repos.
5. **Version file edit on `develop` (step 2) vs a `release/vR` branch.** A
   release branch avoids the one direct bot commit to `develop` and pins the
   release contents exactly (no "develop moved" abort), at the cost of one more
   PR and diverging from `develop` → `main` literally. Proposal: start with
   the direct commit; switch if the abort proves common.

## Not in scope

Environment ladders beyond `dev`/`apps` (see ENVIRONMENTS-DESIGN.md), artifact
promotion instead of rebuilding from the tag, and release notes generation
(the PR body is the seed for it).
