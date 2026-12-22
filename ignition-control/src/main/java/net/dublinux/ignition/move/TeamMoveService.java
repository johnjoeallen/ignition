package net.dublinux.ignition.move;

import static net.dublinux.ignition.move.VolumeCopier.must;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.dublinux.ignition.app.AppProjects;
import net.dublinux.ignition.app.AppRepository;
import net.dublinux.ignition.app.AppService;
import net.dublinux.ignition.app.Channel;
import net.dublinux.ignition.app.DevDeploymentRepository;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.move.TeamMove.State;
import net.dublinux.ignition.move.VolumeCopier.Volume;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.provisioning.ProvisioningService;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.traefik.TraefikDynamicConfig;
import net.dublinux.ignition.upgrade.ForgejoUpgrade;
import net.dublinux.ignition.upgrade.ForgejoUpgradeService;
import net.dublinux.ignition.zone.QuotaService;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Moves a team, with its git and every app volume, to another node.
 *
 * <p><b>Nothing on the node it leaves is deleted or changed</b> beyond stopping its containers. The data is
 * copied cold, compared, started and checked on the new node, and only then does the team switch over. Up to the
 * switch any failure (or a control-plane restart) puts the team back by starting the containers it stopped. After
 * it, the old node keeps the whole stopped stack until a platform admin either {@link #confirm}s — the only thing
 * here that deletes a team's data — or {@link #revert}s to it.
 *
 * <p>The CI build cache ({@code dind-data}) is not copied; it refills.
 */
@Service
public class TeamMoveService {

    private static final Logger log = LoggerFactory.getLogger(TeamMoveService.class);
    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)");
    private static final Pattern ANONYMOUS = Pattern.compile("[0-9a-f]{64}");
    static final String DIND_IMAGE = "docker:27-dind";   // as in zone-compose.yml.tmpl

    private final MoveStore store;
    private final MoveLock lock;
    private final VolumeCopier volumes;
    private final DockerCli docker;
    private final ZoneRepository zones;
    private final NodeRepository nodes;
    private final AppRepository apps;
    private final DevDeploymentRepository devApps;
    private final AppService appService;
    private final RenderService render;
    private final TraefikDynamicConfig traefik;
    private final ForgejoClient forgejo;
    private final ForgejoUpgradeService upgrades;
    private final ProvisioningService provisioning;
    private final QuotaService quotas;

    private final ExecutorService worker = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "team-move");
        t.setDaemon(true);
        return t;
    });

    /** Test hooks. */
    long pollMillis = 2000;
    long idlePollMillis = 10_000;
    Duration idleWait = Duration.ofMinutes(60);
    int tries = 90;

    public TeamMoveService(MoveStore store, MoveLock lock, VolumeCopier volumes, DockerCli docker, ZoneRepository zones,
                           NodeRepository nodes, AppRepository apps, DevDeploymentRepository devApps, AppService appService,
                           RenderService render, TraefikDynamicConfig traefik, ForgejoClient forgejo,
                           ForgejoUpgradeService upgrades, ProvisioningService provisioning, QuotaService quotas) {
        this.store = store;
        this.lock = lock;
        this.volumes = volumes;
        this.docker = docker;
        this.zones = zones;
        this.nodes = nodes;
        this.apps = apps;
        this.devApps = devApps;
        this.appService = appService;
        this.render = render;
        this.traefik = traefik;
        this.forgejo = forgejo;
        this.upgrades = upgrades;
        this.provisioning = provisioning;
        this.quotas = quotas;
    }

    // --- what belongs to a team -----------------------------------------------------------------

    record Container(String id, String name, String project, boolean running) {}

    /** One release, dev or preview deployment. */
    private record Deployment(String name, Channel channel, String project, boolean running) {
        String label() {
            return name + (channel == Channel.DEV ? " (dev)" : "");
        }
    }

    private List<Deployment> deployments(String slug) {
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

    private List<Container> containers(String slug, String host) {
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
    private List<Volume> teamVolumes(String slug, String host) {
        var mine = ownedBy(slug);
        return volumes.composeVolumes(host).stream()
                .filter(v -> mine.test(v.project()) && !v.name().equals(cacheVolume(slug)))
                .sorted(java.util.Comparator.comparing(Volume::name)).toList();
    }

    private static String cacheVolume(String slug) {
        return "zone-" + slug + "-dind-data";
    }

    // --- before the move ------------------------------------------------------------------------

    public record VolumeView(String name, String size) {}

    /** What a move would do, and why it can't ({@code blockers}) or what to know first ({@code warnings}). */
    public record Preflight(String from, String to, List<VolumeView> volumes, String total, String free,
                            List<String> running, List<String> stopped, List<String> blockers, List<String> warnings) {}

    /** Looks, and changes nothing. */
    public Preflight preflight(String slug, String target) {
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
        Node from = node(zone.node());
        Node to = node(target);
        List<String> blockers = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<VolumeView> views = new ArrayList<>();
        String total = "";
        String free = "";
        List<Deployment> all = deployments(slug);
        settledProblem(slug).ifPresent(blockers::add);
        if (from.name().equals(to.name())) {
            blockers.add(slug + " is already on " + to.name());
        }
        if (to.state() != Node.State.ACTIVE) {
            blockers.add(to.name() + " is " + to.state().name().toLowerCase(java.util.Locale.ROOT) + ", not active");
        }
        var limits = quotas.limits(slug);
        if (limits.stackCpus() > to.cpus() || limits.stackMemGb() > to.memGb()) {
            blockers.add(slug + "'s limits are larger than " + to.name());
        }
        try {
            String a = nodeInfo(from);
            String b = nodeInfo(to);
            if (a.split("\t")[0].equals(b.split("\t")[0])) {
                blockers.add(from.name() + " and " + to.name() + " are the same Docker daemon");
            }
            if (!a.split("\t")[1].equals(b.split("\t")[1])) {
                blockers.add("different architectures: " + a.split("\t")[1] + " and " + b.split("\t")[1]);
            }
            if (!docker.docker(to.dockerHost(), List.of("network", "inspect", "traefik-public")).ok()) {
                blockers.add(to.name() + " has no traefik-public network: its Traefik isn't set up");
            }
            volumes.prepare(from.dockerHost());
            volumes.prepare(to.dockerHost());

            List<Container> here = containers(slug, from.dockerHost());
            if (here.stream().noneMatch(c -> c.running() && c.name().equals("zone-" + slug + "-forgejo"))) {
                blockers.add("the team's Forgejo isn't running on " + from.name());
            }
            List<Volume> mine = teamVolumes(slug, from.dockerHost());
            if (mine.stream().noneMatch(v -> v.name().equals("zone-" + slug + "-forgejo-data"))) {
                blockers.add("the team's git volume wasn't found on " + from.name());
            }
            mine.stream().filter(v -> !v.plain()).forEach(v ->
                    blockers.add("volume " + v.name() + " uses a driver or options Ignition can't copy"));
            mountProblems(from.dockerHost(), here, mine, slug, blockers, warnings);

            List<Container> there = containers(slug, to.dockerHost());
            List<String> already = new ArrayList<>(teamVolumes(slug, to.dockerHost()).stream().map(Volume::name).toList());
            if (volumes.exists(to.dockerHost(), cacheVolume(slug))) {
                already.add(cacheVolume(slug));
            }
            if (!there.isEmpty() || !already.isEmpty()) {
                blockers.add(to.name() + " already has containers or volumes for " + slug + ", which are never overwritten: "
                        + String.join(", ", java.util.stream.Stream.concat(there.stream().map(Container::name), already.stream()).toList()));
            }

            Map<String, Long> sizes = volumes.sizesKb(from.dockerHost(), mine.stream().map(Volume::name).toList());
            mine.forEach(v -> views.add(new VolumeView(v.name(), human(sizes.get(v.name())))));
            long sum = sizes.values().stream().mapToLong(Long::longValue).sum();
            long room = volumes.freeKb(to.dockerHost());
            total = human(sum);
            free = human(room);
            if (room < sum + sum / 5 + 5L * 1024 * 1024) {   // a fifth spare, and 5 GB for images
                blockers.add("not enough disk on " + to.name() + ": " + human(sum) + " to copy, " + human(room) + " free");
            }
        } catch (RuntimeException e) {
            blockers.add(e.getMessage());
        }
        for (Deployment d : all) {
            if (!appService.canRehome(slug, d.name(), d.channel())) {
                blockers.add(d.label() + " has no saved compose file to bring it up from — redeploy or delete it first");
            }
        }
        double cpus = limits.stackCpus();
        for (Zone z : zones.findAll()) {
            cpus += z.node().equals(to.name()) ? z.zoneCpus() : 0;
        }
        if (cpus > to.cpus()) {
            warnings.add("%s will have CPU limits of %.0f promised on %.0f cores; busy builds will share them"
                    .formatted(to.name(), cpus, to.cpus()));
        }
        return new Preflight(from.name(), to.name(), views, total, free,
                all.stream().filter(Deployment::running).map(Deployment::label).toList(),
                all.stream().filter(d -> !d.running()).map(Deployment::label).toList(), blockers, warnings);
    }

    /** Data a container keeps somewhere a volume copy would miss. */
    private void mountProblems(String host, List<Container> here, List<Volume> mine, String slug,
                               List<String> blockers, List<String> warnings) {
        if (here.isEmpty()) {
            return;
        }
        Set<String> known = new java.util.HashSet<>(mine.stream().map(Volume::name).toList());
        known.add(cacheVolume(slug));
        List<String> args = new ArrayList<>(List.of("inspect", "-f",
                "{{$c := .Name}}{{range .Mounts}}{{$c}}\t{{.Type}}\t{{.Name}}\t{{.Destination}}\n{{end}}"));
        here.forEach(c -> args.add(c.id()));
        var r = docker.docker(host, args);
        must(r, "inspecting the team's containers");
        for (String line : r.stdout().split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 4 || f[1].equals("tmpfs") || known.contains(f[2])) {
                continue;
            }
            String who = f[0].replaceFirst("^/", "");
            if (f[1].equals("volume") && ANONYMOUS.matcher(f[2]).matches()) {
                warnings.add(who + " keeps " + f[3] + " in an unnamed volume, which is not copied and stays on the old node"
                        + "; if it matters, give it a name in compose.yaml first");
            } else {
                blockers.add(who + " mounts " + (f[2].isEmpty() ? "a host path" : f[2]) + " at " + f[3]
                        + ", which isn't one of the team's own volumes");
            }
        }
    }

    private Optional<String> settledProblem(String slug) {
        var last = store.last(slug);
        if (last.isPresent()) {
            TeamMove m = last.get();
            if (m.state().active()) {
                return Optional.of("a move is already running");
            }
            if (m.keptNode() != null) {
                return Optional.of("the last move isn't confirmed: " + m.keptNode() + " still holds a copy");
            }
            if (m.state() == State.ROLLBACK_FAILED) {
                return Optional.of("the last move could not be undone — use Try again first");
            }
        }
        if (upgrades.running(slug) || upgrades.last(slug)
                .filter(u -> u.state() == ForgejoUpgrade.State.ROLLBACK_FAILED).isPresent()) {
            return Optional.of("its git is being upgraded, or an upgrade needs attention");
        }
        if (provisioning.status(slug).filter(s -> s.state() == ProvisioningService.State.RUNNING).isPresent()) {
            return Optional.of("it is still being provisioned");
        }
        return Optional.empty();
    }

    // --- the move -------------------------------------------------------------------------------

    /** Nothing was touched; the move just ends. */
    static class NothingChanged extends IllegalStateException {
        NothingChanged(String message) {
            super(message);
        }
    }

    public synchronized UUID start(String slug, String target) {
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
        node(target);
        if (target.equals(zone.node())) {
            throw new IllegalStateException(slug + " is already on " + target);
        }
        settledProblem(slug).ifPresent(p -> {
            throw new IllegalStateException("can't move " + slug + ": " + p);
        });
        TeamMove m = new TeamMove(slug, zone.node(), target);
        store.save(m);
        submit(m.id(), () -> run(m));
        return m.id();
    }

    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    private void submit(UUID id, Runnable work) {
        if (!inFlight.add(id)) {
            throw new IllegalStateException("already working on it");
        }
        worker.submit(() -> {
            try {
                work.run();
            } catch (Throwable t) {
                log.error("team move {} crashed", id, t);
            } finally {
                inFlight.remove(id);
            }
        });
    }

    void run(TeamMove m) {
        String slug = m.zone();
        boolean locked = false;
        try {
            step(m, "check", "Checking both nodes", "looking at volumes, space and settings", () -> {
                Preflight p = preflightFor(m);
                if (!p.blockers().isEmpty()) {
                    throw new NothingChanged(String.join("; ", p.blockers()));
                }
                return p.total() + " to copy, " + p.free() + " free on " + m.toNode();
            });
            step(m, "pull", "Pulling the images on " + m.toNode(), "nothing is stopped yet", () -> pullImages(m));
            set(m, State.WAITING_FOR_JOBS, "waiting for the team's CI jobs to finish");
            TeamMoveStep wait = begin(m, "wait", "Waiting for CI jobs to finish", "checking");
            long deadline = System.currentTimeMillis() + idleWait.toMillis();
            while (true) {
                if (!waitUntilIdle(m, wait, deadline)) {
                    return;   // cancelled
                }
                if (!lock.lock(slug, Duration.ofMinutes(15))) {
                    throw new NothingChanged("a deploy or another operation on the team didn't finish");
                }
                locked = true;
                if (claim(m)) {
                    if (jobsRunning(slug, host(m.fromNode())) == 0) {
                        break;
                    }
                    set(m, State.WAITING_FOR_JOBS, "waiting for the team's CI jobs to finish");   // one slipped in
                }
                lock.unlock(slug);
                locked = false;
            }
            end(wait, TeamMoveStep.State.DONE, "no CI jobs running");
        } catch (Throwable t) {
            if (locked) {
                lock.unlock(slug);
            }
            log.info("zone {}: move to {} ended before anything changed: {}", slug, m.toNode(), t.getMessage());
            failRunning(m, t.getMessage());
            set(m, State.FAILED, t.getMessage() + " — nothing was changed");
            return;
        }
        lock.asOwner(slug, () -> {
            try {
                copyAndSwitch(m);
            } catch (Throwable t) {
                log.warn("zone {}: move to {} failed, going back to {}", slug, m.toNode(), m.fromNode(), t);
                failRunning(m, t.getMessage());
                rollBack(m, t.getMessage());
                return;
            }
            finish(m);
        });
    }

    private Preflight preflightFor(TeamMove m) {
        Preflight p = preflight(m.zone(), m.toNode());
        // this very move is what the "already running" blocker sees
        return new Preflight(p.from(), p.to(), p.volumes(), p.total(), p.free(), p.running(), p.stopped(),
                p.blockers().stream().filter(b -> !b.equals("a move is already running")).toList(), p.warnings());
    }

    /** From waiting to stopping, unless someone cancelled meanwhile. */
    private synchronized boolean claim(TeamMove m) {
        if (store.find(m.id()).map(r -> r.state() != State.WAITING_FOR_JOBS).orElse(true)) {
            return false;
        }
        set(m, State.STOPPING, "stopping the team on " + m.fromNode());
        return true;
    }

    private String pullImages(TeamMove m) {
        Zone zone = zones.find(m.zone()).orElseThrow();
        String to = host(m.toNode());
        for (String image : List.of(zone.forgejoImage(), zone.runnerImage(), DIND_IMAGE)) {
            must(docker.docker(to, List.of("pull", image)), "pulling " + image + " on " + m.toNode());
        }
        // Forgejo only ever migrates its database forwards
        String container = "zone-" + m.zone() + "-forgejo";
        var there = docker.docker(host(m.fromNode()), List.of("exec", container, "forgejo", "--version"));
        var here = docker.docker(to, List.of("run", "--rm", "--network", "none", "--entrypoint", "forgejo",
                zone.forgejoImage(), "--version"));
        String a = version(there.stdout());
        String b = version(here.stdout());
        if (!there.ok() || !here.ok() || a.isEmpty() || b.isEmpty()) {
            throw new NothingChanged("couldn't compare the Forgejo versions of the two nodes");
        }
        if (older(b, a)) {
            throw new NothingChanged(m.toNode() + " would run Forgejo " + b + ", older than the team's " + a);
        }
        return "Forgejo " + a + (a.equals(b) ? "" : " → " + b);
    }

    static String version(String s) {
        Matcher v = VERSION.matcher(s == null ? "" : s);
        return v.find() ? v.group() : "";
    }

    static boolean older(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int c = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (c != 0) {
                return c < 0;
            }
        }
        return false;
    }

    /** False if cancelled. */
    private boolean waitUntilIdle(TeamMove m, TeamMoveStep wait, long deadline) {
        int idle = 0;
        while (true) {
            if (store.find(m.id()).map(r -> r.state() != State.WAITING_FOR_JOBS).orElse(true)) {
                return false;
            }
            int jobs = jobsRunning(m.zone(), host(m.fromNode()));
            idle = jobs == 0 ? idle + 1 : 0;
            if (idle >= 3) {   // several looks, because a job can be between steps
                return true;
            }
            detail(wait, jobs < 0 ? "can't tell whether CI jobs are running — retrying"
                    : jobs == 0 ? "no CI jobs running — making sure" : jobs + " CI job container(s) still running");
            if (System.currentTimeMillis() > deadline) {
                throw new NothingChanged("CI jobs were still running after " + idleWait.toMinutes() + " minutes");
            }
            sleep(idlePollMillis);
        }
    }

    private int jobsRunning(String slug, String host) {
        var r = docker.docker(host, List.of("exec", "zone-" + slug + "-dind", "docker", "ps", "-q"));
        return r.ok() ? (int) r.stdout().lines().filter(l -> !l.isBlank()).count() : -1;
    }

    /** Everything up to the moment the new node goes live. The old node's data is only read. */
    private void copyAndSwitch(TeamMove m) {
        String slug = m.zone();
        String from = host(m.fromNode());
        String to = host(m.toNode());

        step(m, "stop", "Stopping the team on " + m.fromNode(), "apps, then CI, then git", () -> {
            List<Container> running = containers(slug, from).stream().filter(Container::running)
                    .sorted(java.util.Comparator.comparingInt(c -> startRank(slug, c))).toList();
            m.setFromContainers(running.stream().map(Container::id).toList());   // written down before any is stopped
            store.save(m);
            docker.docker(from, List.of("exec", "-u", "git", "zone-" + slug + "-forgejo", "forgejo", "manager", "flush-queues"));
            stop(from, m.fromContainers().reversed());
            List<Container> left = containers(slug, from).stream().filter(Container::running).toList();
            if (!left.isEmpty()) {
                throw new IllegalStateException("still running: " + left.stream().map(Container::name).toList());
            }
            return running.size() + " containers stopped; everything stays on " + m.fromNode();
        });

        List<Volume> mine = teamVolumes(slug, from);
        m.setVolumes(mine.stream().map(Volume::name).toList());
        set(m, State.COPYING, "copying to " + m.toNode());
        for (Volume v : mine) {
            List<String> users = volumes.runningUsers(from, v.name());
            if (!users.isEmpty()) {
                throw new IllegalStateException(v.name() + " is still in use by " + users);
            }
            step(m, "copy", "Copying " + v.name(), "starting", () -> {
                TeamMoveStep s = current(m);
                volumes.create(to, v);
                List<String> created = new ArrayList<>(m.createdVolumes());
                created.add(v.name());
                m.setCreatedVolumes(created);
                store.save(m);
                long[] shown = {System.nanoTime(), 0};
                volumes.copy(slug, from, to, v.name(), bytes -> {
                    shown[1] = bytes;
                    if (System.nanoTime() - shown[0] > 1_000_000_000L) {
                        shown[0] = System.nanoTime();
                        detail(s, human(bytes / 1024) + " copied");
                    }
                });
                detail(s, human(shown[1] / 1024) + " copied — comparing every file");
                // both at once, on their own nodes: the team is down while this runs
                var original = java.util.concurrent.CompletableFuture.supplyAsync(() -> volumes.fingerprint(slug, from, v.name()), worker);
                String b = volumes.fingerprint(slug, to, v.name());
                String a = original.join();
                if (!a.equals(b)) {
                    throw new IllegalStateException("the copy of " + v.name() + " differs from the original");
                }
                return human(shown[1] / 1024) + ", " + a.split(" ")[0] + " files, identical";
            });
        }

        set(m, State.STARTING, "starting git on " + m.toNode());
        step(m, "git", "Starting git on " + m.toNode(), "not reachable from outside yet", () -> {
            Zone there = zones.find(slug).orElseThrow();
            there.setNode(m.toNode());   // this copy only, to render for the new node
            String file = render.zoneCompose(there).toString();
            must(docker.compose(to, "zone-" + slug, file, "up", "-d", "forgejo"), "starting Forgejo");
            awaitForgejo(slug, to);
            return "healthy";
        });

        set(m, State.SWITCHING, "switching to " + m.toNode());
        step(m, "switch", "Switching to " + m.toNode(), "checking git answers with the team's own data", () -> {
            store.switchNode(slug, m.toNode());
            checkGit(slug);
            return "git answers, with its accounts and repos";
        });
        // from here on people can reach it and push to it, so it is never rolled back automatically
        m.setKeptNode(m.fromNode());
        set(m, State.FINISHING, "live on " + m.toNode() + " — starting CI and apps");
    }

    /** Live on the new node: bring up the rest. Problems are reported, never a reason to throw the move away. */
    private void finish(TeamMove m) {
        try {
            bringUp(m);
        } catch (Throwable t) {
            log.error("zone {}: finishing the move to {} failed", m.zone(), m.toNode(), t);
            failRunning(m, t.getMessage());
            lock.unlock(m.zone());
            set(m, State.MOVED, "on " + m.toNode() + ", but finishing failed: " + t.getMessage() + ". " + m.fromNode()
                    + " still holds everything: fix it, or go back");
        }
    }

    private void bringUp(TeamMove m) {
        String slug = m.zone();
        String to = host(m.toNode());
        List<String> problems = new ArrayList<>();
        try {
            traefik.syncZone(zones.find(slug).orElseThrow());
        } catch (RuntimeException e) {
            problems.add("routing: " + e.getMessage());
        }
        attempt(m, problems, "ci", "Starting CI on " + m.toNode(), () -> {
            Zone zone = zones.find(slug).orElseThrow();
            must(docker.compose(to, "zone-" + slug, render.zoneCompose(zone).toString(), "up", "-d"), "starting the runner");
            return "build engine and runner started (the build cache starts empty)";
        });
        for (Deployment d : deployments(slug)) {
            attempt(m, problems, "app", (d.running() ? "Starting " : "Preparing ") + d.label(), () -> {
                // the edge and the registry behind it can need a moment to follow the switch
                for (int i = 1; ; i++) {
                    try {
                        appService.rehome(slug, d.name(), d.channel(), d.running());
                        break;
                    } catch (RuntimeException e) {
                        if (i >= 10) {
                            throw e;
                        }
                        sleep(pollMillis * 3);
                    }
                }
                return d.running() ? "started" : "left stopped, as it was";
            });
        }
        lock.unlock(slug);   // everything is in place: a team can deploy a fix for an app that won't answer
        attempt(m, problems, "verify", "Checking the apps answer", () -> {
            List<Deployment> up = deployments(slug).stream().filter(Deployment::running).toList();
            List<String> down = List.of();
            for (int i = 0; i < tries; i++) {
                Map<String, Boolean> rel = appService.liveStates(slug);
                Map<String, Boolean> dev = appService.devLiveStates(slug);
                down = up.stream().filter(d -> !(d.channel() == Channel.DEV ? dev : rel).getOrDefault(d.name(), false))
                        .map(Deployment::label).toList();
                if (down.isEmpty()) {
                    return up.isEmpty() ? "none were running" : up.size() + " answering at their usual addresses";
                }
                sleep(pollMillis);
            }
            throw new IllegalStateException("not answering: " + String.join(", ", down));
        });
        set(m, State.MOVED, "on " + m.toNode() + (problems.isEmpty() ? "" : ", with problems — " + String.join("; ", problems))
                + ". " + m.fromNode() + " still holds everything: check the team works, then confirm");
        log.info("zone {}: moved {} -> {} (copy kept on {}), problems: {}", slug, m.fromNode(), m.toNode(), m.fromNode(), problems);
    }

    /** Before the switch: the old node's containers and data are untouched, so start them again. */
    private void rollBack(TeamMove m, String why) {
        String slug = m.zone();
        try {
            set(m, State.ROLLING_BACK, why);
            String from = host(m.fromNode());
            step(m, "back", "Starting the team on " + m.fromNode() + " again", "its data was not touched", () -> {
                if (!zones.find(slug).orElseThrow().node().equals(m.fromNode())) {
                    store.switchNode(slug, m.fromNode());
                }
                m.setKeptNode(null);
                volumes.killHelpers(from, slug);
                start(from, m.fromContainers());
                awaitForgejo(slug, from);
                Zone zone = zones.find(slug).orElseThrow();
                render.zoneCompose(zone);
                traefik.syncZone(zone);
                return "running as before";
            });
        } catch (Throwable t) {
            log.error("zone {}: could not put the team back on {}", slug, m.fromNode(), t);
            failRunning(m, t.getMessage());
            lock.unlock(slug);
            set(m, State.ROLLBACK_FAILED, "the move failed (" + why + ") and starting the team on " + m.fromNode()
                    + " again failed too: " + t.getMessage() + ". Its data is still all there — fix the cause, then Try again");
            return;
        }
        // the team is safe; now clear the half-made copy, which only this move created
        String leftover = "";
        try {
            clearTarget(m);
        } catch (RuntimeException e) {
            leftover = " Part of the copy is still on " + m.toNode() + " (" + e.getMessage() + ")";
        }
        lock.unlock(slug);
        set(m, State.ROLLED_BACK, "the move failed: " + why + ". The team is back on " + m.fromNode()
                + " with nothing lost." + leftover);
    }

    private void clearTarget(TeamMove m) {
        String slug = m.zone();
        if (m.createdVolumes().isEmpty()) {
            return;   // never got as far as putting anything there
        }
        String to = host(m.toNode());
        volumes.killHelpers(to, slug);
        List<String> ids = containers(slug, to).stream().map(Container::id).toList();
        if (!ids.isEmpty()) {
            must(docker.docker(to, with(List.of("rm", "-f"), ids)), "removing containers");
        }
        docker.docker(to, List.of("network", "rm", "zone-" + slug));
        m.createdVolumes().forEach(v -> volumes.remove(to, v));
    }

    // --- after the move -------------------------------------------------------------------------

    /**
     * The move is good: delete the copy that is not live. The only thing that ever deletes a team's data here, and
     * it takes the team's name typed out. What it deletes is what was copied, plus the build cache.
     */
    public synchronized void confirm(String slug, String typed) {
        TeamMove m = store.last(slug).filter(x -> x.keptNode() != null && (x.state() == State.MOVED || x.state() == State.REVERTED))
                .orElseThrow(() -> new IllegalStateException("there is no move of " + slug + " to confirm"));
        if (!slug.equals(typed == null ? "" : typed.strip())) {
            throw new IllegalArgumentException("type the team's name to confirm");
        }
        String live = zones.find(slug).orElseThrow().node();
        if (live.equals(m.keptNode())) {
            throw new IllegalStateException("refusing: " + live + " is where the team is running");
        }
        if (nodeInfo(node(live)).split("\t")[0].equals(nodeInfo(node(m.keptNode())).split("\t")[0])) {
            throw new IllegalStateException("refusing: " + live + " and " + m.keptNode() + " are the same Docker daemon");
        }
        checkGit(slug);
        State before = m.state();
        set(m, State.CONFIRMING, "deleting the copy on " + m.keptNode());
        submit(m.id(), () -> deleteKept(m, before));
    }

    private void deleteKept(TeamMove m, State before) {
        String slug = m.zone();
        String kept = m.keptNode();
        try {
            step(m, "delete", "Deleting the copy on " + kept, "containers, then volumes", () -> {
                String host = host(kept);
                List<Container> old = containers(slug, host);
                List<String> running = old.stream().filter(Container::running).map(Container::name).toList();
                if (!running.isEmpty()) {
                    throw new IllegalStateException("refusing: running on " + kept + ": " + running);
                }
                if (!old.isEmpty()) {
                    must(docker.docker(host, with(List.of("rm"), old.stream().map(Container::id).toList())), "removing containers");
                }
                old.stream().map(Container::project).distinct().forEach(p ->
                        docker.docker(host, List.of("network", "prune", "-f", "--filter", "label=com.docker.compose.project=" + p)));
                m.volumes().forEach(v -> volumes.remove(host, v));
                volumes.remove(host, cacheVolume(slug));
                volumes.remove(host, ForgejoUpgradeService.restoreVolume(slug));
                List<String> left = teamVolumes(slug, host).stream().map(Volume::name).toList();
                return m.volumes().size() + " volumes deleted" + (left.isEmpty() ? "" : "; not part of the move, so left alone: " + left);
            });
            m.setKeptNode(null);
            set(m, State.CONFIRMED, "the copy on " + kept + " is deleted; the team is on " + zones.find(slug).map(Zone::node).orElse("?"));
        } catch (Throwable t) {
            failRunning(m, t.getMessage());
            set(m, before, "deleting the copy on " + kept + " didn't finish: " + t.getMessage() + " — confirm again to retry");
        } finally {
            lock.unlock(slug);
        }
    }

    /** Go back to the untouched stack on the old node. What happened since the move stays, stopped, on the new one. */
    public synchronized void revert(String slug) {
        TeamMove m = store.last(slug).filter(x -> x.state() == State.MOVED && x.keptNode() != null)
                .orElseThrow(() -> new IllegalStateException("there is no move of " + slug + " to undo"));
        nodeInfo(node(m.fromNode()));   // reachable?
        for (String id : m.fromContainers()) {
            if (!docker.docker(host(m.fromNode()), List.of("inspect", "-f", "{{.Id}}", id)).ok()) {
                throw new IllegalStateException("a container the team needs is gone from " + m.fromNode() + " (" + id.substring(0, 12) + ")");
            }
        }
        if (!lock.lock(slug, Duration.ofSeconds(30))) {
            throw new IllegalStateException("something else is working on the team — try again in a minute");
        }
        set(m, State.REVERTING, "going back to " + m.fromNode());
        submit(m.id(), () -> lock.asOwner(slug, () -> doRevert(m)));
    }

    private void doRevert(TeamMove m) {
        String slug = m.zone();
        String from = host(m.fromNode());
        try {
            step(m, "leave", "Stopping the team on " + m.toNode(), "its data stays there", () -> {
                String to = host(m.toNode());
                List<String> ids = containers(slug, to).stream().filter(Container::running)
                        .sorted(java.util.Comparator.comparingInt(c -> startRank(slug, c))).map(Container::id).toList();
                if (!ids.isEmpty()) {
                    m.setToContainers(ids);
                    store.save(m);
                    stop(to, ids.reversed());
                }
                return "stopped";
            });
            step(m, "return", "Starting the team on " + m.fromNode(), "as it was when it was moved", () -> {
                start(from, m.fromContainers());
                awaitForgejo(slug, from);
                store.switchNode(slug, m.fromNode());
                checkGit(slug);
                traefik.syncZone(zones.find(slug).orElseThrow());
                for (Deployment d : deployments(slug)) {
                    appService.rehome(slug, d.name(), d.channel(), false);   // the saved files, for this node's routing
                }
                return "running";
            });
            m.setKeptNode(m.toNode());
            set(m, State.REVERTED, "back on " + m.fromNode() + ". Anything pushed or saved since the move is only in the copy on "
                    + m.toNode() + ", which is kept until you delete it");
        } catch (Throwable t) {
            log.error("zone {}: going back to {} failed", slug, m.fromNode(), t);
            failRunning(m, t.getMessage());
            String now;
            try {
                stop(from, m.fromContainers().reversed());
                store.switchNode(slug, m.toNode());
                start(host(m.toNode()), m.toContainers());
                traefik.syncZone(zones.find(slug).orElseThrow());
                now = "The team is still on " + m.toNode();
            } catch (RuntimeException e) {
                now = "Starting it on " + m.toNode() + " again failed too: " + e.getMessage();
            }
            set(m, State.MOVED, "going back failed: " + t.getMessage() + ". " + now + "; both nodes still hold their data");
        } finally {
            lock.unlock(slug);
        }
    }

    /** Stop waiting for CI; nothing has been touched. */
    public synchronized void cancel(String slug) {
        TeamMove m = store.last(slug).filter(x -> x.state() == State.WAITING_FOR_JOBS)
                .orElseThrow(() -> new IllegalStateException("no move of " + slug + " is waiting"));
        failRunning(m, "cancelled");
        m.setState(State.CANCELLED, "cancelled — nothing was changed");
        store.save(m);
    }

    /** Try the rollback again after {@link State#ROLLBACK_FAILED}. */
    public synchronized void retry(String slug) {
        TeamMove m = store.last(slug).filter(x -> x.state() == State.ROLLBACK_FAILED)
                .orElseThrow(() -> new IllegalStateException("nothing to retry for " + slug));
        if (!lock.lock(slug, Duration.ofSeconds(30))) {
            throw new IllegalStateException("something else is working on the team — try again in a minute");
        }
        submit(m.id(), () -> lock.asOwner(slug, () -> rollBack(m, "retrying")));
    }

    /** A move interrupted by a control-plane restart: back before the switch, onwards after it. */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        for (TeamMove m : store.active()) {
            String slug = m.zone();
            String why = "the control plane restarted during the move";
            log.warn("zone {}: move {} was interrupted in state {}", slug, m.id(), m.state());
            switch (m.state()) {
                case CHECKING, WAITING_FOR_JOBS -> {
                    failRunning(m, why);
                    set(m, State.FAILED, why + " — nothing was changed");
                }
                case FINISHING -> submit(m.id(), () -> lock.asOwner(slug, () -> {
                    failRunning(m, why);
                    finish(m);
                }));
                case REVERTING -> submit(m.id(), () -> lock.asOwner(slug, () -> {
                    failRunning(m, why);
                    doRevert(m);
                }));
                case CONFIRMING -> {
                    failRunning(m, why);
                    boolean moved = zones.find(slug).map(z -> z.node().equals(m.toNode())).orElse(true);
                    lock.unlock(slug);
                    set(m, moved ? State.MOVED : State.REVERTED, "deleting the copy was interrupted — confirm again to finish it");
                }
                default -> submit(m.id(), () -> lock.asOwner(slug, () -> {
                    failRunning(m, why);
                    rollBack(m, why);
                }));
            }
        }
    }

    // --- the console ----------------------------------------------------------------------------

    public record StepView(String label, String state, String detail) {}

    public record Progress(String zone, String from, String to, String state, String message, String kept, boolean active,
                           boolean canCancel, boolean canRevert, boolean canConfirm, boolean canRetry, List<StepView> steps) {}

    public Optional<Progress> progress(String slug) {
        return store.last(slug).map(m -> new Progress(slug, m.fromNode(), m.toNode(), m.state().name(), m.message(), m.keptNode(),
                m.state().active(), m.state() == State.WAITING_FOR_JOBS, m.state() == State.MOVED && m.keptNode() != null,
                m.keptNode() != null && (m.state() == State.MOVED || m.state() == State.REVERTED), m.state() == State.ROLLBACK_FAILED,
                store.steps(m.id()).stream().map(s -> new StepView(s.label(), s.state().name(), s.detail())).toList()));
    }

    public Optional<TeamMove> last(String slug) {
        return store.last(slug);
    }

    /** Why a node can't be removed: it still holds an unconfirmed copy. */
    public Optional<String> keptOn(String node) {
        return zones.findAll().stream().filter(z -> store.last(z.slug()).filter(m -> node.equals(m.keptNode())).isPresent())
                .map(Zone::slug).findFirst();
    }

    // --- helpers --------------------------------------------------------------------------------

    /** Order to start in: git, then the build engine, then the runner, then apps. Stopping is the reverse. */
    private static int startRank(String slug, Container c) {
        return c.name().equals("zone-" + slug + "-forgejo") ? 0 : c.name().equals("zone-" + slug + "-dind") ? 1
                : c.project().equals("zone-" + slug) ? 2 : 3;
    }

    private void stop(String host, List<String> ids) {
        for (String id : ids) {   // one at a time, in order; a database gets a minute to shut down cleanly
            must(docker.docker(host, List.of("stop", "-t", "60", id)), "stopping a container");
        }
    }

    private void start(String host, List<String> ids) {
        if (!ids.isEmpty()) {
            must(docker.docker(host, with(List.of("start"), ids)), "starting the team's containers");
        }
    }

    private void awaitForgejo(String slug, String host) {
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
    private void checkGit(String slug) {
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

    private String nodeInfo(Node n) {
        var r = docker.docker(n.dockerHost(), List.of("info", "-f", "{{.ID}}\t{{.OSType}}/{{.Architecture}}"));
        if (!r.ok() || r.stdout().strip().split("\t").length != 2) {
            throw new IllegalStateException("can't reach Docker on " + n.name() + ": " + r.stderr().strip());
        }
        return r.stdout().strip();
    }

    private Node node(String name) {
        return nodes.findById(name).orElseThrow(() -> new IllegalArgumentException("no such node: " + name));
    }

    private String host(String node) {
        return node(node).dockerHost();
    }

    private static List<String> with(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    static String human(long kb) {
        return kb < 1024 ? kb + " KB" : kb < 1024 * 1024 ? "%.1f MB".formatted(kb / 1024.0) : "%.1f GB".formatted(kb / 1048576.0);
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
    }

    private void set(TeamMove m, State s, String message) {
        m.setState(s, message);
        store.save(m);
    }

    private TeamMoveStep begin(TeamMove m, String key, String label, String detail) {
        TeamMoveStep s = new TeamMoveStep(m.id(), store.steps(m.id()).size(), key, label);
        s.set(TeamMoveStep.State.RUNNING, detail);
        store.saveStep(s);
        return s;
    }

    private void end(TeamMoveStep s, TeamMoveStep.State state, String detail) {
        s.set(state, detail);
        store.saveStep(s);
    }

    private void detail(TeamMoveStep s, String detail) {
        if (!detail.equals(s.detail())) {
            end(s, s.state(), detail);
        }
    }

    private TeamMoveStep current(TeamMove m) {
        return store.steps(m.id()).getLast();
    }

    private void step(TeamMove m, String key, String label, String doing, Supplier<String> work) {
        TeamMoveStep s = begin(m, key, label, doing);
        String done = work.get();   // a throw leaves it running, for failRunning to mark
        end(s, TeamMoveStep.State.DONE, done);
    }

    private void attempt(TeamMove m, List<String> problems, String key, String label, Supplier<String> work) {
        TeamMoveStep s = begin(m, key, label, "");
        try {
            end(s, TeamMoveStep.State.DONE, work.get());
        } catch (RuntimeException e) {
            log.warn("zone {}: after the move, {}: {}", m.zone(), label, e.getMessage());
            end(s, TeamMoveStep.State.WARNING, e.getMessage());
            problems.add(label + ": " + e.getMessage());
        }
    }

    private void failRunning(TeamMove m, String why) {
        store.steps(m.id()).stream().filter(s -> s.state() == TeamMoveStep.State.RUNNING)
                .forEach(s -> end(s, TeamMoveStep.State.FAILED, why));
    }
}
