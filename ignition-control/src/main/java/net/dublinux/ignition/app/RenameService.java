package net.dublinux.ignition.app;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.zone.ZoneService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Renames a project: its Forgejo repo, the app's name and URL, its secrets and settings. The data is not
 * touched — a deployment keeps the compose project it was created under (see {@link AppProjects}), so its
 * containers are recreated under the new hostname but the named volumes are the same ones.
 */
@Service
public class RenameService {

    private static final Logger log = LoggerFactory.getLogger(RenameService.class);
    private static final Pattern NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$");
    private static final Pattern PREVIEW_SUFFIX = Pattern.compile(".*-pr-\\d+$");

    private final ForgejoClient forgejo;
    private final ZoneService zoneService;
    private final AppService appService;
    private final AppRepository apps;
    private final DevDeploymentRepository devApps;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final RenderService render;

    public RenameService(ForgejoClient forgejo, ZoneService zoneService, AppService appService,
                         AppRepository apps, DevDeploymentRepository devApps, JdbcTemplate jdbc,
                         TransactionTemplate tx, RenderService render) {
        this.forgejo = forgejo;
        this.zoneService = zoneService;
        this.appService = appService;
        this.apps = apps;
        this.devApps = devApps;
        this.jdbc = jdbc;
        this.tx = tx;
        this.render = render;
    }

    public record Result(String name, List<String> notes) {}

    /** Why {@code candidate} can't be a project name, or null if it can. Pure. */
    static String nameProblem(String old, String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return "the new name is empty";
        }
        if (!NAME.matcher(candidate).matches()) {
            return "a project name is lowercase letters, digits and dashes, 1–40 characters, not starting or ending with a dash";
        }
        if (candidate.equals(old)) {
            return "that is already its name";
        }
        if (PREVIEW_SUFFIX.matcher(candidate).matches()) {
            return "names ending in -pr-<number> are reserved for PR previews";
        }
        return null;
    }

    /**
     * Rename {@code old} to {@code candidate} in team {@code slug}. Throws {@link IllegalArgumentException} with a
     * reason, before changing anything, when it can't; after the repo is renamed it carries on and reports what
     * didn't redeploy in {@link Result#notes}.
     */
    public Result rename(String slug, String old, String candidate) {
        String name = ZoneService.sanitizeAppName(candidate);
        String shown = candidate == null ? "" : candidate.strip();
        if (name.equals(old) && !shown.isEmpty() && shown.length() <= 80) {
            // same key, different wording ("Shellogue" -> "Shellogue Pro" is not this; "shellogue" -> "Shellogue" is):
            // only the name the console shows changes
            jdbc.update("update app_config set display_name = ? where zone_slug = ? and name = ?", shown, slug, old);
            return new Result(old, List.of("the displayed name is now " + shown));
        }
        String problem = nameProblem(old, name);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        if (forgejo.get(slug, "/repos/" + slug + "/" + old).status() == 404) {
            throw new IllegalArgumentException("there is no repo called " + old);
        }
        // 404 = free. A 3xx is Forgejo's redirect from a name this team used to have: also free (a repo can be
        // renamed back). Anything else that isn't a plain 200 means we couldn't tell, so don't guess.
        int existing = forgejo.get(slug, "/repos/" + slug + "/" + name).status();
        if (existing >= 200 && existing < 300) {
            throw new IllegalArgumentException("the team already has a repo called " + name);
        }
        if (existing != 404 && !(existing >= 300 && existing < 400)) {
            throw new IllegalArgumentException("couldn't check with Forgejo whether " + name + " is free (" + existing + ")");
        }
        if (taken(slug, name)) {
            throw new IllegalArgumentException("the name " + name + " is already used by an app in this team");
        }

        List<String> notes = new ArrayList<>();

        // previews are temporary and named after the repo: tear them down, a push to the PR brings them back
        for (DeployedApp p : appService.previewsForApp(slug, old)) {
            try {
                appService.undeploy(slug, p.name());
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("couldn't remove the PR preview " + p.name() + " first: " + e.getMessage());
            }
        }

        // pin the compose project (and so the volumes) before the name changes
        apps.findByZoneAndName(slug, old).ifPresent(a -> {
            if (a.project() == null) {
                a.setProject(AppProjects.derived(slug, old, Channel.RELEASE));
                apps.save(a);
            }
        });
        devApps.findByZoneAndName(slug, old).ifPresent(d -> {
            if (d.project() == null) {
                d.setProject(AppProjects.derived(slug, old, Channel.DEV));
                devApps.save(d);
            }
        });
        boolean hadRelease = apps.findByZoneAndName(slug, old).isPresent();
        boolean hadDev = devApps.findByZoneAndName(slug, old).isPresent();

        var patched = forgejo.patch(slug, "/repos/" + slug + "/" + old, java.util.Map.of("name", name));
        if (!patched.ok()) {
            throw new IllegalArgumentException("Forgejo refused to rename the repo (" + patched.status() + ")");
        }
        try {
            tx.executeWithoutResult(s -> {
                jdbc.update("update app set name = ? where zone_slug = ? and name = ?", name, slug, old);
                jdbc.update("update app_dev set name = ? where zone_slug = ? and name = ?", name, slug, old);
                // the name the console shows follows the rename (what was typed, with its capitals and spaces)
                jdbc.update("update app_config set name = ?, display_name = case when display_name is null then null else ? end "
                        + "where zone_slug = ? and name = ?", name, shown.isEmpty() || shown.length() > 80 ? name : shown, slug, old);
                jdbc.update("update app_secret set app = ? where zone_slug = ? and app = ?", name, slug, old);
                jdbc.update("update app_secret_change set app = ? where zone_slug = ? and app = ?", name, slug, old);
            });
        } catch (RuntimeException e) {
            log.error("zone {}: renaming {} to {} failed in the database, renaming the repo back", slug, old, name, e);
            forgejo.patch(slug, "/repos/" + slug + "/" + name, java.util.Map.of("name", old));
            throw new IllegalArgumentException("the database refused the rename; nothing was changed");
        }
        log.info("zone {}: renamed project {} to {} (release={}, dev={})", slug, old, name, hadRelease, hadDev);

        zoneService.setVar(slug, name, "APP_NAME", name);
        for (Channel c : Channel.values()) {
            try {
                Files.deleteIfExists(render.appComposePath(slug, old, c));
            } catch (java.io.IOException ignored) {
                // a stale rendered file is harmless
            }
        }
        if (hadRelease) {
            redeploy(slug, name, SecretScope.RELEASE, "release", notes);
        }
        if (hadDev) {
            redeploy(slug, name, SecretScope.DEV, "dev", notes);
        }
        return new Result(name, notes);
    }

    private void redeploy(String slug, String name, SecretScope scope, String what, List<String> notes) {
        try {
            appService.redeploy(slug, name, scope);
        } catch (RuntimeException e) {
            log.warn("zone {}: {} of {} didn't redeploy after the rename: {}", slug, what, name, e.getMessage());
            notes.add("the " + what + " didn't redeploy (" + e.getMessage() + ") — press Redeploy on the app page");
        }
    }

    private boolean taken(String slug, String name) {
        for (String table : List.of("app", "app_dev", "app_config")) {
            Integer n = jdbc.queryForObject("select count(*) from " + table + " where zone_slug = ? and name = ?",
                    Integer.class, slug, name);
            if (n != null && n > 0) {
                return true;
            }
        }
        return false;
    }
}
