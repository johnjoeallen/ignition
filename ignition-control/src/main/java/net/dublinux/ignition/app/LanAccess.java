package net.dublinux.ignition.app;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import net.dublinux.ignition.config.IgnitionProperties;

/**
 * Where an app is reachable: its public host, its LAN host, or both.
 * A LAN host has the same shape as a public one under a second domain,
 * {@code <name>.<apps|dev>.<slug>.<lan domain>} (LAN-ACCESS-DESIGN.md).
 */
@Service
public class LanAccess {

    private static final Pattern PREVIEW = Pattern.compile("^(.+)-pr-\\d+$");

    private final IgnitionProperties props;
    private final AppConfigRepository configs;

    public LanAccess(IgnitionProperties props, AppConfigRepository configs) {
        this.props = props;
        this.configs = configs;
    }

    public boolean enabled() {
        return props.getLan().enabled();
    }

    public String domain() {
        return props.getLan().getDomain();
    }

    /** The repo a deployment is built from: a PR preview {@code <repo>-pr-<n>} follows its repo. */
    public static String sourceRepo(String name) {
        Matcher m = PREVIEW.matcher(name);
        return m.matches() ? m.group(1) : name;
    }

    /** Is this app (or preview) set to LAN only? Always false when no LAN domain is configured. */
    public boolean lanOnly(String slug, String name) {
        return enabled() && configs.findById(new DeployedApp.Key(slug, sourceRepo(name)))
                .map(AppConfig::lanOnly).orElse(false);
    }

    /** Is this app (or preview) kept off the local network's names? False with no LAN domain (there are none). */
    public boolean publicOnly(String slug, String name) {
        return enabled() && configs.findById(new DeployedApp.Key(slug, sourceRepo(name)))
                .map(AppConfig::publicOnly).orElse(false);
    }

    /** The setting as stored, whether or not a LAN domain is configured right now. */
    public boolean lanOnlySetting(String slug, String repo) {
        return configs.findById(new DeployedApp.Key(slug, repo)).map(AppConfig::lanOnly).orElse(false);
    }

    /** As {@link #lanOnlySetting}, for "no LAN name". */
    public boolean publicOnlySetting(String slug, String repo) {
        return configs.findById(new DeployedApp.Key(slug, repo)).map(AppConfig::publicOnly).orElse(false);
    }

    /** {@code https://<name>.<sub>.<slug>.<lan domain>/}, or null with no LAN domain. */
    public String lanUrl(String slug, String name, String sub) {
        return enabled() ? "https://%s.%s.%s.%s/".formatted(name, sub, slug, domain()) : null;
    }

    /** The address to show and probe: the LAN one for a LAN-only app, the public one otherwise. */
    public String url(String slug, String name, String sub, String baseDomain) {
        return lanOnly(slug, name)
                ? lanUrl(slug, name, sub)
                : "https://%s.%s.%s.%s/".formatted(name, sub, slug, baseDomain);
    }

    public boolean isLanHost(String host) {
        return enabled() && host != null && host.toLowerCase(Locale.ROOT).endsWith("." + domain());
    }
}
