-- The name a person typed when creating the app (mixed case, spaces...). The
-- (zone, name) key stays the sanitised repo-safe form.
alter table app_config add column display_name text;
