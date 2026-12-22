package net.dublinux.ignition.backup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

import net.dublinux.ignition.app.AppService;
import net.dublinux.ignition.app.Channel;
import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.auth.AppUserRepository;
import net.dublinux.ignition.auth.MailService;
import net.dublinux.ignition.backup.BackupFiles.Entry;
import net.dublinux.ignition.backup.BackupFiles.Manifest;
import net.dublinux.ignition.backup.BackupFiles.Private;
import net.dublinux.ignition.backup.BackupFiles.Stored;
import net.dublinux.ignition.backup.BackupFiles.Target;
import net.dublinux.ignition.backup.BackupRun.Op;
import net.dublinux.ignition.backup.BackupRun.State;
import net.dublinux.ignition.backup.BackupStore.Settings;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.move.MoveLock;
import net.dublinux.ignition.move.TeamStack;
import net.dublinux.ignition.move.TeamStack.Container;
import net.dublinux.ignition.move.TeamStack.Deployment;
import net.dublinux.ignition.move.VolumeCopier;
import net.dublinux.ignition.move.VolumeCopier.Volume;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.upgrade.ForgejoUpgradeService;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Backs a team up — git and every app volume — and Ignition's own database, to a folder on a node of your choice,
 * and restores a team from there.
 *
 * <p>Volumes are copied cold, one app at a time, so each is down only while its own data is read. Every backup is
 * then unpacked into a scratch volume and compared with the original before it counts. A restore first takes (and
 * checks) a backup of what it is about to replace, and goes back to that if anything goes wrong.
 *
 * <p>One backup or restore runs at a time, platform-wide.
 */
@Service
public class BackupService {

    private static final Logger log = LoggerFactory.getLogger(BackupService.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    /** A nightly backup that couldn't start on time (Ignition was down) may still start this much later. */
    private static final Duration NIGHTLY_WINDOW = Duration.ofHours(2);

    private final BackupStore store;
    private final BackupFiles files;
    private final TeamStack stack;
    private final VolumeCopier volumes;
    private final MoveLock lock;
    private final DockerCli docker;
    private final ZoneRepository zones;
    private final NodeRepository nodes;
    private final AppService appService;
    private final RenderService render;
    private final ForgejoUpgradeService upgrades;
    private final AppUserRepository users;
    private final MailService mail;
    private final String postgres;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> daemon(r, "backup"));
    private final ExecutorService readers = Executors.newCachedThreadPool(r -> daemon(r, "backup-read"));

    /** Test hooks. */
    long idlePollMillis = 10_000;
    Duration idleWait = Duration.ofMinutes(60);

    public BackupService(BackupStore store, BackupFiles files, TeamStack stack, VolumeCopier volumes, MoveLock lock,
                         DockerCli docker, ZoneRepository zones, NodeRepository nodes, AppService appService, RenderService render,
                         ForgejoUpgradeService upgrades, AppUserRepository users, MailService mail,
                         @Value("${ignition.backup.postgres-container:ignition-postgres}") String postgres) {
        this.store = store;
        this.files = files;
        this.stack = stack;
        this.volumes = volumes;
        this.lock = lock;
        this.docker = docker;
        this.zones = zones;
        this.nodes = nodes;
        this.appService = appService;
        this.render = render;
        this.upgrades = upgrades;
        this.users = users;
        this.mail = mail;
        this.postgres = postgres;
        // before anything is served: a team whose containers a dead control plane had stopped is ours to put right
        store.open().stream().filter(r -> r.state == State.RUNNING)
                .forEach(r -> lock.lock(r.slug, MoveLock.BACKUP, Duration.ZERO));
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    // --- settings -------------------------------------------------------------------------------

    public Optional<Settings> settings() {
        return store.settings();
    }

    /**
     * Checks the folder before saving, so a wrong path is found now and not at night. Give a {@code node} or an
     * {@code ssh} machine ({@code user@host[:port]}), not both.
     */
    public synchronized void configure(String node, String ssh, String path, String nightlyAt, int keep) {
        requireIdle();
        String n = node == null || node.isBlank() ? null : node.strip();
        String remote = ssh == null || ssh.isBlank() ? null : BackupFiles.requireSsh(ssh);
        if ((n == null) == (remote == null)) {
            throw new IllegalArgumentException("choose a node or give a machine over SSH, one of the two");
        }
        String p = BackupFiles.requirePath(path);
        if (keep < 1 || keep > 365) {
            throw new IllegalArgumentException("keep between 1 and 365 nightly backups");
        }
        LocalTime at = nightlyAt == null || nightlyAt.isBlank() ? null : LocalTime.parse(nightlyAt.strip());
        Target t = target(n, remote, p);
        if (remote == null) {
            volumes.prepare(t.host());
        }
        files.adopt(t);
        // a time already past today means tomorrow, not right now
        LocalDate done = at != null && !LocalTime.now().isBefore(at) ? LocalDate.now() : null;
        store.save(new Settings(n, remote, p, at == null ? null : at.toString(), keep, done));
    }

    private Target target(String node, String ssh, String path) {
        if (ssh != null) {
            return Target.ssh(ssh, path);
        }
        return Target.node(nodes.findById(node).orElseThrow(() -> new IllegalArgumentException("no such node: " + node)).dockerHost(), path);
    }

    private void requireIdle() {
        if (!store.open().isEmpty()) {
            throw new IllegalStateException("a backup or restore is running, or needs attention");
        }
    }

    private Target target() {
        Settings s = store.settings().orElseThrow(() -> new IllegalStateException("choose where backups go first"));
        return target(s.node(), s.ssh(), s.path());
    }

    /** Teams living on the very machine that holds the backups: they would be lost together. */
    public List<String> sameMachine() {
        try {
            Target t = target();
            // over SSH there is no daemon to ask, so compare the machine's name with the one each daemon reports
            String field = t.ssh() == null ? "{{.ID}}" : "{{.Name}}";
            String at = t.ssh() == null ? daemon(t.host(), field) : files.hostname(t);
            Set<String> here = nodes.findAll().stream().filter(n -> daemon(n.dockerHost(), field).equals(at)).map(Node::name)
                    .collect(Collectors.toSet());
            return zones.findAll().stream().filter(z -> here.contains(z.node())).map(Zone::slug).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private String daemon(String host, String field) {
        var r = docker.docker(host, List.of("info", "-f", field));
        return r.ok() ? r.stdout().strip() : "unreachable " + host;
    }

    public List<Stored> list() {
        return files.list(target());
    }

    public List<BackupRun> recent() {
        return store.recent();
    }

    public boolean usesNode(String node) {
        return store.settings().filter(s -> node.equals(s.node())).isPresent();
    }

    // --- asking for work ------------------------------------------------------------------------

    /** {@code slug} may be {@link BackupRun#PLATFORM} for Ignition's own database. */
    public UUID backup(String slug) {
        if (!BackupRun.PLATFORM.equals(slug) && zones.find(slug).isEmpty()) {
            throw new IllegalArgumentException("no such team: " + slug);
        }
        files.check(target());
        return submit(new BackupRun(UUID.randomUUID(), Op.BACKUP, "manual", slug));
    }

    public UUID restore(String dir, List<String> wanted, String typed) {
        Manifest m = files.manifest(target(), dir);
        if (BackupRun.PLATFORM.equals(m.team())) {
            throw new IllegalArgumentException("Ignition's own database can't be restored from inside Ignition — see docs/backups.md");
        }
        if (!m.team().equals(typed == null ? "" : typed.strip())) {
            throw new IllegalArgumentException("type the team's name to restore");
        }
        if (zones.find(m.team()).isEmpty()) {
            throw new IllegalStateException("there is no team " + m.team() + " — create it first, then restore into it");
        }
        Set<String> have = m.volumes().stream().map(Entry::name).collect(Collectors.toSet());
        if (wanted == null || wanted.isEmpty() || !have.containsAll(wanted)) {
            throw new IllegalArgumentException("choose what to restore");
        }
        lock.requireSettled(m.team(), "restore");
        BackupRun run = new BackupRun(UUID.randomUUID(), Op.RESTORE, "restore", m.team());
        run.dir = dir;
        run.volumes = List.copyOf(wanted);
        return submit(run);
    }

    public void delete(String dir) {
        if (store.open().stream().anyMatch(r -> dir.equals(r.dir) || dir.equals(r.safetyDir))) {
            throw new IllegalStateException("that backup is in use");
        }
        files.delete(target(), dir);
    }

    /** After {@link State#ATTENTION}: put the team back, again. */
    public void retry(UUID id) {
        BackupRun run = store.find(id).filter(r -> r.state == State.ATTENTION)
                .orElseThrow(() -> new IllegalStateException("nothing to retry"));
        if (!run.platform() && !lock.lock(run.slug, MoveLock.BACKUP, Duration.ofSeconds(30))) {
            throw new IllegalStateException("something else is working on the team — try again in a minute");
        }
        set(run, State.RUNNING, "trying again");
        worker.submit(() -> guarded(run, () -> putRight(run, "it had failed earlier")));
    }

    private synchronized UUID submit(BackupRun run) {
        if (store.open().stream().anyMatch(r -> r.slug.equals(run.slug))) {
            throw new IllegalStateException("a backup or restore of " + (run.platform() ? "Ignition's database" : run.slug)
                    + " is already queued, running, or needs attention");
        }
        store.save(run);
        worker.submit(() -> guarded(run, () -> execute(run)));
        return run.id;
    }

    private void guarded(BackupRun run, Runnable work) {
        try {
            work.run();
        } catch (Throwable t) {
            log.error("backup run {} crashed", run.id, t);
            set(run, State.ATTENTION, String.valueOf(t.getMessage()));
        }
    }

    // --- nightly --------------------------------------------------------------------------------

    @Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public void tick() {
        nightly(LocalDate.now(), LocalTime.now());
    }

    void nightly(LocalDate today, LocalTime now) {
        Settings s = store.settings().orElse(null);
        if (s == null || s.nightlyAt() == null || today.equals(s.lastNightlyOn())) {
            return;
        }
        LocalTime at = LocalTime.parse(s.nightlyAt());
        if (now.isBefore(at)) {
            return;
        }
        store.save(s.ranOn(today));
        if (Duration.between(at, now).compareTo(NIGHTLY_WINDOW) > 0) {
            // starting now would take teams down in the middle of the day
            tell(List.of("last night's backup did not run: Ignition was not running at " + s.nightlyAt()));
            return;
        }
        List<UUID> ids = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        List<String> what = new ArrayList<>(zones.findAll().stream().map(Zone::slug).sorted().toList());
        what.add(BackupRun.PLATFORM);
        for (String slug : what) {
            try {
                ids.add(submit(new BackupRun(UUID.randomUUID(), Op.BACKUP, "nightly", slug)));
            } catch (RuntimeException e) {
                refused.add(e.getMessage());
            }
        }
        worker.submit(() -> {   // runs after them all
            List<String> bad = new ArrayList<>(refused);
            ids.forEach(id -> store.find(id).filter(r -> r.state != State.DONE).ifPresent(r -> bad.add(r.slug + ": " + r.message)));
            tell(bad);
        });
    }

    private void tell(List<String> problems) {
        if (problems.isEmpty()) {
            return;
        }
        log.warn("nightly backup problems: {}", problems);
        users.findByStatusOrderByCreatedAt(AppUser.Status.ACTIVE).stream().filter(AppUser::isPlatformAdmin)
                .forEach(u -> mail.sendBackupProblems(u.email(), problems));
    }

    // --- running --------------------------------------------------------------------------------

    private void execute(BackupRun run) {
        boolean locked = false;
        try {
            set(run, State.RUNNING, "checking the backup folder");
            Target t = target();
            files.check(t);
            if (run.platform()) {
                platform(run, t);
                return;
            }
            waitAndLock(run);
            locked = true;
            if (upgrades.running(run.slug)) {
                throw new IllegalStateException("its git is being upgraded");
            }
            lock.asOwner(run.slug, () -> {
                if (run.op == Op.BACKUP) {
                    backup(run, t);
                } else {
                    restore(run, t);
                }
            });
        } catch (Throwable e) {
            log.warn("{} of {} failed", run.op, run.slug, e);
            if (locked || run.platform()) {
                putRight(run, String.valueOf(e.getMessage()));
            } else {
                set(run, State.FAILED, e.getMessage() + " — nothing was touched");
            }
        }
    }

    /** Between CI jobs, so none loses its git server halfway. */
    private void waitAndLock(BackupRun run) {
        long deadline = System.currentTimeMillis() + idleWait.toMillis();
        for (int idle = 0; ; ) {
            idle = jobs(run.slug) == 0 ? idle + 1 : 0;
            if (idle >= 3) {
                if (!lock.lock(run.slug, MoveLock.BACKUP, Duration.ofMinutes(15))) {
                    throw new IllegalStateException("a deploy, a move or another operation on the team didn't finish");
                }
                if (jobs(run.slug) == 0) {
                    return;
                }
                lock.unlock(run.slug, MoveLock.BACKUP);
                idle = 0;
            }
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("CI jobs were still running after " + idleWait.toMinutes() + " minutes");
            }
            say(run, "waiting for CI jobs to finish");
            sleep(idlePollMillis);
        }
    }

    private int jobs(String slug) {
        String host = host(slug);
        int n = stack.jobsRunning(slug, host);
        // no build engine running means no jobs either
        return n >= 0 || stack.containers(slug, host).stream().anyMatch(c -> c.running() && c.name().equals("zone-" + slug + "-dind"))
                ? n : 0;
    }

    private void backup(BackupRun run, Target t) {
        List<Volume> all = stack.teamVolumes(run.slug, host(run.slug));
        if (all.isEmpty()) {
            throw new IllegalStateException("the team has no volumes on its node");
        }
        String dir = stamp(run.slug, run.kind);
        Manifest m = save(run, t, all, run.kind, true);
        lock.unlock(run.slug, MoveLock.BACKUP);   // everything is running again; the rest only reads the copy
        verify(run, t, m);
        files.finish(t, run, dir, m, secrets(run.slug));
        run.dir = dir;
        String pruned = run.kind.equals("nightly") ? prune(run.slug, t) : "";
        done(run, all.size() + " volumes, " + human(m.volumes().stream().mapToLong(Entry::kb).sum())
                + ", unpacked again and identical" + pruned);
    }

    private static String stamp(String slug, String kind) {
        return slug + "/" + STAMP.format(Instant.now()) + "-" + kind;
    }

    /**
     * Copies the volumes into an unfinished backup. App by app: stop it, copy, start it again ({@code restart});
     * a restore leaves everything stopped, so nothing can be written after the copy.
     */
    private Manifest save(BackupRun run, Target t, List<Volume> wanted, String kind, boolean restart) {
        String slug = run.slug;
        String host = host(slug);
        for (Volume v : wanted) {
            if (!v.plain()) {
                throw new IllegalStateException("volume " + v.name() + " uses a driver or options Ignition can't copy");
            }
        }
        volumes.prepare(host);
        String checkOn = checkOn(t, slug);
        volumes.prepare(checkOn);
        Map<String, Long> kb = volumes.sizesKb(host, wanted.stream().map(Volume::name).toList());
        long sum = kb.values().stream().mapToLong(Long::longValue).sum();
        long largest = kb.values().stream().mapToLong(Long::longValue).max().orElse(0);
        long spare = 1024 * 1024;
        if (files.freeKb(t) < sum + spare) {
            throw new IllegalStateException("not enough space in the backup folder: " + human(sum) + " to save, "
                    + human(files.freeKb(t)) + " free");
        }
        if (volumes.freeKb(checkOn) < largest + spare) {
            throw new IllegalStateException("not enough Docker disk space to test the backup: needs " + human(largest) + " on "
                    + (t.ssh() == null ? "the backup node" : "the team's node"));
        }
        String version = forgejoVersion(slug, host);
        files.begin(t, run);
        List<Entry> entries = new ArrayList<>();
        Map<String, List<Volume>> byProject = wanted.stream().collect(Collectors.groupingBy(Volume::project,
                java.util.TreeMap::new, Collectors.toList()));
        for (var e : byProject.entrySet()) {
            stopProject(run, host, e.getKey());
            for (Volume v : e.getValue()) {
                List<String> using = volumes.runningUsers(host, v.name());
                if (!using.isEmpty()) {
                    throw new IllegalStateException(v.name() + " is still in use by " + using);
                }
                var print = CompletableFuture.supplyAsync(() -> volumes.fingerprint(tag(slug), host, v.name()), readers);
                files.store(t, run, v.name() + ".tar.gz", true, host, volumes.reader(tag(slug), v.name()), progress(run, "copying " + v.name()));
                entries.add(new Entry(v.name(), v.project(), v.labels(), kb.get(v.name()), print.join()));
            }
            if (restart) {
                startStopped(run, host);
            }
        }
        return new Manifest(1, slug, kind, Instant.now().toString(), zone(slug).node(), version, 0, entries);
    }

    /**
     * The daemon a backup is test-unpacked on: the backup node's own, so it doesn't cross the network twice — or,
     * for a machine over SSH, which has none, the team's node.
     */
    private String checkOn(Target t, String slug) {
        return t.ssh() == null ? t.host() : host(slug);
    }

    /** A backup counts only once it has been unpacked and found the same as the original. */
    private void verify(BackupRun run, Target t, Manifest m) {
        String scratch = BackupFiles.scratch(run);
        String on = checkOn(t, run.slug);
        for (Entry e : m.volumes()) {
            say(run, "checking the copy of " + e.name());
            volumes.remove(on, scratch);
            volumes.create(on, new Volume(scratch, "local", true, Map.of()));
            files.unpack(t, run, null, tag(run.slug), on, e.name(), n -> { });
            if (!volumes.fingerprint(tag(run.slug), on, scratch).equals(e.fingerprint())) {
                throw new IllegalStateException("the copy of " + e.name() + " differs from the original");
            }
        }
        volumes.remove(on, scratch);
    }

    private Private secrets(String slug) {
        List<BackupFiles.Compose> composes = new ArrayList<>();
        for (Deployment d : stack.deployments(slug)) {
            Path p = render.appComposePath(slug, d.name(), d.channel());
            try {
                if (Files.exists(p)) {
                    composes.add(new BackupFiles.Compose(d.name(), d.channel().name(), Files.readString(p)));
                }
            } catch (java.io.IOException e) {
                throw new IllegalStateException("can't read " + p, e);
            }
        }
        return new Private(store.secrets(slug), composes);
    }

    /** Only nightly backups are ever deleted by themselves, and only once a newer one is safely there. */
    private String prune(String slug, Target t) {
        int keep = store.settings().orElseThrow().keep();
        try {
            List<Stored> old = files.list(t).stream().filter(s -> s.dir().startsWith(slug + "/") && s.dir().endsWith("-nightly"))
                    .skip(keep).toList();
            old.forEach(s -> files.delete(t, s.dir()));
            return "";
        } catch (RuntimeException e) {
            return "; older ones could not be deleted: " + e.getMessage();
        }
    }

    private void platform(BackupRun run, Target t) {
        files.begin(t, run);
        files.store(t, run, "ignition.dump", false, "local",
                List.of("exec", postgres, "sh", "-c", "pg_dump -Fc -U \"$POSTGRES_USER\" \"$POSTGRES_DB\""), progress(run, "saving the database"));
        say(run, "reading the dump back");
        files.feed(t, run, "ignition.dump", "local", List.of("exec", "-i", postgres, "pg_restore", "-f", "/dev/null"));
        String dir = stamp(BackupRun.PLATFORM, run.kind);
        files.finish(t, run, dir, new Manifest(1, BackupRun.PLATFORM, run.kind, Instant.now().toString(), "", "", 0, List.of()),
                new Private(Map.of(), List.of()));
        run.dir = dir;
        done(run, "saved and read back" + (run.kind.equals("nightly") ? prune(BackupRun.PLATFORM, t) : ""));
    }

    // --- restoring ------------------------------------------------------------------------------

    private void restore(BackupRun run, Target t) {
        String slug = run.slug;
        lock.requireSettled(slug, "restore");
        String host = host(slug);
        Manifest m = files.manifest(t, run.dir);
        List<Entry> wanted = m.volumes().stream().filter(e -> run.volumes.contains(e.name())).toList();
        boolean git = wanted.stream().anyMatch(e -> e.name().equals("zone-" + slug + "-forgejo-data"));
        if (git) {
            String now = forgejoVersion(slug, host);
            if (!m.forgejoVersion().isEmpty() && VolumeCopier.older(now, m.forgejoVersion())) {
                throw new IllegalStateException("the backup is from Forgejo " + m.forgejoVersion() + ", newer than the team's " + now);
            }
        }
        for (Entry e : wanted) {
            say(run, "checking the backup of " + e.name());
            files.test(t, run.dir, e.name());
        }
        for (String project : wanted.stream().map(Entry::project).distinct().toList()) {
            stopProject(run, host, project);
        }
        List<Volume> present = stack.teamVolumes(slug, host).stream().filter(v -> run.volumes.contains(v.name())).toList();
        if (!present.isEmpty()) {
            Manifest before = save(run, t, present, "before-restore", false);
            verify(run, t, before);
            String dir = stamp(slug, "before-restore");
            files.finish(t, run, dir, before, secrets(slug));
            run.safetyDir = dir;
        }
        run.created = wanted.stream().map(Entry::name).filter(n -> present.stream().noneMatch(v -> v.name().equals(n))).toList();
        store.save(run);   // from here a failure or a restart goes back to safetyDir

        Private p = files.secrets(t, run.dir);
        replace(run, t, run.dir, wanted, host);
        if (git) {
            store.putSecrets(slug, p.secrets());   // the accounts and tokens that go with that git data
        }
        startStopped(run, host);
        createMissingZone(run, wanted, host);
        if (git) {
            stack.awaitForgejo(slug, host);
            stack.checkGit(slug);
        }
        // only once git is known good: the apps' images come from it
        List<String> problems = createMissingApps(run, m, wanted, p, host);
        lock.unlock(slug, MoveLock.BACKUP);
        done(run, wanted.size() + " volumes restored from " + run.dir
                + (run.safetyDir == null ? "" : ". What was there before is saved as " + run.safetyDir)
                + (problems.isEmpty() ? "" : ". The data is back, but these did not start — redeploy them: " + String.join("; ", problems)));
    }

    private void replace(BackupRun run, Target t, String dir, List<Entry> entries, String host) {
        for (Entry e : entries) {
            if (!volumes.exists(host, e.name())) {
                volumes.create(host, new Volume(e.name(), "local", true, e.labels()));
            }
            List<String> using = volumes.runningUsers(host, e.name());
            if (!using.isEmpty()) {
                throw new IllegalStateException(e.name() + " is in use by " + using);
            }
            files.unpack(t, run, dir, tag(run.slug), host, e.name(), progress(run, "restoring " + e.name()));
            if (!volumes.fingerprint(tag(run.slug), host, e.name()).equals(e.fingerprint())) {
                throw new IllegalStateException("the restored " + e.name() + " differs from the backup");
            }
        }
    }

    /** On a node that has lost the team, there are no containers to start again: make them, git's first. */
    private void createMissingZone(BackupRun run, List<Entry> wanted, String host) {
        String slug = run.slug;
        if (wanted.stream().noneMatch(e -> e.project().equals("zone-" + slug))
                || stack.containers(slug, host).stream().anyMatch(c -> c.project().equals("zone-" + slug))) {
            return;
        }
        say(run, "creating the team's git and CI containers");
        var r = docker.compose(host, "zone-" + slug, render.zoneCompose(zone(slug)).toString(), "up", "-d");
        if (!r.ok()) {
            throw new IllegalStateException("starting git failed: " + r.stderr().strip());
        }
        stack.awaitForgejo(slug, host);
    }

    /**
     * Apps that should be running and have no containers. One with volumes starts when one of them was restored and
     * none is missing (never on an empty database); one without any comes back with git, where its image lives.
     * A failure is reported, not a reason to undo a restore whose data is already back and checked.
     */
    private List<String> createMissingApps(BackupRun run, Manifest m, List<Entry> wanted, Private p, String host) {
        String slug = run.slug;
        boolean git = wanted.stream().anyMatch(e -> e.name().equals("zone-" + slug + "-forgejo-data"));
        Set<String> there = stack.containers(slug, host).stream().map(Container::project).collect(Collectors.toSet());
        List<String> problems = new ArrayList<>();
        for (Deployment d : stack.deployments(slug)) {
            if (!d.running() || there.contains(d.project())) {
                continue;
            }
            List<Entry> its = m.volumes().stream().filter(e -> e.project().equals(d.project())).toList();
            boolean due = its.isEmpty() ? git
                    : its.stream().anyMatch(wanted::contains) && its.stream().allMatch(e -> volumes.exists(host, e.name()));
            if (!due) {
                continue;
            }
            say(run, "starting " + d.label());
            try {
                if (!appService.canRehome(slug, d.name(), d.channel())) {
                    p.composes().stream().filter(c -> c.app().equals(d.name()) && Channel.valueOf(c.channel()) == d.channel()).findFirst()
                            .ifPresent(c -> render.writeAppCompose(slug, d.name(), d.channel(), c.text()));
                }
                appService.rehome(slug, d.name(), d.channel(), true);
            } catch (RuntimeException e) {
                log.warn("restore of {}: {} did not start", slug, d.label(), e);
                problems.add(d.label() + " (" + e.getMessage() + ")");
            }
        }
        return problems;
    }

    // --- putting things right -------------------------------------------------------------------

    /** After a failure or a restart: data back as it was if a restore had begun replacing it, and the team running. */
    private void putRight(BackupRun run, String why) {
        String slug = run.slug;
        try {
            Target t = target();
            if (!run.platform()) {
                String host = host(slug);
                volumes.killHelpers(host, tag(slug));
                volumes.killHelpers(checkOn(t, slug), tag(slug));
                boolean undo = run.op == Op.RESTORE && (run.safetyDir != null || !run.created.isEmpty());
                if (undo) {
                    undo(run, t, host);
                    why += ". Everything was put back as it was before the restore";
                }
                String forgejo = "zone-" + slug + "-forgejo";
                boolean git = !run.stopped.isEmpty() && stack.containers(slug, host).stream()
                        .anyMatch(c -> c.name().equals(forgejo) && run.stopped.contains(c.id()));
                startStopped(run, host);
                if (git) {
                    stack.awaitForgejo(slug, host);
                }
            }
            lock.unlock(slug, MoveLock.BACKUP);
            try {   // only tidying up from here
                files.discard(t, run);
                if (!run.platform()) {
                    volumes.remove(checkOn(t, slug), BackupFiles.scratch(run));
                }
            } catch (RuntimeException e) {
                why += ". Part of the unfinished copy may be left on the backup node: " + e.getMessage();
            }
            set(run, State.FAILED, why + (run.platform() ? "" : ". The team is running as before"));
        } catch (Throwable e) {
            log.error("could not put {} right after a failed {}", slug, run.op, e);
            lock.unlock(slug, MoveLock.BACKUP);
            set(run, State.ATTENTION, why + ". Then putting the team back failed too: " + e.getMessage()
                    + (run.safetyDir == null ? "" : ". Its data from before the restore is safe in " + run.safetyDir)
                    + ". Fix the cause, then Try again");
        }
    }

    private void undo(BackupRun run, Target t, String host) {
        String slug = run.slug;
        Set<String> projects = files.manifest(t, run.dir).volumes().stream().filter(e -> run.volumes.contains(e.name()))
                .map(Entry::project).collect(Collectors.toSet());
        List<String> running = stack.containers(slug, host).stream().filter(c -> c.running() && projects.contains(c.project()))
                .sorted(Comparator.comparingInt(c -> -TeamStack.startRank(slug, c))).map(Container::id).toList();
        Set<String> again = new java.util.LinkedHashSet<>(run.stopped);
        again.addAll(running.reversed());
        run.stopped = List.copyOf(again);   // whatever ran before or during the restore runs again afterwards
        store.save(run);
        stack.stop(host, running);
        if (run.safetyDir != null) {
            replace(run, t, run.safetyDir, files.manifest(t, run.safetyDir).volumes(), host);
            store.putSecrets(slug, files.secrets(t, run.safetyDir).secrets());
        }
        for (String v : run.created) {   // did not exist before the restore
            var using = docker.docker(host, List.of("ps", "-aq", "--no-trunc", "--filter", "volume=" + v));
            using.stdout().lines().filter(id -> !id.isBlank()).forEach(id -> docker.docker(host, List.of("rm", id.strip())));
            volumes.remove(host, v);
        }
        Set<String> left = stack.containers(slug, host).stream().map(Container::id).collect(Collectors.toSet());
        run.stopped = run.stopped.stream().filter(left::contains).toList();
    }

    /** A control plane that died mid-run: finish the "putting right" it couldn't. */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        for (BackupRun run : store.open()) {
            if (run.state == State.ATTENTION) {
                continue;   // waits for someone to press Try again
            }
            if (run.state == State.QUEUED) {
                set(run, State.FAILED, "the control plane restarted before it began — nothing was touched");
            } else {
                worker.submit(() -> guarded(run, () -> lock.asOwner(run.slug, () -> putRight(run, "the control plane restarted"))));
            }
        }
    }

    // --- helpers --------------------------------------------------------------------------------

    /** Stops what runs in one compose project, written down first. The build engine has nothing to copy and stays up. */
    private void stopProject(BackupRun run, String host, String project) {
        String slug = run.slug;
        List<Container> running = stack.containers(slug, host).stream()
                .filter(c -> c.running() && c.project().equals(project) && !c.name().equals("zone-" + slug + "-dind"))
                .sorted(Comparator.comparingInt(c -> TeamStack.startRank(slug, c))).toList();
        if (running.isEmpty()) {
            return;
        }
        List<String> ids = running.stream().map(Container::id).toList();
        List<String> all = new ArrayList<>(run.stopped);
        all.addAll(ids);
        run.stopped = all;
        say(run, "stopping " + project);
        if (project.equals("zone-" + slug)) {
            docker.docker(host, List.of("exec", "-u", "git", "zone-" + slug + "-forgejo", "forgejo", "manager", "flush-queues"));
        }
        stack.stop(host, ids.reversed());
    }

    private void startStopped(BackupRun run, String host) {
        stack.start(host, run.stopped);
        run.stopped = List.of();
        store.save(run);
    }

    private String forgejoVersion(String slug, String host) {
        var r = docker.docker(host, List.of("run", "--rm", "--network", "none", "--entrypoint", "forgejo",
                zone(slug).forgejoImage(), "--version"));
        String v = VolumeCopier.version(r.stdout());
        if (!r.ok() || v.isEmpty()) {
            throw new IllegalStateException("couldn't read the team's Forgejo version: " + r.stderr().strip());
        }
        return v;
    }

    private static String tag(String slug) {
        return "backup-" + slug;
    }

    private Zone zone(String slug) {
        return zones.find(slug).orElseThrow(() -> new IllegalStateException("no such team: " + slug));
    }

    private String host(String slug) {
        return nodes.findById(zone(slug).node()).orElseThrow().dockerHost();
    }

    private LongConsumer progress(BackupRun run, String what) {
        long[] shown = {0};
        return bytes -> {
            if (System.nanoTime() - shown[0] > 1_000_000_000L) {
                shown[0] = System.nanoTime();
                say(run, what + ": " + human(bytes / 1024));
            }
        };
    }

    public static String human(long kb) {
        return VolumeCopier.human(kb);
    }

    private void say(BackupRun run, String message) {
        run.message = message;
        store.save(run);
    }

    private void done(BackupRun run, String message) {
        set(run, State.DONE, message);
        log.info("{} of {} done: {}", run.op, run.slug, message);
    }

    private void set(BackupRun run, State s, String message) {
        run.state = s;
        run.message = message;
        run.finishedAt = s.active() ? null : Instant.now();
        store.save(run);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
    }

    /** For the page: the server's clock, which the nightly time is in. */
    public static String serverZone() {
        return ZoneId.systemDefault().getId();
    }
}
