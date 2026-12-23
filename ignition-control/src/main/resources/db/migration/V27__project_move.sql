-- A project (one app and its repo) moved from one team to another. The source is only read until the move is
-- confirmed; 'journal' records everything made in the target team, so it can be taken away again.
create table project_move (
    id          uuid primary key,
    from_zone   text        not null references zone(slug) on delete cascade,
    to_zone     text        not null references zone(slug) on delete cascade,
    app         text        not null,
    state       text        not null,
    message     text        not null default '',
    steps       text        not null default '[]',
    journal     text        not null default '{}',
    started_at  timestamptz not null default now(),
    finished_at timestamptz
);
