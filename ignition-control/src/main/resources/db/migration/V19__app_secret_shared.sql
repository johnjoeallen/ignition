-- A fourth secret scope, 'shared': one set per app that every deployment gets (release, dev and PR
-- previews). An environment's own secret of the same name wins over the shared one.
-- The check constraints are the ones Postgres named when V11 created the tables.
alter table app_secret drop constraint if exists app_secret_scope_check;
alter table app_secret add constraint app_secret_scope_check
    check (scope in ('release', 'dev', 'preview', 'shared'));

alter table app_secret_change drop constraint if exists app_secret_change_scope_check;
alter table app_secret_change add constraint app_secret_change_scope_check
    check (scope in ('release', 'dev', 'preview', 'shared'));
