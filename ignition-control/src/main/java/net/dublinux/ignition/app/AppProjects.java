package net.dublinux.ignition.app;

import java.util.HashSet;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Which compose project an app's deployment runs under. Normally {@code app-<zone>-<name>[-dev]}, but a
 * renamed app keeps its old project (its volumes are prefixed with it), so the name is stored on the
 * deployment row and read from there.
 */
@Component
public class AppProjects {

    private final AppRepository apps;
    private final DevDeploymentRepository devApps;

    public AppProjects(AppRepository apps, DevDeploymentRepository devApps) {
        this.apps = apps;
        this.devApps = devApps;
    }

    public static String derived(String slug, String name, Channel channel) {
        return "app-" + slug + "-" + name + channel.projectSuffix();
    }

    /** The project of an existing deployment (or the default if there is none, or none was stored). */
    public String of(String slug, String name, Channel channel) {
        String stored = channel == Channel.DEV
                ? devApps.findByZoneAndName(slug, name).map(DevDeployment::project).orElse(null)
                : apps.findByZoneAndName(slug, name).map(DeployedApp::project).orElse(null);
        return stored != null ? stored : derived(slug, name, channel);
    }

    /**
     * The project for a deploy. An existing deployment keeps its own; a new one gets the default name unless a
     * renamed app is still living under it (then a numbered one), so two apps never share a project.
     */
    public String forDeploy(String slug, String name, Channel channel) {
        boolean exists = channel == Channel.DEV
                ? devApps.findByZoneAndName(slug, name).isPresent()
                : apps.findByZoneAndName(slug, name).isPresent();
        if (exists) {
            return of(slug, name, channel);
        }
        return free(derived(slug, name, channel), inUse(slug));
    }

    private Set<String> inUse(String slug) {
        Set<String> used = new HashSet<>();
        for (DeployedApp a : apps.findByZone(slug)) {
            used.add(a.project() != null ? a.project() : derived(slug, a.name(), Channel.RELEASE));
        }
        for (DevDeployment d : devApps.findByZoneOrderByName(slug)) {
            used.add(d.project() != null ? d.project() : derived(slug, d.name(), Channel.DEV));
        }
        return used;
    }

    /** {@code wanted}, or {@code wanted-2}, {@code wanted-3}… — the first one not in {@code used}. */
    static String free(String wanted, Set<String> used) {
        if (!used.contains(wanted)) {
            return wanted;
        }
        for (int i = 2; ; i++) {
            String c = wanted + "-" + i;
            if (!used.contains(c)) {
                return c;
            }
        }
    }
}
