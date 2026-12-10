-- Per-zone resource limit overrides. A null column = the platform default
-- (ignition.quotas.*). Edited by a platform admin from the console.
create table zone_quota (
    zone_slug    text primary key references zone(slug) on delete cascade,
    cpu_forgejo  double precision,
    mem_forgejo  text,
    cpu_dind     double precision,
    mem_dind     text,
    cpu_runner   double precision,
    mem_runner   text,
    cpu_app      double precision,
    mem_app      text,
    cpu_svc      double precision,
    mem_svc      text
);
