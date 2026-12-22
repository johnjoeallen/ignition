-- Moving a team to another node. The data is copied, checked and switched over; the copy on the node it
-- left stays there (kept_node) until a platform admin confirms the move, which is what deletes it.
create table team_move (
    id              uuid primary key,
    zone_slug       text        not null references zone(slug) on delete cascade,
    from_node       text        not null,
    to_node         text        not null,
    state           text        not null,
    message         text        not null default '',
    -- newline-separated: volumes copied (exactly what a confirm may delete), the ones already created on the
    -- target, and the containers that were running on each side, so going back starts exactly those
    volumes         text        not null default '',
    created_volumes text        not null default '',
    from_containers text        not null default '',
    to_containers   text        not null default '',
    -- the node that still holds the copy that is not live; a node can't be removed while it does
    kept_node       text        references node(name) on delete restrict,
    started_at      timestamptz not null,
    finished_at     timestamptz
);
create index team_move_zone on team_move (zone_slug, started_at desc);
create table team_move_step (
    id         uuid primary key,
    move_id    uuid        not null references team_move(id) on delete cascade,
    seq        integer     not null,
    step_key   text        not null,
    label      text        not null,
    state      text        not null,
    detail     text        not null default '',
    updated_at timestamptz not null
);
create index team_move_step_move on team_move_step (move_id, seq);
