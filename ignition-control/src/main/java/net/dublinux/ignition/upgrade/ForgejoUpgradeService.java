package net.dublinux.ignition.upgrade;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.upgrade.ForgejoUpgrade.State;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Moves a team's Forgejo to the newest <b>LTS</b> line, and puts it back if that goes wrong.
 *
 * <p>Never automatic: only {@link #start} (a platform admin's click) changes a team's image. It offers both
 * a move to a newer LTS line and a newer <em>patch</em> of the line a team is on. The run is
 * <ol>
 *   <li><b>precheck</b> — the target is an allowed LTS line, the target image pulls, and the team's CI
 *       sandbox is <b>idle</b>: the upgrade waits (up to {@code idle-wait}) for running job containers to
 *       finish and gives up, changing nothing, if they don't; it can be cancelled while it waits. The node
 *       must also have room for a restore point;</li>
 *   <li><b>back up</b> — stop Forgejo and the runner and take a cold, exact copy of Forgejo's data volume
 *       into a restore volume (database, repos, keys, {@code app.ini}, all byte for byte);</li>
 *   <li><b>upgrade</b> — pin the new image on the zone and recreate the stack (Forgejo migrates its own
 *       database on start);</li>
 *   <li><b>verify</b> — wait for health, check the version and that the admin API still answers;</li>
 *   <li>on <em>any</em> failure after the backup began: <b>roll back</b> — restore the volume, pin the old
 *       image again, recreate the stack, and verify. Forgejo cannot be downgraded in place, so restoring
 *       the copy is the only way back.</li>
 * </ol>
 * Several teams can be <em>waiting</em> at once, but only one runs its backup/upgrade/verify at a time,
 * platform-wide. Rows persist, so a control-plane restart mid-upgrade is recovered by rolling back (or, if
 * nothing had been touched yet, just marking the run failed).
 */
@Service
public class ForgejoUpgradeService {

    private static final Logger log = LoggerFactory.getLogger(ForgejoUpgradeService.class);

    /**
     * What the console needs to draw the Upgrade button. {@code patch}: the team is already on the target
     * line and a newer patch of it is on offer (same tag, new image).
     */
    public record Availability(boolean available, String reason, String current, String target, boolean patch) {
        public Availability(boolean available, String reason, String current, String target) {
            this(available, reason, current, target, false);
        }
    }

    /** The steps of a normal run, in order; rollback steps are appended if it fails. */
    private static final List<String> PLAN = List.of("pull", "wait", "space", "stop", "snapshot", "start", "health", "verify");
    private static final Pattern NUMERIC_TAG = Pattern.compile("\\d+(\\.\\d+)*");
    private static final EnumSet<State> ACTIVE = EnumSet.of(State.PRECHECK, State.WAITING_FOR_JOBS, State.BACKING_UP,
            State.UPGRADING, State.VERIFYING, State.ROLLING_BACK);
    /** The states that touch a team's data — never two at once. */
    private static final EnumSet<State> EXECUTING = EnumSet.of(State.BACKING_UP, State.UPGRADING, State.VERIFYING,
            State.ROLLING_BACK);

    private final IgnitionProperties props;
    private final ZoneRepository zones;
    private final NodeRepository nodes;
    private final RenderService render;
    private final DockerCli docker;
    private final ForgejoClient forgejo;
    private final ForgejoUpgradeRepository upgrades;
    private final ForgejoUpgradeStepRepository steps;
    /** Waiting runs and runs in progress each get a thread; {@link #platformLock} serialises the risky part. */
    private final ExecutorService worker = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "forgejo-upgrade");
        t.setDaemon(true);
        return t;
    });
    private final Object platformLock = new Object();
    /** Zones with a newer patch of their pinned LTS image available (refreshed by {@link #refreshUpdates}). */
    private final java.util.Map<String, Boolean> patchAvailable = new java.util.concurrent.ConcurrentHashMap<>();

    /** Test hooks: how long to wait for health, between polls, and for an idle CI sandbox. */
    int healthTries = 150;
    long pollMillis = 2000;
    long idleWaitMillis = -1;           // -1 = ignition.forgejo.idle-wait
    long idlePollMillis = 10_000;
    int idleSettlePolls = 3;            // consecutive idle polls before a team counts as idle

    public ForgejoUpgradeService(IgnitionProperties props, ZoneRepository zones, NodeRepository nodes,
                                 RenderService render, DockerCli docker, ForgejoClient forgejo,
                                 ForgejoUpgradeRepository upgrades, ForgejoUpgradeStepRepository steps) {
        this.steps = steps;
        this.props = props;
        this.zones = zones;
        this.nodes = nodes;
        this.render = render;
        this.docker = docker;
        this.forgejo = forgejo;
        this.upgrades = upgrades;
    }

    private net.dublinux.ignition.move.MoveLock moveLock = net.dublinux.ignition.move.MoveLock.none();

    @org.springframework.beans.factory.annotation.Autowired
    void setMoveLock(net.dublinux.ignition.move.MoveLock moveLock) {
        this.moveLock = moveLock;
    }

    // --- what the console shows ---------------------------------------------------------------

    /** Is an upgrade on offer for this team, and if not, why not. */
    public Availability availability(Zone zone) {
        List<String> lines = props.getForgejo().getLtsLines();
        String target = props.getForgejo().targetImage();
        String current = zone.forgejoImage();
        if (upgrades.existsByZoneAndStateIn(zone.slug(), ACTIVE)) {
            return new Availability(false, "an upgrade is running", current, target);
        }
        var last = upgrades.findFirstByZoneOrderByStartedAtDesc(zone.slug());
        if (last.isPresent() && last.get().state() == State.ROLLBACK_FAILED) {
            return new Availability(false, "the last upgrade could not be rolled back — needs attention", current, target);
        }
        int at = lines.indexOf(current);
        boolean onNewestLine = current.equals(target) || (at >= 0 && at >= lines.size() - 1);
        if (!onNewestLine) {
            return new Availability(true, "upgrade " + tag(current) + " → " + tag(target), current, target);
        }
        if (at >= 0 && Boolean.TRUE.equals(patchAvailable.get(zone.slug()))) {
            return new Availability(true, "a newer patch of " + tag(current) + " is available", current, current, true);
        }
        return new Availability(false, "up to date (" + tag(current) + ")", current, target);
    }

    public Optional<ForgejoUpgrade> last(String slug) {
        return upgrades.findFirstByZoneOrderByStartedAtDesc(slug);
    }

    public boolean running(String slug) {
        return upgrades.existsByZoneAndStateIn(slug, ACTIVE);
    }

    /** The version the team's Forgejo reports right now, e.g. {@code 11.0.16+gitea-1.22.0}. */
    public Optional<String> runningVersion(String slug) {
        var r = forgejo.get(slug, "/version");
        if (!r.ok() || r.body() == null) {
            return Optional.empty();
        }
        String v = r.body().path("version").asText("");
        return v.isBlank() ? Optional.empty() : Optional.of(v);
    }

    // --- start -------------------------------------------------------------------------------

    /** Validates and queues an upgrade; the work happens on the worker thread. Returns the run's id. */
    public java.util.UUID start(String slug) {
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
        if (moveLock.locked(slug)) {
            throw new IllegalStateException(slug + " is being moved, backed up or restored — try again when that has finished");
        }
        moveLock.requireSettled(slug, "upgrade");   // the copy a move keeps must stay on the version it was copied at
        Availability a = availability(zone);
        if (!a.available()) {
            throw new IllegalStateException("no upgrade available for " + slug + ": " + a.reason());
        }
        if (!props.getForgejo().getLtsLines().contains(a.target())) {
            throw new IllegalStateException("refusing a non-LTS target: " + a.target());
        }
        var row = upgrades.save(new ForgejoUpgrade(slug, a.current(), a.target(), restoreVolume(slug)));
        for (String key : PLAN) {
            step(row, key);   // the whole plan is visible (pending) from the start
        }
        worker.submit(() -> run(row.id()));
        return row.id();
    }

    // --- the run ------------------------------------------------------------------------------

    /** Nothing on the team has been touched — the run just ends, with this message. */
    static class NothingChanged extends IllegalStateException {
        NothingChanged(String message) {
            super(message);
        }
    }

    /** Runs that have a worker thread right now (a run that is active in the database but not here is lost). */
    private final java.util.Set<java.util.UUID> inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Runs one upgrade. Whatever happens inside, the row never stays "running" with nobody working on it:
     * an unexpected error rolls an executing run back, or fails one that had not started changing anything.
     */
    void run(java.util.UUID id) {
        inFlight.add(id);
        try {
            runInner(id);
        } catch (Throwable t) {
            log.error("forgejo upgrade {} crashed", id, t);
            upgrades.findById(id).filter(r -> r.state().active()).ifPresent(r -> {
                String why = "unexpected error: " + t;
                if (EXECUTING.contains(r.state())) {
                    rollBack(r, why);
                } else {
                    failRunning(r, why);
                    skipPending(r);
                    set(r, State.FAILED, why + " — nothing was changed");
                }
            });
        } finally {
            inFlight.remove(id);
        }
    }

    private void runInner(java.util.UUID id) {
        ForgejoUpgrade u = upgrades.findById(id).orElse(null);
        if (u == null) {
            return;
        }
        String slug = u.zone();
        try {
            Zone zone = zones.find(slug).orElseThrow(() -> new NothingChanged("team no longer exists"));
            String host = dockerHost(zone);
            String project = "zone-" + slug;

            // remember exactly what runs now (a patch upgrade moves the tag), then pull the target, so a
            // bad pull fails before anything is touched
            var running = docker.docker(host, List.of("inspect", "-f", "{{.Image}}", "zone-" + slug + "-forgejo"));
            if (running.ok() && !running.stdout().isBlank()) {
                u.setFromImageId(running.stdout().strip());
                upgrades.save(u);
            }
            stepStart(u, "pull", "downloading " + u.toImage());
            var pull = docker.docker(host, List.of("pull", u.toImage()));
            if (!pull.ok()) {
                throw new NothingChanged("pulling " + u.toImage() + " failed: " + pull.stderr().strip());
            }
            stepDone(u, "pull", "pulled");

            // wait for the CI sandbox to be idle, then — holding the platform lock, so only one team's
            // risky phase runs at a time — check once more and go
            String composeFile = render.zoneCompose(zone).toString();
            set(u, State.WAITING_FOR_JOBS, "waiting for the team's CI jobs to finish");
            stepStart(u, "wait", "checking for running CI jobs");
            long deadline = System.currentTimeMillis()
                    + (idleWaitMillis >= 0 ? idleWaitMillis : props.getForgejo().getIdleWait().toMillis());
            while (true) {
                waitUntilIdle(u, host, project, composeFile, deadline);
                synchronized (platformLock) {
                    if (!stillWaiting(u)) {
                        return;   // cancelled while it waited
                    }
                    if (jobsRunning(host, project, composeFile) == 0) {
                        stepDone(u, "wait", "no CI jobs running");
                        execute(u, zone, host, project);
                        return;
                    }
                }
            }
        } catch (NothingChanged e) {
            log.info("zone {}: forgejo upgrade ended without changes: {}", slug, e.getMessage());
            failRunning(u, e.getMessage());
            skipPending(u);
            set(u, State.FAILED, e.getMessage());
        } catch (Exception e) {
            log.warn("zone {}: forgejo upgrade failed: {}", slug, e.getMessage());
            failRunning(u, e.getMessage());
            skipPending(u);
            rollBack(u, e.getMessage());
        }
    }

    /** The risky part: back up, upgrade, verify. Runs only while holding {@link #platformLock}. */
    private void execute(ForgejoUpgrade u, Zone zone, String host, String project) {
        String slug = u.zone();
        stepStart(u, "space", "measuring Forgejo's data and the node's free disk");
        stepDone(u, "space", checkRoom(host, slug, u));

        // back up
        set(u, State.BACKING_UP, "stopping git and taking a restore point");
        stepStart(u, "stop", "flushing Forgejo's queues, then stopping Forgejo and the runner");
        Path compose = render.zoneCompose(zone);
        docker.compose(host, project, compose.toString(), "exec", "-T", "-u", "git", "forgejo",
                "forgejo", "manager", "flush-queues");   // best effort — an older/stopped Forgejo may refuse
        must(docker.compose(host, project, compose.toString(), "stop", "runner", "forgejo"), "stopping git");
        stepDone(u, "stop", "git and CI are down");
        stepStart(u, "snapshot", "copying the data volume to " + u.restoreVolume());
        must(docker.docker(host, List.of("run", "--rm", "--entrypoint", "sh",
                "-v", dataVolume(slug) + ":/data:ro", "-v", u.restoreVolume() + ":/restore", u.fromImage(),
                "-c", "find /restore -mindepth 1 -delete && tar -C /data -cpf /restore/data.tar . && sync"
                        + " && tar -tf /restore/data.tar > /dev/null")), "taking the restore point");
        u.setRestoreReady(true);
        set(u, State.BACKING_UP, "restore point taken");
        stepDone(u, "snapshot", "restore point saved and checked");

        // upgrade
        set(u, State.UPGRADING, "starting " + tag(u.toImage()));
        stepStart(u, "start", "recreating Forgejo on " + u.toImage());
        zone.setForgejoImage(u.toImage());
        zones.save(zone);
        compose = render.zoneCompose(zone);
        must(docker.composeUp(host, project, compose.toString()), "starting " + u.toImage());
        stepDone(u, "start", "container started");

        // verify
        set(u, State.VERIFYING, "waiting for " + tag(u.toImage()) + " to come up");
        stepStart(u, "health", "the database is being migrated — this can take a few minutes");
        awaitHealthy(host, project, compose);
        stepDone(u, "health", "healthy");
        stepStart(u, "verify", "asking Forgejo for its version and calling the admin API");
        String version = verify(slug, u.toImage());
        stepDone(u, "verify", "Forgejo " + version.split("\\+")[0] + ", admin API answering");

        set(u, State.DONE, u.fromImage().equals(u.toImage())
                ? "updated to the newest " + tag(u.toImage()) + " patch"
                : "upgraded " + tag(u.fromImage()) + " → " + tag(u.toImage()));
        patchAvailable.remove(slug);
        log.info("zone {}: forgejo upgraded {} -> {}", slug, u.fromImage(), u.toImage());
    }

    /**
     * Blocks until the team's CI sandbox has been idle for {@code idleSettlePolls} polls in a row, the run is
     * cancelled, or the deadline passes. Several polls, because a job can be between steps.
     */
    private void waitUntilIdle(ForgejoUpgrade u, String host, String project, String composeFile, long deadline) {
        int idle = 0;
        String lastMsg = "";
        while (true) {
            if (!stillWaiting(u)) {
                return;
            }
            int running = jobsRunning(host, project, composeFile);
            if (running == 0) {
                if (++idle >= idleSettlePolls) {
                    return;
                }
                String msg = "no CI jobs running — making sure (" + idle + "/" + idleSettlePolls + ")";
                if (!msg.equals(lastMsg)) {
                    lastMsg = msg;
                    stepDetail(u, "wait", msg);
                }
            } else {
                idle = 0;
                String msg = running < 0 ? "can't tell whether CI jobs are running — retrying"
                        : running + " CI job container" + (running == 1 ? " is" : "s are") + " still running";
                if (!msg.equals(lastMsg)) {
                    lastMsg = msg;
                    set(u, State.WAITING_FOR_JOBS, "waiting: " + msg);
                    stepDetail(u, "wait", msg);
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new NothingChanged("CI jobs were still running after "
                        + Duration.ofMillis(idleWaitMillis >= 0 ? idleWaitMillis : props.getForgejo().getIdleWait().toMillis())
                                .toMinutes() + " minutes — nothing was changed; try again when the team is idle");
            }
            sleep(idlePollMillis);
        }
    }

    /** Re-reads the row: false once someone cancelled it. */
    private boolean stillWaiting(ForgejoUpgrade u) {
        return upgrades.findById(u.id()).map(r -> r.state() == State.WAITING_FOR_JOBS).orElse(false);
    }

    /**
     * Running containers in the team's Docker-in-Docker sandbox — every CI job step runs there, and nothing
     * else does. -1 if it can't be read.
     */
    int jobsRunning(String host, String project, String composeFile) {
        var r = docker.compose(host, project, composeFile, "exec", "-T", "dind", "docker", "ps", "-q");
        if (!r.ok()) {
            return -1;
        }
        return (int) r.stdout().lines().filter(l -> !l.isBlank()).count();
    }

    /** Cancels a run that is still waiting for the team's jobs to finish. */
    public void cancel(String slug) {
        var u = upgrades.findFirstByZoneOrderByStartedAtDesc(slug)
                .filter(r -> r.state() == State.WAITING_FOR_JOBS)
                .orElseThrow(() -> new IllegalStateException("no upgrade is waiting for " + slug));
        set(u, State.CANCELLED, "cancelled before it started — nothing was changed");
        stepFinish(u, "wait", ForgejoUpgradeStep.State.SKIPPED, "cancelled");
        skipPending(u);
    }

    /** Puts the old version back: restore the volume copy, pin the old image, recreate, verify. */
    void rollBack(ForgejoUpgrade u, String why) {
        String slug = u.zone();
        try {
            failRunning(u, why);
            skipPending(u);
            Zone zone = zones.find(slug).orElseThrow(() -> new IllegalStateException("team no longer exists"));
            String host = dockerHost(zone);
            String project = "zone-" + slug;
            set(u, State.ROLLING_BACK, "upgrade failed (" + why + ") — restoring " + tag(u.fromImage()));
            if (u.restoreReady()) {
                step(u, "restore");
            }
            step(u, "restart");
            step(u, "reverify");

            if (u.restoreReady()) {
                stepStart(u, "restore", "putting the snapshot back");
                Path compose = render.zoneCompose(zone);
                docker.compose(host, project, compose.toString(), "rm", "-sf", "forgejo", "runner");
                must(docker.docker(host, List.of("run", "--rm", "--entrypoint", "sh",
                        "-v", dataVolume(slug) + ":/data", "-v", u.restoreVolume() + ":/restore:ro", u.fromImage(),
                        "-c", "find /data -mindepth 1 -delete && tar -C /data -xpf /restore/data.tar")),
                        "restoring the restore point");
                stepDone(u, "restore", "data volume restored");
            }
            stepStart(u, "restart", "starting " + u.fromImage());
            zone.setForgejoImage(u.fromImage());
            zones.save(zone);
            // a patch upgrade moved the tag: point it back at the exact image that ran before, and start
            // without pulling (a pull would move it again)
            if (u.fromImageId() != null) {
                var tagBack = docker.docker(host, List.of("tag", u.fromImageId(), u.fromImage()));
                if (!tagBack.ok()) {
                    log.warn("zone {}: could not re-tag the previous image ({}): starting {} as it stands now",
                            slug, tagBack.stderr().strip(), u.fromImage());
                }
            }
            Path compose = render.zoneCompose(zone);
            must(docker.compose(host, project, compose.toString(), "up", "-d", "--remove-orphans"),
                    "starting " + u.fromImage());
            awaitHealthy(host, project, compose);
            stepDone(u, "restart", "healthy");
            stepStart(u, "reverify", "calling the admin API");
            var user = forgejo.get(slug, "/user");
            if (!user.ok()) {
                throw new IllegalStateException("restored, but the admin API answers " + user.status());
            }
            stepDone(u, "reverify", "admin API answering");
            set(u, u.restoreReady() ? State.ROLLED_BACK : State.FAILED,
                    "upgrade failed: " + why + (u.restoreReady() ? " — restored " + tag(u.fromImage()) : " — nothing was changed"));
        } catch (Exception e) {
            log.error("zone {}: ROLLBACK FAILED: {} (original failure: {})", slug, e.getMessage(), why);
            failRunning(u, e.getMessage());
            skipPending(u);
            set(u, State.ROLLBACK_FAILED, "upgrade failed (" + why + ") and the rollback failed: " + e.getMessage()
                    + " — the restore point " + u.restoreVolume() + " is kept");
        }
    }

    /** Returns what it found, for the progress panel. */
    private String checkRoom(String host, String slug, ForgejoUpgrade u) {
        var r = docker.docker(host, List.of("run", "--rm", "--entrypoint", "sh",
                "-v", dataVolume(slug) + ":/data:ro", "-v", u.restoreVolume() + ":/restore", u.fromImage(),
                "-c", "du -sk /data | cut -f1; df -Pk /restore | tail -1 | tr -s ' ' | cut -d' ' -f4"));
        if (!r.ok()) {
            throw new NothingChanged("checking free space for a restore point failed: " + r.stderr().strip());
        }
        String[] n = r.stdout().strip().split("\\s+");
        try {
            long used = Long.parseLong(n[0]);
            long free = Long.parseLong(n[1]);
            if (free < used + used / 3 + 51_200) {   // the copy, a third spare, 50 MB
                throw new NothingChanged("not enough free space for a restore point (need about "
                        + (used / 1024 + 50) + " MB, node has " + free / 1024 + " MB free)");
            }
            return "Forgejo's data is " + used / 1024 + " MB; the node has " + free / 1024 + " MB free";
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
            throw new NothingChanged("could not read free space: " + r.stdout().strip());
        }
    }

    /** The version is the target line, and the admin API still works with the bot token. Returns the version. */
    String verify(String slug, String image) {
        var v = forgejo.get(slug, "/version");
        if (!v.ok()) {
            throw new IllegalStateException("the version endpoint answers " + v.status());
        }
        String version = v.body().path("version").asText("");
        String tag = tag(image);
        if (NUMERIC_TAG.matcher(tag).matches() && !(version.equals(tag) || version.startsWith(tag + "."))) {
            throw new IllegalStateException("expected version " + tag + " but Forgejo reports " + version);
        }
        var user = forgejo.get(slug, "/user");
        if (!user.ok()) {
            throw new IllegalStateException("the admin API answers " + user.status() + " after the upgrade");
        }
        return version;
    }

    private void awaitHealthy(String host, String project, Path compose) {
        for (int i = 0; i < healthTries; i++) {
            var r = docker.compose(host, project, compose.toString(), "ps", "--format", "{{.Service}} {{.Health}}");
            for (String line : r.stdout().split("\n")) {
                String[] p = line.strip().split("\\s+");
                if (p.length >= 2 && p[0].equals("forgejo") && p[1].equals("healthy")) {
                    return;
                }
            }
            sleep(pollMillis);
        }
        throw new IllegalStateException("forgejo did not become healthy");
    }

    // --- the progress panel ---------------------------------------------------------------------

    public record StepView(String label, String state, String detail) {}

    public record Progress(String zone, String state, boolean terminal, boolean waiting, boolean acknowledged,
                           String message, String from, String to, boolean patch, List<StepView> steps) {}

    /** The latest upgrade's steps, for the panel. */
    public Optional<Progress> progress(String slug) {
        return upgrades.findFirstByZoneOrderByStartedAtDesc(slug).map(u -> new Progress(
                slug, u.state().name(), !u.state().active(), u.state() == State.WAITING_FOR_JOBS, u.acknowledged(),
                u.message(), tag(u.fromImage()), tag(u.toImage()), u.fromImage().equals(u.toImage()),
                steps.findByUpgradeIdOrderBySeq(u.id()).stream()
                        .map(st -> new StepView(st.label(), st.state().name(), st.detail())).toList()));
    }

    /** The platform admin pressed OK: stop reopening the panel for the latest finished upgrade. */
    public void acknowledge(String slug) {
        upgrades.findFirstByZoneOrderByStartedAtDesc(slug).filter(u -> !u.state().active()).ifPresent(u -> {
            u.setAcknowledged(true);
            upgrades.save(u);
        });
    }

    private String label(String key, ForgejoUpgrade u) {
        boolean patch = u.fromImage().equals(u.toImage());
        return switch (key) {
            case "pull" -> patch ? "Pulling the newest " + tag(u.toImage()) + " image" : "Pulling the " + tag(u.toImage()) + " image";
            case "wait" -> "Waiting for CI jobs to finish";
            case "space" -> "Checking free space for the snapshot";
            case "stop" -> "Stopping git and CI";
            case "snapshot" -> "Snapshotting the data volume";
            case "start" -> patch ? "Starting the new " + tag(u.toImage()) + " image"
                    : "Starting Forgejo " + tag(u.toImage()) + " (migrates the database)";
            case "health" -> "Waiting for Forgejo to become healthy";
            case "verify" -> "Verifying the version and the admin API";
            case "restore" -> "Restoring the snapshot";
            case "restart" -> "Starting the previous version (" + tag(u.fromImage()) + ")";
            case "reverify" -> "Checking the previous version works";
            default -> key;
        };
    }

    /** The step with this key, created (pending, at the end) if the run doesn't have it yet. */
    private ForgejoUpgradeStep step(ForgejoUpgrade u, String key) {
        return steps.findByUpgradeIdAndKey(u.id(), key).orElseGet(() ->
                steps.save(new ForgejoUpgradeStep(u.id(), steps.countByUpgradeId(u.id()), key, label(key, u))));
    }

    private void stepStart(ForgejoUpgrade u, String key, String detail) {
        var st = step(u, key);
        st.set(ForgejoUpgradeStep.State.RUNNING, detail);
        steps.save(st);
    }

    private void stepDetail(ForgejoUpgrade u, String key, String detail) {
        var st = step(u, key);
        st.set(st.state(), detail);
        steps.save(st);
    }

    private void stepDone(ForgejoUpgrade u, String key, String detail) {
        stepFinish(u, key, ForgejoUpgradeStep.State.DONE, detail);
    }

    private void stepFinish(ForgejoUpgrade u, String key, ForgejoUpgradeStep.State state, String detail) {
        var st = step(u, key);
        st.set(state, detail);
        steps.save(st);
    }

    /** Whatever step was in progress when something went wrong is the one that failed. */
    private void failRunning(ForgejoUpgrade u, String detail) {
        for (var st : steps.findByUpgradeIdOrderBySeq(u.id())) {
            if (st.state() == ForgejoUpgradeStep.State.RUNNING) {
                st.set(ForgejoUpgradeStep.State.FAILED, detail);
                steps.save(st);
            }
        }
    }

    /** Steps that will now never run. */
    private void skipPending(ForgejoUpgrade u) {
        for (var st : steps.findByUpgradeIdOrderBySeq(u.id())) {
            if (st.state() == ForgejoUpgradeStep.State.PENDING) {
                st.set(ForgejoUpgradeStep.State.SKIPPED, null);
                steps.save(st);
            }
        }
    }

    // --- is a newer patch out? ------------------------------------------------------------------

    /**
     * For every team on an LTS line, pulls that line's tag (once per node and image) and compares the
     * image the team's container runs with what the tag now points at. A different id means a newer patch.
     * Results are cached for the console, so the teams page never waits on Docker.
     */
    @Scheduled(fixedDelay = 6 * 60 * 60 * 1000L, initialDelay = 2 * 60 * 1000L)
    public void refreshUpdates() {
        List<String> lines = props.getForgejo().getLtsLines();
        java.util.Map<String, String> pulled = new java.util.HashMap<>();   // node + image -> image id ("" = failed)
        for (Zone z : zones.findAll()) {
            if (!lines.contains(z.forgejoImage())) {
                patchAvailable.remove(z.slug());
                continue;
            }
            try {
                String host = dockerHost(z);
                String latest = pulled.computeIfAbsent(host + " " + z.forgejoImage(), k -> {
                    if (!docker.docker(host, List.of("pull", z.forgejoImage())).ok()) {
                        return "";
                    }
                    var id = docker.docker(host, List.of("image", "inspect", "-f", "{{.Id}}", z.forgejoImage()));
                    return id.ok() ? id.stdout().strip() : "";
                });
                var run = docker.docker(host, List.of("inspect", "-f", "{{.Image}}", "zone-" + z.slug() + "-forgejo"));
                if (latest.isBlank() || !run.ok() || run.stdout().isBlank()) {
                    continue;   // can't tell: keep whatever was known
                }
                patchAvailable.put(z.slug(), !latest.equals(run.stdout().strip()));
            } catch (RuntimeException e) {
                log.warn("zone {}: update check failed: {}", z.slug(), e.getMessage());
            }
        }
    }

    /** Runs {@link #refreshUpdates} in the background (the console's "Check for updates"). */
    public void refreshUpdatesAsync() {
        worker.submit(this::refreshUpdates);
    }

    // --- housekeeping -------------------------------------------------------------------------

    /** A run interrupted by a control-plane restart is rolled back (or, if nothing was touched, just restarted). */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        for (ForgejoUpgrade u : upgrades.findByStateIn(ACTIVE)) {
            if (!EXECUTING.contains(u.state())) {   // still queued or waiting: nothing was touched
                set(u, State.FAILED, "interrupted by a control-plane restart before it started — nothing was changed");
                continue;
            }
            log.warn("zone {}: forgejo upgrade {} was interrupted in state {} — rolling back", u.zone(), u.id(), u.state());
            submitRollback(u, "interrupted by a control-plane restart");
        }
    }

    /** Rolls a run back on the worker pool, marked in flight so nothing else touches it meanwhile. */
    private void submitRollback(ForgejoUpgrade u, String why) {
        inFlight.add(u.id());   // before the thread starts, so the lost-run sweep can't queue it twice
        worker.submit(() -> {
            try {
                rollBack(u, why);
            } finally {
                inFlight.remove(u.id());
            }
        });
    }

    /**
     * A run that is active in the database but has no worker (its thread died, or the control plane was
     * replaced) would block the team's git and the Upgrade button forever. Every minute, anything older than
     * two minutes and not in flight is cleaned up: rolled back if it had started changing things, else failed.
     */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 90_000L)
    public void reapLostRuns() {
        Instant cutoff = Instant.now().minus(Duration.ofMinutes(2));
        for (ForgejoUpgrade u : upgrades.findByStateIn(ACTIVE)) {
            if (inFlight.contains(u.id()) || u.startedAt().isAfter(cutoff)) {
                continue;
            }
            log.warn("zone {}: forgejo upgrade {} is {} but nothing is working on it — cleaning up", u.zone(), u.id(), u.state());
            if (EXECUTING.contains(u.state())) {
                submitRollback(u, "the upgrade lost its worker");
            } else {
                failRunning(u, "the upgrade lost its worker");
                skipPending(u);
                set(u, State.FAILED, "the upgrade lost its worker — nothing was changed");
            }
        }
    }

    /** Deletes restore points older than {@code restore-point-days}. */
    @Scheduled(fixedDelay = 6 * 60 * 60 * 1000L, initialDelay = 5 * 60 * 1000L)
    public void reapRestorePoints() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(props.getForgejo().getRestorePointDays()));
        for (ForgejoUpgrade u : upgrades.findByRestoreKeptTrueAndFinishedAtBefore(cutoff)) {
            if (u.state() != State.DONE && u.state() != State.ROLLED_BACK && u.state() != State.FAILED) {
                continue;   // ROLLBACK_FAILED keeps its restore point until someone deals with it
            }
            Optional<Zone> zone = zones.find(u.zone());
            if (zone.isPresent()) {
                docker.docker(dockerHost(zone.get()), List.of("volume", "rm", u.restoreVolume()));
            }
            u.setRestoreKept(false);
            upgrades.save(u);
        }
    }

    // --- helpers ------------------------------------------------------------------------------

    public static String restoreVolume(String slug) {
        return "zone-" + slug + "-forgejo-restore";
    }

    private static String dataVolume(String slug) {
        return "zone-" + slug + "-forgejo-data";
    }

    /** {@code codeberg.org/forgejo/forgejo:15.0} → {@code 15.0} */
    static String tag(String image) {
        int i = image.lastIndexOf(':');
        return i < 0 ? image : image.substring(i + 1);
    }

    private String dockerHost(Zone zone) {
        return nodes.findById(zone.node()).map(Node::dockerHost).orElse("local");
    }

    private void set(ForgejoUpgrade u, State state, String message) {
        if (state != State.CANCELLED && upgrades.findById(u.id()).map(r -> r.state() == State.CANCELLED).orElse(false)) {
            return;   // cancelled meanwhile (this instance is stale) — never overwrite that
        }
        u.setState(state, message);
        upgrades.save(u);
    }

    private static void must(DockerCli.Result r, String what) {
        if (!r.ok()) {
            String err = r.stderr().isBlank() ? r.stdout() : r.stderr();
            throw new IllegalStateException(what + " failed: " + err.strip());
        }
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
    }
}
