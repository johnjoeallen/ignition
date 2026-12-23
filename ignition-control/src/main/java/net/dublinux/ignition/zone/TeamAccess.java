package net.dublinux.ignition.zone;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.provisioning.ProvisioningService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Who may do what in a team's Forgejo organisation. Team admins are in {@code Owners}; everyone else is in
 * {@code members}, which can branch, open and merge pull requests, but cannot change branch protection, secrets or
 * settings. CI signs in as the organisation's own account, which can push images and comment, and nothing else —
 * never as {@code ignition-bot}, whose token is site admin and must not reach a workflow. Everything is per
 * organisation, so it holds if several teams ever share one Forgejo.
 */
class TeamAccess {

    private static final Logger log = LoggerFactory.getLogger(TeamAccess.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    static final String OWNERS = "Owners";
    static final String MEMBERS = "members";
    static final String CI = "ci";
    private static final List<String> CI_SCOPES = List.of("write:package", "write:issue");

    private final ForgejoClient forgejo;
    private final ZoneRepository zones;

    TeamAccess(ForgejoClient forgejo, ZoneRepository zones) {
        this.forgejo = forgejo;
        this.zones = zones;
    }

    static String ciUser(String slug) {
        String name = "ci-" + slug;
        return name.length() <= 40 ? name : name.substring(0, 40).replaceAll("[._-]+$", "");
    }

    /**
     * Puts an account in the team that matches its role and takes it out of the other. Added first, then removed,
     * so nobody is left with no access in between. Returns false if Forgejo refused either step.
     */
    boolean place(String slug, String username, boolean admin) {
        int owners = teamId(slug, OWNERS);
        int members = membersTeam(slug);
        int join = admin ? owners : members;
        int leave = admin ? members : owners;
        if (join <= 0 || !forgejo.put(slug, "/teams/" + join + "/members/" + username, Map.of()).ok()) {
            log.warn("zone {}: could not add {} to the {} team", slug, username, admin ? OWNERS : MEMBERS);
            return false;
        }
        if (leave > 0 && logins(slug, leave).contains(username)
                && !forgejo.delete(slug, "/teams/" + leave + "/members/" + username).ok()) {
            log.warn("zone {}: could not remove {} from the {} team", slug, username, admin ? MEMBERS : OWNERS);
            return false;
        }
        return true;
    }

    /** Accounts in {@code Owners}, other than the bot, that are not in {@code admins} are moved to {@code members}. */
    boolean demoteStrays(String slug, Set<String> admins) {
        int owners = teamId(slug, OWNERS);
        if (owners <= 0) {
            return false;
        }
        boolean ok = true;
        for (String login : logins(slug, owners)) {
            if (!login.equals(ProvisioningService.BOT_USER) && !admins.contains(login)) {
                ok &= place(slug, login, false);
            }
        }
        return ok;
    }

    /** Site admins other than the bot: nothing in Ignition makes one, so each is worth a look. */
    List<String> otherSiteAdmins(String slug) {
        var res = forgejo.get(slug, "/admin/users?limit=50");
        List<String> out = new ArrayList<>();
        if (res.ok() && res.body() != null && res.body().isArray()) {
            for (JsonNode u : res.body()) {
                String login = u.path("login").asText("");
                if (u.path("is_admin").asBoolean(false) && !login.equals(ProvisioningService.BOT_USER)) {
                    out.add(login);
                }
            }
        }
        return out;
    }

    /**
     * The CI account's token, creating the account, its team and the token as needed. Empty if that fails: callers
     * must then give CI no token at all, never the bot's.
     */
    String ciToken(String slug) {
        String user = ciUser(slug);
        String email = "ci@" + slug + ".invalid";
        String stored = zones.secret(slug, "ci_token");
        if (!stored.isBlank() && forgejo.getAsUser(slug, "/packages/" + slug + "?limit=1", stored).ok()) {
            return stored;
        }
        var existing = forgejo.get(slug, "/users/" + user);
        if (existing.ok()) {
            if (!email.equalsIgnoreCase(existing.body().path("email").asText(""))) {
                log.error("zone {}: the login {} belongs to someone else, so CI has no account", slug, user);
                return "";
            }
        } else if (!forgejo.post(slug, "/admin/users", Map.of("username", user, "email", email,
                "password", randomPassword(), "must_change_password", false)).ok()) {
            log.error("zone {}: could not create the CI account {}", slug, user);
            return "";
        }
        forgejo.patch(slug, "/admin/users/" + user, Map.of("source_id", 0, "login_name", user,
                "admin", false, "max_repo_creation", 0, "allow_create_organization", false));
        int team = ciTeam(slug);
        if (team <= 0 || !forgejo.put(slug, "/teams/" + team + "/members/" + user, Map.of()).ok()) {
            log.error("zone {}: could not put {} in the CI team", slug, user);
            return "";
        }
        forgejo.deleteBasicAuth(slug, "/users/" + user + "/tokens/ci?sudo=" + user);
        var res = forgejo.postBasicAuth(slug, "/users/" + user + "/tokens?sudo=" + user,
                Map.of("name", "ci", "scopes", CI_SCOPES));
        String token = res.ok() ? res.body().path("sha1").asText("") : "";
        if (token.isBlank()) {
            log.error("zone {}: could not mint a token for {} ({})", slug, user, res.status());
            return "";
        }
        zones.putSecret(slug, "ci_username", user);
        zones.putSecret(slug, "ci_token", token);
        return token;
    }

    /**
     * Replaces the bot's token and revokes every other one it has. Uses the bot's password, so it also recovers a
     * team whose stored token no longer works (an older Ignition database restored).
     */
    boolean rotateBotToken(String slug) {
        String bot = ProvisioningService.BOT_USER;
        var before = forgejo.getBasicAuth(slug, "/users/" + bot + "/tokens?limit=50");
        if (!before.ok()) {
            log.warn("zone {}: could not list {}'s tokens ({})", slug, bot, before.status());
            return false;
        }
        var made = forgejo.postBasicAuth(slug, "/users/" + bot + "/tokens",
                Map.of("name", "ignition-" + System.currentTimeMillis(), "scopes", List.of("all")));
        String token = made.ok() ? made.body().path("sha1").asText("") : "";
        if (token.isBlank() || !forgejo.getAsUser(slug, "/admin/users?limit=1", token).ok()) {
            log.warn("zone {}: could not mint a new {} token ({})", slug, bot, made.status());
            return false;
        }
        zones.putSecret(slug, "forgejo_token", token);
        boolean ok = true;
        for (JsonNode t : before.body()) {
            ok &= forgejo.deleteBasicAuth(slug, "/users/" + bot + "/tokens/" + t.path("id").asLong()).ok();
        }
        zones.putSecret(slug, "bot_token_rotated", ok ? "true" : "");
        return ok;
    }

    /** True if the bot's token has never been replaced, or has stopped working. */
    boolean botTokenNeedsRotating(String slug) {
        return !"true".equals(zones.secret(slug, "bot_token_rotated"))
                || !forgejo.get(slug, "/admin/users?limit=1").ok();
    }

    private int membersTeam(String slug) {
        int id = teamId(slug, MEMBERS);
        return id > 0 ? id : createTeam(slug, Map.of(
                "name", MEMBERS, "permission", "write",
                "includes_all_repositories", true, "can_create_org_repo", true,
                "units", List.of("repo.code", "repo.issues", "repo.pulls", "repo.releases", "repo.actions",
                        "repo.packages", "repo.wiki", "repo.projects")));
    }

    private int ciTeam(String slug) {
        int id = teamId(slug, CI);
        return id > 0 ? id : createTeam(slug, Map.of(
                "name", CI, "permission", "read", "includes_all_repositories", true,
                "units_map", Map.of("repo.code", "read", "repo.issues", "read", "repo.pulls", "read",
                        "repo.packages", "write")));
    }

    private int createTeam(String slug, Map<String, ?> team) {
        var res = forgejo.post(slug, "/orgs/" + slug + "/teams", team);
        if (!res.ok()) {
            log.warn("zone {}: could not create the {} team ({}): {}", slug, team.get("name"), res.status(),
                    res.message());
            return -1;
        }
        return res.body().path("id").asInt(-1);
    }

    private int teamId(String slug, String name) {
        var res = forgejo.get(slug, "/orgs/" + slug + "/teams?limit=50");
        if (res.ok() && res.body() != null && res.body().isArray()) {
            for (JsonNode t : res.body()) {
                if (name.toLowerCase(Locale.ROOT).equals(t.path("name").asText().toLowerCase(Locale.ROOT))) {
                    return t.path("id").asInt(-1);
                }
            }
        }
        return -1;
    }

    private List<String> logins(String slug, int team) {
        var res = forgejo.get(slug, "/teams/" + team + "/members?limit=50");
        List<String> out = new ArrayList<>();
        if (res.ok() && res.body() != null && res.body().isArray()) {
            res.body().forEach(u -> out.add(u.path("login").asText()));
        }
        return out;
    }

    private static String randomPassword() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return Base64.getEncoder().encodeToString(b) + "aA1!";
    }
}
