# Claude Code and MCP

Ignition has an MCP server at `https://<domain>/mcp`, so Claude Code can run a piece of work — issue, branch, pull
request, merge — without `tea` or console clicks. Code still travels by `git`.

## Set up once

1. In the console, open **Account** (your email, top bar) and create an **MCP key**. It is shown once, with the command
   to run:

    ```sh
    claude mcp add --scope user --transport http ignition https://<domain>/mcp --header "Authorization: Bearer <key>"
    ```

2. That is all. The first clone from each team still asks for your git username and token from the console.

## What a key can do

One key covers every team you are a member of, and acts as you with your own git token. A platform admin's key is no
wider than their memberships.

| Tool | What it does |
|---|---|
| `current_app` | Which team and app a checkout belongs to, from its remote |
| `list_teams`, `list_apps` | Your teams, and a team's apps with clone URLs |
| `list_issues`, `get_issue`, `create_issue`, `comment_issue` | Issues; a new one gets its branch at once |
| `open_pr`, `get_pr`, `merge_pr` | The issue's pull request into `main`; merging is a squash |
| `ci_status` | Runs queued or running now |

`merge_pr` refuses while there are conflicts, a failed or unfinished check, a review still wanted, changes requested,
or nothing to merge. There are no tools for releases, deletes, members, secrets or platform administration.

Keys last up to 365 days (90 by default). Revoke your own on **Account**; a platform admin can revoke a person's keys
on **Users**. Treat a key like a password: it can merge to `main`.
