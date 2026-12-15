-- A "route" publishes any host:port through the edge as <name>.proxy.<BASE_DOMAIN>,
-- with no team behind it. The database is the truth; the Traefik file is regenerated
-- from these rows on startup (and whenever one changes), like the zone routes.
-- (The move-team-between-nodes branch will take the next free number when it lands.)
create table proxy_route (
    name             text primary key,
    scheme           text    not null check (scheme in ('http', 'https')),
    host             text    not null,
    port             integer not null check (port between 1 and 65535),
    pass_host_header boolean not null default false,
    insecure_tls     boolean not null default false,
    access           text    not null default 'IP_ALLOWLIST'
                     check (access in ('PUBLIC', 'IP_ALLOWLIST', 'BASIC')),
    allow_cidrs      text,
    basic_user       text,
    basic_hash       text,
    description      text,
    created_at       timestamptz not null default now()
);
