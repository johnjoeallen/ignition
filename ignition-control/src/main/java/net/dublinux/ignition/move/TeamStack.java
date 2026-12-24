package net.dublinux.ignition.move;

import static net.dublinux.ignition.move.VolumeCopier.must;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.dublinux.ignition.app.AppProjects;
import net.dublinux.ignition.app.AppRepository;
import net.dublinux.ignition.app.Channel;
import net.dublinux.ignition.app.DevDeploymentRepository;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.move.VolumeCopier.Volume;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.springframework.stereotype.Component;

/** Everything on a node that belongs to one team — its containers and volumes — and how to stop and start it. */
@Component
public class TeamStack {

    private final VolumeCopier volumes;
    private final DockerCli docker;
    private final ZoneRepository zones;
    private final AppRepository apps;
    private final DevDeploymentRepository devApps;
    private final ForgejoClient forgejo;

    /** Test hooks. */
    public long pollMillis = 2000;
    public int tries = 90;

    public TeamStack(VolumeCopier volumes, DockerCli docker, ZoneRepository zones, AppRepository apps,
                     DevDeploymentRepository devApps, ForgejoClient forgejo) {
        this.volumes = volumes;
        this.docker = docker;
        this.zones = zones;
        this.apps = apps;
        this.devApps = devApps;
        this.forgejo = forgejo;
    }

    public record Container(String id, String name, String project, boolean running) {}

    /** One release, dev or preview deployment. */
    public record Deployment(String name, Channel channel, String project, boolean running) {
        public String label() {
            return name + (channel == Channel.DEV ? " (dev)" : "");
        }
    }

    public List<Deployment> deployments(String slug) {
        List<Deployment> out = new ArrayList<>();
        apps.findByZone(slug).forEach(a -> out.add(new Deployment(a.name(), Channel.RELEASE,
                a.project() != null ? a.project() : AppProjects.derived(slug, a.name(), Channel.RELEASE), a.running())));
        devApps.findByZoneOrderByName(slug).forEach(d -> out.add(new Deployment(d.name(), Channel.DEV,
                d.project() != null ? d.project() : AppProjects.derived(slug, d.name(), Channel.DEV), d.running())));
        return out;
    }

    /**
     * Which team a compose project belongs to, or null. A deployment's recorded project wins; otherwise it is read
     * from the name, longest team name first — {@code app-red-fox-web} is team {@code red-fox}'s, not {@code red}'s.
     */
    static String ownerOf(String project, Collection<String> slugs, Map<String, String> recorded) {
        String known = recorded.get(project);
        if (known != null) {
            return known;
        }
        String best = null;
        for (String s : slugs) {
            if ((project.equals("zone-" + s) || project.startsWith("app-" + s + "-"))
                    && (best == null || s.length() > best.length())) {
                best = s;
            }
        }
        return best;
    }

    private java.util.function.Predicate<String> ownedBy(String slug) {
        List<String> slugs = zones.findAll().stream().map(Zone::slug).toList();
        Map<String, String> recorded = new HashMap<>();
        for (String s : slugs) {
            deployments(s).forEach(d -> recorded.put(d.project(), s));
        }
        return project -> slug.equals(ownerOf(project, slugs, recorded));
    }

    public List<Container> containers(String slug, String host) {
        var mine = ownedBy(slug);
        var r = docker.docker(host, List.of("ps", "-a", "--no-trunc", "--filter", "label=com.docker.compose.project",
                "--format", "{{.ID}}\t{{.Names}}\t{{.Label \"com.docker.compose.project\"}}\t{{.State}}"));
        must(r, "listing containers");
        List<Container> out = new ArrayList<>();
        for (String line : r.stdout().split("\n")) {
            String[] f = line.split("\t");
            if (f.length == 4 && mine.test(f[2])) {
                String state = f[3].strip();
                out.add(new Container(f[0], f[1], f[2], state.equals("running") || state.equals("restarting") || state.equals("paused")));
            }
        }
        return out;
    }

    /** The team's volumes on a node, the CI build cache left out. */
    public List<Volume> teamVolumes(String slug, String host) {
        var mine = ownedBy(slug);
        return volumes.composeVolumes(host).stream()
                .filter(v -> mine.test(v.project()) && !v.name().equals(cacheVolume(slug))
                        && !v.name().equals(oldCacheVolume(slug)))
                .sorted(java.util.Comparator.comparing(Volume::name)).toList();
    }

    public static String cacheVolume(String slug) {
        return "zone-" + slug + "-dind-rootless-data";
    }

    /** The build cache from before the sandbox ran rootless; only root can use it, so it is removed, never copied. */
    public static String oldCacheVolume(String slug) {
        return "zone-" + slug + "-dind-data";
    }

    /** CI job containers running now; -1 if that can't be told. */
    public int jobsRunning(String slug, String host) {
        var r = docker.docker(host, List.of("exec", "zone-" + slug + "-dind", "docker", "ps", "-q"));
        return r.ok() ? (int) r.stdout().lines().filter(l -> !l.isBlank()).count() : -1;
    }

    /** Order to start in: git, then the build engine, then the runner, then apps. Stopping is the reverse. */
    public static int startRank(String slug, Container c) {
        return c.name().equals("zone-" + slug + "-forgejo") ? 0 : c.name().equals("zone-" + slug + "-dind") ? 1
                : c.project().equals("zone-" + slug) ? 2 : 3;
    }

    public void stop(String host, List<String> ids) {
        for (String id : ids) {   // one at a time, in order; a database gets a minute to shut down cleanly
            must(docker.docker(host, List.of("stop", "-t", "60", id)), "stopping a container");
        }
    }

    public void start(String host, List<String> ids) {
        if (!ids.isEmpty()) {
            must(docker.docker(host, with(List.of("start"), ids)), "starting the team's containers");
        }
    }

    public void awaitForgejo(String slug, String host) {
        for (int i = 0; i < tries; i++) {
            var r = docker.docker(host, List.of("inspect", "-f", "{{.State.Health.Status}}", "zone-" + slug + "-forgejo"));
            if (r.ok() && r.stdout().strip().equals("healthy")) {
                return;
            }
            sleep(pollMillis);
        }
        throw new IllegalStateException("Forgejo did not become healthy");
    }

    /** The team's Forgejo, wherever it now is, knows Ignition's own account and has the team's organisation. */
    public void checkGit(String slug) {
        int user = 0;
        int org = 0;
        for (int i = 0; i < Math.min(tries, 30); i++) {
            user = forgejo.get(slug, "/user").status();
            org = forgejo.get(slug, "/orgs/" + slug).status();
            // no organisation yet is normal for a team that never created an app
            if (user == 200 && (org == 200 || org == 404)) {
                return;
            }
            sleep(pollMillis);
        }
        throw new IllegalStateException("the team's Forgejo isn't answering properly (" + user + ", " + org + ")");
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
    }

    private static List<String> with(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }
}
