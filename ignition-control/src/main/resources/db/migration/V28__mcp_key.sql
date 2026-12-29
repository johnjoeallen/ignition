-- API keys for the MCP endpoint. A key belongs to a person and acts as them in every team they are a member of.
-- Only a SHA-256 of the key is kept.
create table mcp_key (
    id           uuid primary key,
    user_id      uuid        not null references app_user(id) on delete cascade,
    name         text        not null,
    key_hash     text        not null unique,
    hint         text        not null,
    created_at   timestamptz not null default now(),
    expires_at   timestamptz not null,
    last_used_at timestamptz,
    revoked_at   timestamptz
);
create index mcp_key_user on mcp_key (user_id);
