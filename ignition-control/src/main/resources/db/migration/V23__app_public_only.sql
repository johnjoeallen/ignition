-- An app kept off the local network: it has its public hostname and no LAN one. The opposite of
-- lan_only, and the two can't both be set (the app would have no address at all).
alter table app_config add column public_only boolean not null default false;
alter table app_config add constraint app_config_has_an_address check (not (lan_only and public_only));
