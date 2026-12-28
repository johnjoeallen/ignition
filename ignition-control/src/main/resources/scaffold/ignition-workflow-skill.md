---
name: ignition-workflow
description: How to work on this repo - issue, Ignition's branch, fix, then ship (push, PR, squash merge, close). Use before changing any file, and when asked to ship, push or raise a PR.
---

# Ignition workflow

Flow: issue -> check out the branch Ignition created -> fix -> ship (push, PR, merge, close).

**Ignition creates the branch for an issue. Do not create or rename issue branches yourself.**

## Before changing anything

1. Run `git status`, `git branch --show-current` and `git fetch --prune origin`.
2. Work out whether the request belongs to the current branch, judging by its issue, name and commits.
3. If it does, carry on there.
4. If it does not, or you are unsure, stop and ask. Offer:
   - **New issue** (the default; Ignition creates the branch)
   - **Local branch from main, no issue** (experiments, spikes, quick looks)
   - **Keep it on the current branch** (it really is part of this work)
5. If on `main` with a new piece of work, ask which of the first two the user wants. Skip the question if they have already said.

Also ask if uncommitted or untracked files look unrelated to the current work. Never stash, discard, reset or commit them without a yes.

## Issue route

1. **Issue.** Use the existing one if the user names it. Otherwise draft a short title and description, confirm, then create it: `tea issues create --title "..." --description "..."`.
2. **Check out** Ignition's branch: `git fetch origin`, find it with `git branch -r --list 'origin/<issue>-*'`, then `git switch <branch>`. If it is not there, wait a few seconds and fetch again. If it is still missing, or there is more than one, tell the user. Do not create one.
3. **Fix.** Make only the changes the issue needs. Run the build and tests. Mention unrelated problems and offer a separate issue.
4. **Commit** referencing `#<issue>`. Stage files by name, not `git add -A`.
5. When the work is ready, give a short summary and ask one question: **"Ship it? (push, PR, merge, close)"**

## Ship

A yes to "ship it", or the user asking for it, covers all these steps. Do not ask again between them.

1. `git fetch origin`, then `git merge origin/main`. If this brings in changes, run the build and tests again.
2. `git push origin HEAD`
3. `tea pr create --base main --head <branch> --title "..." --description "... Closes #<issue>"` (skip if a PR is already open).
4. `tea pr merge --style squash <pr>`
5. Check the issue closed; close it if not.
6. `git switch main`, `git pull --ff-only`, then delete the merged branch locally, and on origin if it is still there.

Report in one or two lines: PR number, merged, issue closed.

**Stop and ask** if there is a merge conflict, a failing build or test, a failing check, a requested review not yet given, or a refused push or merge. Say what blocked it and what you suggest. Do not resolve conflicts, force-push or bypass a protection without a yes.

If the user asks only to push, or only to raise a PR, do just that.

## Local-only route

1. `git switch -c spike/<short-slug> origin/main`
2. Commit locally. Do not push, open a PR or create an issue unless asked.
3. To keep the work later: create the issue, check out Ignition's branch for it, `git cherry-pick` the spike commits onto it, and continue from there. Ask before deleting the spike branch.

## Rules

- Never commit or push directly to `main`.
- If `tea` is missing or not logged in, say so and ask the user to set it up. Never ask for a token in chat or write one into the repo.
- Check `tea <command> --help` if a flag is rejected.
