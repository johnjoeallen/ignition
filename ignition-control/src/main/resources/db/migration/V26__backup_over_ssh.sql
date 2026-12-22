-- Backups can go to any machine reachable over SSH, not only to a node.
alter table backup_settings alter column node_name drop not null;
alter table backup_settings add column ssh text;   -- user@host[:port]
alter table backup_settings add constraint backup_settings_where check (num_nonnulls(node_name, ssh) = 1);
