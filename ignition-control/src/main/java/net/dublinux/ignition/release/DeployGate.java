package net.dublinux.ignition.release;

import java.util.regex.Pattern;

import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.springframework.stereotype.Component;

/**
 * What CI may put on the release host. A team's deploy token is readable by anyone who can push a branch, so a
 * release deploy is accepted only for the commit of a {@code vX.Y.Z} tag (which only Ignition can create) and the
 * image named after it, or for a PR preview. It does not check what is inside the image.
 */
@Component
public class DeployGate {

    private static final Pattern TAG = Pattern.compile("v\\d+\\.\\d+\\.\\d+");

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private final ForgejoClient forgejo;
    private final ZoneRepository zones;

    public DeployGate(ForgejoClient forgejo, ZoneRepository zones) {
        this.forgejo = forgejo;
        this.zones = zones;
    }

    /** Why this release-channel deploy is refused, or null if it is allowed. */
    public String refusal(String slug, String app, String repo, String image, String ref) {
        if (!NAME.matcher(app).matches() || !NAME.matcher(repo).matches()) {
            return "bad app or repo name";
        }
        if (!app.equals(repo)) {
            // a preview must not be able to take over an app that has a repo of its own
            boolean preview = app.matches(Pattern.quote(repo) + "-pr-\\d+")
                    && forgejo.get(slug, "/repos/" + slug + "/" + app).status() == 404;
            return preview ? null : "only a PR preview (<repo>-pr-<number>) may deploy from another repo";
        }
        String tag = image.substring(image.lastIndexOf(':') + 1);
        String expected = zones.find(slug).map(Zone::gitHost).orElse("") + "/" + slug + "/" + app + ":" + tag;
        if (!TAG.matcher(tag).matches() || !image.equalsIgnoreCase(expected)) {
            return "a release deploys " + app + "'s own image tagged vX.Y.Z — cut a release in the console";
        }
        var res = forgejo.get(slug, "/repos/%s/%s/tags/%s".formatted(slug, app, tag));
        if (!res.ok() || res.body() == null) {
            return "there is no release " + tag + " of " + app;
        }
        return ref.equals(res.body().path("commit").path("sha").asText()) ? null
                : "ref is not the commit " + tag + " was made from";
    }
}
