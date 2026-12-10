-- Git visibility, stored here (not just in Forgejo) so ZoneService can self-heal Forgejo back to it.
-- git_public: anonymous visitors may browse the team's Forgejo (its public repos). Off = sign-in required.
-- repo_default_public: whether a newly created repo starts public. Existing teams keep today's
-- behaviour (everything private, sign-in required).
alter table zone add column git_public          boolean not null default false;
alter table zone add column repo_default_public boolean not null default false;
-- Per-app override of the code repo's visibility; null = follow the team default.
alter table app_config add column repo_public boolean;
