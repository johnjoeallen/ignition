package net.dublinux.ignition.web;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

import net.dublinux.ignition.auth.CurrentUser;
import net.dublinux.ignition.mirror.MirrorService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * GitHub push mirror controls (GITHUB-MIRROR-DESIGN.md). Three levels: the platform admin allows a team
 * ({@code /teams/{slug}/mirror-allowed}, falls to the PLATFORM_ADMIN catch-all in SecurityConfig); the
 * team admin sets the token and the team/repo switches ({@code /teams/{slug}/mirror/**},
 * {@code /teams/{slug}/repos/{repo}/mirror/**}, both behind the team check plus {@code isZoneAdmin} here).
 * The token is never echoed or logged.
 */
@Controller
public class MirrorController {

    private final MirrorService mirror;
    private final CurrentUser currentUser;

    public MirrorController(MirrorService mirror, CurrentUser currentUser) {
        this.mirror = mirror;
        this.currentUser = currentUser;
    }

    @PostMapping("/teams/{slug}/mirror-allowed")
    public String allow(@PathVariable String slug, @RequestParam(defaultValue = "false") boolean allowed,
                        @RequestParam(required = false) String back) {
        String to = "team".equals(back) ? "/teams/" + slug : "/";
        try {
            mirror.setAllowed(slug, allowed);
            return "redirect:" + to + "?m=" + enc("GitHub mirroring " + (allowed ? "allowed" : "not allowed") + " for " + slug);
        } catch (RuntimeException e) {
            return "redirect:" + to + "?m=" + enc(e.getMessage());
        }
    }

    @PostMapping("/teams/{slug}/mirror/token")
    public String setToken(@PathVariable String slug, @RequestParam String token,
                           @RequestParam(required = false) String expires) {
        requireAdmin(slug);
        try {
            LocalDate when = expires == null || expires.isBlank() ? null : LocalDate.parse(expires.strip());
            mirror.setToken(slug, token, when);
            return team(slug, "token saved — mirrors re-created with it");
        } catch (java.time.format.DateTimeParseException e) {
            return team(slug, "expiry must be a date (yyyy-mm-dd)");
        } catch (RuntimeException e) {
            return team(slug, e.getMessage());
        }
    }

    @PostMapping("/teams/{slug}/mirror/token/delete")
    public String deleteToken(@PathVariable String slug) {
        requireAdmin(slug);
        mirror.clearToken(slug);
        return team(slug, "token removed — mirroring stopped until you add another");
    }

    @PostMapping("/teams/{slug}/mirror/settings")
    public String settings(@PathVariable String slug, @RequestParam(defaultValue = "false") boolean mirrorAll,
                           @RequestParam(required = false) String githubOwner) {
        requireAdmin(slug);
        try {
            mirror.setMirrorAll(slug, mirrorAll, githubOwner);
            return team(slug, "mirror settings saved");
        } catch (RuntimeException e) {
            return team(slug, e.getMessage());
        }
    }

    @PostMapping("/teams/{slug}/repos/{repo}/mirror")
    public String repo(@PathVariable String slug, @PathVariable String repo,
                       @RequestParam(defaultValue = "false") boolean enabled,
                       @RequestParam(required = false) String target,
                       @RequestParam(defaultValue = "false") boolean confirmPrivate) {
        requireAdmin(slug);
        try {
            if (enabled && !confirmPrivate) {
                return repoPage(slug, repo, "tick the box to confirm the GitHub repo's visibility is what you want — "
                        + "the code is copied there");
            }
            mirror.setRepo(slug, repo, enabled, target);
            return repoPage(slug, repo, enabled ? "mirroring to GitHub on" : "mirroring to GitHub off");
        } catch (RuntimeException e) {
            return repoPage(slug, repo, e.getMessage());
        }
    }

    @PostMapping("/teams/{slug}/repos/{repo}/mirror/sync")
    public String sync(@PathVariable String slug, @PathVariable String repo) {
        requireAdmin(slug);
        mirror.syncNow(slug, repo);
        return repoPage(slug, repo, "push requested — status updates when GitHub answers");
    }

    /** Re-create the Forgejo mirror (after fixing the token or the target). */
    @PostMapping("/teams/{slug}/repos/{repo}/mirror/recreate")
    public String recreate(@PathVariable String slug, @PathVariable String repo) {
        requireAdmin(slug);
        mirror.reconcile(slug, repo);
        return repoPage(slug, repo, "mirror re-created");
    }

    /** Start a repo from an existing GitHub repo, then mirror back to it. */
    @PostMapping("/teams/{slug}/mirror/import")
    public String importRepo(@PathVariable String slug, @RequestParam String repo, @RequestParam String target) {
        requireAdmin(slug);
        try {
            String name = repo.strip().toLowerCase(java.util.Locale.ROOT);
            var res = mirror.importFromGithub(slug, name, target);
            if (!res.ok()) {
                return team(slug, "import failed — " + res.message());
            }
            return repoPage(slug, name, "imported from GitHub — mirroring back to it is on"
                    + (res.message() == null ? "" : ". Note: " + res.message()));
        } catch (RuntimeException e) {
            return team(slug, e.getMessage());
        }
    }

    private void requireAdmin(String slug) {
        if (!currentUser.isZoneAdmin(slug)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "only a team admin can change GitHub mirroring");
        }
    }

    private static String team(String slug, String msg) {
        return "redirect:/teams/" + slug + "?m=" + enc(msg);
    }

    private static String repoPage(String slug, String repo, String msg) {
        return "redirect:/teams/" + slug + "/repos/" + repo + "?m=" + enc(msg);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
