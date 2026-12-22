-- Backups: where they go, when, and what each backup or restore did. The backups themselves (and their manifests)
-- are files on the chosen node; the page lists them from there, so they outlive this database and any team.
create table backup_settings (
    id              int primary key check (id = 1),
    node_name       text not null references node (name) on delete restrict,
    path            text not null,
    nightly_at      text,                 -- HH:mm, server time; null = off
    keep            int  not null,        -- nightly backups kept per team
    last_nightly_on date
);

create table backup_run (
    id          uuid primary key,
    op          text not null,            -- BACKUP | RESTORE
    kind        text not null,            -- nightly | manual | before-restore
    zone_slug   text not null,            -- '_platform' = Ignition's own database; no foreign key: history outlives a team
    dir         text,                     -- the backup written, or the one restored from
    state       text not null,
    message     text not null default '',
    volumes     text not null default '', -- what a restore replaces
    stopped     text not null default '', -- container ids to start again, in order
    created     text not null default '', -- volumes a restore had to create
    safety_dir  text,                     -- a restore's own backup of what it is about to replace
    started_at  timestamptz not null default now(),
    finished_at timestamptz
);
create index backup_run_recent on backup_run (started_at desc);
