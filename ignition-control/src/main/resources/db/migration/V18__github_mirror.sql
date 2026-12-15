-- GitHub push mirror (see GITHUB-MIRROR-DESIGN.md). The database is the truth; MirrorService
-- reconciles each team's Forgejo push mirrors to it.
-- The GitHub token itself is a zone_secret row named github-pat (encrypted), never a column.
alter table zone add column mirror_allowed       boolean not null default false;   -- platform admin's per-team switch
alter table zone add column mirror_all           boolean not null default false;   -- team admin: mirror every repo
alter table zone add column mirror_github_owner  text;                              -- default GitHub owner for "mirror all"
alter table zone add column mirror_token_set_at  timestamptz;
alter table zone add column mirror_token_expires date;
-- per repo
alter table app_config add column mirror_enabled    boolean not null default false;
alter table app_config add column mirror_target     text;          -- owner/repo on GitHub
-- last status read back from Forgejo, so the console can warn without a live call
alter table app_config add column mirror_state      text;
alter table app_config add column mirror_error      text;
alter table app_config add column mirror_checked_at timestamptz;
alter table app_config add column mirror_last_push  timestamptz;
