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

In a project with the workflow skill, Claude suggests this when the server is missing and `tea` is not set up.

## What a key can do

One key covers every team you are a member of, and acts as you with your own git token. A platform admin's key is no
wider than their memberships, apart from the admin tool below.

| Tool | What it does |
|---|---|
| `current_app` | Which team and app a checkout belongs to, from its remote |
| `list_teams`, `list_apps` | Your teams, and a team's apps with clone URLs |
| `create_app` | A new app with its starter files and workflows, as **Create app** in the console does. Any team member can. Refused if the name is taken; nothing is deployed |
| `set_secret` | Create or update one app secret (an environment variable it is deployed with), for `shared` (default), `release`, `dev` or `preview`. Team admins only. With no value, a new secret gets a random `dummy-…` value and an existing one is kept. Values are never returned; applies at the next deploy |
| `set_app_description` | Change an app's description, as any team member can in the console |
| `list_issues`, `get_issue`, `create_issue`, `comment_issue` | Issues; a new one gets its branch at once. "Show open issues" lists the current app's; name apps, or say all, for others |
| `open_pr`, `get_pr`, `merge_pr` | The issue's pull request into `main`; merging is a squash |
| `close` | Closes an issue, pull request or branch without merging: the PR and issue are closed and the branch deleted, or kept if you say so |
| `ci_status` | Runs queued or running now |
| `ci_logs` | The latest CI runs; for one of them, which jobs failed and the log lines that show why, or more of each log on request |
| `latest_skills`, `latest_workflows` | The current skill and CI workflow files, to update a project's copy |
| `release_status`, `release` | What is unreleased, and a `major`, `minor` or `fix` release after your yes. Any team member can, as in the console |
| `help` | What you can ask for |

The server also offers these as prompts, which Claude Code shows as slash commands: `/mcp__ignition__help`, `/mcp__ignition__issues`, `/mcp__ignition__release`, `/mcp__ignition__close`,
`/mcp__ignition__update_skills` and `/mcp__ignition__update_workflows` (the middle part is the name you gave the
server). An update is written into your checkout for you to commit on an issue's branch;
Claude asks before replacing a file the project has edited.

`merge_pr` refuses while there are conflicts, a failed or unfinished check, a review still wanted, changes requested,
or nothing to merge. `close` refuses to delete a branch with commits that are not on `main` until you agree to lose them, and Claude asks
about uncommitted changes in your checkout first. `release` tags only the `main` commit you were shown, and refuses if `main` has moved or nothing is unreleased.
Merges and releases are made by `ignition-bot`, the only account that can make them; see
[Merging and releasing](roles.md#merging-and-releasing).
There are no tools for members or for reading secret
values, and nothing else is deleted. A value you give `set_secret` passes through your chat with Claude.

## Platform admins

| Tool | What it does |
|---|---|
| `user_activity` | By email: the account, teams, viewer access, MCP keys, secrets last set (names only), sign-ins and git activity in every team, for the last 30 days (up to 365) |

Ask, for example, "show all activity for someone@example.com in the last week". Other people are not offered the tool,
and each lookup is written to the control-plane log with who asked. It does not show console clicks, which
Ignition does not record, or releases cut from the console, which git records as the bot's. Activity in a team goes
when the person's git account there is removed. Sign-ins are kept for 30 days.

The console's **Sign-ins** page lists the same sign-ins for everyone: password, passkey and emailed link, accepted or
refused, and refused MCP keys (accepted ones are not listed; **Account** shows when a key was last used).

Keys last up to 365 days (90 by default). Revoke your own on **Account**; a platform admin can revoke a person's keys
on **Users**. Treat a key like a password: it can merge to `main`, and an admin's can read anyone's activity.
