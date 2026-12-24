package net.dublinux.ignition.backup;

import static net.dublinux.ignition.move.TeamMoveServiceTest.NEW;
import static net.dublinux.ignition.move.TeamMoveServiceTest.OLD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongConsumer;

import net.dublinux.ignition.app.AppRepository;
import net.dublinux.ignition.app.AppService;
import net.dublinux.ignition.app.Channel;
import net.dublinux.ignition.app.DeployedApp;
import net.dublinux.ignition.app.DevDeploymentRepository;
import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.auth.AppUserRepository;
import net.dublinux.ignition.auth.MailService;
import net.dublinux.ignition.backup.BackupRun.State;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.move.MoveLock;
import net.dublinux.ignition.move.TeamMoveServiceTest;
import net.dublinux.ignition.move.TeamMoveServiceTest.FakeDocker;
import net.dublinux.ignition.move.TeamStack;
import net.dublinux.ignition.move.VolumeCopier;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.upgrade.ForgejoUpgradeService;
import net.dublinux.ignition.zone.ZoneRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BackupServiceTest {

    static class MemoryStore extends BackupStore {
        Settings settings = new Settings("new", null, "/srv/bk", "02:00", 2, null);
        final Map<UUID, BackupRun> runs = new LinkedHashMap<>();
        Map<String, String> secrets = new HashMap<>(Map.of("forgejo_token", "then"));
        MemoryStore() { super(null); }
        @Override public Optional<Settings> settings() { return Optional.ofNullable(settings); }
        @Override public void save(Settings s) { settings = s; }
        @Override public synchronized void save(BackupRun b) { runs.put(b.id, b); }
        @Override public synchronized Optional<BackupRun> find(UUID id) { return Optional.ofNullable(runs.get(id)); }
        @Override public synchronized List<BackupRun> open() {
            return runs.values().stream().filter(r -> r.state.active() || r.state == State.ATTENTION).toList();
        }
        @Override public Map<String, String> secrets(String slug) { return Map.copyOf(secrets); }
        @Override public void putSecrets(String slug, Map<String, String> s) { secrets.putAll(s); }
    }

    /** The backup folder in memory: directory -> file -> content. */
    class MemoryFiles extends BackupFiles {
        final Map<String, Map<String, String>> dirs = new LinkedHashMap<>();
        final Map<String, Manifest> manifests = new LinkedHashMap<>();
        final Map<String, Private> privates = new HashMap<>();
        final List<String> badUnpack = new ArrayList<>();   // "dir volume" that comes out wrong
        MemoryFiles() { super(docker, "helper"); }
        private String part(BackupRun r) { return "partial" + r.id; }
        @Override public void check(Target t) { }
        @Override public long freeKb(Target t) { return 99_999_999; }
        @Override public List<Stored> list(Target t) {
            return manifests.entrySet().stream().map(e -> new Stored(e.getKey(), e.getValue()))
                    .sorted(java.util.Comparator.comparing(Stored::dir).reversed()).toList();
        }
        @Override public Manifest manifest(Target t, String dir) { return manifests.get(dir); }
        @Override public Private secrets(Target t, String dir) { return privates.get(dir); }
        @Override public void begin(Target t, BackupRun r) { dirs.put(part(r), new HashMap<>()); }
        @Override public void store(Target t, BackupRun r, String file, boolean gzip, String host, List<String> from, LongConsumer p) {
            String v = file.replace(".tar.gz", "");
            // what is stored is what is there right now: a running app would be caught out
            assertThat(docker.volumes.get(host)).containsKey(v);
            stoppedWhileCopying.add(v + ":" + !docker.containers.get(host).entrySet().stream()
                    .filter(c -> v.startsWith(c.getValue().project() + "_") || v.startsWith(c.getValue().project() + "-"))
                    .anyMatch(c -> c.getValue().running()[0] && !c.getKey().endsWith("dind")));
            if (failStore) { throw new IllegalStateException("disk full"); }
            dirs.get(part(r)).put(v, docker.volumes.get(host).get(v));
        }
        @Override public void test(Target t, String dir, String volume) {
            if (!dirs.get(dir).containsKey(volume)) { throw new IllegalStateException("bad archive"); }
        }
        @Override public void unpack(Target t, BackupRun r, String dir, String tag, String host, String volume, LongConsumer p) {
            String content = dirs.get(dir == null ? part(r) : dir).get(volume);
            docker.volumes.get(host).put(dir == null ? scratch(r) : volume, badUnpack.contains(dir + " " + volume) ? "garbage" : content);
        }
        @Override public void finish(Target t, BackupRun r, String dir, Manifest m, Private p) {
            dirs.put(dir, dirs.remove(part(r)));
            manifests.put(dir, m);
            privates.put(dir, p);
        }
        @Override public void discard(Target t, BackupRun r) { dirs.remove(part(r)); }
        @Override public void delete(Target t, String dir) { dirs.remove(dir); manifests.remove(dir); }
    }

    final FakeDocker docker = new FakeDocker();
    final List<String> stoppedWhileCopying = new ArrayList<>();
    boolean failStore;
    final MemoryStore store = new MemoryStore();
    final MemoryFiles files = new MemoryFiles();
    final MoveLock lock = MoveLock.none();
    final MailService mail = mock(MailService.class);
    final AppService appService = mock(AppService.class);
    int gitStatus = 200;
    BackupService svc;
    static final String GIT = "zone-qb-forgejo-data";
    static final String DB = "app-qb-shop_db";

    @BeforeEach
    void setUp() {
        docker.add(OLD, "zone-qb-forgejo", "zone-qb", true);
        docker.add(OLD, "zone-qb-dind", "zone-qb", true);
        docker.add(OLD, "zone-qb-runner", "zone-qb", true);
        docker.add(OLD, "web", "app-qb-shop", true);
        docker.add(OLD, "db", "app-qb-shop", true);
        docker.add(OLD, "asleep", "app-qb-idle", false);
        docker.volumes.get(OLD).putAll(Map.of(GIT, "repos", "zone-qb-dind-data", "cache", "zone-qb-dind-rootless-data", "cache", DB, "rows"));
        svc = service();
    }

    BackupService service() {
        var zones = mock(ZoneRepository.class);
        when(zones.find("qb")).thenReturn(Optional.of(TeamMoveServiceTest.zoneOn("old")));
        when(zones.findAll()).thenReturn(List.of(TeamMoveServiceTest.zoneOn("old")));
        var nodes = mock(NodeRepository.class);
        when(nodes.findById("old")).thenReturn(Optional.of(new Node("old", OLD, 8, 16, List.of(), Node.State.ACTIVE)));
        when(nodes.findById("new")).thenReturn(Optional.of(new Node("new", NEW, 8, 16, List.of(), Node.State.ACTIVE)));
        var apps = mock(AppRepository.class);
        when(apps.findByZone("qb")).thenReturn(List.of(new DeployedApp("qb", "shop", "old", "s:v1", 8080, "d"),
                new DeployedApp("qb", "site", "old", "w:v1", 8080, "d")));   // an app with no volumes
        var forgejo = mock(ForgejoClient.class);
        when(forgejo.get(any(), any())).thenAnswer(i -> new ForgejoClient.Response(gitStatus, null));
        var render = mock(RenderService.class);
        when(render.appComposePath(any(), any(), any())).thenReturn(Path.of("target/no-such-dir/x.yml"));
        when(render.zoneCompose(any())).thenReturn(Path.of("/tmp/z.yml"));
        var users = mock(AppUserRepository.class);
        when(users.findByStatusOrderByCreatedAt(AppUser.Status.ACTIVE)).thenReturn(List.of(
                new AppUser("admin@example.com", AppUser.Status.ACTIVE, true, true), new AppUser("dev@example.com", AppUser.Status.ACTIVE, false, true)));
        var copier = new VolumeCopier(docker, "helper");
        var stack = new TeamStack(copier, docker, zones, apps, mock(DevDeploymentRepository.class), forgejo);
        stack.pollMillis = 1;
        stack.tries = 3;
        var s = new BackupService(store, files, stack, copier, lock, docker, zones, nodes, appService, render,
                mock(ForgejoUpgradeService.class), users, mail, "pg");
        s.idlePollMillis = 1;
        return s;
    }

    BackupRun settle(UUID id) {
        for (int i = 0; i < 5000 && store.find(id).orElseThrow().state.active(); i++) {
            sleep();
        }
        return store.find(id).orElseThrow();
    }

    static void sleep() {
        try {
            Thread.sleep(2);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    void everythingRunsAsBefore() {
        assertThat(docker.running(OLD)).containsExactlyInAnyOrder("zone-qb-forgejo", "zone-qb-dind", "zone-qb-runner", "web", "db");
        assertThat(lock.locked("qb")).isFalse();
    }

    @Test
    void aBackupCopiesEachAppStoppedAndIsTestedBeforeItCounts() {
        BackupRun r = settle(svc.backup("qb"));
        assertThat(r.state).as(r.message).isEqualTo(State.DONE);
        assertThat(files.dirs.get(r.dir)).isEqualTo(Map.of(GIT, "repos", DB, "rows"));   // no build cache
        assertThat(stoppedWhileCopying).containsExactlyInAnyOrder(GIT + ":true", DB + ":true");
        assertThat(docker.volumes.get(NEW)).isEmpty();   // the scratch volume is gone
        everythingRunsAsBefore();
        assertThat(docker.log).noneMatch(c -> c.startsWith(OLD) && c.contains("-v ") && !c.contains(":ro"));
        assertThat(docker.log).noneMatch(c -> c.contains("stop -t 60 zone-qb-dind"));
    }

    @Test
    void aFailedOrWrongCopyIsNoBackupAndTheTeamRuns() {
        failStore = true;
        BackupRun r = settle(svc.backup("qb"));
        assertThat(r.state).isEqualTo(State.FAILED);
        assertThat(r.message).contains("disk full").contains("running as before");
        everythingRunsAsBefore();
        failStore = false;
        files.badUnpack.add("null " + GIT);
        r = settle(svc.backup("qb"));
        assertThat(r.state).isEqualTo(State.FAILED);
        assertThat(r.message).contains("differs from the original");
        assertThat(files.dirs).isEmpty();
        assertThat(docker.volumes.get(NEW)).isEmpty();
        everythingRunsAsBefore();
    }

    @Test
    void aRestoreReplacesOnlyWhatWasChosenAndKeepsWhatWasThere() {
        String dir = settle(svc.backup("qb")).dir;
        docker.volumes.get(OLD).putAll(Map.of(GIT, "newer-repos", DB, "newer-rows"));
        assertThatThrownBy(() -> svc.restore(dir, List.of(DB), "")).hasMessageContaining("type the team's name");
        assertThatThrownBy(() -> svc.restore(dir, List.of("other_volume"), "qb")).hasMessageContaining("choose what");
        BackupRun r = settle(svc.restore(dir, List.of(DB), "qb"));
        assertThat(r.state).as(r.message).isEqualTo(State.DONE);
        assertThat(docker.volumes.get(OLD)).containsEntry(DB, "rows").containsEntry(GIT, "newer-repos");
        assertThat(files.dirs.get(r.safetyDir)).isEqualTo(Map.of(DB, "newer-rows"));
        everythingRunsAsBefore();
    }

    @Test
    void aFailedRestorePutsBackDataCredentialsAndContainers() {
        String dir = settle(svc.backup("qb")).dir;
        docker.volumes.get(OLD).putAll(Map.of(GIT, "newer-repos", DB, "newer-rows"));
        store.secrets.put("forgejo_token", "now");
        gitStatus = 401;   // the restored git doesn't answer
        BackupRun r = settle(svc.restore(dir, List.of(DB, GIT), "qb"));
        assertThat(r.state).as(r.message).isEqualTo(State.FAILED);
        assertThat(r.message).contains("put back as it was");
        assertThat(docker.volumes.get(OLD)).containsEntry(DB, "newer-rows").containsEntry(GIT, "newer-repos");
        assertThat(store.secrets).containsEntry("forgejo_token", "now");
        everythingRunsAsBefore();
    }

    @Test
    void whenPuttingBackFailsItSaysWhereTheDataIsAndCanBeRetried() {
        String dir = settle(svc.backup("qb")).dir;
        docker.volumes.get(OLD).put(DB, "newer-rows");
        files.badUnpack.add(dir + " " + DB);
        docker.failOn = c -> c.contains(" start ");
        BackupRun r = settle(svc.restore(dir, List.of(DB), "qb"));
        assertThat(r.state).isEqualTo(State.ATTENTION);
        assertThat(r.message).contains(r.safetyDir);
        assertThatThrownBy(() -> svc.backup("qb")).hasMessageContaining("needs attention");
        docker.failOn = c -> false;
        svc.retry(r.id);
        assertThat(settle(r.id).state).isEqualTo(State.FAILED);
        assertThat(docker.volumes.get(OLD)).containsEntry(DB, "newer-rows");
        everythingRunsAsBefore();
    }

    @Test
    void aRestoreBringsBackAVolumeThatIsGone() {
        String dir = settle(svc.backup("qb")).dir;
        docker.volumes.get(OLD).remove(DB);
        BackupRun r = settle(svc.restore(dir, List.of(DB), "qb"));
        assertThat(r.state).as(r.message).isEqualTo(State.DONE);
        assertThat(docker.volumes.get(OLD)).containsEntry(DB, "rows");
        assertThat(r.safetyDir).isNull();
    }

    @Test
    void aRestartStartsWhatABackupHadStoppedAndUndoesAHalfDoneRestore() {
        docker.containers.get(OLD).get("web").running()[0] = false;
        docker.containers.get(OLD).get("db").running()[0] = false;
        var b = new BackupRun(UUID.randomUUID(), BackupRun.Op.BACKUP, "manual", "qb");
        b.state = State.RUNNING;
        b.stopped = List.of("web", "db");
        store.save(b);
        svc = service();
        assertThatThrownBy(() -> lock.enter("qb")).hasMessageContaining("backed up or restored");
        svc.recoverInterrupted();
        assertThat(settle(b.id).state).isEqualTo(State.FAILED);
        everythingRunsAsBefore();

        String dir = settle(svc.backup("qb")).dir;
        docker.volumes.get(OLD).put(DB, "half");
        var r = new BackupRun(UUID.randomUUID(), BackupRun.Op.RESTORE, "restore", "qb");
        r.state = State.RUNNING;
        r.dir = dir;
        r.safetyDir = dir;
        r.volumes = List.of(DB);
        store.save(r);
        svc = service();
        svc.recoverInterrupted();
        assertThat(settle(r.id).state).isEqualTo(State.FAILED);
        assertThat(docker.volumes.get(OLD)).containsEntry(DB, "rows");
        everythingRunsAsBefore();
    }

    @Test
    void nightlyRunsOncePrunesOnlyNightliesAndMailsProblems() {
        for (String d : List.of("qb/20200101-020000-nightly", "qb/20200102-020000-nightly", "qb/20200101-120000-manual")) {
            files.manifests.put(d, new BackupFiles.Manifest(1, "qb", "nightly", "", "old", "", 0, List.of()));
        }
        LocalDate day = LocalDate.of(2026, 1, 1);
        svc.nightly(day, LocalTime.of(1, 59));
        assertThat(store.runs).isEmpty();
        svc.nightly(day, LocalTime.of(2, 1));
        svc.nightly(day, LocalTime.of(2, 2));
        assertThat(store.runs).hasSize(2);   // the team and Ignition's own database, once
        store.runs.keySet().forEach(this::settle);
        assertThat(files.manifests.keySet()).contains("qb/20200102-020000-nightly", "qb/20200101-120000-manual")
                .doesNotContain("qb/20200101-020000-nightly");
        svc.nightly(day.plusDays(1), LocalTime.of(9, 0));   // hours late: say so, don't stop teams at 9
        assertThat(store.runs).hasSize(2);
        verify(mail).sendBackupProblems(any(), org.mockito.ArgumentMatchers.argThat(p -> p.toString().contains("did not run")));
        verify(mail, never()).sendBackupProblems(org.mockito.ArgumentMatchers.eq("dev@example.com"), any());
    }

    @Test
    void aMoveAndABackupDontReleaseEachOthersLock() {
        assertThat(lock.lock("qb", MoveLock.MOVE, Duration.ZERO)).isTrue();
        assertThat(lock.lock("qb", MoveLock.BACKUP, Duration.ofMillis(10))).isFalse();
        lock.unlock("qb", MoveLock.BACKUP);
        assertThat(lock.locked("qb")).isTrue();
        lock.unlock("qb", MoveLock.MOVE);
        assertThat(lock.locked("qb")).isFalse();
    }

    @Test
    void pathsAndBackupNamesCantReachElsewhere() {
        for (String p : List.of("/", "relative", "/a/../b", "/a,readonly", "/a b", "/a;x")) {
            assertThatThrownBy(() -> BackupFiles.requirePath(p)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(BackupFiles.requirePath("/srv/ignition-backups/")).isEqualTo("/srv/ignition-backups");
        for (String d : List.of("qb", "../x/20260101-020000-nightly", "qb/.partial-1", "qb/20260101-020000-nightly/..", "qb/$(x)")) {
            assertThatThrownBy(() -> BackupFiles.requireDir(d)).isInstanceOf(IllegalArgumentException.class);
        }
        BackupFiles.requireDir("_platform/20260101-020000-nightly");
        BackupFiles.requireDir("red-fox/20260101-020000-before-restore");
    }

    @Test
    void overSshTheScriptArrivesAsOneQuotedArgumentAndTheMachineCantBeAnOption() {
        var c = BackupFiles.sshCommand("bk@nas.lan:2222", "printf '%s' x");
        assertThat(c).containsSequence("-p", "2222", "bk@nas.lan").endsWith("exec sh -c 'printf '\\''%s'\\'' x'");
        for (String bad : List.of("nas", "-oProxyCommand=x@y", "a@-b", "a@b;c", "a b@c", "a@b:port")) {
            assertThatThrownBy(() -> BackupFiles.requireSsh(bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void overSshABackupIsTestedOnTheTeamsNode() {
        store.settings = new BackupStore.Settings(null, "bk@nas", "/srv/bk", null, 2, null);
        BackupRun r = settle(svc.backup("qb"));
        assertThat(r.state).as(r.message).isEqualTo(State.DONE);
        assertThat(docker.log).anyMatch(l -> l.startsWith(OLD + " volume create") && l.contains("backup-check"));
        assertThat(docker.log).noneMatch(l -> l.startsWith(NEW));
        everythingRunsAsBefore();
    }

    @Test
    void aNodeThatLostTheTeamGetsEveryAppBackVolumesOrNot() {
        String dir = settle(svc.backup("qb")).dir;
        docker.containers.get(OLD).clear();
        docker.volumes.get(OLD).clear();
        BackupRun r = settle(svc.restore(dir, List.of(GIT, DB), "qb"));
        assertThat(r.state).as(r.message).isEqualTo(State.DONE);
        verify(appService).rehome("qb", "shop", Channel.RELEASE, true);
        verify(appService).rehome("qb", "site", Channel.RELEASE, true);
    }

    @Test
    void anAppIsNeverStartedOnAMissingDatabaseNorWithoutItsImages() {
        String dir = settle(svc.backup("qb")).dir;
        docker.containers.get(OLD).clear();
        docker.volumes.get(OLD).clear();
        BackupRun r = settle(svc.restore(dir, List.of(GIT), "qb"));
        assertThat(r.state).as(r.message).isEqualTo(State.DONE);
        verify(appService, never()).rehome("qb", "shop", Channel.RELEASE, true);
        verify(appService).rehome("qb", "site", Channel.RELEASE, true);
        org.mockito.Mockito.clearInvocations(appService);
        r = settle(svc.restore(dir, List.of(DB), "qb"));
        verify(appService).rehome("qb", "shop", Channel.RELEASE, true);
        verify(appService, never()).rehome("qb", "site", Channel.RELEASE, true);
    }

    @Test
    void anAppThatWontStartDoesNotUndoTheRestore() {
        String dir = settle(svc.backup("qb")).dir;
        docker.containers.get(OLD).clear();
        docker.volumes.get(OLD).clear();
        org.mockito.Mockito.doThrow(new IllegalStateException("no image")).when(appService)
                .rehome("qb", "site", Channel.RELEASE, true);
        BackupRun r = settle(svc.restore(dir, List.of(GIT, DB), "qb"));
        assertThat(r.state).as(r.message).isEqualTo(State.DONE);
        assertThat(r.message).contains("site (no image)");
        assertThat(docker.volumes.get(OLD)).containsEntry(DB, "rows").containsEntry(GIT, "repos");
        verify(appService).rehome("qb", "shop", Channel.RELEASE, true);
    }
}
