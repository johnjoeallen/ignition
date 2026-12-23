package net.dublinux.ignition.move;

import static net.dublinux.ignition.move.VolumeCopier.must;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import net.dublinux.ignition.app.AppComposeBuilder;
import net.dublinux.ignition.app.AppProjects;
import net.dublinux.ignition.app.AppRepository;
import net.dublinux.ignition.app.AppService;
import net.dublinux.ignition.app.Channel;
import net.dublinux.ignition.app.DeployedApp;
import net.dublinux.ignition.app.DevDeployment;
import net.dublinux.ignition.app.DevDeploymentRepository;
import net.dublinux.ignition.app.LanAccess;
import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.provisioning.ProvisioningService;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.upgrade.ForgejoUpgradeService;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import net.dublinux.ignition.zone.ZoneService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Moves one app — its repo with issues and pull requests, its deployments and their volumes — to another team.
 *
 * <p><b>The source is only read until the move is confirmed.</b> Its containers are stopped, nothing more: its
 * repo, volumes, images, settings and records stay as they are. Everything made in the target team is written
 * down in the move's journal <em>before</em> it is made, so a failure, a restart or a revert can take exactly
 * that away again and start the source. {@link #confirm} is the only code that deletes anything of the source.
 */
@Service
public class ProjectMoveService {

    private static final Logger log = LoggerFactory.getLogger(ProjectMoveService.class);

    /** Variables and secrets Ignition sets itself, with the new team's values. */
    private static final List<String> MANAGED = List.of("REGISTRY", "CONTROL_URL", "APP_NAME", "APP_PORT",
            "REGISTRY_USER", "DEPLOY_TOKEN", "IGNITION_FORGE_TOKEN", "FORGEJO_TOKEN");
    private static final Pattern PREVIEW = Pattern.compile("^(.*)-pr-\\d+$");
    private static final Pattern ANONYMOUS = Pattern.compile("[0-9a-f]{64}");
    private static final List<Channel> CHANNELS = List.of(Channel.RELEASE, Channel.DEV);

    public enum State {
        RUNNING, SWITCHED, REVERTING, CONFIRMING, CLEANUP_FAILED, FAILED, REVERTED, CONFIRMED;

        public boolean busy() {
            return this == RUNNING || this == REVERTING || this == CONFIRMING;
        }

        public boolean open() {
            return busy() || this == SWITCHED || this == CLEANUP_FAILED;
        }
    }

    public record Step(String label, String state, String detail) {}

    public record Move(UUID id, String from, String to, String app, State state, String message, List<Step> steps,
                       Instant startedAt) {}

    /** What the move has done so far. Written before each thing is made. */
    public static class Journal {
        public String fromNode;
        public String toNode;
        /** Channel name → the source's compose project; previews by their app name. */
        public Map<String, String> fromProjects = new LinkedHashMap<>();
        public Map<String, String> toProjects = new LinkedHashMap<>();
        public Map<String, Boolean> wasRunning = new LinkedHashMap<>();
        public Map<String, Boolean> wasIdle = new LinkedHashMap<>();
        public List<String> stopped = new ArrayList<>();
        public List<String> fromImages = new ArrayList<>();
        public List<String> toImages = new ArrayList<>();
        public List<String> fromVolumes = new ArrayList<>();
        public List<String> toVolumes = new ArrayList<>();
        public boolean repoCreated;
        public boolean rowsCreated;
        public boolean sourceFrozen;
        /** The source repo as it was copied, to tell whether anyone has pushed to it since. */
        public String snapshot = "";
    }

    /** What a move would do, and why it can't ({@code blockers}) or what to know first ({@code warnings}). */
    public record Preflight(List<String> moves, List<String> blockers, List<String> warnings) {}

    private final JdbcTemplate jdbc;
    private final MoveLock lock;
    private final VolumeCopier volumes;
    private final DockerCli docker;
    private final ZoneRepository zones;
    private final ZoneService zoneService;
    private final NodeRepository nodes;
    private final AppRepository apps;
    private final DevDeploymentRepository devApps;
    private final AppService appService;
    private final AppProjects projects;
    private final AppComposeBuilder composeBuilder;
    private final RenderService render;
    private final LanAccess lan;
    private final ForgejoClient forgejo;
    private final ForgejoUpgradeService upgrades;
    private final ProvisioningService provisioning;
    private final MoveStore teamMoves;
    private final IgnitionProperties props;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();
    private final java.util.Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    /** Test hooks. */
    public long pollMillis = 2000;
    public int settleTries = 60;

    public ProjectMoveService(JdbcTemplate jdbc, MoveLock lock, VolumeCopier volumes, DockerCli docker,
                              ZoneRepository zones, ZoneService zoneService, NodeRepository nodes, AppRepository apps,
                              DevDeploymentRepository devApps, AppService appService, AppProjects projects,
                              AppComposeBuilder composeBuilder, RenderService render, LanAccess lan,
                              ForgejoClient forgejo, ForgejoUpgradeService upgrades,
                              ProvisioningService provisioning, MoveStore teamMoves, IgnitionProperties props) {
        this.props = props;
        this.jdbc = jdbc;
        this.lock = lock;
        this.volumes = volumes;
        this.docker = docker;
        this.zones = zones;
        this.zoneService = zoneService;
        this.nodes = nodes;
        this.apps = apps;
        this.devApps = devApps;
        this.appService = appService;
        this.projects = projects;
        this.composeBuilder = composeBuilder;
        this.render = render;
        this.lan = lan;
        this.forgejo = forgejo;
        this.upgrades = upgrades;
        this.provisioning = provisioning;
        this.teamMoves = teamMoves;
    }

    // --- records --------------------------------------------------------------------------------

    private static final String COLUMNS = "select id, from_zone, to_zone, app, state, message, steps, journal, started_at from project_move";

    private record Row(Move move, Journal journal) {}

    private List<Row> rows(String where, Object... args) {
        return jdbc.query(COLUMNS + " " + where, (rs, i) -> {
            List<Step> steps = new ArrayList<>(List.of(json.readValue(rs.getString("steps"), Step[].class)));
            Move m = new Move(rs.getObject("id", UUID.class), rs.getString("from_zone"), rs.getString("to_zone"),
                    rs.getString("app"), State.valueOf(rs.getString("state")), rs.getString("message"), steps,
                    rs.getTimestamp("started_at").toInstant());
            return new Row(m, json.readValue(rs.getString("journal"), Journal.class));
        }, args);
    }

    private Row row(UUID id) {
        return rows("where id = ?", id).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no such project move"));
    }

    public List<Move> recent() {
        return rows("order by started_at desc limit 30").stream().map(Row::move).toList();
    }

    private void setState(UUID id, State state, String message) {
        jdbc.update("update project_move set state = ?, message = ?, finished_at = case when ? then null else now() end"
                + " where id = ?", state.name(), message == null ? "" : message, state.busy(), id);
    }

    private void save(UUID id, Journal j) {
        jdbc.update("update project_move set journal = ? where id = ?", json.writeValueAsString(j), id);
    }

    /** Runs one step, recorded with what it did. */
    private void step(UUID id, String label, Supplier<String> work) {
        List<Step> steps = row(id).move().steps();
        steps.add(new Step(label, "RUNNING", ""));
        saveSteps(id, steps);
        try {
            String detail = work.get();
            steps.set(steps.size() - 1, new Step(label, "DONE", detail));
            saveSteps(id, steps);
        } catch (RuntimeException e) {
            steps.set(steps.size() - 1, new Step(label, "FAILED", String.valueOf(e.getMessage())));
            saveSteps(id, steps);
            throw e;
        }
    }

    private void saveSteps(UUID id, List<Step> steps) {
        jdbc.update("update project_move set steps = ? where id = ?", json.writeValueAsString(steps), id);
    }

    // --- before the move ------------------------------------------------------------------------

    public record Deployed(Channel channel, String project, String image, int port, boolean running, boolean idle) {}

    private List<Deployed> deployments(String slug, String app) {
        List<Deployed> out = new ArrayList<>();
        apps.findByZoneAndName(slug, app).ifPresent(a -> out.add(new Deployed(Channel.RELEASE,
                a.project() != null ? a.project() : AppProjects.derived(slug, app, Channel.RELEASE),
                a.image(), a.port(), a.running(), a.idleStopped())));
        devApps.findByZoneAndName(slug, app).ifPresent(d -> out.add(new Deployed(Channel.DEV,
                d.project() != null ? d.project() : AppProjects.derived(slug, app, Channel.DEV),
                d.image(), d.port(), d.running(), d.idleStopped())));
        return out;
    }

    private List<DeployedApp> previews(String slug, String app) {
        return apps.findByZone(slug).stream().filter(a -> {
            var m = PREVIEW.matcher(a.name());
            return m.matches() && m.group(1).equals(app);
        }).toList();
    }

    private Zone zone(String slug) {
        return zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
    }

    private String host(String node) {
        return nodes.findById(node).map(Node::dockerHost)
                .orElseThrow(() -> new IllegalStateException("no such node: " + node));
    }

    /** Looks, and changes nothing. */
    public Preflight preflight(String from, String to, String app) {
        Zone a = zone(from);
        Zone b = zone(to);
        List<String> moves = new ArrayList<>();
        List<String> blockers = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (from.equals(to)) {
            blockers.add("the two teams are the same");
            return new Preflight(moves, blockers, warnings);
        }
        if (PREVIEW.matcher(app).matches()) {
            blockers.add("a PR preview can't be moved");
            return new Preflight(moves, blockers, warnings);
        }
        for (String s : List.of(from, to)) {
            try {
                lock.requireSettled(s, "move a project involving");
            } catch (IllegalStateException e) {
                blockers.add(e.getMessage());
            }
            if (lock.locked(s) || teamMoves.last(s).filter(m -> m.state().active()).isPresent()) {
                blockers.add(s + " is busy being moved, backed up or restored");
            }
            if (upgrades.running(s)) {
                blockers.add(s + "'s git is being upgraded");
            }
            if (provisioning.status(s).filter(p -> p.state() == ProvisioningService.State.RUNNING).isPresent()) {
                blockers.add(s + " is still being provisioned");
            }
        }
        try {
            var repo = forgejo.get(from, "/repos/" + from + "/" + app);
            if (!repo.ok()) {
                blockers.add(from + " has no repo called " + app + " (git said " + repo.status() + ")");
                return new Preflight(moves, blockers, warnings);
            }
            moves.add("the repo " + from + "/" + app + ": branches, tags, issues, pull requests, releases and wiki");
            int there = forgejo.get(to, "/repos/" + to + "/" + app).status();
            if (there != 404) {
                blockers.add(there == 200 ? to + " already has a repo called " + app : to + "'s git isn't answering (" + there + ")");
            }
            if (apps.findByZoneAndName(to, app).isPresent() || devApps.findByZoneAndName(to, app).isPresent()
                    || jdbc.queryForObject("select (select count(*) from app_config where zone_slug = ? and name = ?)"
                            + " + (select count(*) from app_secret where zone_slug = ? and app = ?)", Integer.class,
                            to, app, to, app) > 0) {
                blockers.add(to + " already has settings or a deployment for an app called " + app);
            }
            if (!a.forgejoImage().equals(b.forgejoImage())
                    && VolumeCopier.older(forgejoVersion(to), forgejoVersion(from))) {
                blockers.add(to + " runs an older Forgejo than " + from + " — upgrade its git first");
            }
            var reach = docker.docker(host(b.node()), List.of("exec", "zone-" + to + "-forgejo", "curl",
                    props.isInsecureTls() ? "-fsSk" : "-fsS", "-m", "20", "-o", "/dev/null", trim(a.forgejoUrl()) + "/api/healthz"));
            if (!reach.ok()) {
                blockers.add(to + "'s git can't reach " + from + "'s at " + a.forgejoUrl() + ", so it can't import the repo");
            }

            String fromHost = host(a.node());
            String toHost = host(b.node());
            volumes.prepare(fromHost);
            volumes.prepare(toHost);
            if (!a.node().equals(b.node())) {
                if (!docker.docker(toHost, List.of("network", "inspect", "traefik-public")).ok()) {
                    blockers.add(b.node() + " has no traefik-public network: its Traefik isn't set up");
                }
            }
            List<Deployed> deployed = deployments(from, app);
            List<String> sources = deployed.stream().map(Deployed::project).toList();
            for (Deployed d : deployed) {
                moves.add("the " + (d.channel() == Channel.DEV ? "dev " : "") + "deployment, "
                        + (d.running() ? "running" : "stopped"));
                if (!appService.canRehome(from, app, d.channel())) {
                    blockers.add("the " + d.channel().subdomain() + " deployment has no saved compose file — redeploy it first");
                }
                if (!d.image().startsWith(a.gitHost() + "/" + from + "/")) {
                    blockers.add("its image " + d.image() + " isn't from " + from + "'s registry");
                }
                if (lan.lanOnly(from, app) && !lan.enabled()) {
                    blockers.add("it is LAN only but no LAN domain is configured");
                }
            }
            List<String> mine = volumes.composeVolumes(fromHost).stream().filter(v -> sources.contains(v.project()))
                    .map(v -> {
                        if (!v.plain()) {
                            blockers.add("volume " + v.name() + " uses a driver or options Ignition can't copy");
                        }
                        if (!v.name().startsWith(v.project() + "_")) {
                            blockers.add("volume " + v.name() + " isn't named after its app, so it can't be renamed");
                        }
                        return v.name();
                    }).sorted().toList();
            Map<String, Long> sizes = volumes.sizesKb(fromHost, mine);
            mine.forEach(v -> moves.add("volume " + v + " (" + VolumeCopier.human(sizes.get(v)) + ")"));
            long sum = sizes.values().stream().mapToLong(Long::longValue).sum();
            long room = volumes.freeKb(toHost);
            if (room < sum + sum / 5 + 2L * 1024 * 1024) {
                blockers.add("not enough disk on " + b.node() + ": " + VolumeCopier.human(sum) + " to copy, "
                        + VolumeCopier.human(room) + " free");
            }
            unnamed(fromHost, sources).forEach(u -> warnings.add(u + " is in an unnamed volume, which is not moved"));

            var secrets = forgejo.get(from, "/repos/" + from + "/" + app + "/actions/secrets?limit=50");
            if (secrets.ok() && secrets.body() != null) {
                List<String> own = new ArrayList<>();
                secrets.body().forEach(s -> {
                    String n = s.path("name").asText("");
                    if (MANAGED.stream().noneMatch(n::equalsIgnoreCase)) {
                        own.add(n);
                    }
                });
                if (!own.isEmpty()) {
                    warnings.add("CI secrets can't be read back, so add these to the new repo yourself: " + String.join(", ", own));
                }
            }
            if (!previews(from, app).isEmpty()) {
                warnings.add("PR previews are stopped and not moved; open pull requests need the label re-added");
            }
            Integer mirrored = jdbc.queryForObject("select count(*) from app_config where zone_slug = ? and name = ?"
                    + " and mirror_enabled", Integer.class, from, app);
            if (mirrored != null && mirrored > 0) {
                warnings.add("the GitHub mirror is not set up in " + to + " — turn it on there after confirming");
            }
            warnings.add("addresses change: " + app + ".apps." + from + "." + a.baseDomain() + " becomes " + app
                    + ".apps." + to + "." + b.baseDomain() + ", and the git remote moves to " + trim(b.forgejoUrl()) + "/" + to + "/" + app);
            warnings.add("anything configured with the old address (sign-in callbacks, passkeys, .env values) needs updating");
            warnings.add("older image tags and CI run history are not moved; " + from + "'s members need adding to " + to);
            if (!teamMoves.backedUpSince(from, Instant.now().minus(Duration.ofDays(1)))) {
                warnings.add("there is no backup of " + from + " from the last 24 hours");
            }
        } catch (RuntimeException e) {
            blockers.add(String.valueOf(e.getMessage()));
        }
        return new Preflight(moves, blockers, warnings);
    }

    private String forgejoVersion(String slug) {
        var r = forgejo.get(slug, "/version");
        String v = r.ok() && r.body() != null ? VolumeCopier.version(r.body().path("version").asText("")) : "";
        if (v.isEmpty()) {
            throw new IllegalStateException("couldn't read " + slug + "'s Forgejo version");
        }
        return v;
    }

    private List<String> unnamed(String host, List<String> composeProjects) {
        List<String> out = new ArrayList<>();
        for (String p : composeProjects) {
            List<String> ids = containers(host, p, true);
            if (ids.isEmpty()) {
                continue;
            }
            List<String> args = new ArrayList<>(List.of("inspect", "-f",
                    "{{$c := .Name}}{{range .Mounts}}{{$c}}\t{{.Type}}\t{{.Name}}\t{{.Destination}}\n{{end}}"));
            args.addAll(ids);
            var r = docker.docker(host, args);
            must(r, "inspecting the app's containers");
            for (String line : r.stdout().split("\n")) {
                String[] f = line.split("\t");
                if (f.length == 4 && f[1].equals("volume") && ANONYMOUS.matcher(f[2]).matches()) {
                    out.add(f[0].replaceFirst("^/", "") + ": " + f[3]);
                }
            }
        }
        return out;
    }

    private List<String> containers(String host, String project, boolean all) {
        List<String> args = new ArrayList<>(List.of("ps", "-q", "--no-trunc", "--filter",
                "label=com.docker.compose.project=" + project));
        if (all) {
            args.add("-a");
        }
        var r = docker.docker(host, args);
        must(r, "listing the containers of " + project);
        return r.stdout().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    private static String trim(String url) {
        return url.replaceAll("/+$", "");
    }

    // --- the move -------------------------------------------------------------------------------

    public synchronized UUID start(String from, String to, String app) {
        Preflight p = preflight(from, to, app);
        if (!p.blockers().isEmpty()) {
            throw new IllegalStateException("can't move " + app + ": " + String.join("; ", p.blockers()));
        }
        UUID id = UUID.randomUUID();
        jdbc.update("insert into project_move (id, from_zone, to_zone, app, state) values (?, ?, ?, ?, 'RUNNING')",
                id, from, to, app);
        submit(id, () -> run(id));
        return id;
    }

    private void submit(UUID id, Runnable work) {
        if (!inFlight.add(id)) {
            throw new IllegalStateException("already working on it");
        }
        worker.submit(() -> {
            try {
                work.run();
            } catch (Throwable t) {
                log.error("project move {} crashed", id, t);
            } finally {
                inFlight.remove(id);
            }
        });
    }

    private boolean lockBoth(Move m) {
        // in name order, so two moves in opposite directions can't wait for each other
        List<String> order = java.util.stream.Stream.of(m.from(), m.to()).sorted().toList();
        if (!lock.lock(order.get(0), MoveLock.PROJECT, Duration.ofMinutes(15))) {
            return false;
        }
        if (!lock.lock(order.get(1), MoveLock.PROJECT, Duration.ofMinutes(15))) {
            lock.unlock(order.get(0), MoveLock.PROJECT);
            return false;
        }
        return true;
    }

    private void unlockBoth(Move m) {
        lock.unlock(m.from(), MoveLock.PROJECT);
        lock.unlock(m.to(), MoveLock.PROJECT);
    }

    void run(UUID id) {
        Move m = row(id).move();
        if (!lockBoth(m)) {
            setState(id, State.FAILED, "another operation on one of the teams didn't finish — nothing was changed");
            return;
        }
        try {
            copy(m);
            setState(id, State.SWITCHED, "running in " + m.to() + "; " + m.from() + "'s copy is stopped and kept");
        } catch (Throwable t) {
            log.warn("project move of {}/{} to {} failed, undoing it", m.from(), m.app(), m.to(), t);
            undo(id, State.FAILED, t.getMessage() + " — undone; " + m.from() + " is as it was");
        } finally {
            unlockBoth(m);
        }
    }

    private void copy(Move m) {
        UUID id = m.id();
        String from = m.from();
        String to = m.to();
        String app = m.app();
        Zone a = zone(from);
        Zone b = zone(to);
        Journal j = row(id).journal();
        j.fromNode = a.node();
        j.toNode = b.node();
        String fromHost = host(a.node());
        String toHost = host(b.node());
        List<Deployed> deployed = deployments(from, app);
        deployed.forEach(d -> {
            j.fromProjects.put(d.channel().name(), d.project());
            j.wasRunning.put(d.channel().name(), d.running());
            j.wasIdle.put(d.channel().name(), d.idle());
        });
        previews(from, app).forEach(p -> {
            j.fromProjects.put(p.name(), p.project() != null ? p.project() : AppProjects.derived(from, p.name(), Channel.RELEASE));
            j.wasRunning.put(p.name(), p.running());
            j.wasIdle.put(p.name(), p.idleStopped());
        });
        save(id, j);

        step(id, "Importing the repo into " + to, () -> importRepo(m, a, b, j));

        step(id, "Copying container images", () -> {
            registryLogin(fromHost, toHost, a, b);
            for (Deployed d : deployed) {
                String target = b.gitHost() + "/" + to + "/" + d.image().substring((a.gitHost() + "/" + from + "/").length());
                must(docker.docker(toHost, List.of("pull", d.image())), "pulling " + d.image());
                must(docker.docker(toHost, List.of("tag", d.image(), target)), "tagging " + target);
                j.fromImages.add(d.image());
                j.toImages.add(target);
                save(id, j);
                must(docker.docker(toHost, List.of("push", target)), "pushing " + target);
            }
            return j.toImages.isEmpty() ? "nothing deployed" : String.join(", ", j.toImages);
        });

        step(id, "Stopping the app in " + from, () -> {
            j.sourceFrozen = true;
            List<String> running = new ArrayList<>();
            for (String p : j.fromProjects.values()) {
                running.addAll(containers(fromHost, p, false));
            }
            j.stopped = running;   // written down before any is stopped
            save(id, j);
            markStopped(from, app, j);
            for (String c : running) {
                must(docker.docker(fromHost, List.of("stop", "-t", "60", c)), "stopping a container");
            }
            return running.size() + " containers stopped; its data stays where it is";
        });

        Map<String, String> renamed = new TreeMap<>();
        for (Deployed d : deployed) {
            String project = AppProjects.derived(to, app, d.channel());
            // never adopt something that is already there under this name
            if (!containers(toHost, project, true).isEmpty()
                    || volumes.composeVolumes(toHost).stream().anyMatch(v -> v.project().equals(project))) {
                throw new IllegalStateException(b.node() + " already has containers or volumes of " + project);
            }
            renamed.put(d.project(), project);
            j.toProjects.put(d.channel().name(), project);
        }
        save(id, j);
        for (VolumeCopier.Volume v : volumes.composeVolumes(fromHost)) {
            if (!renamed.containsKey(v.project())) {
                continue;
            }
            String project = renamed.get(v.project());
            String target = project + v.name().substring(v.project().length());
            step(id, "Copying volume " + v.name(), () -> {
                List<String> users = volumes.runningUsers(fromHost, v.name());
                if (!users.isEmpty()) {
                    throw new IllegalStateException(v.name() + " is still in use by " + users);
                }
                if (volumes.exists(toHost, target)) {
                    throw new IllegalStateException("volume " + target + " already exists");
                }
                j.fromVolumes.add(v.name());
                j.toVolumes.add(target);
                save(id, j);
                Map<String, String> labels = new LinkedHashMap<>(v.labels());
                labels.put("com.docker.compose.project", project);
                labels.remove("com.docker.compose.config-hash");   // it describes the old project's definition
                volumes.create(toHost, new VolumeCopier.Volume(target, v.driver(), true, labels));
                volumes.copy(from, fromHost, toHost, v.name(), target, bytes -> { });
                String before = volumes.fingerprint(from, fromHost, v.name());
                if (!before.equals(volumes.fingerprint(from, toHost, target))) {
                    throw new IllegalStateException("the copy of " + v.name() + " differs from the original");
                }
                return target + ": " + before.split(" ")[0] + " files, identical";
            });
        }

        step(id, "Setting up " + app + " in " + to, () -> {
            j.rowsCreated = true;
            save(id, j);
            copyRecords(m, b, deployed, j);
            return "settings, secrets and deployments recorded";
        });

        step(id, "Starting it in " + to, () -> {
            boolean internal = nodes.findById(b.node()).map(Node::internalOnly).orElse(false);
            int started = 0;
            for (int i = 0; i < deployed.size(); i++) {
                Deployed d = deployed.get(i);
                String project = j.toProjects.get(d.channel().name());
                String compose;
                try {
                    compose = Files.readString(render.appComposePath(from, app, d.channel()));
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("the saved compose file can't be read");
                }
                Path file = render.writeAppCompose(to, app, d.channel(), composeBuilder.retarget(compose, d.project(),
                        project, to, app, d.channel(), j.toImages.get(i), internal, lan.lanOnly(to, app), lan.publicOnly(to, app)));
                if (d.running()) {
                    must(docker.composeUp(toHost, project, file.toString()), "starting " + project);
                    awaitUp(toHost, project);
                    started++;
                }
            }
            return started == 0 ? "nothing was running, so nothing was started" : started + " deployment(s) running";
        });
    }

    private String importRepo(Move m, Zone a, Zone b, Journal j) {
        String from = m.from();
        String to = m.to();
        String app = m.app();
        JsonNode source = ok(forgejo.get(from, "/repos/" + from + "/" + app), "reading the repo");
        zoneService.ensureOrg(to);
        if (forgejo.get(to, "/repos/" + to + "/" + app).status() != 404) {
            throw new IllegalStateException(to + " already has a repo called " + app);
        }
        j.repoCreated = true;
        save(m.id(), j);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clone_addr", trim(a.forgejoUrl()) + "/" + from + "/" + app + ".git");
        body.put("auth_token", zoneService.zoneForgejoToken(from));
        body.put("service", "forgejo");
        body.put("repo_owner", to);
        body.put("repo_name", app);
        body.put("description", source.path("description").asText(""));
        body.put("private", source.path("private").asBoolean(true));
        for (String k : List.of("wiki", "issues", "labels", "milestones", "releases", "pull_requests", "lfs")) {
            body.put(k, true);
        }
        var res = forgejo.postSlow(to, "/repos/migrate", body);
        if (!res.ok()) {
            if (res.status() == 409) {
                j.repoCreated = false;   // someone else's: never delete it
                save(m.id(), j);
            }
            throw new IllegalStateException("git could not import the repo (" + res.status() + "): " + res.message());
        }
        forgejo.patch(to, "/repos/" + to + "/" + app, Map.of("has_actions", true, "has_issues", true, "has_pull_requests", true));
        if (!zoneService.adoptRepo(to, app)) {
            throw new IllegalStateException(to + "'s git refused to store the CI secrets");
        }
        var vars = forgejo.get(from, "/repos/" + from + "/" + app + "/actions/variables?limit=50");
        if (vars.ok() && vars.body() != null) {
            vars.body().forEach(v -> {
                String name = v.path("name").asText("");
                if (!name.isEmpty() && MANAGED.stream().noneMatch(name::equalsIgnoreCase)) {
                    zoneService.setVar(to, app, name, v.path("data").asText(""));
                }
            });
        }
        String want = refs(from, app);
        String got = refs(to, app);
        if (!want.equals(got)) {
            throw new IllegalStateException("the imported repo's branches or tags differ from the original");
        }
        Map<Integer, String> issues = issues(from, app);
        if (!issues.keySet().equals(issues(to, app).keySet())) {
            throw new IllegalStateException("not every issue and pull request was imported");
        }
        j.snapshot = want + "\n" + issues;
        save(m.id(), j);
        return want.lines().count() + " branches and tags, " + issues.size() + " issues and pull requests, identical";
    }

    private static JsonNode ok(ForgejoClient.Response r, String what) {
        if (!r.ok() || r.body() == null) {
            throw new IllegalStateException(what + " failed (" + r.status() + "): " + r.message());
        }
        return r.body();
    }

    private List<JsonNode> paged(String slug, String path) {
        List<JsonNode> out = new ArrayList<>();
        for (int page = 1; page < 500; page++) {
            JsonNode body = ok(forgejo.get(slug, path + (path.contains("?") ? "&" : "?") + "limit=50&page=" + page),
                    "reading " + path);
            if (body.isEmpty()) {
                break;
            }
            body.forEach(out::add);
        }
        return out;
    }

    /** Every branch and tag with the commit it points at. */
    private String refs(String slug, String app) {
        String repo = "/repos/" + slug + "/" + app;
        var lines = new java.util.TreeSet<String>();
        paged(slug, repo + "/branches").forEach(x -> lines.add("branch " + x.path("name").asText() + " " + x.path("commit").path("id").asText()));
        paged(slug, repo + "/tags").forEach(x -> lines.add("tag " + x.path("name").asText() + " " + x.path("commit").path("sha").asText()));
        return String.join("\n", lines);
    }

    /** Issue and pull request numbers, each with when it last changed. */
    private Map<Integer, String> issues(String slug, String app) {
        Map<Integer, String> out = new TreeMap<>();
        paged(slug, "/repos/" + slug + "/" + app + "/issues?state=all")
                .forEach(x -> out.put(x.path("number").asInt(), x.path("updated_at").asText()));
        return out;
    }

    private void registryLogin(String fromHost, String toHost, Zone a, Zone b) {
        for (Zone z : List.of(a, b)) {
            must(docker.docker(toHost, List.of("login", z.gitHost(), "-u", zoneService.registryUser(z.slug()), "--password-stdin"),
                    zoneService.registryToken(z.slug())), "signing in to " + z.gitHost());
        }
    }

    /** The source shows as stopped, so nothing wakes it or counts it as running. */
    private void markStopped(String from, String app, Journal j) {
        jdbc.update("update app set running = false, idle_stopped = false where zone_slug = ? and name = ?", from, app);
        jdbc.update("update app_dev set running = false, idle_stopped = false where zone_slug = ? and name = ?", from, app);
        j.fromProjects.keySet().stream().filter(k -> PREVIEW.matcher(k).matches()).forEach(p ->
                jdbc.update("update app set running = false, idle_stopped = false where zone_slug = ? and name = ?", from, p));
    }

    private void copyRecords(Move m, Zone b, List<Deployed> deployed, Journal j) {
        String from = m.from();
        String to = m.to();
        String app = m.app();
        boolean repoPublic = !ok(forgejo.get(to, "/repos/" + to + "/" + app), "reading the new repo").path("private").asBoolean(true);
        jdbc.update("insert into app_config (zone_slug, name, idle_ttl_minutes, display_name, repo_public, lan_only, public_only)"
                + " select ?, name, idle_ttl_minutes, display_name, coalesce(repo_public, ?), lan_only, public_only"
                + " from app_config where zone_slug = ? and name = ?", to, repoPublic, from, app);
        jdbc.update("insert into app_secret (zone_slug, app, scope, name, value, updated_by, updated_at)"
                + " select ?, app, scope, name, value, updated_by, updated_at from app_secret where zone_slug = ? and app = ?",
                to, from, app);
        jdbc.update("insert into app_secret_change (zone_slug, app, scope, changed_at)"
                + " select ?, app, scope, changed_at from app_secret_change where zone_slug = ? and app = ?", to, from, app);
        for (int i = 0; i < deployed.size(); i++) {
            Deployed d = deployed.get(i);
            String project = j.toProjects.get(d.channel().name());
            String deployId = "moved-" + m.id().toString().substring(0, 8);
            if (d.channel() == Channel.DEV) {
                DevDeployment row = new DevDeployment(to, app, b.node(), j.toImages.get(i), d.port(), deployId);
                row.setProject(project);
                if (!d.running()) {
                    row.markStopped();
                }
                devApps.save(row);
            } else {
                DeployedApp row = new DeployedApp(to, app, b.node(), j.toImages.get(i), d.port(), deployId);
                row.setProject(project);
                if (!d.running()) {
                    row.markStopped();
                }
                apps.save(row);
            }
        }
    }

    /** Every container of the project is running, none restarting or unhealthy, a few looks in a row. */
    private void awaitUp(String host, String project) {
        int good = 0;
        for (int i = 0; i < settleTries; i++) {
            var r = docker.docker(host, List.of("ps", "-a", "--filter", "label=com.docker.compose.project=" + project,
                    "--format", "{{.State}} {{.Status}}"));
            must(r, "checking " + project);
            List<String> lines = r.stdout().lines().filter(l -> !l.isBlank()).toList();
            boolean up = !lines.isEmpty() && lines.stream().allMatch(l -> l.startsWith("running")
                    && !l.contains("(unhealthy)") && !l.contains("health: starting"));
            good = up ? good + 1 : 0;
            if (good >= 5) {
                return;
            }
            try {
                Thread.sleep(pollMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
        }
        throw new IllegalStateException(project + " did not come up and stay up");
    }

    // --- undoing it -----------------------------------------------------------------------------

    /** Back to the source. Whatever was written in the new team since the move is lost; {@code typed} is the app's name. */
    public synchronized void revert(UUID id, String typed) {
        Move m = row(id).move();
        if (m.state() != State.SWITCHED && m.state() != State.CLEANUP_FAILED) {
            throw new IllegalStateException("this move can't be reverted now");
        }
        requireName(m, typed);
        setState(id, State.REVERTING, "removing it from " + m.to() + " and starting it in " + m.from());
        submit(id, () -> {
            if (!lockBoth(m)) {
                setState(id, State.CLEANUP_FAILED, "another operation on one of the teams didn't finish — try again");
                return;
            }
            try {
                undo(id, State.REVERTED, "reverted: running in " + m.from() + " again, and removed from " + m.to());
            } finally {
                unlockBoth(m);
            }
        });
    }

    private static void requireName(Move m, String typed) {
        if (typed == null || !typed.strip().equals(m.app())) {
            throw new IllegalArgumentException("type " + m.app() + " to go on");
        }
    }

    /** Takes away what the move made, then starts the source. Safe to run again after a partial failure. */
    private void undo(UUID id, State end, String message) {
        Move m = row(id).move();
        Journal j = row(id).journal();
        String to = m.to();
        String app = m.app();
        try {
            step(id, "Undoing", () -> {
                if (j.toNode == null) {
                    return "nothing had been made";
                }
                // the new copy goes first, so the two never run side by side
                String toHost = host(j.toNode);
                for (String project : j.toProjects.values()) {
                    removeProject(toHost, project);
                }
                j.toVolumes.forEach(v -> volumes.remove(toHost, v));
                if (j.rowsCreated) {
                    removeRecords(to, app);
                }
                j.toImages.forEach(image -> deletePackage(to, image));
                if (j.repoCreated) {
                    var res = forgejo.delete(to, "/repos/" + to + "/" + app);
                    if (!res.ok() && res.status() != 404) {
                        throw new IllegalStateException("could not delete the repo from " + to + " (" + res.status() + ")");
                    }
                }
                if (j.sourceFrozen) {
                    startSource(m, j);
                }
                return m.from() + " is as it was";
            });
            setState(id, end, message);
        } catch (RuntimeException e) {
            log.error("project move {}: cleaning up failed", id, e);
            setState(id, State.CLEANUP_FAILED, message + ". But cleaning up failed: " + e.getMessage() + " — fix that and use Revert");
        }
    }

    private void removeProject(String host, String project) {
        List<String> ids = containers(host, project, true);
        if (!ids.isEmpty()) {
            List<String> args = new ArrayList<>(List.of("rm", "-f"));
            args.addAll(ids);
            must(docker.docker(host, args), "removing the containers of " + project);
        }
        docker.compose(host, project, null, "down", "--remove-orphans");   // its networks
    }

    private void removeRecords(String slug, String app) {
        apps.deleteByZoneAndName(slug, app);
        devApps.deleteByZoneAndName(slug, app);
        jdbc.update("delete from app_config where zone_slug = ? and name = ?", slug, app);
        jdbc.update("delete from app_secret where zone_slug = ? and app = ?", slug, app);
        jdbc.update("delete from app_secret_change where zone_slug = ? and app = ?", slug, app);
        for (Channel c : CHANNELS) {
            try {
                Files.deleteIfExists(render.appComposePath(slug, app, c));
            } catch (java.io.IOException e) {
                log.warn("could not delete the compose file of {}/{}", slug, app, e);
            }
        }
    }

    /** {@code host/owner/name:tag} out of the team's registry. */
    private void deletePackage(String slug, String image) {
        String[] parts = image.split("/", 3);
        if (parts.length < 3) {
            return;
        }
        int colon = parts[2].lastIndexOf(':');
        String name = colon < 0 ? parts[2] : parts[2].substring(0, colon);
        String tag = colon < 0 ? "latest" : parts[2].substring(colon + 1);
        forgejo.delete(slug, "/packages/" + slug + "/container/" + java.net.URLEncoder.encode(name,
                java.nio.charset.StandardCharsets.UTF_8) + "/" + tag);
    }

    private void startSource(Move m, Journal j) {
        String from = m.from();
        String app = m.app();
        String host = host(j.fromNode);
        List<String> gone = new ArrayList<>();
        for (String c : j.stopped) {
            if (!docker.docker(host, List.of("start", c)).ok()) {
                gone.add(c);
            }
        }
        j.wasRunning.forEach((key, running) -> {
            Channel channel = key.equals(Channel.DEV.name()) ? Channel.DEV : Channel.RELEASE;
            String name = PREVIEW.matcher(key).matches() ? key : app;
            jdbc.update("update " + (channel == Channel.DEV ? "app_dev" : "app")
                    + " set running = ?, idle_stopped = ? where zone_slug = ? and name = ?",
                    running, j.wasIdle.getOrDefault(key, false), from, name);
            // containers that vanished meanwhile (a prune, a reboot) are made again from the saved compose file
            if (!gone.isEmpty() && running && !PREVIEW.matcher(key).matches()
                    && containers(host, j.fromProjects.get(key), false).isEmpty()) {
                appService.rehome(from, name, channel, true);
            }
        });
    }

    // --- making it final ------------------------------------------------------------------------

    /**
     * The move is good: delete the source's repo, volumes, images and records. Refused if the source repo has
     * changed since it was copied, unless {@code discardChanges}.
     */
    public synchronized void confirm(UUID id, String typed, boolean discardChanges) {
        Move m = row(id).move();
        if (m.state() != State.SWITCHED) {
            throw new IllegalStateException("this move can't be confirmed now");
        }
        requireName(m, typed);
        Journal j = row(id).journal();
        if (!discardChanges) {
            String now = forgejo.get(m.from(), "/repos/" + m.from() + "/" + m.app()).status() == 404 ? j.snapshot
                    : refs(m.from(), m.app()) + "\n" + issues(m.from(), m.app());
            if (!now.equals(j.snapshot)) {
                throw new IllegalStateException("the old repo " + m.from() + "/" + m.app() + " has changed since it was copied"
                        + " (a push, or an issue or pull request). Bring those changes across, or tick the box to discard them");
            }
        }
        setState(id, State.CONFIRMING, "deleting " + m.from() + "'s copy");
        submit(id, () -> {
            if (!lockBoth(m)) {
                setState(id, State.SWITCHED, "another operation on one of the teams didn't finish — confirm again");
                return;
            }
            try {
                step(id, "Deleting " + m.from() + "'s copy", () -> deleteSource(m, j));
                setState(id, State.CONFIRMED, "moved to " + m.to());
            } catch (RuntimeException e) {
                log.error("project move {}: deleting the source failed", id, e);
                setState(id, State.SWITCHED, "deleting " + m.from() + "'s copy stopped: " + e.getMessage() + " — confirm again");
            } finally {
                unlockBoth(m);
            }
        });
    }

    private String deleteSource(Move m, Journal j) {
        String from = m.from();
        String app = m.app();
        String host = host(j.fromNode);
        for (String project : j.fromProjects.values()) {
            removeProject(host, project);
        }
        j.fromVolumes.forEach(v -> volumes.remove(host, v));
        // volumes of the app's previews were never copied; they go with it
        volumes.composeVolumes(host).stream().filter(v -> j.fromProjects.containsValue(v.project()))
                .forEach(v -> volumes.remove(host, v.name()));
        // every tag the app ever pushed, then the repo
        var packages = forgejo.get(from, "/packages/" + from + "?type=container&limit=50&q=" + app);
        if (packages.ok() && packages.body() != null) {
            packages.body().forEach(p -> {
                if (p.path("name").asText().equals(app)) {
                    deletePackage(from, "registry/" + from + "/" + app + ":" + p.path("version").asText());
                }
            });
        }
        var res = forgejo.delete(from, "/repos/" + from + "/" + app);
        if (!res.ok() && res.status() != 404) {
            throw new IllegalStateException("could not delete the repo from " + from + " (" + res.status() + ")");
        }
        j.fromProjects.keySet().stream().filter(k -> PREVIEW.matcher(k).matches())
                .forEach(p -> apps.deleteByZoneAndName(from, p));
        removeRecords(from, app);
        return "repo, volumes, images and settings deleted";
    }

    // --- after a restart ------------------------------------------------------------------------

    /** A move or revert cut off by a restart is undone; a cut-off deletion waits to be confirmed again. */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        for (Row r : rows("where state in ('RUNNING','REVERTING','CONFIRMING')")) {
            Move m = r.move();
            if (m.state() == State.CONFIRMING) {
                setState(m.id(), State.SWITCHED, "Ignition restarted while deleting " + m.from() + "'s copy — confirm again");
                continue;
            }
            boolean reverting = m.state() == State.REVERTING;
            submit(m.id(), () -> {
                lockBoth(m);
                try {
                    undo(m.id(), reverting ? State.REVERTED : State.FAILED,
                            "Ignition restarted during the " + (reverting ? "revert" : "move") + " — undone; " + m.from() + " is as it was");
                } finally {
                    unlockBoth(m);
                }
            });
        }
    }

    /** Is a move being worked on right now? */
    public boolean busy() {
        return Optional.ofNullable(jdbc.queryForObject("select count(*) from project_move where state in"
                + " ('RUNNING','REVERTING','CONFIRMING')", Integer.class)).orElse(0) > 0;
    }
}
