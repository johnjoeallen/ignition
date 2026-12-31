package net.dublinux.ignition.zone;

import java.util.List;
import java.util.Map;

import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.provisioning.ProvisioningService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * What stops a person's git token shipping code: only the bot may merge into {@code main}, and only the bot may
 * create a {@code v*} tag (a pushed tag starts a release). The console and the MCP server check who is asking and
 * then act as the bot. A repo admin (a team's {@code Owners}) can still remove either rule: Forgejo lets admins
 * edit them.
 */
class RepoProtection {

    private static final Logger log = LoggerFactory.getLogger(RepoProtection.class);
    static final String RELEASE_TAGS = "v*";
    private static final List<String> BOT = List.of(ProvisioningService.BOT_USER);

    private final ForgejoClient forgejo;

    RepoProtection(ForgejoClient forgejo) {
        this.forgejo = forgejo;
    }

    /** Both rules, made or corrected. False if Forgejo refused either. */
    boolean protect(String slug, String repo) {
        boolean main = protectMain(slug, "/repos/" + slug + "/" + repo);
        boolean tags = protectTags(slug, "/repos/" + slug + "/" + repo);
        if (!main || !tags) {
            log.warn("zone {}: {} is not fully protected (main: {}, {} tags: {})", slug, repo, main, RELEASE_TAGS, tags);
        }
        return main && tags;
    }

    private boolean protectMain(String slug, String repo) {
        // apply_to_admins: without it a repo admin's token merges regardless of the whitelist
        Map<String, Object> rule = Map.of("enable_push", false, "enable_merge_whitelist", true,
                "merge_whitelist_usernames", BOT, "merge_whitelist_teams", List.of(), "apply_to_admins", true);
        var existing = forgejo.get(slug, repo + "/branch_protections/main");
        if (existing.status() == 404) {
            var create = new java.util.HashMap<String, Object>(rule);
            create.put("branch_name", "main");
            return forgejo.post(slug, repo + "/branch_protections", create).ok();
        }
        if (!existing.ok()) {
            return false;
        }
        JsonNode now = existing.body();
        boolean right = !now.path("enable_push").asBoolean(true) && now.path("apply_to_admins").asBoolean(false)
                && now.path("enable_merge_whitelist").asBoolean(false)
                && onlyBot(now.path("merge_whitelist_usernames")) && now.path("merge_whitelist_teams").isEmpty();
        return right || forgejo.patch(slug, repo + "/branch_protections/main", rule).ok();
    }

    private boolean protectTags(String slug, String repo) {
        Map<String, Object> rule = Map.of("name_pattern", RELEASE_TAGS, "whitelist_usernames", BOT,
                "whitelist_teams", List.of());
        var existing = forgejo.get(slug, repo + "/tag_protections");
        if (!existing.ok() || existing.body() == null) {
            return false;
        }
        for (JsonNode t : existing.body()) {
            if (RELEASE_TAGS.equals(t.path("name_pattern").asText())) {
                return onlyBot(t.path("whitelist_usernames")) && t.path("whitelist_teams").isEmpty()
                        || forgejo.patch(slug, repo + "/tag_protections/" + t.path("id").asLong(), rule).ok();
            }
        }
        return forgejo.post(slug, repo + "/tag_protections", rule).ok();
    }

    private static boolean onlyBot(JsonNode names) {
        return names.size() == 1 && BOT.get(0).equalsIgnoreCase(names.get(0).asText());
    }
}
