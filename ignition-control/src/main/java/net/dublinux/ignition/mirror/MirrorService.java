package net.dublinux.ignition.mirror;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import net.dublinux.ignition.app.AppConfig;
import net.dublinux.ignition.app.AppConfigRepository;
import net.dublinux.ignition.app.DeployedApp;
import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import net.dublinux.ignition.zone.ZoneService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * One-way GitHub push mirror of a team's repos (GITHUB-MIRROR-DESIGN.md). The database holds the
 * intent — platform switch, team switch, per-repo switch and target, the token in {@code zone_secret}
 * as {@code github-pat} — and this service makes Forgejo's push mirrors match it. Forgejo has no
 * "update" for a push mirror, so any change of token or target deletes and recreates it.
 */
@Service
public class MirrorService {

    private static final Logger log = LoggerFactory.getLogger(MirrorService.class);
    static final String TOKEN = "github-pat";
    private static final Pattern TARGET = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})/[A-Za-z0-9._-]{1,100}$");
    private static final Pattern OWNER = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})$");

    private final ZoneRepository zones;
    private final AppConfigRepository configs;
    private final ForgejoClient forgejo;
    private final ZoneService zoneService;
    private final IgnitionProperties props;
    private final GithubProbe probe;

    public MirrorService(ZoneRepository zones, AppConfigRepository configs, ForgejoClient forgejo,
                         ZoneService zoneService, IgnitionProperties props, GithubProbe probe) {
        this.probe = probe;
        this.zones = zones;
        this.configs = configs;
        this.forgejo = forgejo;
        this.zoneService = zoneService;
        this.props = props;
    }

    // --- what a team's settings look like ------------------------------------------------------

    /** The team-level view the console renders. The token value is never in it. */
    public record TeamView(boolean featureOn, boolean allowed, boolean mirrorAll, String githubOwner,
                           boolean tokenSet, Instant tokenSetAt, LocalDate tokenExpires,
                           MirrorState tokenState, String tokenMessage) {
        /** The repo-level switches only do anything when this is true. */
        public boolean usable() { return featureOn && allowed && tokenSet; }
    }

    public boolean featureOn() { return props.getMirror().isEnabled(); }

    public TeamView team(String slug) {
        Zone z = zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
        boolean set = zones.hasSecret(slug, TOKEN);
        MirrorState ts = tokenStateOf(set, z.mirrorTokenExpires(), LocalDate.now(ZoneOffset.UTC));
        return new TeamView(featureOn(), z.mirrorAllowed(), z.mirrorAll(), z.mirrorGithubOwner(), set,
                z.mirrorTokenSetAt(), z.mirrorTokenExpires(), ts, tokenMessage(ts, z.mirrorTokenExpires()));
    }

    /** Pure: the token's own state from its recorded expiry (what Ignition knows without asking GitHub). */
    static MirrorState tokenStateOf(boolean set, LocalDate expires, LocalDate today) {
        if (!set) {
            return MirrorState.BLOCKED;
        }
        return expires != null && expires.isBefore(today) ? MirrorState.TOKEN_EXPIRED : MirrorState.OK;
    }

    private String tokenMessage(MirrorState s, LocalDate expires) {
        if (s == MirrorState.TOKEN_EXPIRED) {
            return "The token expired on " + expires + ". Paste a new one — nothing is being pushed until you do.";
        }
        if (s == MirrorState.OK && expires != null
                && ChronoUnit.DAYS.between(LocalDate.now(ZoneOffset.UTC), expires) <= props.getMirror().getExpiryWarnDays()) {
            return "The token expires on " + expires + ". Replace it before then or the mirror stops.";
        }
        return null;
    }

    // --- switches ------------------------------------------------------------------------------

    /** Platform admin: allow or forbid mirroring for one team. Forbidding removes the Forgejo mirrors, keeps the settings. */
    public void setAllowed(String slug, boolean allowed) {
        Zone z = zone(slug);
        z.setMirrorAllowed(allowed);
        zones.save(z);
        reconcileAll(slug);
    }

    /** Team admin: mirror every repo (to {@code <owner>/<repo>}) or only the ones switched on. */
    public void setMirrorAll(String slug, boolean all, String githubOwner) {
        Zone z = zone(slug);
        String owner = githubOwner == null ? "" : githubOwner.strip();
        if (all && owner.isEmpty() && (z.mirrorGithubOwner() == null || z.mirrorGithubOwner().isBlank())) {
            throw new IllegalArgumentException("name the GitHub user or organisation the repos go to");
        }
        if (!owner.isEmpty() && !OWNER.matcher(owner).matches()) {
            throw new IllegalArgumentException("not a valid GitHub user or organisation name: " + owner);
        }
        z.setMirrorAll(all);
        if (!owner.isEmpty()) {
            z.setMirrorGithubOwner(owner);
        }
        zones.save(z);
        reconcileAll(slug);
    }

    /** Team admin: store the token (write-only) and recreate every mirror with it. */
    public void setToken(String slug, String token, LocalDate expires) {
        String t = token == null ? "" : token.strip();
        if (t.length() < 20 || t.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("that doesn't look like a GitHub token");
        }
        if (expires != null && !expires.isAfter(LocalDate.now(ZoneOffset.UTC))) {
            throw new IllegalArgumentException("the expiry date is in the past");
        }
        Zone z = zone(slug);
        zones.putSecret(slug, TOKEN, t);
        z.setMirrorToken(Instant.now(), expires);
        zones.save(z);
        log.info("zone {}: GitHub token set (expires {})", slug, expires);   // never the value
        reconcileAll(slug);
    }

    public void clearToken(String slug) {
        Zone z = zone(slug);
        zones.deleteSecret(slug, TOKEN);
        z.setMirrorToken(null, null);
        zones.save(z);
        log.info("zone {}: GitHub token removed", slug);
        reconcileAll(slug);
    }

    /** Team admin: switch one repo's mirror on or off. */
    public void setRepo(String slug, String repo, boolean enabled, String target) {
        AppConfig cfg = config(slug, repo);
        String t = target == null ? "" : normalizeTarget(target);
        if (enabled && t.isEmpty() && effectiveTarget(zone(slug), cfg) == null) {
            throw new IllegalArgumentException("name the GitHub repo to push to, as owner/repo");
        }
        if (!t.isEmpty() && !TARGET.matcher(t).matches()) {
            throw new IllegalArgumentException("not a valid GitHub repo: " + target + " (use owner/repo)");
        }
        cfg.setMirror(enabled, t.isEmpty() ? cfg.mirrorTarget() : t);
        configs.save(cfg);
        log.info("zone {}: mirror for {} {} -> {}", slug, repo, enabled ? "on" : "off", cfg.mirrorTarget());
        reconcile(slug, repo);
    }

    /** {@code https://github.com/o/r(.git)} or {@code o/r} → {@code o/r}. */
    static String normalizeTarget(String raw) {
        String s = raw.strip();
        s = s.replaceFirst("^https?://[^/]+/", "").replaceFirst("\\.git$", "").replaceAll("/+$", "");
        return s;
    }

    // --- reconcile -----------------------------------------------------------------------------

    /** The GitHub repo this repo pushes to, or null if it is not meant to be mirrored. */
    String effectiveTarget(Zone z, AppConfig cfg) {
        if (cfg.mirrorTarget() != null && !cfg.mirrorTarget().isBlank() && (cfg.mirrorEnabled() || z.mirrorAll())) {
            return cfg.mirrorTarget();
        }
        if (z.mirrorAll() && z.mirrorGithubOwner() != null && !z.mirrorGithubOwner().isBlank()) {
            return z.mirrorGithubOwner() + "/" + cfg.name();
        }
        return null;
    }

    private boolean wanted(Zone z, AppConfig cfg) {
        boolean enabled = cfg.mirrorEnabled() || z.mirrorAll();
        return featureOn() && z.mirrorAllowed() && zones.hasSecret(z.slug(), TOKEN)
                && enabled && effectiveTarget(z, cfg) != null
                && !MirrorState.TOKEN_EXPIRED.equals(tokenStateOf(true, z.mirrorTokenExpires(), LocalDate.now(ZoneOffset.UTC)));
    }

    /** Every repo of the team: used when a team-wide input (switch, token) changed. Always recreates. */
    public void reconcileAll(String slug) {
        var res = forgejo.get(slug, "/orgs/" + slug + "/repos?limit=100");
        if (!res.ok() || !res.body().isArray()) {
            log.warn("zone {}: mirror reconcile could not list repos ({})", slug, res.status());
            return;
        }
        for (JsonNode r : res.body()) {
            try {
                reconcile(slug, r.path("name").asText(), true);
            } catch (RuntimeException e) {
                log.warn("zone {}: mirror reconcile of {} failed: {}", slug, r.path("name").asText(), e.getMessage());
            }
        }
    }

    public void reconcile(String slug, String repo) {
        reconcile(slug, repo, true);
    }

    /** Make Forgejo's push mirrors for one repo match the database. Ours are the ones pointing at the mirror host. */
    void reconcile(String slug, String repo, boolean recreate) {
        Zone z = zone(slug);
        AppConfig cfg = config(slug, repo);
        String base = "/repos/" + slug + "/" + repo + "/push_mirrors";
        String host = props.getMirror().getHost();
        var existing = forgejo.get(slug, base);
        List<String> ours = new ArrayList<>();
        if (existing.ok() && existing.body().isArray()) {
            for (JsonNode m : existing.body()) {
                if (m.path("remote_address").asText("").contains("//" + host + "/")) {
                    ours.add(m.path("remote_name").asText());
                }
            }
        }
        boolean want = wanted(z, cfg);
        String target = effectiveTarget(z, cfg);
        if (!want || recreate) {
            for (String n : ours) {
                forgejo.delete(slug, base + "/" + n);
            }
            ours.clear();
        }
        if (!want) {
            saveStatus(cfg, blockedState(z, cfg), null, null);
            return;
        }
        if (ours.isEmpty()) {
            var created = forgejo.post(slug, base, Map.of(
                    "remote_address", props.getMirror().getScheme() + "://" + host + "/" + target + ".git",
                    "remote_username", props.getMirror().getCloneUser(),
                    "remote_password", zones.secret(slug, TOKEN),
                    "interval", props.getMirror().getInterval(),
                    "sync_on_commit", true));
            if (!created.ok()) {
                saveStatus(cfg, MirrorState.FAILED, "Forgejo refused to create the mirror (" + created.status() + "): "
                        + created.message(), null);
                return;
            }
            saveStatus(cfg, MirrorState.PENDING, null, null);
            // a new mirror pushes nothing until the next commit; push what is already there
            forgejo.post(slug, base + "-sync", Map.of());
        }
    }

    /** Why a repo that is switched on isn't being mirrored: an expired token is a problem, anything else is waiting. */
    private MirrorState blockedState(Zone z, AppConfig cfg) {
        if (!(cfg.mirrorEnabled() || z.mirrorAll())) {
            return MirrorState.OFF;
        }
        boolean expired = zones.hasSecret(z.slug(), TOKEN)
                && tokenStateOf(true, z.mirrorTokenExpires(), LocalDate.now(ZoneOffset.UTC)) == MirrorState.TOKEN_EXPIRED;
        return expired ? MirrorState.TOKEN_EXPIRED : MirrorState.BLOCKED;
    }

    // --- status --------------------------------------------------------------------------------

    /**
     * Read each mirrored repo's status back from Forgejo and record it, so the team page can show a
     * warning without a live call per repo. A push collision is retried once with a sync before it is
     * reported. Cheap for a team with a few mirrored repos; called on page load.
     */
    public void refresh(String slug) {
        Zone z = zones.find(slug).orElse(null);
        if (z == null || !featureOn()) {
            return;
        }
        for (AppConfig cfg : configs.findAll()) {
            if (!cfg.zone().equals(slug) || !(cfg.mirrorEnabled() || z.mirrorAll())) {
                continue;
            }
            try {
                refreshRepo(z, cfg);
            } catch (RuntimeException e) {
                log.warn("zone {}: mirror status of {} unreadable: {}", slug, cfg.name(), e.getMessage());
            }
        }
    }

    private void refreshRepo(Zone z, AppConfig cfg) {
        if (!wanted(z, cfg)) {
            saveStatus(cfg, blockedState(z, cfg), null, null);
            return;
        }
        String base = "/repos/" + z.slug() + "/" + cfg.name() + "/push_mirrors";
        var res = forgejo.get(z.slug(), base);
        if (!res.ok() || !res.body().isArray()) {
            return;   // Forgejo unreachable: keep the last known status rather than invent one
        }
        for (JsonNode m : res.body()) {
            if (!m.path("remote_address").asText("").contains("//" + props.getMirror().getHost() + "/")) {
                continue;
            }
            String err = m.path("last_error").asText("");
            Instant last = parseTime(m.path("last_update").asText(""));
            if (MirrorState.transientCollision(err)) {
                forgejo.post(z.slug(), base + "-sync", Map.of());
                saveStatus(cfg, MirrorState.PENDING, null, last);
                return;
            }
            MirrorState s = MirrorState.classify(err);
            if (!err.isBlank()) {
                // git's wording is only a hint; GitHub's HTTP status is the authority
                var seen = probe.probe(effectiveTarget(z, cfg), zones.secret(z.slug(), TOKEN));
                if (seen.state() != null) {
                    s = seen.state();
                }
                recordExpiry(z, seen.tokenExpires());
            }
            if (s == MirrorState.OK && last == null) {
                s = MirrorState.PENDING;
            }
            saveStatus(cfg, s, err.isBlank() ? null : firstLine(err), last);
            return;
        }
        saveStatus(cfg, MirrorState.FAILED, "the mirror is missing in Forgejo — press Re-create", null);
    }

    /** GitHub told us when the token expires: trust that over (or in place of) what the team typed. */
    private void recordExpiry(Zone z, LocalDate fromGithub) {
        if (fromGithub != null && !fromGithub.equals(z.mirrorTokenExpires())) {
            z.setMirrorToken(z.mirrorTokenSetAt(), fromGithub);
            zones.save(z);
        }
    }

    /** Push now (and read the result a moment later on the next refresh). */
    public void syncNow(String slug, String repo) {
        forgejo.post(slug, "/repos/" + slug + "/" + repo + "/push_mirrors-sync", Map.of());
    }

    public record RepoView(boolean enabled, String target, MirrorState state, String error, Instant lastPush,
                           Instant checkedAt) {}

    public RepoView repo(String slug, String repo) {
        Zone z = zone(slug);
        AppConfig cfg = config(slug, repo);
        MirrorState s = cfg.mirrorState() == null ? MirrorState.OFF : MirrorState.valueOf(cfg.mirrorState());
        boolean on = cfg.mirrorEnabled() || z.mirrorAll();
        return new RepoView(on, effectiveTarget(z, cfg), on ? s : MirrorState.OFF, cfg.mirrorError(),
                cfg.mirrorLastPush(), cfg.mirrorCheckedAt());
    }

    /** Repos whose mirror needs a person, for the team-page banner. */
    public List<String> problems(String slug) {
        List<String> out = new ArrayList<>();
        Zone z = zones.find(slug).orElse(null);
        if (z == null) {
            return out;
        }
        for (AppConfig cfg : configs.findAll()) {
            if (cfg.zone().equals(slug) && (cfg.mirrorEnabled() || z.mirrorAll()) && cfg.mirrorState() != null
                    && MirrorState.valueOf(cfg.mirrorState()).problem()) {
                out.add(cfg.name());
            }
        }
        return out;
    }

    // --- import --------------------------------------------------------------------------------

    /**
     * Start a repo from an existing GitHub repo: Forgejo clones it (not a mirror — one copy, then
     * Forgejo is the source), after which the usual app setup is applied and the push mirror turned on.
     * Needed whenever the GitHub repo already has commits, since a push mirror never forces.
     */
    public ImportResult importFromGithub(String slug, String repo, String target) {
        String t = normalizeTarget(target);
        if (!TARGET.matcher(t).matches()) {
            throw new IllegalArgumentException("not a valid GitHub repo: " + target + " (use owner/repo)");
        }
        TeamView tv = team(slug);
        if (!tv.usable()) {
            throw new IllegalStateException("GitHub mirroring is not set up for this team yet (needs the platform's "
                    + "permission and a token)");
        }
        zoneService.ensureOrg(slug);
        if (forgejo.get(slug, "/repos/" + slug + "/" + repo).ok()) {
            throw new IllegalStateException("this team already has a repo called " + repo
                    + " — pick a new name, or switch mirroring on from that repo's page");
        }
        // Plain git clone (history, branches, tags): the token is the password, any username works on GitHub.
        // A failed migration can leave a half-made repo behind, which would block the retry — remove it.
        var res = forgejo.post(slug, "/repos/migrate", Map.of(
                "clone_addr", props.getMirror().getScheme() + "://" + props.getMirror().getHost() + "/" + t + ".git",
                "service", "git",
                "auth_username", props.getMirror().getCloneUser(),
                "auth_token", zones.secret(slug, TOKEN),
                "repo_name", repo,
                "repo_owner", slug,
                "mirror", false,
                "private", true));
        if (!res.ok()) {
            forgejo.delete(slug, "/repos/" + slug + "/" + repo);
            return new ImportResult(false, "Forgejo said (" + res.status() + "): " + res.message());
        }
        zoneService.setRepoPublic(slug, repo, false);
        var applied = zoneService.createApp(slug, repo, "");   // existing-repo path: deploy config goes in via PR
        setRepo(slug, repo, true, t);
        log.info("zone {}: imported {} from GitHub {}", slug, repo, t);
        // the code is in and mirroring is on either way; a problem applying the deploy setup is a warning
        return new ImportResult(true, applied.ok() ? null : applied.message());
    }

    /** {@code warning} is set when the import worked but the app setup that follows it did not fully apply. */
    public record ImportResult(boolean ok, String message) {
    }

    // --- helpers -------------------------------------------------------------------------------

    private void saveStatus(AppConfig cfg, MirrorState s, String error, Instant lastPush) {
        cfg.setMirrorStatus(s.name(), error, lastPush);
        configs.save(cfg);
    }

    private static Instant parseTime(String s) {
        try {
            Instant i = Instant.parse(s);
            return i.getEpochSecond() <= 0 ? null : i;   // Forgejo's "never" is 1970-01-01
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String firstLine(String s) {
        String t = s.strip();
        int nl = t.indexOf('\n');
        t = nl < 0 ? t : t.substring(0, nl);
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    private Zone zone(String slug) {
        return zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
    }

    private AppConfig config(String slug, String repo) {
        return configs.findById(new DeployedApp.Key(slug, repo)).orElseGet(() -> new AppConfig(slug, repo, null));
    }
}
