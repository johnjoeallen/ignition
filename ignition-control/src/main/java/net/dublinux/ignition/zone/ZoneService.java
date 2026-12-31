package net.dublinux.ignition.zone;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;
import net.dublinux.ignition.move.TeamStack;
import net.dublinux.ignition.app.AppRepository;
import net.dublinux.ignition.app.DeployedApp;
import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.provisioning.ProvisioningService;
import net.dublinux.ignition.provisioning.ProvisioningStatusRepository;
import net.dublinux.ignition.release.ReleaseService;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.traefik.TraefikDynamicConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Zone lifecycle + the zone-admin surface. Provisioning lives in
 * {@code ProvisioningService}; this covers destroy and the console
 * actions (proxied Forgejo admin API, or a project-scoped {@code docker
 * compose}).
 */
@Service
public class ZoneService {

    private static final Logger log = LoggerFactory.getLogger(ZoneService.class);

    private final ZoneRepository zones;
    private final NodeRepository nodes;
    private final AppRepository apps;
    private final net.dublinux.ignition.app.DevDeploymentRepository devApps;
    private final ForgejoClient forgejo;
    private final ReleaseService releases;
    private final DockerCli docker;
    private final RenderService render;
    private final TraefikDynamicConfig traefik;
    private final ProvisioningStatusRepository statuses;
    private final IgnitionProperties props;
    private final net.dublinux.ignition.app.AppConfigRepository appConfigs;

    private final TeamAccess access;

    private final RepoProtection protection;

    public ZoneService(ZoneRepository zones, NodeRepository nodes, AppRepository apps,
                       net.dublinux.ignition.app.DevDeploymentRepository devApps,
                       ForgejoClient forgejo, ReleaseService releases, DockerCli docker,
                       RenderService render, TraefikDynamicConfig traefik,
                       ProvisioningStatusRepository statuses, IgnitionProperties props,
                       net.dublinux.ignition.app.AppConfigRepository appConfigs) {
        this.appConfigs = appConfigs;
        this.zones = zones;
        this.nodes = nodes;
        this.apps = apps;
        this.devApps = devApps;
        this.forgejo = forgejo;
        this.access = new TeamAccess(forgejo, zones);
        this.protection = new RepoProtection(forgejo);
        this.releases = releases;
        this.docker = docker;
        this.render = render;
        this.traefik = traefik;
        this.statuses = statuses;
        this.props = props;
    }

    public List<Zone> list() {
        return zones.findAll();
    }

    public Optional<Zone> get(String slug) {
        return zones.find(slug);
    }

    public String zoneToken(String slug) {
        return zones.secret(slug, "zone-token");
    }

    public String deployToken(String slug) {
        return zones.secret(slug, "deploy-token");
    }

    /** The Forgejo bot account's username for this zone — not a real login. */
    /** The bot's Forgejo token for a team, for calls made on the team's behalf outside this class. */
    public String zoneForgejoToken(String slug) {
        return zones.secret(slug, "forgejo_token");
    }

    /** What a node signs in to a team's registry with: the CI account, or the bot until the team has one. */
    public String registryUser(String slug) {
        return zones.secret(slug, "ci_token").isBlank() ? ProvisioningService.BOT_USER : zones.secret(slug, "ci_username");
    }

    public String registryToken(String slug) {
        String ci = zones.secret(slug, "ci_token");
        return ci.isBlank() ? zones.secret(slug, "forgejo_token") : ci;
    }

    public String botUser(String slug) {
        return zones.secret(slug, "forgejo_username");
    }

    // --- destroy / move ----------------------------------------------------

    private net.dublinux.ignition.move.MoveLock moveLock = net.dublinux.ignition.move.MoveLock.none();

    @org.springframework.beans.factory.annotation.Autowired
    void setMoveLock(net.dublinux.ignition.move.MoveLock moveLock) {
        this.moveLock = moveLock;
    }

    /**
     * Tear down a zone's stack and every app it deployed, on its node, volumes included. Refused while a move
     * is unfinished: the other node still holds a copy, which would be left with nothing pointing at it.
     */
    public void destroy(String slug) {
        moveLock.requireSettled(slug, "destroy");
        try (var hold = moveLock.enter(slug)) {
            doDestroy(slug);
        }
    }

    private void doDestroy(String slug) {
        Zone zone = zones.find(slug)
                .orElseThrow(() -> new IllegalArgumentException("no such zone: " + slug));
        String dockerHost = dockerHost(zone);

        // No -f: `compose -p <project> down -v` rebuilds the project model from
        // the running resources' labels, so every container / network / named
        // volume goes even for a multi-service app whose rendered file is gone.
        for (DeployedApp app : apps.findByZone(slug)) {
            docker.compose(dockerHost, app.project() != null ? app.project() : "app-" + slug + "-" + app.name(), null,
                    "down", "-v", "--remove-orphans");
            apps.deleteByZoneAndName(slug, app.name());
        }

        for (var dev : devApps.findByZoneOrderByName(slug)) {
            docker.compose(dockerHost, dev.project() != null ? dev.project() : "app-" + slug + "-" + dev.name() + "-dev", null,
                    "down", "-v", "--remove-orphans");
            devApps.deleteByZoneAndName(slug, dev.name());
        }

        traefik.removeZoneRouter(slug);
        traefik.removeZoneLan(slug);

        Path compose = render.zoneCompose(zone);
        DockerCli.Result down = docker.compose(dockerHost, "zone-" + slug, compose.toString(),
                "down", "-v", "--remove-orphans");
        if (!down.ok()) {
            DockerCli.Result ps = docker.docker(dockerHost, List.of(
                    "ps", "-aq", "--filter", "name=^zone-" + slug + "-"));
            for (String id : ps.stdout().split("\\s+")) {
                if (!id.isBlank()) {
                    docker.docker(dockerHost, List.of("rm", "-f", id));
                }
            }
        }

        // the Forgejo upgrade restore point is a plain volume, not part of the compose project
        docker.docker(dockerHost, List.of("volume", "rm", "-f", "zone-" + slug + "-forgejo-restore"));
        docker.docker(dockerHost, List.of("volume", "rm", "-f", TeamStack.oldCacheVolume(slug)));

        zones.delete(slug);                    // cascades zone_secret + app rows
        statuses.deleteById(slug);
        wipeWorkDir(slug);
        log.info("zone {} destroyed", slug);
    }

    private String dockerHost(Zone zone) {
        return nodes.findById(zone.node()).map(n -> n.dockerHost()).orElse("local");
    }

    private void wipeWorkDir(String slug) {
        Path dir = props.zoneWorkDir(slug);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new UncheckedIOException("deleting " + p, e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("removing " + dir, e);
        }
    }

    // --- git access — not a separate concept from team membership. Every
    // team member's Forgejo login is their sanitized email, provisioned (and
    // torn down) automatically alongside their Ignition membership; there's
    // no separate "add a Forgejo user" step or password to hand out. ---

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    /**
     * Every non-admin scope Forgejo has — a member's PAT should be able to do
     * anything a normal user can do through the API, the same as they can
     * through the web UI with their password. In particular {@code
     * write:package}: the container registry (git.<slug>...) authenticates
     * with a token exactly like this one. {@link #createApp} seeds the zone
     * bot's token as the repo's {@code IGNITION_FORGE_TOKEN} secret so CI can push;
     * this scope is what lets a member's own PAT do the same from their
     * machine, or stand in for that secret in a hand-run of the workflow.
     * {@code write:X} implies read:X too. Deliberately excludes the one
     * admin-only scope (site-wide admin) — this is a normal user's token.
     */
    private static final List<String> PAT_SCOPES = List.of(
            "write:activitypub", "write:issue", "write:misc", "write:notification",
            "write:organization", "write:package", "write:repository", "write:user");

    /**
     * The Forgejo login a member's email actually resolved to. Not just
     * {@code usernameFromEmail(email)} — a username collision means the real
     * login can carry a numeric suffix (see {@link #ensureGitAccess}), so
     * this reads back the mapping {@code ensureGitAccess} recorded, falling
     * back to the bare sanitized form only for an email nothing's ever
     * provisioned yet (nothing to look up).
     */
    public String gitUsername(String slug, String email) {
        String stored = zones.secret(slug, "git_user_" + email.toLowerCase(Locale.ROOT));
        return stored.isBlank() ? usernameFromEmail(email) : stored;
    }

    /** The git login recorded for this email in a team, or empty — never a guess that could be someone else's. */
    public java.util.Optional<String> recordedGitUsername(String slug, String email) {
        return java.util.Optional.of(zones.secret(slug, "git_user_" + email.toLowerCase(Locale.ROOT)))
                .filter(name -> !name.isBlank());
    }

    /**
     * The stored credentials for a git login — null fields if never
     * provisioned/minted. Decrypted with a key derived from {@code userId}
     * (PBKDF2, see {@link UserSecretCipher}), not the shared zone-secret
     * key every other {@code zone_secret} row uses — {@code userId} must be
     * the same account the credentials were written for, or decryption
     * fails outright rather than silently returning someone else's value.
     */
    public record GitCreds(String password, String pat) {}

    public GitCreds gitCredentials(String slug, String username, java.util.UUID userId) {
        String pw = zones.userSecret(slug, "git_pw_" + username, userId);
        String pat = zones.userSecret(slug, "git_pat_" + username, userId);
        return new GitCreds(pw.isBlank() ? null : pw, pat.isBlank() ? null : pat);
    }

    /**
     * Ensures a Forgejo account exists for this member, in the zone's org,
     * with a password and a personal access token — both stored (encrypted
     * with a key derived from their own {@code userId}, so they can be shown
     * back to that person later, not just once at creation. Idempotent —
     * safe to call every time someone's added, or re-added. A username
     * collision (two different emails sanitizing to the same login) is
     * resolved the way Gmail suggests alternatives on a taken address —
     * append a number and try again — not with a separator, so {@code alice}
     * collides to {@code alice2}, {@code alice3}, ….
     */
    public String ensureGitAccess(String slug, String email, java.util.UUID userId, boolean teamAdmin) {
        String emailKey = "git_user_" + email.toLowerCase(Locale.ROOT);
        String base = usernameFromEmail(email);
        String username = base;
        for (int suffix = 2; suffix <= 20; suffix++) {
            var existing = forgejo.get(slug, "/users/" + username);
            if (!existing.ok()) {
                break; // free to use
            }
            if (email.equalsIgnoreCase(existing.body().path("email").asText(""))) {
                return adoptExistingAccount(slug, emailKey, username, userId, teamAdmin);
            }
            username = base + suffix;
        }
        String password = randBase64(18);
        var res = forgejo.post(slug, "/admin/users", Map.of(
                "username", username, "email", email, "password", password,
                "must_change_password", false));
        if (!res.ok()) {
            // The loop above only probed candidate *usernames* — but Forgejo
            // enforces *email* uniqueness account-wide, so it can reject a
            // username that really was free, because the same person already
            // has an account under some other login entirely (e.g. from
            // before this zone existed, or before the sanitizer picked this
            // particular username). Recognize that specific rejection and go
            // find the real account instead of just failing outright and
            // leaving this person with team membership but no working login.
            if (res.status() == 422 && res.message() != null && res.message().contains("e-mail already in use")) {
                String realUsername = findByEmail(slug, email);
                if (realUsername != null) {
                    log.warn("zone {}: {} already has a Forgejo account as {} (found by email — the {} we "
                            + "tried was free but the address wasn't) — adopting it instead of failing",
                            slug, email, realUsername, username);
                    return adoptExistingAccount(slug, emailKey, realUsername, userId, teamAdmin);
                }
            }
            log.warn("zone {}: could not create Forgejo account {} for {} ({}): {}",
                    slug, username, email, res.status(), res.message());
            return username;
        }
        setGitRole(slug, username, teamAdmin);
        zones.putSecret(slug, emailKey, username);
        zones.putUserSecret(slug, "git_pw_" + username, password, userId);
        log.info("zone {}: git password generated for {} ({})", slug, username, email);
        ensurePat(slug, username, userId);
        return username;
    }

    /** An account that already exists (found either by username or by email) — assert membership and fresh, readable creds. */
    private String adoptExistingAccount(String slug, String emailKey, String username, java.util.UUID userId,
                                        boolean teamAdmin) {
        setGitRole(slug, username, teamAdmin);
        zones.putSecret(slug, emailKey, username);
        // The account predates us knowing its password (this ignition-control
        // never set one it kept, or the row is stale — including a row this
        // user's key can no longer decrypt, e.g. written before per-user
        // encryption existed) — Forgejo won't hand back an existing password
        // either way, so the only way to have one on file to show is to set a
        // fresh one now. userSecret(), not hasSecret(): a row can exist and
        // still not be readable with this user's key.
        if (zones.userSecret(slug, "git_pw_" + username, userId).isBlank()) {
            resetGitPassword(slug, username, userId);
        }
        ensurePat(slug, username, userId);
        return username;
    }

    /** Forgejo's admin user search, filtered to an exact email match — for the "email already in use" fallback above. */
    private String findByEmail(String slug, String email) {
        var res = forgejo.get(slug, "/admin/users?limit=50&q="
                + java.net.URLEncoder.encode(email, StandardCharsets.UTF_8));
        if (!res.ok() || res.body() == null || !res.body().isArray()) {
            return null;
        }
        for (JsonNode u : res.body()) {
            if (email.equalsIgnoreCase(u.path("email").asText(""))) {
                return u.path("login").asText(null);
            }
        }
        return null;
    }

    /**
     * Mints a personal access token for a git login if one isn't already
     * stored and readable. Self-healing, like everything else here — checked
     * by actually decrypting (userSecret), not just row-presence (hasSecret):
     * a row can exist and still not be readable with this user's key, e.g. if
     * it predates per-user encryption. In that case the old token still works
     * fine for git (we just can't show it), so it's deleted and replaced
     * rather than left as silent clutter alongside the new one.
     *
     * <p>The delete is unconditional, not gated on us having a stored row —
     * Forgejo enforces a unique token <em>name</em> per user, so a token
     * named {@code ignition} can exist on its side from an earlier attempt
     * that got this far and then failed before we ever stored anything (a
     * response we couldn't parse, a save that never happened, ...). Trying
     * to create over that gets a 400 "access token name has been used
     * already" — seen live — forever, since our own bookkeeping has no
     * record of it to react to. A delete of a token that isn't there is a
     * harmless no-op, so it's cheaper to always clear the way than to keep
     * guessing whether it's needed from state that can't see Forgejo's side.
     */
    private void ensurePat(String slug, String username, java.util.UUID userId) {
        if (!zones.userSecret(slug, "git_pat_" + username, userId).isBlank()) {
            return;
        }
        mintPat(slug, username, userId);
    }

    /** Mints a fresh PAT unconditionally, replacing whatever's on file — see {@link #ensurePat} for the gated version. */
    private void mintPat(String slug, String username, java.util.UUID userId) {
        forgejo.deleteBasicAuth(slug, "/users/" + username + "/tokens/ignition?sudo=" + username);
        // sudo: the bot is a Forgejo site admin (see ProvisioningService), so this
        // executes as `username` rather than as the bot itself. Basic auth, not the
        // bot's usual token — Forgejo refuses token auth on this endpoint outright
        // (see ForgejoClient#postBasicAuth).
        log.info("zone {}: minting PAT for {} (scopes {})", slug, username, PAT_SCOPES);
        var res = forgejo.postBasicAuth(slug, "/users/" + username + "/tokens?sudo=" + username,
                Map.of("name", "ignition", "scopes", PAT_SCOPES));
        if (!res.ok()) {
            log.warn("zone {}: could not mint a PAT for {} ({}): {}", slug, username, res.status(), res.message());
            return;
        }
        // Forgejo returns the raw token only on creation, as `sha1` (legacy field name, carried from Gitea).
        String token = res.body().path("sha1").asText("");
        if (token.isBlank()) {
            token = res.body().path("token").asText("");
        }
        if (token.isBlank()) {
            // Only the field names: the body holds the token, under whatever name this Forgejo gives it.
            log.warn("zone {}: PAT create for {} returned 2xx but no sha1/token field — fields returned: {}",
                    slug, username, res.body().propertyNames());
            return;
        }
        zones.putUserSecret(slug, "git_pat_" + username, token, userId);
        log.info("zone {}: PAT minted for {}", slug, username);
    }

    /** Regenerates a member's PAT on demand — the old one stops working immediately (Forgejo deletes it first). */
    public String resetPat(String slug, String username, java.util.UUID userId) {
        mintPat(slug, username, userId);
        return zones.userSecret(slug, "git_pat_" + username, userId);
    }

    /** Team admins are organisation owners; members get write access and no more. */
    public boolean setGitRole(String slug, String username, boolean teamAdmin) {
        ensureOrg(slug);
        return access.place(slug, username, teamAdmin);
    }

    /** What {@link #secureTeam} did. {@code problems} is empty when the team is fully secured. */
    public record Secured(List<RefreshResult> repos, List<String> problems) {}

    /**
     * Brings an existing team to the least-privilege set-up: git roles match Ignition's, every repo's CI uses the
     * CI account, and — once no repo depends on it — the bot's old token, which workflows could read, is revoked.
     * Safe to run again.
     *
     * @param adminsByGitLogin each member's git login, and whether they are a team admin
     */
    public Secured secureTeam(String slug, Map<String, Boolean> adminsByGitLogin) {
        List<String> problems = new ArrayList<>();
        ensureOrg(slug);
        for (var m : adminsByGitLogin.entrySet()) {
            if (forgejo.get(slug, "/users/" + m.getKey()).ok() && !access.place(slug, m.getKey(), m.getValue())) {
                problems.add("could not set " + m.getKey() + "'s git role");
            }
        }
        if (!access.demoteStrays(slug, adminsByGitLogin.entrySet().stream().filter(Map.Entry::getValue)
                .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()))) {
            problems.add("could not check who owns the organisation");
        }
        if (!forgejo.get(slug, "/orgs/" + slug + "/repos?limit=50").ok()) {
            problems.add("could not list the repos, so CI was not updated and the old token still works");
            return new Secured(List.of(), problems);
        }
        List<RefreshResult> results = reseedWorkflows(slug);
        if (results.stream().anyMatch(RefreshResult::failed)) {
            problems.add("some repos could not be updated, so the old token still works");
        } else if (access.botTokenNeedsRotating(slug) && !access.rotateBotToken(slug)) {
            problems.add("could not revoke the old token");
        }
        List<String> open = protectRepos(slug);
        if (!open.isEmpty()) {
            problems.add("main or release tags are not protected on " + String.join(", ", open));
        }
        List<String> admins = access.otherSiteAdmins(slug);
        if (!admins.isEmpty()) {
            problems.add("unexpected Forgejo site admins: " + String.join(", ", admins));
        }
        return new Secured(results, problems);
    }

    /** A fresh random git password for a member, stored (encrypted per-user) so it can be shown back to them. */
    public String resetGitPassword(String slug, String username, java.util.UUID userId) {
        String pw = randBase64(18);
        forgejo.patch(slug, "/admin/users/" + username, Map.of("password", pw, "must_change_password", false));
        zones.putUserSecret(slug, "git_pw_" + username, pw, userId);
        log.info("zone {}: git password reset for {}", slug, username);
        return pw;
    }

    public void removeGitAccess(String slug, String username) {
        forgejo.delete(slug, "/admin/users/" + username);
        zones.deleteSecret(slug, "git_pw_" + username);
        zones.deleteSecret(slug, "git_pat_" + username);
    }

    private static String randBase64(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    /**
     * The mailbox part of an email (before {@code @}), lowercased and
     * stripped down to what Forgejo accepts in a username (letters, digits,
     * {@code .-_}), with the domain dropped entirely and leading/trailing/
     * repeated separators collapsed.
     */
    private static String usernameFromEmail(String email) {
        String mailbox = email.split("@", 2)[0];
        String cleaned = mailbox.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]", "-")
                .replaceAll("[._-]{2,}", "-")
                .replaceAll("^[._-]+|[._-]+$", "");
        return cleaned.isBlank() ? "user" : cleaned;
    }

    // --- the zone's org — one org per zone (name = slug) so every zone user
    // can see every repo, instead of everything piling up under the bot account ---

    private static final String OWNERS_TEAM = "Owners";

    /**
     * Create the zone's org if it doesn't exist yet (idempotent — the bot
     * account, which owns every zone, already owns it after the first call).
     * Returns the {@code Owners} team id, or -1 if it couldn't be found.
     */
    /** The org is {@code public} only if the team's git is set public (stored on the zone row). */
    private String orgVisibility(String slug) {
        return zones.find(slug).map(Zone::gitPublic).orElse(false) ? "public" : "private";
    }

    public int ensureOrg(String slug) {
        String visibility = orgVisibility(slug);
        var created = forgejo.post(slug, "/orgs", Map.of("username", slug, "visibility", visibility));
        if (!created.ok()) {
            log.debug("zone {}: org create said ({}): {} — fine if it already exists",
                    slug, created.status(), created.message());
        }
        // idempotent — also fixes an org created under a different config value
        var patched = forgejo.patch(slug, "/orgs/" + slug, Map.of("visibility", visibility));
        if (patched.ok()) {
            String actual = patched.body() == null ? "" : patched.body().path("visibility").asText("");
            if (!visibility.equals(actual)) {
                // Forgejo 11 (Gitea 1.22 base) answers 200 and silently ignores `visibility` on org edit.
                log.info("zone {}: PATCH visibility={} was accepted but ignored (org reports '{}') — setting it in the database",
                        slug, visibility, actual);
                forceOrgVisibilityInDb(slug, visibility);
            }
        } else {
            log.warn("zone {}: could not set org visibility to {} ({}): {}",
                    slug, visibility, patched.status(), patched.message());
        }
        var teams = forgejo.get(slug, "/orgs/" + slug + "/teams?limit=50");
        if (teams.ok() && teams.body() != null && teams.body().isArray()) {
            for (JsonNode t : teams.body()) {
                if (OWNERS_TEAM.equalsIgnoreCase(t.path("name").asText())) {
                    return t.path("id").asInt(-1);
                }
            }
        }
        return -1;
    }

    /**
     * Repos created before org support existed (or by any direct API use)
     * still belong to the bot service account. Transfer them into the org —
     * the bot owns the org it created, so Forgejo transfers immediately, no
     * acceptance step. The bot has no password anyone knows (by design), so
     * this is the only way those repos become visible to the team without an
     * operator doing it by hand in Forgejo.
     */
    private void migrateBotRepos(String slug) {
        String bot = zones.secret(slug, "forgejo_username");
        if (bot.isBlank()) {
            return;
        }
        var res = forgejo.get(slug, "/users/" + bot + "/repos?limit=50");
        if (!res.ok() || res.body() == null || !res.body().isArray()) {
            return;
        }
        for (JsonNode r : res.body()) {
            String name = r.path("name").asText("");
            if (name.isBlank()) {
                continue;
            }
            var transfer = forgejo.post(slug, "/repos/" + bot + "/" + name + "/transfer",
                    Map.of("new_owner", slug));
            if (transfer.ok()) {
                log.info("zone {}: moved repo {} from {} to org {}", slug, name, bot, slug);
            }
        }
    }

    /**
     * Self-heal from the database. Each repo's wanted visibility is its {@code app_config.repo_public}
     * (set explicitly, or recorded when the repo was created); Forgejo is patched to match. A repo
     * with no recorded value (made by {@code git push}, or before this existed) is <em>adopted</em>:
     * its current Forgejo value is recorded, so the database is the truth from then on.
     */
    private void fixRepoVisibility(String slug, JsonNode repoList) {
        if (repoList == null || !repoList.isArray()) {
            return;
        }
        for (JsonNode r : repoList) {
            String name = r.path("name").asText("");
            boolean isPrivate = r.path("private").asBoolean(false);
            var key = new DeployedApp.Key(slug, name);
            var cfg = appConfigs.findById(key).orElseGet(() -> new net.dublinux.ignition.app.AppConfig(slug, name, null));
            if (cfg.repoPublic() == null) {
                cfg.setRepoPublic(!isPrivate);
                appConfigs.save(cfg);
                continue;
            }
            boolean wantPrivate = !cfg.repoPublic();
            if (isPrivate != wantPrivate) {
                var patched = forgejo.patch(slug, "/repos/" + slug + "/" + name, Map.of("private", wantPrivate));
                if (patched.ok()) {
                    log.info("zone {}: repo {} was {}, made {}", slug, name,
                            isPrivate ? "private" : "public", wantPrivate ? "private" : "public");
                } else {
                    log.warn("zone {}: could not make repo {} {} ({}): {}",
                            slug, name, wantPrivate ? "private" : "public", patched.status(), patched.message());
                }
            }
        }
    }

    /** Sets one repo public or private: recorded in the database first, then pushed to Forgejo. */
    public ForgejoClient.Response setRepoPublic(String slug, String repo, boolean isPublic) {
        var cfg = appConfigs.findById(new DeployedApp.Key(slug, repo))
                .orElseGet(() -> new net.dublinux.ignition.app.AppConfig(slug, repo, null));
        cfg.setRepoPublic(isPublic);
        appConfigs.save(cfg);
        return forgejo.patch(slug, "/repos/" + slug + "/" + repo, Map.of("private", !isPublic));
    }

    /** The repo's recorded visibility: true = public. Falls back to the team default. */
    public boolean repoIsPublic(String slug, String repo) {
        return appConfigs.findById(new DeployedApp.Key(slug, repo)).map(net.dublinux.ignition.app.AppConfig::repoPublic)
                .orElse(zones.find(slug).map(Zone::repoDefaultPublic).orElse(false));
    }

    /**
     * Team-level git visibility. {@code gitPublic}: anonymous visitors may browse the team's Forgejo
     * (public repos only) — applied by re-rendering the zone compose ({@code REQUIRE_SIGNIN_VIEW}) and
     * {@code up -d}, a few seconds' Forgejo restart. {@code repoDefaultPublic}: where new repos start.
     */
    public void setGitVisibility(String slug, boolean gitPublic, boolean repoDefaultPublic) {
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
        zone.setGitPublic(gitPublic);
        zone.setRepoDefaultPublic(repoDefaultPublic);
        zones.save(zone);
        // always apply (a no-op when nothing changed): repairs a team whose earlier apply never took
        applyZoneCompose(zone, false);
        String problem = syncOrgVisibility(slug);
        if (problem != null) {
            throw new IllegalStateException("saved, but the team's org is not " + orgVisibility(slug) + " in Forgejo yet: " + problem);
        }
        // Verify what an anonymous visitor really gets; if Forgejo still demands sign-in, recreate it once.
        if (gitPublic && !anonymousCanViewOrg(slug)) {
            applyZoneCompose(zone, true);
            syncOrgVisibility(slug);
            if (!anonymousCanViewOrg(slug)) {
                throw new IllegalStateException("saved and the org is public, but Forgejo still refuses anonymous visitors"
                        + " (HTTP " + forgejo.getAnonymous(slug, "/orgs/" + slug).status() + ") — check its REQUIRE_SIGNIN_VIEW setting");
            }
        }
    }

    private void applyZoneCompose(Zone zone, boolean recreateForgejo) {
        var args = recreateForgejo ? new String[] {"up", "-d", "--force-recreate", "forgejo"} : new String[] {"up", "-d"};
        try (var hold = moveLock.enter(zone.slug())) {
            var r = docker.compose(dockerHost(zone), "zone-" + zone.slug(), render.zoneCompose(zone).toString(), args);
            if (!r.ok()) {
                throw new IllegalStateException("saved, but applying it to the team's git failed: " + r.stderr());
            }
        }
    }

    /**
     * Brings one team's Forgejo up to the current compose template, leaving the CI engine and runner alone.
     * Compose recreates it only if its configuration changed, so this is safe to repeat.
     */
    public void applyForgejoSettings(Zone zone) {
        try (var hold = moveLock.enter(zone.slug())) {
            var r = docker.compose(dockerHost(zone), "zone-" + zone.slug(), render.zoneCompose(zone).toString(),
                    "up", "-d", "--no-deps", "forgejo");
            if (!r.ok()) {
                throw new IllegalStateException(r.stderr().isBlank() ? r.stdout() : r.stderr());
            }
        }
    }

    /** Waits (Forgejo may be restarting) for an unauthenticated request for the org to succeed. */
    private boolean anonymousCanViewOrg(String slug) {
        for (int i = 0; i < 30; i++) {
            var r = forgejo.getAnonymous(slug, "/orgs/" + slug);
            if (r.ok()) {
                return true;
            }
            if (r.status() == 401 || r.status() == 403 || r.status() == 404) {
                // answered, and refused — but a restarting Forgejo can also answer oddly; give it a few tries
                if (i >= 4) {
                    return false;
                }
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /**
     * Forgejo 11 ignores {@code visibility} on {@code PATCH /orgs/{org}} (HTTP 200, nothing changes; fixed
     * by 15.0). Its image ships {@code sqlite3}, so set it in the database directly — taking effect
     * immediately, no restart. {@code user.type = 1} is an organisation; visibility 0 = public, 2 = private.
     * Returns whether the command ran; callers re-read the org to confirm.
     */
    private boolean forceOrgVisibilityInDb(String slug, String visibility) {
        int v = "public".equals(visibility) ? 0 : 2;
        String name = slug.toLowerCase(Locale.ROOT).replace("'", "''");
        try {
            var r = compose(slug, "exec", "-T", "-u", "git", "forgejo", "sqlite3", "-cmd", ".timeout 10000",
                    "/data/gitea/gitea.db",
                    "update user set visibility=" + v + " where type=1 and lower_name='" + name + "';");
            if (!r.ok()) {
                log.warn("zone {}: could not set org visibility in the database: {}", slug, r.stderr());
            }
            return r.ok();
        } catch (RuntimeException e) {
            log.warn("zone {}: could not set org visibility in the database: {}", slug, e.getMessage());
            return false;
        }
    }

    /**
     * Sets the zone's org to the stored visibility and <em>verifies</em> it. Forgejo has usually just
     * been restarted (REQUIRE_SIGNIN_VIEW), so wait for its API first, then retry the patch.
     * Returns null on success, else why it didn't take.
     */
    private String syncOrgVisibility(String slug) {
        String want = orgVisibility(slug);
        String last = "Forgejo did not answer";
        for (int i = 0; i < 30; i++) {
            var cur = forgejo.get(slug, "/orgs/" + slug);
            if (cur.ok()) {
                if (want.equals(cur.body().path("visibility").asText(""))) {
                    return null;
                }
                var patched = forgejo.patch(slug, "/orgs/" + slug, Map.of("visibility", want));
                last = patched.ok() ? "Forgejo accepted the change but still reports '"
                        + (patched.body() == null ? "" : patched.body().path("visibility").asText("")) + "'"
                        : "Forgejo said (%d): %s".formatted(patched.status(), patched.message());
                if (patched.ok() && patched.body() != null && want.equals(patched.body().path("visibility").asText(""))) {
                    return null;
                }
                if (patched.ok() && forceOrgVisibilityInDb(slug, want)) {
                    var again = forgejo.get(slug, "/orgs/" + slug);
                    if (again.ok() && want.equals(again.body().path("visibility").asText(""))) {
                        return null;
                    }
                }
            } else {
                last = "Forgejo said (%d): %s".formatted(cur.status(), cur.message());
                if (cur.status() == 404) {
                    ensureOrg(slug);   // org missing — create it with the right visibility
                }
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
        }
        log.warn("zone {}: org visibility {} did not apply: {}", slug, want, last);
        return last;
    }

    // --- Forgejo repos -----------------------------------------------------

    public record RepoView(String owner, String name, String fullName, String htmlUrl, String cloneUrl,
                           String description, String version) {}

    /** Every repo in the zone's org — all repos are org-owned, so every zone user can see them. */
    public List<RepoView> repos(String slug) {
        ensureOrg(slug);
        migrateBotRepos(slug);
        var res = forgejo.get(slug, "/orgs/" + slug + "/repos?limit=50");
        fixRepoVisibility(slug, res.body());
        List<RepoView> out = new ArrayList<>();
        if (res.ok() && res.body() != null && res.body().isArray()) {
            for (JsonNode r : res.body()) {
                String name = r.path("name").asText("");
                protection.protect(slug, name); // self-heal: catches a repo that predates this protection
                out.add(toRepoView(slug, r));
            }
        }
        return out;
    }

    /** One repo's own info — for its management page, without fetching every repo in the org to get it. */
    public RepoView repoInfo(String slug, String repo) {
        var res = forgejo.get(slug, "/repos/%s/%s".formatted(slug, repo));
        return toRepoView(slug, res.body());
    }

    private RepoView toRepoView(String slug, JsonNode r) {
        String owner = slug;
        String name = r.path("name").asText("");
        int[] v = ReleaseService.latestSemver(
                forgejo.get(slug, "/repos/%s/%s/tags?limit=50".formatted(owner, name)).body());
        String version = (v[0] == 0 && v[1] == 0 && v[2] == 0)
                ? "no releases yet" : "v%d.%d.%d".formatted(v[0], v[1], v[2]);
        return new RepoView(owner, name, r.path("full_name").asText(""), r.path("html_url").asText(""),
                r.path("clone_url").asText(""), r.path("description").asText(""), version);
    }

    /** One file from an app repo at {@code ref}, as raw text — via the Forgejo contents API. */
    private java.util.Optional<String> repoFile(String slug, String repo, String path, String ref) {
        String r = (ref == null || ref.isBlank()) ? "main" : ref;
        var res = forgejo.get(slug, "/repos/%s/%s/contents/%s?ref=%s"
                .formatted(slug, repo, path, java.net.URLEncoder.encode(r, StandardCharsets.UTF_8)));
        if (res.ok() && res.body() != null && res.body().hasNonNull("content")) {
            String b64 = res.body().get("content").asText().replaceAll("\\s", "");
            return java.util.Optional.of(new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8));
        }
        return java.util.Optional.empty();
    }

    /**
     * The app repo's own {@code compose.yaml} (or {@code compose.yml} /
     * {@code docker-compose.y*ml}), at {@code ref}, as raw text — for
     * {@link net.dublinux.ignition.app.AppComposeBuilder}. {@code compose.override.yaml}
     * is deliberately never read (it's local-dev only). Empty if the repo has none.
     */
    public java.util.Optional<String> appCompose(String slug, String repo, String ref) {
        for (String file : net.dublinux.ignition.app.AppComposeBuilder.COMPOSE_FILENAMES) {
            var content = repoFile(slug, repo, file, ref);
            if (content.isPresent()) {
                return content;
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * The app repo's {@code .env} at {@code ref} — {@code KEY=VALUE} runtime
     * config merged into the deployed web container. Read at the deploy ref, so
     * a PR branch's {@code .env} is what its preview gets. {@code .env.local} is
     * never read (local-dev only). Empty if the repo has none.
     */
    public java.util.Optional<String> appEnv(String slug, String repo, String ref) {
        return repoFile(slug, repo, ".env", ref);
    }

    /** Repo description is a plain Forgejo repo setting — the bot's own token is enough, no PAT needed. */
    public ForgejoClient.Response updateRepoDescription(String slug, String repo, String description) {
        return forgejo.patch(slug, "/repos/" + slug + "/" + repo, Map.of("description", description));
    }

    // --- issues / branches / pull requests, as the calling user's own PAT ---
    //
    // Every action here is attributed to the real person, not ignition-bot —
    // it authenticates with the caller's own personal access token (minted
    // in ensureGitAccess, decrypted with a key derived from their own
    // userId). null/blank if they have no PAT on file yet (shouldn't happen
    // for an existing member — the team console page self-heals this on
    // every load — but a stale/undecryptable row is treated as absent, same
    // as everywhere else this cipher is used).

    /** The calling user's own PAT for this team, or {@code null} if they have none yet. */
    public String myPat(String slug, String email, java.util.UUID userId) {
        String username = gitUsername(slug, email);
        String pat = zones.userSecret(slug, "git_pat_" + username, userId);
        return pat.isBlank() ? null : pat;
    }

    /**
     * Every branch here traces back to an issue — its name is always derived
     * the same deterministic way, so nothing about the branch/PR/merge chain
     * for an issue ever needs to be stored; it's re-derived from the issue
     * number and title every time.
     *
     * <p>Cut to {@link #MAX_BRANCH_NAME}, because Forgejo refuses a longer
     * name in its API and web UI. A name that already fits is left exactly as
     * it was, so existing branches still match their issue.
     */
    public static String issueBranch(int number, String title) {
        String name = number + "-" + TeamNameSuggester.slugify(title);
        return name.length() <= MAX_BRANCH_NAME
                ? name
                : name.substring(0, MAX_BRANCH_NAME).replaceAll("-+$", "");
    }

    static final int MAX_BRANCH_NAME = 100;

    public record IssueView(int number, String title, String body, String htmlUrl, String branchName) {}

    /**
     * Open issues on a repo — not pull requests, even though Forgejo shares
     * the tracker between them (a PR is stored as an issue with extra data,
     * and shows up in this same endpoint's results). Seen live: a PR opened
     * for issue #1 showed up as a second row, issue #2, with the PR's own
     * title — meaning the previous filter, {@code type=issue} (singular),
     * wasn't a value Forgejo actually recognized and was silently ignored,
     * so every PR came back indistinguishable from a plain issue.
     * {@code type=issues} (plural) is my best correction from memory of the
     * API shape, not verified against a live swagger doc — so the
     * {@code pull_request} check below filters again client-side regardless,
     * since every issue object reliably carries that field (present only on
     * a PR) and one query param already turned out to be wrong once.
     */
    public List<IssueView> issues(String slug, String repo) {
        var res = forgejo.get(slug, "/repos/%s/%s/issues?type=issues&state=open&limit=50".formatted(slug, repo));
        List<IssueView> out = new ArrayList<>();
        if (res.ok() && res.body() != null && res.body().isArray()) {
            java.util.Set<String> existing = null;
            for (JsonNode i : res.body()) {
                if (i.hasNonNull("pull_request")) {
                    continue; // a PR, not a plain issue — see above
                }
                int number = i.path("number").asInt();
                String title = i.path("title").asText("");
                if (existing == null) {
                    existing = branchNames(slug, repo).orElse(null);
                }
                out.add(new IssueView(number, title, i.path("body").asText(""), i.path("html_url").asText(""),
                        existing == null ? issueBranch(number, title) : branchAmong(existing, number, title)));
            }
            if (existing != null) { // can't tell what exists — don't guess
                ensureIssueBranches(slug, repo, out, existing);
            }
        }
        return out;
    }

    /**
     * The branch of an issue. Its name was made from the title the issue was opened with, which may have been
     * edited since, so fall back to the branch that starts with the issue's number.
     */
    public String branchFor(String slug, String repo, int number, String title) {
        return branchNames(slug, repo).map(names -> branchAmong(names, number, title))
                .orElseGet(() -> issueBranch(number, title));
    }

    private static String branchAmong(java.util.Set<String> existing, int number, String title) {
        String expected = issueBranch(number, title);
        if (existing.contains(expected)) {
            return expected;
        }
        return existing.stream().filter(b -> b.startsWith(number + "-")).sorted().findFirst().orElse(expected);
    }

    /** Empty if Forgejo can't be asked. */
    private java.util.Optional<java.util.Set<String>> branchNames(String slug, String repo) {
        java.util.Set<String> names = new java.util.HashSet<>();
        for (int page = 1; page <= 20; page++) { // Forgejo returns at most 50 a page
            var res = forgejo.get(slug, "/repos/%s/%s/branches?limit=50&page=%d".formatted(slug, repo, page));
            if (!res.ok() || res.body() == null || !res.body().isArray()) {
                return java.util.Optional.empty();
            }
            res.body().forEach(b -> names.add(b.path("name").asText("")));
            if (res.body().size() < 50) {
                break;
            }
        }
        return java.util.Optional.of(names);
    }

    /** Edits an issue as the person doing it. Its branch keeps its name. */
    public ForgejoClient.Response editIssue(String slug, String repo, String email, java.util.UUID userId,
                                            int number, String title, String body) {
        moveLock.requireNotMoving(slug, repo);
        return forgejo.patchAsUser(slug, "/repos/%s/%s/issues/%d".formatted(slug, repo, number),
                Map.of("title", title, "body", body == null ? "" : body), myPat(slug, email, userId));
    }

    /**
     * Gives every open issue in the team its branch, without anyone looking at it. An issue opened outside the
     * console (Forgejo's own UI, the API, {@code tea}) has none until this runs. A project being moved between
     * teams is left alone: its branches are compared with the copy.
     */
    public void createMissingIssueBranches(String slug) {
        var res = forgejo.get(slug, "/orgs/" + slug + "/repos?limit=50");
        if (!res.ok() || res.body() == null || !res.body().isArray()) {
            return;
        }
        for (JsonNode r : res.body()) {
            if (r.path("open_issues_count").asInt() == 0) {
                continue;
            }
            String repo = r.path("name").asText("");
            try {
                moveLock.requireNotMoving(slug, repo);
            } catch (net.dublinux.ignition.move.MoveLock.ProjectIsMoving e) {
                continue;
            }
            issues(slug, repo);
        }
    }

    /**
     * An open issue always has its branch — but a re-opened issue doesn't:
     * closing one deletes the branch (see {@link #closePrForIssue}), and
     * Forgejo's own reopen doesn't bring it back. Nothing tells us about a
     * new or reopened issue (no webhook), so this runs whenever open issues
     * are listed, by a page or by {@link IssueBranchKeeper}: any open issue
     * whose derived branch is missing gets it created off {@code main}. Best-effort, as the bot —
     * a failure is logged and retried on the next listing.
     */
    private void ensureIssueBranches(String slug, String repo, List<IssueView> open, java.util.Set<String> existing) {
        for (IssueView i : open) {
            if (existing.contains(i.branchName())) {
                continue;
            }
            var created = forgejo.post(slug, "/repos/%s/%s/branches".formatted(slug, repo),
                    Map.of("new_branch_name", i.branchName(), "old_branch_name", "main"));
            if (created.ok()) {
                log.info("zone {}: recreated missing branch {} for open issue #{} on {}", slug, i.branchName(), i.number(), repo);
            } else {
                log.warn("zone {}: open issue #{} on {} has no branch {} and recreating it failed: {}",
                        slug, i.number(), repo, i.branchName(), created.message());
            }
        }
    }

    /**
     * Opening an issue always creates its branch too — {@code <number>-<slugified-title>}
     * off {@code main} — there's deliberately no other way to create a branch
     * here, so every branch traces back to the issue that justified it.
     */
    public record IssueOpenResult(boolean ok, int number, String branchName, String message) {}

    public IssueOpenResult createIssue(String slug, String repo, String email, java.util.UUID userId,
                                       String title, String body) {
        var res = forgejo.postAsUser(slug, "/repos/%s/%s/issues".formatted(slug, repo),
                Map.of("title", title, "body", body == null ? "" : body), myPat(slug, email, userId));
        if (!res.ok()) {
            return new IssueOpenResult(false, 0, null, res.message());
        }
        int number = res.body().path("number").asInt();
        String branchName = issueBranch(number, title);
        var branchRes = createBranch(slug, repo, email, userId, branchName, "main");
        if (!branchRes.ok()) {
            log.warn("zone {}: issue #{} opened on {}/{} but branch {} failed: {}",
                    slug, number, slug, repo, branchName, branchRes.message());
            return new IssueOpenResult(true, number, null,
                    "issue opened, but branch creation failed: " + branchRes.message());
        }
        return new IssueOpenResult(true, number, branchName, "");
    }

    /** Not exposed on its own — only {@link #createIssue} calls this, so every branch traces back to an issue. */
    private ForgejoClient.Response createBranch(String slug, String repo, String email, java.util.UUID userId,
                                                String newBranchName, String fromBranch) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("new_branch_name", newBranchName);
        if (fromBranch != null && !fromBranch.isBlank()) {
            body.put("old_branch_name", fromBranch);
        }
        return forgejo.postAsUser(slug, "/repos/%s/%s/branches".formatted(slug, repo), body, myPat(slug, email, userId));
    }

    public record PullView(int number, String title, String head, String base, boolean mergeable, String htmlUrl) {}

    /** Open PR numbers for a repo — cheap (no per-PR mergeability probe). {@code null} if the repo/API is unreachable. */
    public java.util.Set<Integer> openPullNumbers(String slug, String repo) {
        var res = forgejo.get(slug, "/repos/%s/%s/pulls?state=open&limit=50".formatted(slug, repo));
        if (!res.ok() || res.body() == null || !res.body().isArray()) {
            return null;
        }
        java.util.Set<Integer> out = new java.util.HashSet<>();
        res.body().forEach(p -> out.add(p.path("number").asInt()));
        return out;
    }

    /** The head commit of PR {@code number} — what a preview of it was built from. Empty if the PR can't be read. */
    public java.util.Optional<String> pullHeadSha(String slug, String repo, int number) {
        var res = forgejo.get(slug, "/repos/%s/%s/pulls/%d".formatted(slug, repo, number));
        if (!res.ok() || res.body() == null) {
            return java.util.Optional.empty();
        }
        String sha = res.body().path("head").path("sha").asText("");
        return sha.isBlank() ? java.util.Optional.empty() : java.util.Optional.of(sha);
    }

    /** Best-effort delete of a container package tag (a preview's {@code :pr-<n>}). */
    public void deletePackageTag(String slug, String repo, String tag) {
        var res = forgejo.delete(slug, "/packages/%s/container/%s/%s".formatted(slug, repo, tag));
        if (!res.ok() && res.status() != 404) {
            log.warn("zone {}: deleting package {} :{} failed ({}): {}", slug, repo, tag, res.status(), res.message());
        }
    }

    public List<PullView> pulls(String slug, String repo) {
        var res = forgejo.get(slug, "/repos/%s/%s/pulls?state=open&limit=50".formatted(slug, repo));
        List<PullView> out = new ArrayList<>();
        if (res.ok() && res.body() != null && res.body().isArray()) {
            for (JsonNode p : res.body()) {
                int number = p.path("number").asInt();
                String head = p.path("head").path("ref").asText("");
                String base = p.path("base").path("ref").asText("");
                // The list endpoint's own `mergeable` field isn't live —
                // reported enabled for a PR that Forgejo's own UI shows only
                // "Close" for, confirmed live. Fetch it per PR from the
                // single-PR endpoint instead, which actually computes it fresh.
                boolean noConflicts = forgejo.get(slug, "/repos/%s/%s/pulls/%d".formatted(slug, repo, number))
                        .body().path("mergeable").asBoolean(false);
                // Still not enough on its own, though: "mergeable" means "no
                // conflicts", not "there's something to merge" — a branch
                // identical to base trivially has no conflicts, so it still
                // reported true for exactly that case. hasDiff() below is a
                // second, independent check for an actual diff between the two.
                boolean mergeable = noConflicts && hasDiff(slug, repo, base, head);
                out.add(new PullView(number, p.path("title").asText(""), head, base, mergeable,
                        p.path("html_url").asText("")));
            }
        }
        return out;
    }

    /**
     * Whether {@code head} actually differs from {@code base} — via
     * Forgejo/Gitea's compare endpoint. {@code commits} as an array on the
     * response is my best recollection of that endpoint's shape, not
     * verified against a live instance; if this misbehaves (always true, or
     * always false), that field is the first thing to check. Fails open
     * (returns true) on anything unexpected, so a shape mismatch here can't
     * make an actually-mergeable PR look permanently blocked — worst case is
     * back to the original "no conflicts" check alone.
     */
    private boolean hasDiff(String slug, String repo, String base, String head) {
        var res = forgejo.get(slug, "/repos/%s/%s/compare/%s...%s".formatted(slug, repo, base, head));
        JsonNode commits = res.body() == null ? null : res.body().path("commits");
        return commits == null || !commits.isArray() || !commits.isEmpty();
    }

    /**
     * Opens a PR for an issue's branch into {@code main} — the only target,
     * always. {@code Closes #<n>} in the body is Forgejo/Gitea's own
     * close-on-merge keyword, so merging the PR closes the issue too, with
     * no separate step.
     */
    public ForgejoClient.Response openPrForIssue(String slug, String repo, String email, java.util.UUID userId,
                                                 int issueNumber, String issueTitle) {
        return createPullRequest(slug, repo, email, userId, issueTitle,
                branchFor(slug, repo, issueNumber, issueTitle), "main", "Closes #" + issueNumber);
    }

    /** Not exposed on its own — only {@link #openPrForIssue} calls this. */
    private ForgejoClient.Response createPullRequest(String slug, String repo, String email, java.util.UUID userId,
                                                      String title, String head, String base, String body) {
        return forgejo.postAsUser(slug, "/repos/%s/%s/pulls".formatted(slug, repo),
                Map.of("title", title, "head", head, "base", base == null || base.isBlank() ? "main" : base,
                        "body", body == null ? "" : body),
                myPat(slug, email, userId));
    }

    /** Merges the open PR for an issue's branch — found by matching {@code pulls()} on the derived branch name. */
    public ForgejoClient.Response mergePrForIssue(String slug, String repo, String email, java.util.UUID userId,
                                                  int issueNumber, String issueTitle) {
        String branch = branchFor(slug, repo, issueNumber, issueTitle);
        String pat = myPat(slug, email, userId);
        var pr = pulls(slug, repo).stream()
                .filter(p -> p.head().equals(branch))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no open PR for issue #" + issueNumber + " yet"));
        if (pat == null) {
            throw new IllegalArgumentException("you have no git token for this team yet, so you cannot merge");
        }
        var mergeRes = mergePullRequest(slug, repo, email, pr.number());
        if (mergeRes.ok()) {
            // Belt-and-braces: delete_branch_after_merge above is a real
            // Gitea/Forgejo API option, but this session has had more than
            // one field on this API not behave as documented — a harmless
            // no-op (404) if Forgejo already deleted it, actual cleanup if not.
            var branchRes = forgejo.deleteAsUser(slug, "/repos/%s/%s/branches/%s".formatted(slug, repo, branch), pat);
            if (!branchRes.ok() && branchRes.status() != 404) {
                log.warn("zone {}: PR merged for issue #{} but deleting branch {} failed ({}): {}",
                        slug, issueNumber, branch, branchRes.status(), branchRes.message());
            }
        }
        return mergeRes;
    }

    /** Merges an open PR that no issue stands behind, such as a workflow refresh. */
    public ForgejoClient.Response mergePull(String slug, String repo, String email, java.util.UUID userId, int number) {
        if (myPat(slug, email, userId) == null) {
            throw new IllegalArgumentException("you have no git token for this team yet, so you cannot merge");
        }
        return mergePullRequest(slug, repo, email, number);
    }

    /**
     * Not exposed on its own — only {@link #mergePrForIssue} and {@link #mergePull} call this. Merged by the bot, the only account
     * {@code main} lets merge, so the caller must already have checked who is asking. The message names them.
     */
    private ForgejoClient.Response mergePullRequest(String slug, String repo, String email, int index) {
        return forgejo.post(slug, "/repos/%s/%s/pulls/%d/merge".formatted(slug, repo, index),
                Map.of("Do", "merge", "delete_branch_after_merge", true,
                        "MergeMessageField", "Merged by " + gitUsername(slug, email)));
    }

    /**
     * Closes the open PR for an issue's branch without merging it — the
     * escape hatch for exactly the case Forgejo's own UI shows only "Close"
     * for (a branch with nothing to merge): rather than a merge attempt that
     * can only ever 405, just close it. Found the same way merging finds it —
     * by matching the derived branch name, not a stored PR number.
     *
     * <p>Deliberately terminal, not a way to retry: also closes the issue
     * itself and deletes the branch, so this issue drops out of the open
     * list and there's nothing left to ever open another PR against — no
     * half-abandoned branch sitting around, no way back into a PR that only
     * ever 405'd. If the work still needs doing, that's a new issue.
     */
    public ForgejoClient.Response closePrForIssue(String slug, String repo, String email, java.util.UUID userId,
                                                  int issueNumber, String issueTitle) {
        String branch = branchFor(slug, repo, issueNumber, issueTitle);
        String pat = myPat(slug, email, userId);
        var pr = pulls(slug, repo).stream()
                .filter(p -> p.head().equals(branch))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no open PR for issue #" + issueNumber + " yet"));
        var closeRes = forgejo.patchAsUser(slug, "/repos/%s/%s/pulls/%d".formatted(slug, repo, pr.number()),
                Map.of("state", "closed"), pat);
        if (!closeRes.ok()) {
            return closeRes;
        }
        var branchRes = forgejo.deleteAsUser(slug, "/repos/%s/%s/branches/%s".formatted(slug, repo, branch), pat);
        if (!branchRes.ok()) {
            log.warn("zone {}: PR closed for issue #{} but deleting branch {} failed ({}): {}",
                    slug, issueNumber, branch, branchRes.status(), branchRes.message());
        }
        var issueRes = forgejo.patchAsUser(slug, "/repos/%s/%s/issues/%d".formatted(slug, repo, issueNumber),
                Map.of("state", "closed"), pat);
        if (!issueRes.ok()) {
            log.warn("zone {}: PR closed for issue #{} but closing the issue itself failed ({}): {}",
                    slug, issueNumber, issueRes.status(), issueRes.message());
        }
        return closeRes;
    }

    /**
     * Every app listens on this port inside its container — Traefik routes
     * to it directly over the docker network (no host port is ever
     * published, so there's nothing to "expose"). Not user-configurable:
     * one fewer knob that has to agree with the Dockerfile's {@code EXPOSE}.
     * The container also gets it as a {@code PORT} env var, so an app can
     * just honor {@code $PORT} instead of hardcoding it.
     */
    public static final int APP_PORT = 8080;

    /**
     * "Create an app" — an app <em>is</em> its repo. Creates the repo in the
     * zone's org (private or public per the team's default for new repos,
     * recorded in the database so the visibility can be self-healed), then
     * seeds it with a starter {@code Dockerfile} +
     * page and the deploy workflow, and sets the repo variables/secrets that
     * workflow needs — so the team can clone, push, and hit Release with
     * nothing to configure by hand.
     *
     * <p>Idempotent: run against a name that already exists it re-applies the
     * variables/secrets (and any starter file still missing), so "Create app"
     * doubles as "repair this app's deploy config" — the way a fix to what we
     * seed (e.g. a renamed {@code IGNITION_FORGE_TOKEN}) reaches apps made before it.
     */
    public ForgejoClient.Response createApp(String slug, String name, String description) {
        return createApp(slug, name, description, name);
    }

    /**
     * Turns a free-form app name ("My Cool App!") into the repo-safe key used
     * everywhere else: lowercase {@code [a-z0-9-]}, runs of anything else
     * collapsed to one dash, no leading/trailing dash, at most 40 chars.
     * Returns "" if nothing usable is left.
     */
    public static String sanitizeAppName(String raw) {
        String s = java.text.Normalizer.normalize(raw == null ? "" : raw, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+", "");
        if (s.length() > 40) {
            s = s.substring(0, 40);
        }
        return s.replaceAll("-+$", "");
    }

    /**
     * The name of the repo secret that carries the zone bot's token. <b>Not</b> {@code FORGEJO_TOKEN}: Forgejo 15
     * refuses to store a secret whose name starts with {@code FORGEJO_} (HTTP 400 "invalid secret name" — the same
     * rule as {@code GITEA_} and {@code GITHUB_}), though 11 accepted it. After that upgrade a repo seeded with the old
     * name got no secret, the workflow fell back to the per-run token, and every push died with {@code unauthorized:
     * reqPackageAccess}. The workflows read this name first and the old one second, so repos seeded before the
     * upgrade (whose old secret survived) keep working until they are refreshed.
     */
    public static final String REGISTRY_TOKEN_SECRET = "IGNITION_FORGE_TOKEN";

    /** Prefixes Forgejo reserves for itself; a secret that starts with one is refused (verified on 15.0). */
    private static final java.util.List<String> RESERVED_SECRET_PREFIXES = java.util.List.of("FORGEJO_", "GITEA_", "GITHUB_");

    static boolean validSecretName(String name) {
        return RESERVED_SECRET_PREFIXES.stream().noneMatch(name::startsWith);
    }

    /**
     * The repo variables and secrets the deploy and PR-preview workflows read — set on "Create app", and re-applied
     * to every repo by the zone-wide refresh (so a fix to what we seed reaches apps made before it).
     * Returns {@code false} if a secret could not be stored; that is never silent, because CI would then fall back
     * to a token that cannot push.
     */
    boolean seedDeployConfig(String slug, String name, Zone zone) {
        setVar(slug, name, "REGISTRY", zone.gitHost());
        setVar(slug, name, "CONTROL_URL", props.getPublicUrl().replaceAll("/+$", ""));
        setVar(slug, name, "APP_NAME", name);
        setVar(slug, name, "APP_PORT", Integer.toString(APP_PORT));
        boolean ok = setSecret(slug, name, "DEPLOY_TOKEN", zones.secret(slug, "deploy-token"));

        // Registry auth for `docker push` in the deploy workflow. The per-run Actions token (github.token) can't
        // write to Forgejo's container registry — verified on 15.0: it can't even open an upload (401), however the
        // job's `permissions:` are set. So CI gets a real token, but anyone who can push a branch can read it: it is
        // the organisation's CI account's, which can push images and comment, never the bot's.
        String ciToken = access.ciToken(slug);
        if (ciToken.isBlank()) {
            return false;
        }
        setVar(slug, name, "REGISTRY_USER", TeamAccess.ciUser(slug));
        ok &= setSecret(slug, name, REGISTRY_TOKEN_SECRET, ciToken);
        // Repos seeded before Forgejo 15 may still hold the bot's token under the old name. Gone already is fine.
        forgejo.delete(slug, "/repos/" + slug + "/" + name + "/actions/secrets/FORGEJO_TOKEN");
        return ok;
    }

    /**
     * Sets up a repo that arrived from another team as one of this team's apps: the variables and secrets its
     * workflows read (with this team's credentials), the preview label and the protected {@code main}.
     */
    public boolean adoptRepo(String slug, String name) {
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalStateException("no such zone: " + slug));
        boolean ok = seedDeployConfig(slug, name, zone);
        ensureLabel(slug, name, "deploy-preview", "3fb950", "Deploy this PR to a throwaway preview environment");
        protection.protect(slug, name);
        return ok;
    }

    /** {@code name} must already be the sanitised key; {@code displayName} is what the person typed. */
    public ForgejoClient.Response createApp(String slug, String name, String description, String displayName) {
        moveLock.requireNotMoving(slug, name);
        ensureOrg(slug);
        ForgejoClient.Response repo = forgejo.post(slug, "/orgs/" + slug + "/repos", Map.of(
                "name", name, "description", description == null ? "" : description,
                "private", !zones.find(slug).map(Zone::repoDefaultPublic).orElse(false), "auto_init", true));
        boolean existed = repo.status() == 409;
        if (!repo.ok() && !existed) {
            return repo;
        }
        if (!existed) {   // record it, so the self-heal has the truth
            setRepoPublic(slug, name, zones.find(slug).map(Zone::repoDefaultPublic).orElse(false));
        }
        if (existed) {
            log.info("zone {}: app {} already exists — re-applying deploy config", slug, name);
        }
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalStateException("no such zone: " + slug));

        if (!existed) {
            putFile(slug, name, ".forgejo/workflows/deploy.yml", scaffold("deploy.yml"),
                    "ignition: add the deploy workflow");
        }
        putFile(slug, name, "Dockerfile", scaffold("Dockerfile"), "ignition: starter Dockerfile");
        putFile(slug, name, "nginx.conf", scaffold("nginx.conf"), "ignition: starter nginx config");
        putFile(slug, name, "index.html", scaffold("index.html"), "ignition: starter page");
        putFile(slug, name, "compose.yaml", scaffold("compose.yaml"),
                "ignition: add compose.yaml (what Ignition deploys)");
        putFile(slug, name, "compose.override.yaml", scaffold("compose.override.yaml"),
                "ignition: add compose.override.yaml (local dev only)");
        putFile(slug, name, ".env", scaffold("app.env"),
                "ignition: add .env (runtime config, read at the deployed commit)");
        putFile(slug, name, ".gitignore", scaffold("gitignore"), "ignition: add .gitignore");
        if (!existed) {   // only a new project: the team's own copy is theirs to edit
            putFile(slug, name, SKILL_PATH, scaffold("ignition-workflow-skill.md"),
                    "ignition: add the ignition-workflow skill for Claude Code");
        }
        if (!existed) {
            putFile(slug, name, ".forgejo/workflows/pr-preview.yml", scaffold("pr-preview.yml"),
                    "ignition: add the PR-preview workflow (deploy-preview label)");
        } else {
            refreshWorkflows(slug, name); // existing repo: updates go through a PR, not main
        }
        ensureLabel(slug, name, "deploy-preview", "3fb950",
                "Deploy this PR to a throwaway preview environment");

        boolean configured = seedDeployConfig(slug, name, zone);

        if (configured && !displayName.equals(name)) {
            var key = new net.dublinux.ignition.app.DeployedApp.Key(slug, name);
            var cfg = appConfigs.findById(key).orElseGet(() -> new net.dublinux.ignition.app.AppConfig(slug, name, null));
            cfg.setDisplayName(displayName);
            appConfigs.save(cfg);
        }

        // After seeding, not before — the scaffold commits above go straight
        // to main themselves, so protecting it first would just block them.
        protection.protect(slug, name);

        if (!configured) {
            // The repo exists and the rest was applied, but CI cannot push without the token: say so, don't claim success.
            return new ForgejoClient.Response(502, tools.jackson.databind.json.JsonMapper.builder().build().createObjectNode().put("message",
                    "created " + name + ", but Forgejo refused to store its CI secrets — pushes from CI will fail "
                            + "(see the control-plane log)"));
        }
        // A 409 from the create is expected on a repair run — the config above
        // still applied, so report success to the console.
        return existed
                ? forgejo.get(slug, "/repos/" + slug + "/" + name)
                : repo;
    }

    /**
     * "Delete app" — an app <em>is</em> its repo, so this drops the whole
     * Forgejo repo: code, history, issues, PRs, releases, packages. The
     * caller stops any live deployment first ({@link net.dublinux.ignition.app.AppService#undeploy});
     * this is just the repo. Irreversible. A 404 means it was already gone —
     * still a success from the console's point of view.
     */
    public ForgejoClient.Response deleteApp(String slug, String name) {
        moveLock.requireNotMoving(slug, name);
        var res = forgejo.delete(slug, "/repos/" + slug + "/" + name);
        if (res.ok()) {
            log.info("zone {}: app {} deleted (repo removed)", slug, name);
        } else if (res.status() != 404) {
            log.warn("zone {}: deleting app {} failed ({}): {}", slug, name, res.status(), res.message());
        }
        return res;
    }

    /**
     * Protects every repo of the team (see {@link RepoProtection}); returns those Forgejo would not protect. A repo
     * made in the last few minutes is left for next time: it may still be receiving its first commits.
     */
    public List<String> protectRepos(String slug) {
        List<String> failed = new ArrayList<>();
        for (int page = 1; page <= 20; page++) {
            var res = forgejo.get(slug, "/orgs/" + slug + "/repos?limit=50&page=" + page);
            if (!res.ok() || res.body() == null || res.body().isEmpty()) {
                break;
            }
            for (JsonNode r : res.body()) {
                String name = r.path("name").asText("");
                if (justCreated(r.path("created_at").asText(""))) {
                    continue;
                }
                try {
                    moveLock.requireNotMoving(slug, name);
                } catch (RuntimeException moving) {
                    continue;
                }
                if (!protection.protect(slug, name)) {
                    failed.add(name);
                }
            }
        }
        return failed;
    }

    private static boolean justCreated(String createdAt) {
        try {
            return java.time.OffsetDateTime.parse(createdAt).toInstant()
                    .isAfter(java.time.Instant.now().minus(java.time.Duration.ofMinutes(10)));
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    /** Create a repo label if it isn't there yet — labels aren't unique by name in Forgejo, so check first. */
    private void ensureLabel(String slug, String repo, String labelName, String color, String description) {
        var existing = forgejo.get(slug, "/repos/" + slug + "/" + repo + "/labels");
        if (existing.ok() && existing.body() != null && existing.body().isArray()) {
            for (JsonNode l : existing.body()) {
                if (labelName.equals(l.path("name").asText())) {
                    return;
                }
            }
        }
        var res = forgejo.post(slug, "/repos/" + slug + "/" + repo + "/labels",
                Map.of("name", labelName, "color", color, "description", description));
        if (!res.ok()) {
            log.warn("zone {}: creating label {} on {} failed ({}): {}",
                    slug, labelName, repo, res.status(), res.message());
        }
    }

    /** Branch the workflow refresh commits to; one standing PR per repo, reused across re-runs. */
    static final String REFRESH_BRANCH = "ignition/refresh-workflows";
    private static final String SKILL_PATH = ".claude/skills/ignition-workflow/SKILL.md";
    private static final java.util.List<String> MANAGED_WORKFLOWS = java.util.List.of("deploy.yml", "pr-preview.yml");

    /** What a refresh did for one repo. {@code prUrl} is set when a PR is open. */
    public record RefreshResult(String repo, boolean upToDate, boolean failed, String prUrl) {}

    /**
     * Brings the platform-owned workflows (deploy, pr-preview) in one repo up to
     * the current scaffold <em>through a pull request</em> — {@code main} is
     * protected, and the team should see and merge the change anyway. Creates (or
     * reuses) {@link #REFRESH_BRANCH} off {@code main}, commits only the files
     * that differ, and opens a PR if none is open for that branch. Nothing
     * changed on {@code main} → no branch, no PR.
     */
    public RefreshResult refreshWorkflows(String slug, String repo) {
        String base = "/repos/" + slug + "/" + repo;
        java.util.Map<String, String> stale = new java.util.LinkedHashMap<>();
        for (String wf : MANAGED_WORKFLOWS) {
            String path = ".forgejo/workflows/" + wf;
            String want = scaffold(wf);
            if (!repoFile(slug, repo, path, "main").map(want::equals).orElse(false)) {
                stale.put(path, want);
            }
        }
        if (stale.isEmpty()) {
            return new RefreshResult(repo, true, false, null);
        }
        var br = forgejo.post(slug, base + "/branches",
                Map.of("new_branch_name", REFRESH_BRANCH, "old_branch_name", "main"));
        if (!br.ok() && br.status() != 409 && br.status() != 422) { // 409/422: branch already exists — reuse it
            log.warn("zone {}: refresh branch on {} failed ({}): {}", slug, repo, br.status(), br.message());
            return new RefreshResult(repo, false, true, null);
        }
        for (var e : stale.entrySet()) {
            if (!putOnBranch(slug, repo, e.getKey(), e.getValue())) {
                return new RefreshResult(repo, false, true, null);
            }
        }
        var open = pulls(slug, repo).stream().filter(pr -> pr.head().equals(REFRESH_BRANCH)).findFirst();
        if (open.isPresent()) {
            return new RefreshResult(repo, false, false, open.get().htmlUrl());
        }
        var pr = forgejo.post(slug, base + "/pulls", Map.of(
                "title", "ignition: refresh deploy workflows", "head", REFRESH_BRANCH, "base", "main",
                "body", "Updates the platform-owned workflows (`deploy.yml`, `pr-preview.yml`) to the current "
                        + "Ignition versions — e.g. build args `VERSION`, `GIT_TAG`, `GIT_SHA`, `CHANNEL`. "
                        + "Merge to pick them up."));
        if (!pr.ok()) {
            log.warn("zone {}: opening refresh PR on {} failed ({}): {}", slug, repo, pr.status(), pr.message());
            return new RefreshResult(repo, false, true, null);
        }
        return new RefreshResult(repo, false, false, pr.body().path("html_url").asText(null));
    }

    /** Creates or updates one file on {@link #REFRESH_BRANCH}; identical content is a no-op. */
    private boolean putOnBranch(String slug, String repo, String path, String content) {
        String url = "/repos/" + slug + "/" + repo + "/contents/" + path;
        var cur = forgejo.get(slug, url + "?ref=" + REFRESH_BRANCH.replace("/", "%2F"));
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("content", Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)));
        body.put("message", "ignition: update " + path);
        body.put("branch", REFRESH_BRANCH);
        ForgejoClient.Response res;
        if (cur.ok() && cur.body() != null && cur.body().hasNonNull("sha")) {
            String existing = new String(Base64.getDecoder().decode(
                    cur.body().path("content").asText("").replaceAll("\\s", "")), StandardCharsets.UTF_8);
            if (existing.equals(content)) {
                return true;
            }
            body.put("sha", cur.body().get("sha").asText());
            res = forgejo.put(slug, url, body);
        } else {
            res = forgejo.post(slug, url, body);
        }
        if (!res.ok()) {
            log.warn("zone {}: committing {} to {} on {} failed ({}): {}", slug, path, REFRESH_BRANCH, repo,
                    res.status(), res.message());
        }
        return res.ok();
    }

    /** Refreshes every repo in the zone (one PR each, where anything is stale). */
    public java.util.List<RefreshResult> reseedWorkflows(String slug) {
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalStateException("no such zone: " + slug));
        return repos(slug).stream().map(r -> {
            // the variables and secrets first (this is what repairs a repo CI can no longer push from), then the files
            boolean configured = seedDeployConfig(slug, r.name(), zone);
            RefreshResult files = refreshWorkflows(slug, r.name());
            return configured ? files : new RefreshResult(r.name(), files.upToDate(), true, files.prUrl());
        }).toList();
    }

    private void putFile(String slug, String repo, String path, String content, String message) {
        var res = forgejo.post(slug, "/repos/" + slug + "/" + repo + "/contents/" + path, Map.of(
                "content", Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)),
                "message", message,
                "branch", "main"));
        if (!res.ok()) {
            log.warn("zone {}: seeding {} in {} failed ({}): {}", slug, path, repo, res.status(), res.message());
        }
    }

    /**
     * Forgejo splits create and update for Actions variables: {@code POST
     * .../actions/variables/{name}} creates, {@code PUT} only updates an
     * existing one (a {@code PUT} to a missing name 404s "variable not
     * found"). We create on first seed and fall back to {@code PUT} if the
     * name is already there (a re-seed), so this stays idempotent.
     */
    public void setVar(String slug, String repo, String key, String value) {
        String path = "/repos/" + slug + "/" + repo + "/actions/variables/" + key;
        var res = forgejo.post(slug, path, Map.of("value", value));
        if (res.status() == 409) { // already exists — update it instead
            res = forgejo.put(slug, path, Map.of("value", value));
        }
        if (!res.ok()) {
            log.warn("zone {}: setting variable {} on {} failed ({}): {}",
                    slug, key, repo, res.status(), res.message());
        }
    }

    private boolean setSecret(String slug, String repo, String key, String value) {
        if (!validSecretName(key)) {
            throw new IllegalArgumentException("Forgejo refuses secret names starting with "
                    + RESERVED_SECRET_PREFIXES + ": " + key);
        }
        var res = forgejo.put(slug, "/repos/" + slug + "/" + repo + "/actions/secrets/" + key,
                Map.of("data", value));
        if (!res.ok()) {
            log.error("zone {}: setting secret {} on {} failed ({}): {}",
                    slug, key, repo, res.status(), res.message());
        }
        return res.ok();
    }

    /** A platform-owned file as this version of Ignition seeds it, by the path it has in a project. */
    public record ManagedFile(String path, String content) {}

    public static List<ManagedFile> latestSkills() {
        return List.of(new ManagedFile(SKILL_PATH, scaffold("ignition-workflow-skill.md")));
    }

    public static List<ManagedFile> latestWorkflows() {
        return MANAGED_WORKFLOWS.stream()
                .map(wf -> new ManagedFile(".forgejo/workflows/" + wf, scaffold(wf))).toList();
    }

    private static String scaffold(String name) {
        try (var in = ZoneService.class.getResourceAsStream("/scaffold/" + name)) {
            if (in == null) {
                throw new IllegalStateException("missing scaffold resource " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public ReleaseService.Result release(String slug, String owner, String repo, String kind) {
        moveLock.requireNotMoving(slug, repo);
        return releases.cut(slug, owner, repo, kind);
    }

    /** A release of one commit, asked for by this person and made, like every release, by the bot. */
    public ReleaseService.Result releaseFor(String slug, String repo, String kind, String commit, String email) {
        moveLock.requireNotMoving(slug, repo);
        return releases.cut(slug, slug, repo, kind, commit, gitUsername(slug, email));
    }

    /** What's merged to {@code main} that the latest release doesn't cover — for the app page. */
    public ReleaseService.Pending pendingRelease(String slug, String repo) {
        return releases.pending(slug, slug, repo);
    }

    /**
     * What this repo's CI is doing right now (queued or running builds), or null if Forgejo can't be
     * asked — the caller must then leave the page as it was, not clear it. Forgejo 15 lists queued and
     * running runs; 11 has only the tasks a runner has already picked up.
     */
    public List<CiActivity.Action> ciActivity(String slug, String repo) {
        String base = "/repos/%s/%s/actions/".formatted(slug, repo);
        ForgejoClient.Response runs = forgejo.get(slug, base + "runs?limit=30");
        if (runs.ok() && runs.body() != null) return CiActivity.fromRuns(runs.body());
        if (runs.status() == 404) {
            ForgejoClient.Response tasks = forgejo.get(slug, base + "tasks?limit=30");
            if (tasks.ok() && tasks.body() != null) return CiActivity.fromTasks(tasks.body());
        }
        return null;
    }

    /**
     * "Deploy from main" — dispatch the repo's {@code deploy.yml} workflow
     * against {@code main} with {@code channel=dev}, so CI builds the current
     * HEAD and {@code POST /deploy}s it to {@code <app>.dev.<slug>.<domain>}.
     * A plain push to {@code main} still deploys nothing; this button is the
     * only trigger for the dev host.
     */
    public ForgejoClient.Response deployFromMain(String slug, String repo) {
        return forgejo.post(slug,
                "/repos/%s/%s/actions/workflows/deploy.yml/dispatches".formatted(slug, repo),
                Map.of("ref", "main", "inputs", Map.of("channel", "dev")));
    }

    /**
     * Closed issues whose work isn't in a release yet — approximated as
     * "closed after the last release was cut" ({@code since}), or every closed
     * issue if the repo has never been released ({@code since == null}). An
     * issue closed without merging counts too; the point is to make "you
     * closed this but never shipped it" visible, and that's still true.
     */
    public List<IssueView> unreleasedClosedIssues(String slug, String repo, java.time.Instant since) {
        var res = forgejo.get(slug,
                "/repos/%s/%s/issues?type=issues&state=closed&limit=50&sort=recentupdate".formatted(slug, repo));
        List<IssueView> out = new ArrayList<>();
        if (res.ok() && res.body() != null && res.body().isArray()) {
            for (JsonNode i : res.body()) {
                if (i.hasNonNull("pull_request")) {
                    continue; // a PR, not a plain issue — see issues()
                }
                if (since != null) {
                    String closedAt = i.path("closed_at").asText("");
                    if (closedAt.isBlank()) {
                        continue;
                    }
                    try {
                        if (!java.time.Instant.parse(closedAt).isAfter(since)) {
                            continue;
                        }
                    } catch (java.time.format.DateTimeParseException e) {
                        continue;
                    }
                }
                int number = i.path("number").asInt();
                String title = i.path("title").asText("");
                out.add(new IssueView(number, title, i.path("body").asText(""), i.path("html_url").asText(""),
                        issueBranch(number, title)));
            }
        }
        return out;
    }

    // --- runner / stack (project-scoped compose) --------------------------

    public boolean restartRunner(String slug) {
        try (var hold = moveLock.enter(slug)) {
            return compose(slug, "restart", "runner").ok();
        }
    }

    public String stack(String slug) {
        DockerCli.Result r = compose(slug, "ps", "--format", "{{.Service}}={{.State}}");
        return r.ok() && !r.stdout().isBlank() ? r.stdout().strip().replace("\n", " ") : "—";
    }

    private DockerCli.Result compose(String slug, String... args) {
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such zone: " + slug));
        Path compose = render.zoneCompose(zone);
        return docker.compose(dockerHost(zone), "zone-" + slug, compose.toString(), args);
    }

    // --- recreate on start (picks up a compose/label/image change) --------

    /**
     * Recreates every zone's containers from the current template — a
     * plain {@code down} + {@code up -d}, deliberately never {@code -v} — so
     * a change to {@code zone-compose.yml.tmpl} (a new Traefik label, an
     * image bump) reaches zones that are already running. Volumes
     * (forgejo-data, dind-rootless-data, runner-data) are untouched either way, so no
     * zone data — repos, Forgejo's own host keys, the DB-stored tokens/PATs —
     * is at risk. Off by default ({@link IgnitionProperties#isRecreateZonesOnStart()});
     * {@code update-and-run.sh} turns it on for its own restart. Best-effort:
     * one zone failing doesn't stop the rest.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recreateZonesOnStart() {
        if (!props.isRecreateZonesOnStart()) {
            return;
        }
        List<Zone> all = zones.findAll();
        log.info("recreating {} zone stack(s) on start (IGN_RECREATE_ZONES_ON_START=true)", all.size());
        for (Zone zone : all) {
            String slug = zone.slug();
            try (var hold = moveLock.enter(slug)) {   // refused for a team that is mid-move: recovery owns it
                Path compose = render.zoneCompose(zone);
                String host = dockerHost(zone);
                docker.compose(host, "zone-" + slug, compose.toString(), "down", "--remove-orphans");
                DockerCli.Result up = docker.compose(host, "zone-" + slug, compose.toString(), "up", "-d");
                if (up.ok()) {
                    log.info("zone {}: stack recreated", slug);
                    // the cache from before the sandbox ran rootless is unused once it is up again
                    docker.docker(host, List.of("volume", "rm", "-f", TeamStack.oldCacheVolume(slug)));
                } else {
                    log.warn("zone {}: recreate failed: {}", slug, up.stderr().isBlank() ? up.stdout() : up.stderr());
                }
            } catch (RuntimeException e) {
                log.warn("zone {}: recreate failed", slug, e);
            }
        }
    }
}
