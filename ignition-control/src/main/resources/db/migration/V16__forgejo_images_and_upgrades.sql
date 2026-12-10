-- The Forgejo and runner image each team runs is pinned per team, so re-rendering a zone's compose
-- (limits, git visibility, recreate-on-start) can never change anyone's version. Only a successful
-- upgrade changes these. Existing teams are backfilled with what they run today.
alter table zone add column forgejo_image text not null default 'codeberg.org/forgejo/forgejo:11';
alter table zone add column runner_image  text not null default 'code.forgejo.org/forgejo/runner:13';

-- One row per Forgejo upgrade attempt. restore_volume holds a cold copy of the data volume taken
-- before the upgrade; restore_ready says the copy completed (safe to roll back to).
create table forgejo_upgrade (
    id             uuid primary key,
    zone_slug      text        not null references zone(slug) on delete cascade,
    from_image     text        not null,
    to_image       text        not null,
    -- the exact image (sha256) the team ran before: a patch upgrade moves the tag, so a rollback needs this
    from_image_id  text,
    state          text        not null,
    message        text        not null default '',
    restore_volume text        not null,
    restore_ready  boolean     not null default false,
    restore_kept   boolean     not null default true,
    -- a platform admin has seen the result (the progress panel's OK) — until then the panel reopens
    acknowledged   boolean     not null default false,
    started_at     timestamptz not null,
    finished_at    timestamptz
);
create index forgejo_upgrade_zone on forgejo_upgrade (zone_slug, started_at desc);

-- The steps of an attempt, in order, shown live in the console's progress panel. Rollback steps are
-- appended if the upgrade fails.
create table forgejo_upgrade_step (
    id          uuid primary key,
    upgrade_id  uuid        not null references forgejo_upgrade(id) on delete cascade,
    seq         integer     not null,
    step_key    text        not null,
    label       text        not null,
    state       text        not null,
    detail      text        not null default '',
    updated_at  timestamptz not null
);
create index forgejo_upgrade_step_upgrade on forgejo_upgrade_step (upgrade_id, seq);
