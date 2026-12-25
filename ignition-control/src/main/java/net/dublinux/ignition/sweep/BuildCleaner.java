package net.dublinux.ignition.sweep;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import net.dublinux.ignition.app.AppRepository;
import net.dublinux.ignition.app.DevDeploymentRepository;
import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.move.MoveLock;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Removes old builds, which pile up because every build is from scratch ({@code --no-cache}): the build cache and
 * images in a team's build engine, and old images on its node and in its registry.
 *
 * <p>Images are removed only if the seeded workflows made their tag (a commit id, {@code main-<commit>} or
 * {@code vX.Y.Z}) and nothing is deployed from them. A team's own tags are left alone. A team with an unfinished
 * move is skipped.
 */
@Component
public class BuildCleaner {

    private static final Logger log = LoggerFactory.getLogger(BuildCleaner.class);
    private static final Pattern RELEASE = Pattern.compile("^v\\d+\\.\\d+\\.\\d+$");
    private static final Pattern BUILD = Pattern.compile("^([0-9a-f]{40}|main-[0-9a-f]{12})$");
    private static final int PAGE = 50;

    private final IgnitionProperties props;
    private final ZoneRepository zones;
    private final NodeRepository nodes;
    private final AppRepository apps;
    private final DevDeploymentRepository devs;
    private final ForgejoClient forgejo;
    private final DockerCli docker;
    private final MoveLock moveLock;

    public BuildCleaner(IgnitionProperties props, ZoneRepository zones, NodeRepository nodes, AppRepository apps,
                        DevDeploymentRepository devs, ForgejoClient forgejo, DockerCli docker, MoveLock moveLock) {
        this.props = props;
        this.zones = zones;
        this.nodes = nodes;
        this.apps = apps;
        this.devs = devs;
        this.forgejo = forgejo;
        this.docker = docker;
        this.moveLock = moveLock;
    }

    @Scheduled(fixedDelayString = "${ignition.cleanup.interval:24h}", initialDelay = 900_000)
    public void clean() {
        if (props.getCleanup().isEnabled()) {
            cleanNow();
        }
    }

    /** Clean every team now. */
    public void cleanNow() {
        for (Zone z : zones.findAll()) {
            try (var hold = moveLock.enter(z.slug())) {
                moveLock.requireSettled(z.slug(), "clean up");
                String host = nodes.findById(z.node()).map(n -> n.dockerHost()).orElse("local");
                buildEngine(z.slug(), host);
                Set<String> deployed = deployed(z.slug());
                nodeImages(z, host, deployed);
                registry(z.slug(), deployed);
            } catch (RuntimeException e) {
                log.warn("cleanup of {} skipped: {}", z.slug(), e.getMessage());
            }
        }
    }

    private void buildEngine(String slug, String host) {
        String until = "until=" + props.getCleanup().getKeepCache().toHours() + "h";
        for (List<String> prune : List.of(
                List.of("container", "prune", "-f"),
                List.of("image", "prune", "-af"),
                List.of("builder", "prune", "-af"))) {
            List<String> args = new ArrayList<>(List.of("exec", "zone-" + slug + "-dind", "docker"));
            args.addAll(prune);
            args.addAll(List.of("--filter", until));
            var res = docker.docker(host, args);
            if (!res.ok()) {
                log.warn("cleanup of {}: {} prune in the build engine failed: {}", slug, prune.get(0), res.stderr().strip());
            }
        }
    }

    /** {@code <slug>/<repo>:<tag>} of everything deployed from this team's registry. */
    private Set<String> deployed(String slug) {
        Set<String> out = new HashSet<>();
        apps.findByZone(slug).forEach(a -> out.add(withoutHost(a.image())));
        devs.findByZoneOrderByName(slug).forEach(d -> out.add(withoutHost(d.image())));
        return out;
    }

    private static String withoutHost(String image) {
        return image.substring(image.indexOf('/') + 1);
    }

    /** Images the node pulled for earlier deployments. Docker refuses to remove one a container still uses. */
    private void nodeImages(Zone z, String host, Set<String> deployed) {
        String prefix = z.gitHost() + "/" + z.slug() + "/";
        var res = docker.docker(host, List.of("image", "ls", "--format", "{{.Repository}}:{{.Tag}}"));
        if (!res.ok()) {
            log.warn("cleanup of {}: listing the node's images failed: {}", z.slug(), res.stderr().strip());
            return;
        }
        for (String image : res.stdout().lines().map(String::strip).toList()) {
            String tag = image.substring(image.lastIndexOf(':') + 1);
            if (image.startsWith(prefix) && pipelineTag(tag) && !deployed.contains(withoutHost(image))) {
                docker.docker(host, List.of("image", "rm", image));
            }
        }
    }

    private static boolean pipelineTag(String tag) {
        return RELEASE.matcher(tag).matches() || BUILD.matcher(tag).matches();
    }

    private record Version(String repo, String tag, Instant created) {}

    private void registry(String slug, Set<String> deployed) {
        Map<String, List<Version>> releases = new HashMap<>();
        List<Version> old = new ArrayList<>();
        Instant cutoff = Instant.now().minus(props.getCleanup().getKeepBuilds());
        // list everything before deleting anything, or the pages would shift under us
        for (int page = 1; ; page++) {
            var res = forgejo.get(slug, "/packages/%s?type=container&limit=%d&page=%d".formatted(slug, PAGE, page));
            if (!res.ok() || res.body() == null || !res.body().isArray()) {
                log.warn("cleanup of {}: listing the registry failed ({})", slug, res.status());
                return;
            }
            for (JsonNode p : res.body()) {
                Version v = new Version(p.path("name").asText(), p.path("version").asText(),
                        OffsetDateTime.parse(p.path("created_at").asText()).toInstant());
                if (RELEASE.matcher(v.tag()).matches()) {
                    releases.computeIfAbsent(v.repo(), k -> new ArrayList<>()).add(v);
                } else if (BUILD.matcher(v.tag()).matches() && v.created().isBefore(cutoff)) {
                    old.add(v);
                }
            }
            if (res.body().isEmpty()) {
                break;
            }
        }
        releases.values().forEach(list -> list.stream()
                .sorted(Comparator.comparing(Version::created).reversed())
                .skip(Math.max(0, props.getCleanup().getKeepReleases()))
                .forEach(old::add));
        int removed = 0;
        for (Version v : old) {
            if (deployed.contains(slug + "/" + v.repo() + ":" + v.tag()) || v.repo().contains("/")) {
                continue;
            }
            var res = forgejo.delete(slug, "/packages/%s/container/%s/%s".formatted(slug, v.repo(), v.tag()));
            if (res.ok()) {
                removed++;
            } else if (res.status() != 404) {
                log.warn("cleanup of {}: deleting {}:{} failed ({})", slug, v.repo(), v.tag(), res.status());
            }
        }
        if (removed > 0) {
            log.info("cleanup of {}: removed {} old image(s) from the registry", slug, removed);
        }
    }
}
