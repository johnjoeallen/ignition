# Moving a project to another team

**Project moves** in the console (platform admin) moves one app to another team, on the same node or a different one.
Nothing of the original is deleted until you confirm, so you can go back.

## How it goes

1. **Check.** Choose the team, the app and the destination. The page lists what would move, anything in the way, and
   what you should know first. It changes nothing.
2. **Move.** The repo is imported into the new team's git, the deployed images are copied, the app is stopped, its
   volumes are copied and compared file by file, and it is started in the new team.
3. Then either:
   - **Revert** — removes it from the new team and starts the original again. Anything written in the new team since
     the move (data, commits, issues) is lost.
   - **Confirm** — permanently deletes the original repo, volumes, images, settings and secrets. It is refused if the
     old repo has had a push, issue or pull request since it was copied, unless you tick the box to discard them.

If a step fails, or Ignition restarts partway, the move is undone and the app started where it was.

Until you confirm or revert, the old app is frozen (no deploy, release, start, rename, delete or settings changes),
and neither team can be destroyed, moved to another node, upgraded or restored.

## What moves

| Moves | Does not |
|---|---|
| Branches, tags, issues, pull requests, labels, milestones, releases, wiki | CI run history |
| Release and dev deployments, running or stopped, and their named volumes | PR previews, unnamed volumes |
| The images those deployments run | older image tags |
| App settings, app secrets, your own CI variables | your own CI secrets (add them again), the GitHub mirror (turn it on again) |

Issues and comments keep the original author's name, but are not linked to an account in the new git. Members of the
old team are not added to the new one.

## Afterwards

The app's addresses change from `…<old team>.…` to `…<new team>.…`, and so does the git remote:

```sh
git remote set-url origin https://git.<new team>.<domain>/<new team>/<app>.git
```

Update anything that stored the old address: sign-in callbacks, `.env` values, bookmarks. Passkeys registered on the
old address stop working.

## Requirements

- The new team's git must be able to reach the old team's at its public address, with a certificate it trusts.
- The new team must not already have a repo, deployment or settings under that name.
- The new team's Forgejo must not be older than the old one's.
