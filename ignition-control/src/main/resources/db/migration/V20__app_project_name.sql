-- The compose project an app's containers, networks and volumes live under. Null = the default,
-- app-<zone>-<name>[-dev]. A rename changes the app's name and URL but keeps this, so the data (named
-- volumes are prefixed with the project) stays where it is.
alter table app     add column project text;
alter table app_dev add column project text;
