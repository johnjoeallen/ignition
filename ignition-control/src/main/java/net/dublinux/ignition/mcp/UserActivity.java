package net.dublinux.ignition.mcp;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import net.dublinux.ignition.app.AppSecretRepository;
import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.auth.AppUserRepository;
import net.dublinux.ignition.auth.ZoneMemberRepository;
import net.dublinux.ignition.auth.ZoneViewerRepository;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import net.dublinux.ignition.zone.ZoneService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Everything Ignition can tell about one email address, for a platform admin: the account, its teams and keys, the
 * secrets it last set (never their values), its sign-ins and its activity feed in each team's git. Ignition keeps
 * no log of console clicks, and what the console does as the bot (releases, for one) is not anyone's activity.
 */
@Component
public class UserActivity {

    private static final Logger log = LoggerFactory.getLogger(UserActivity.class);
    private static final int PAGE = 50;
    private static final int MAX_PAGES = 5;

    private final AppUserRepository users;
    private final ZoneMemberRepository members;
    private final ZoneViewerRepository viewers;
    private final McpKeyRepository keys;
    private final AppSecretRepository secrets;
    private final ZoneRepository zones;
    private final ZoneService zoneService;
    private final ForgejoClient forgejo;
    private final net.dublinux.ignition.auth.LoginAudit logins;

    public UserActivity(AppUserRepository users, ZoneMemberRepository members, ZoneViewerRepository viewers,
                        McpKeyRepository keys, AppSecretRepository secrets, ZoneRepository zones,
                        ZoneService zoneService, ForgejoClient forgejo,
                        net.dublinux.ignition.auth.LoginAudit logins) {
        this.logins = logins;
        this.users = users;
        this.members = members;
        this.viewers = viewers;
        this.keys = keys;
        this.secrets = secrets;
        this.zones = zones;
        this.zoneService = zoneService;
        this.forgejo = forgejo;
    }

    Map<String, Object> of(String email, int days) {
        Instant since = Instant.now().minus(days, ChronoUnit.DAYS);
        AppUser user = users.findByEmailIgnoreCase(email).orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("email", email);
        out.put("days", days);
        if (user == null) {
            out.put("account", "no Ignition account with this email");
        } else {
            Map<String, Object> account = new LinkedHashMap<>();
            account.put("status", user.status().name());
            account.put("platform_admin", user.isPlatformAdmin());
            account.put("created", text(user.createdAt()));
            account.put("activated", text(user.activatedAt()));
            out.put("account", account);
            out.put("teams", members.findByUserId(user.id()).stream()
                    .map(m -> Map.of("team", m.zoneSlug(), "role", m.role().name(), "added", text(m.addedAt())))
                    .toList());
            out.put("mcp_keys", keys.findAll().stream().filter(k -> k.getUserId().equals(user.id()))
                    .map(k -> Map.of("name", k.getName(), "created", text(k.getCreatedAt()),
                            "last_used", text(k.getLastUsedAt()), "expires", text(k.getExpiresAt()),
                            "revoked", text(k.getRevokedAt())))
                    .toList());
        }
        out.put("sign_ins", logins.of(email, since, 100).stream()
                .map(e -> Map.of("when", text(e.getAt()), "method", e.getMethod(), "success", e.isSuccess(),
                        "reason", String.valueOf(e.getReason()), "from", String.valueOf(e.getIp())))
                .toList());
        out.put("viewer_of", viewers.findByEmailIgnoreCase(email).stream()
                .map(v -> Map.of("team", v.zoneSlug(), "added", text(v.addedAt()))).toList());
        out.put("secrets_last_set", secrets.findAll().stream()
                .filter(s -> email.equalsIgnoreCase(s.updatedBy()))
                .map(s -> Map.of("team", s.zone(), "app", s.app(), "environment", s.scope(),
                        "name", s.name(), "when", text(s.updatedAt())))
                .toList());

        List<Map<String, Object>> git = new ArrayList<>();
        List<String> notChecked = new ArrayList<>();
        List<String> cutShort = new ArrayList<>();
        for (Zone zone : zones.findAll()) {
            String slug = zone.slug();
            try {
                zoneService.recordedGitUsername(slug, email)
                        .ifPresent(login -> feed(slug, login, since, git, notChecked, cutShort));
            } catch (RuntimeException e) {
                log.warn("zone {}: reading activity failed", slug, e);
                notChecked.add(slug);
            }
        }
        git.sort(Comparator.comparing((Map<String, Object> e) -> Instant.parse((String) e.get("when"))).reversed());
        out.put("git_activity", git);
        out.put("teams_not_checked", notChecked);
        out.put("teams_with_more_than_shown", cutShort);
        return out;
    }

    private void feed(String slug, String login, Instant since, List<Map<String, Object>> git,
                      List<String> notChecked, List<String> cutShort) {
        for (int page = 1; page <= MAX_PAGES; page++) {
            var res = forgejo.get(slug, "/users/%s/activities/feeds?only-performed-by=true&limit=%d&page=%d"
                    .formatted(login, PAGE, page));
            if (res.status() == 404) {
                return; // the git login has since been removed
            }
            if (!res.ok() || res.body() == null || !res.body().isArray()) {
                notChecked.add(slug);
                return;
            }
            for (JsonNode a : res.body()) {
                Instant when;
                try {
                    when = java.time.OffsetDateTime.parse(a.path("created").asText("")).toInstant();
                } catch (DateTimeParseException e) {
                    continue;
                }
                if (when.isBefore(since)) {
                    return; // newest first
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("when", when.toString());
                entry.put("team", slug);
                entry.put("repo", a.path("repo").path("name").asText(""));
                entry.put("action", a.path("op_type").asText(""));
                entry.put("ref", a.path("ref_name").asText(""));
                String content = a.path("content").asText("");
                entry.put("detail", content.length() > 300 ? content.substring(0, 300) + "…" : content);
                git.add(entry);
            }
            if (res.body().size() < PAGE) {
                return;
            }
        }
        cutShort.add(slug);
    }

    private static String text(Instant when) {
        return when == null ? "never" : when.toString();
    }
}
