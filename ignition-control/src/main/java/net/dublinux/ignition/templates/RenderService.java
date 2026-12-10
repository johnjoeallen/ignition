package net.dublinux.ignition.templates;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.config.IgnitionProperties.Quotas;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.zone.Zone;
import org.springframework.stereotype.Service;

/**
 * PostgreSQL is the source of truth; this re-materialises the files external
 * tools still need — the zone / app compose files, the runner config — into the
 * ephemeral work dir, from the current row state, right before the {@code docker}
 * call that reads them. Every method is idempotent and safe to call on a fresh
 * (wiped) work dir.
 */
@Service
public class RenderService {

    private final ComposeTemplate templates;
    private final IgnitionProperties props;
    private final NodeRepository nodes;
    private final net.dublinux.ignition.zone.QuotaService quotas;

    public RenderService(ComposeTemplate templates, IgnitionProperties props, NodeRepository nodes,
                         net.dublinux.ignition.zone.QuotaService quotas) {
        this.quotas = quotas;
        this.templates = templates;
        this.props = props;
        this.nodes = nodes;
    }

    /**
     * The git router's TLS labels — only for a node that is its own edge. A node behind the
     * controller's edge serves plain HTTP on {@code web}; the edge holds the certs.
     */
    static String gitTlsLabels(String slug, String base) {
        String r = "traefik.http.routers.zone-" + slug + "-git";
        String in = "      ";   // continuation lines of the ${GIT_TLS_LABELS} value, at label indent
        return r + ".tls: \"true\"\n"
                + in + r + ".tls.certresolver: le\n"
                // git.<slug> is two labels deep — this zone gets its own *.<slug> cert, plus the
                // *.apps.<slug> (release) and *.dev.<slug> (dev host) wildcards every app router relies on.
                + in + r + ".tls.domains[0].main: " + slug + "." + base + "\n"
                + in + r + ".tls.domains[0].sans: \"*." + slug + "." + base + ",*.apps." + slug + "." + base
                + ",*.dev." + slug + "." + base + "\"";
    }

    /** {@code <work>/zones/<slug>/docker-compose.yml} — returns its path. */
    public Path zoneCompose(Zone zone) {
        var q = quotas.limits(zone.slug());
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("ZONE_SLUG", zone.slug());
        vars.put("BASE_DOMAIN", zone.baseDomain());
        vars.put("CPU_FORGEJO", num(q.cpuForgejo()));
        vars.put("MEM_FORGEJO", q.memForgejo());
        vars.put("CPU_DIND", num(q.cpuDind()));
        vars.put("MEM_DIND", q.memDind());
        vars.put("CPU_RUNNER", num(q.cpuRunner()));
        vars.put("MEM_RUNNER", q.memRunner());
        boolean internal = nodes.findById(zone.node()).map(net.dublinux.ignition.node.Node::internalOnly).orElse(false);
        vars.put("GIT_ENTRYPOINT", internal ? "web" : "websecure");
        vars.put("GIT_TLS_LABELS", internal ? "" : gitTlsLabels(zone.slug(), zone.baseDomain()));
        vars.put("FORGEJO_IMAGE", zone.forgejoImage());
        vars.put("RUNNER_IMAGE", zone.runnerImage());
        vars.put("GIT_REQUIRE_SIGNIN", String.valueOf(!zone.gitPublic()));
        vars.put("GIT_PUSH_CREATE_PRIVATE", String.valueOf(!zone.repoDefaultPublic()));
        return write(props.zoneWorkDir(zone.slug()).resolve("docker-compose.yml"),
                templates.renderZone(vars));
    }

    /**
     * Write an already-rendered app compose file (from
     * {@link net.dublinux.ignition.app.AppComposeBuilder}) to
     * {@code <work>/zones/<slug>/apps/<name>[-dev]-compose.yml} and return its
     * path — the file {@code docker compose up} reads.
     */
    public Path writeAppCompose(String slug, String name,
                                net.dublinux.ignition.app.Channel channel, String composeYaml) {
        Path written = write(appComposePath(slug, name, channel), composeYaml);
        // the rendered file can carry the app's secrets — owner-only, best effort
        try {
            Files.setPosixFilePermissions(written, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // non-POSIX filesystem
        }
        return written;
    }

    /** The path {@link #writeAppCompose} wrote — last deploy's rendered compose. May not exist. */
    public Path appComposePath(String slug, String name, net.dublinux.ignition.app.Channel channel) {
        return props.appWorkDir(slug).resolve(name + channel.projectSuffix() + "-compose.yml");
    }

    /** {@code <work>/zones/<slug>/runner-config.yml} — returns its path. */
    public Path runnerConfig(String slug, int capacity, String uuid, String secret) {
        String yaml = """
                log: { level: info }
                runner:
                  file: /data/.runner
                  capacity: %d
                  timeout: 3h
                  envs:
                    DOCKER_HOST: tcp://dind:2375
                  labels:
                    - "ubuntu-latest:docker://code.forgejo.org/oci/node:22-bookworm"
                    - "docker-cli:docker://code.forgejo.org/oci/docker:cli"
                container: { network: host, valid_volumes: [] }
                server:
                  connections:
                    default: { url: "http://forgejo:3000", uuid: "%s", token: "%s" }
                """.formatted(capacity, uuid, secret);
        return write(props.zoneWorkDir(slug).resolve("runner-config.yml"), yaml);
    }

    public Path write(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content);
            return path;
        } catch (IOException e) {
            throw new UncheckedIOException("writing " + path, e);
        }
    }

    private static String num(double d) {
        return d == Math.floor(d) ? "%.1f".formatted(d) : Double.toString(d);
    }
}
