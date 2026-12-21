-- An app set to LAN only has no public hostname at all: its routers sit only on the LAN listener
-- (LAN-ACCESS-DESIGN.md). Per repo; PR previews follow the repo they were built from.
alter table app_config add column lan_only boolean not null default false;
