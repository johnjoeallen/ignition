package net.dublinux.ignition.upgrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.upgrade.ForgejoUpgrade.State;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ForgejoUpgradeServiceTest {

    static final String V11 = "codeberg.org/forgejo/forgejo:11";
    static final String V15 = "codeberg.org/forgejo/forgejo:15.0";

    /** Records every docker/compose command as one string; {@code failOn} makes a matching one fail. */
    static class FakeDocker extends DockerCli {
        final List<String> log = new ArrayList<>();
        Predicate<String> failOn = c -> false;
        String duOutput = "1000\n50000000\n";   // 1 MB used, ~50 GB free
        /** What `docker ps -q` in the team's dind returns, one entry per poll; the last one repeats. */
        final java.util.ArrayDeque<String> ps = new java.util.ArrayDeque<>();
        String runningId = "sha256:old";   // the image the team's forgejo container runs
        String latestId = "sha256:new";    // what the pulled tag points at now

        private Result answer(String cmd) {
            log.add(cmd);
            if (failOn.test(cmd)) {
                return new Result(1, "", "boom: " + cmd);
            }
            if (cmd.equals("compose exec -T dind docker ps -q")) {
                return new Result(0, ps.size() > 1 ? ps.poll() : ps.isEmpty() ? "" : ps.peek(), "");
            }
            if (cmd.startsWith("docker inspect -f {{.Image}} zone-qb-forgejo")) {
                return new Result(0, runningId + "\n", "");
            }
            if (cmd.startsWith("docker image inspect")) {
                return new Result(0, latestId + "\n", "");
            }
            if (cmd.contains("du -sk")) {
                return new Result(0, duOutput, "");
            }
            if (cmd.contains(" ps --format")) {
                return new Result(0, "forgejo healthy\nrunner running\n", "");
            }
            return new Result(0, "", "");
        }

        @Override public Result docker(String host, List<String> args) { return answer("docker " + String.join(" ", args)); }
        @Override public Result docker(String host, List<String> args, String stdin) { return docker(host, args); }
        @Override public Result compose(String host, String project, String file, String... args) {
            return answer("compose " + String.join(" ", args));
        }
        @Override public Result composeUp(String host, String project, String file) { return answer("compose up -d"); }
    }

    final JsonMapper json = JsonMapper.builder().build();
    FakeDocker docker;
    Zone zone;
    String forgejoVersion;
    boolean userBroken;
    Error crashOnce;   // thrown (once) by the next Forgejo API call
    final List<ForgejoUpgrade> rows = new ArrayList<>();
    final List<ForgejoUpgradeStep> stepRows = new ArrayList<>();
    ForgejoUpgradeService svc;
    IgnitionProperties props;

    JsonNode node(String j) {
        return json.readTree(j);
    }

    @BeforeEach
    void setUp() {
        docker = new FakeDocker();
        props = new IgnitionProperties();
        zone = new Zone("qb", "node-1", "ignition.example", 3, 4, "git.qb.ignition.example",
                "https://git.qb.ignition.example/", "apps.qb.ignition.example");
        zone.setForgejoImage(V11);
        forgejoVersion = "15.0.12+gitea-1.22.0";
        userBroken = false;

        var zones = mock(ZoneRepository.class);
        when(zones.find("qb")).thenReturn(Optional.of(zone));
        when(zones.save(any(Zone.class))).thenAnswer(i -> i.getArgument(0));
        when(zones.findAll()).thenAnswer(i -> List.of(zone));
        var nodes = mock(NodeRepository.class);
        when(nodes.findById(any())).thenReturn(Optional.empty());   // -> "local"
        var render = mock(RenderService.class);
        when(render.zoneCompose(any(Zone.class))).thenAnswer(i -> {
            docker.log.add("render " + ((Zone) i.getArgument(0)).forgejoImage());
            return Path.of("/tmp/compose.yml");
        });
        var forgejo = mock(ForgejoClient.class);
        when(forgejo.get(any(), any())).thenAnswer(i -> {
            if (crashOnce != null) {
                Error e = crashOnce;
                crashOnce = null;
                throw e;
            }
            String path = i.getArgument(1);
            if (path.equals("/version")) {
                return new ForgejoClient.Response(200, node("{\"version\":\"" + forgejoVersion + "\"}"));
            }
            // a broken admin API only counts while the new image is the one pinned
            return new ForgejoClient.Response(userBroken && zone.forgejoImage().equals(V15) ? 401 : 200, node("{}"));
        });
        var repo = mock(ForgejoUpgradeRepository.class);
        when(repo.save(any(ForgejoUpgrade.class))).thenAnswer(i -> {
            ForgejoUpgrade u = i.getArgument(0);
            if (!rows.contains(u)) {
                rows.add(u);
            }
            return u;
        });
        when(repo.findById(any())).thenAnswer(i -> rows.stream().filter(r -> r.id().equals(i.getArgument(0))).findFirst());
        when(repo.findByStateIn(any())).thenAnswer(i -> {
            java.util.Collection<State> s = i.getArgument(0);
            return rows.stream().filter(r -> s.contains(r.state())).toList();
        });
        when(repo.existsByZoneAndStateIn(any(), any())).thenAnswer(i -> {
            java.util.Collection<State> s = i.getArgument(1);
            return rows.stream().anyMatch(r -> r.zone().equals(i.getArgument(0)) && s.contains(r.state()));
        });
        when(repo.findFirstByZoneOrderByStartedAtDesc(any())).thenAnswer(i -> rows.stream()
                .filter(r -> r.zone().equals(i.getArgument(0))).reduce((a, b) -> b));

        var stepRepo = mock(ForgejoUpgradeStepRepository.class);
        when(stepRepo.save(any(ForgejoUpgradeStep.class))).thenAnswer(i -> {
            ForgejoUpgradeStep st = i.getArgument(0);
            if (!stepRows.contains(st)) {
                stepRows.add(st);
            }
            return st;
        });
        when(stepRepo.findByUpgradeIdOrderBySeq(any())).thenAnswer(i -> stepRows.stream()
                .filter(st -> st.upgradeId().equals(i.getArgument(0)))
                .sorted(java.util.Comparator.comparingInt(ForgejoUpgradeStep::seq)).toList());
        when(stepRepo.findByUpgradeIdAndKey(any(), any())).thenAnswer(i -> stepRows.stream()
                .filter(st -> st.upgradeId().equals(i.getArgument(0)) && st.key().equals(i.getArgument(1))).findFirst());
        when(stepRepo.countByUpgradeId(any())).thenAnswer(i -> (int) stepRows.stream()
                .filter(st -> st.upgradeId().equals(i.getArgument(0))).count());
        svc = new ForgejoUpgradeService(props, zones, nodes, render, docker, forgejo, repo, stepRepo);
        svc.healthTries = 2;
        svc.pollMillis = 0;
        svc.idlePollMillis = 0;
        svc.idleSettlePolls = 1;
        svc.idleWaitMillis = 200;
    }

    ForgejoUpgrade newRow() {
        var u = new ForgejoUpgrade("qb", V11, V15, ForgejoUpgradeService.restoreVolume("qb"));
        rows.add(u);
        return u;
    }

    /** label -> state of every step of the run, in order. */
    java.util.LinkedHashMap<String, String> stepStates(ForgejoUpgrade u) {
        var out = new java.util.LinkedHashMap<String, String>();
        stepRows.stream().filter(st -> st.upgradeId().equals(u.id()))
                .sorted(java.util.Comparator.comparingInt(ForgejoUpgradeStep::seq))
                .forEach(st -> out.put(st.key(), st.state().name()));
        return out;
    }

    int idx(String contains) {
        for (int i = 0; i < docker.log.size(); i++) {
            if (docker.log.get(i).contains(contains)) {
                return i;
            }
        }
        return -1;
    }

    // --- availability -----------------------------------------------------------------------

    @Test
    void anOldTeamHasAnUpgradeAvailableAndANewOneDoesNot() {
        assertThat(svc.availability(zone).available()).isTrue();
        assertThat(svc.availability(zone).reason()).contains("11").contains("15.0");
        zone.setForgejoImage(V15);
        var a = svc.availability(zone);
        assertThat(a.available()).isFalse();
        assertThat(a.reason()).contains("up to date");
    }

    @Test
    void noUpgradeWhileOneIsRunningOrAfterAFailedRollback() {
        var u = newRow();
        assertThat(svc.availability(zone).available()).isFalse();      // PRECHECK = active
        u.setState(State.ROLLBACK_FAILED, "x");
        assertThat(svc.availability(zone).reason()).contains("needs attention");
    }

    @Test
    void aTargetOutsideTheLtsListIsNeverOffered() {
        props.getForgejo().setLtsLines(new ArrayList<>(List.of("codeberg.org/forgejo/forgejo:15.0")));
        zone.setForgejoImage("codeberg.org/forgejo/forgejo:17.0");   // not in the list, but also not the target
        // availability only ever proposes the configured target; start() re-checks it is in the list
        assertThat(svc.availability(zone).target()).isEqualTo(V15);
        props.getForgejo().getLtsLines().clear();
        props.getForgejo().getLtsLines().add("codeberg.org/forgejo/forgejo:15.0");
        assertThatThrownBy(() -> svc.start("nope")).hasMessageContaining("no such team");
    }

    // --- the run ----------------------------------------------------------------------------

    @Test
    void successBacksUpBeforeTouchingTheImageThenPinsTheNewOne() {
        var u = newRow();
        svc.run(u.id());

        assertThat(u.state()).isEqualTo(State.DONE);
        assertThat(zone.forgejoImage()).isEqualTo(V15);
        assertThat(u.restoreReady()).isTrue();
        // order: pull, stop git, tar the volume, only then re-render with the new image and bring it up
        assertThat(idx("docker pull " + V15)).isLessThan(idx("compose stop runner forgejo"));
        assertThat(idx("compose stop runner forgejo")).isLessThan(idx("tar -C /data -cpf /restore/data.tar"));
        assertThat(idx("tar -C /data -cpf")).isLessThan(idx("render " + V15));
        assertThat(idx("render " + V15)).isLessThan(idx("compose up -d"));
        assertThat(docker.log).noneMatch(c -> c.contains("find /data -mindepth 1 -delete"));   // no restore
    }

    @Test
    void aFailedStartRestoresTheVolumeAndPutsTheOldImageBack() {
        docker.failOn = c -> c.equals("compose up -d") && zone.forgejoImage().equals(V15);
        var u = newRow();
        svc.run(u.id());

        assertThat(u.state()).isEqualTo(State.ROLLED_BACK);
        assertThat(u.message()).contains("restored");
        assertThat(zone.forgejoImage()).isEqualTo(V11);
        int restore = idx("find /data -mindepth 1 -delete && tar -C /data -xpf /restore/data.tar");
        assertThat(restore).isGreaterThan(idx("tar -C /data -cpf"));
        assertThat(docker.log.subList(restore, docker.log.size())).anyMatch(c -> c.equals("render " + V11));
    }

    @Test
    void aWrongVersionAfterTheUpgradeCountsAsAFailureAndRollsBack() {
        forgejoVersion = "11.0.16+gitea-1.22.0";   // the image changed but Forgejo isn't on the target line
        var u = newRow();
        svc.run(u.id());
        assertThat(u.state()).isEqualTo(State.ROLLED_BACK);
        assertThat(u.message()).contains("expected version 15.0");
        assertThat(zone.forgejoImage()).isEqualTo(V11);
    }

    @Test
    void aBrokenAdminApiAfterTheUpgradeRollsBack() {
        userBroken = true;
        var u = newRow();
        svc.run(u.id());
        assertThat(u.state()).isEqualTo(State.ROLLED_BACK);
        assertThat(u.message()).contains("admin API answers 401");
        assertThat(zone.forgejoImage()).isEqualTo(V11);
    }

    @Test
    void aFailedBackupNeverUpgradesAndLeavesTheTeamRunning() {
        docker.failOn = c -> c.contains("tar -C /data -cpf");
        var u = newRow();
        svc.run(u.id());

        assertThat(u.state()).isEqualTo(State.FAILED);
        assertThat(u.restoreReady()).isFalse();
        assertThat(zone.forgejoImage()).isEqualTo(V11);
        assertThat(docker.log).noneMatch(c -> c.contains("find /data -mindepth 1 -delete"));   // nothing to restore from
        assertThat(docker.log.get(docker.log.size() - 1)).isEqualTo("compose ps --format {{.Service}} {{.Health}}");
    }

    @Test
    void aFailedPullChangesNothingAtAll() {
        docker.failOn = c -> c.startsWith("docker pull");
        var u = newRow();
        svc.run(u.id());
        assertThat(u.state()).isEqualTo(State.FAILED);
        assertThat(docker.log).noneMatch(c -> c.contains("stop runner forgejo"));
        assertThat(zone.forgejoImage()).isEqualTo(V11);
    }

    @Test
    void notEnoughRoomStopsBeforeAnythingIsStopped() {
        docker.duOutput = "9000000\n1000\n";   // ~9 GB to copy, 1 MB free
        var u = newRow();
        svc.run(u.id());
        assertThat(u.state()).isEqualTo(State.FAILED);
        assertThat(u.message()).contains("not enough free space");
        assertThat(docker.log).noneMatch(c -> c.contains("stop runner forgejo"));
    }

    @Test
    void aRollbackThatFailsIsFlaggedAndKeepsTheRestorePoint() {
        docker.failOn = c -> (c.equals("compose up -d") && zone.forgejoImage().equals(V15))
                || c.contains("tar -C /data -xpf");
        var u = newRow();
        svc.run(u.id());
        assertThat(u.state()).isEqualTo(State.ROLLBACK_FAILED);
        assertThat(u.message()).contains("rollback failed").contains(u.restoreVolume());
        assertThat(svc.availability(zone).available()).isFalse();
    }

    @Test
    void aRestartMidUpgradeIsRolledBackFromTheRestorePoint() {
        var u = newRow();
        u.setState(State.UPGRADING, "x");
        u.setRestoreReady(true);
        zone.setForgejoImage(V15);
        svc.rollBack(u, "interrupted by a control-plane restart");
        assertThat(u.state()).isEqualTo(State.ROLLED_BACK);
        assertThat(zone.forgejoImage()).isEqualTo(V11);
    }

    // --- waiting for CI jobs ----------------------------------------------------------------------

    @Test
    void itWaitsForRunningJobsAndOnlyThenStopsGit() {
        docker.ps.add("job1\njob2\n");
        docker.ps.add("job1\n");
        docker.ps.add("");           // idle from here on
        svc.idleSettlePolls = 2;
        svc.idleWaitMillis = 5000;
        var u = newRow();
        svc.run(u.id());

        assertThat(u.state()).isEqualTo(State.DONE);
        long polls = docker.log.stream().filter(c -> c.equals("compose exec -T dind docker ps -q")).count();
        assertThat(polls).isGreaterThanOrEqualTo(5);   // 2 busy, then 2 settled idle, then the strict check under the lock
        // nothing was stopped until every poll said idle
        int lastBusyPoll = 2;
        int stopAt = idx("compose stop runner forgejo");
        assertThat(docker.log.subList(0, stopAt).stream().filter(c -> c.equals("compose exec -T dind docker ps -q")).count())
                .isGreaterThan(lastBusyPoll);
    }

    @Test
    void ifJobsNeverFinishItGivesUpAndChangesNothing() {
        docker.ps.add("job1\n");   // busy forever
        svc.idleWaitMillis = 30;
        svc.idlePollMillis = 5;
        var u = newRow();
        svc.run(u.id());

        assertThat(u.state()).isEqualTo(State.FAILED);
        assertThat(u.message()).contains("still running").contains("nothing was changed");
        assertThat(zone.forgejoImage()).isEqualTo(V11);
        assertThat(docker.log).noneMatch(c -> c.contains("stop runner forgejo"));
        assertThat(docker.log).noneMatch(c -> c.contains("tar -C /data"));
    }

    @Test
    void anUpgradeThatIsWaitingCanBeCancelled() throws Exception {
        docker.ps.add("job1\n");
        svc.idleWaitMillis = 10_000;
        svc.idlePollMillis = 5;
        var u = newRow();
        var t = new Thread(() -> svc.run(u.id()));
        t.start();
        for (int i = 0; i < 400 && u.state() != State.WAITING_FOR_JOBS; i++) {
            Thread.sleep(5);
        }
        assertThat(u.state()).isEqualTo(State.WAITING_FOR_JOBS);
        assertThat(u.message()).contains("1 CI job container is still running");
        svc.cancel("qb");
        t.join(3000);

        assertThat(t.isAlive()).isFalse();
        assertThat(u.state()).isEqualTo(State.CANCELLED);
        assertThat(docker.log).noneMatch(c -> c.contains("stop runner forgejo"));
        assertThat(zone.forgejoImage()).isEqualTo(V11);
        assertThatThrownBy(() -> svc.cancel("qb")).hasMessageContaining("no upgrade is waiting");
    }

    @Test
    void whileWaitingTheTeamIsNotOfferedAnotherUpgradeAndCannotBeMovedOrDestroyed() {
        var u = newRow();
        u.setState(State.WAITING_FOR_JOBS, "w");
        assertThat(svc.running("qb")).isTrue();
        assertThat(svc.availability(zone).available()).isFalse();
    }

    // --- patch upgrades ---------------------------------------------------------------------------

    private ForgejoUpgrade patchRow() {
        var u = new ForgejoUpgrade("qb", V15, V15, ForgejoUpgradeService.restoreVolume("qb"));
        rows.add(u);
        return u;
    }

    @Test
    void aNewerPatchIsOfferedOnlyAfterTheCheckFindsOne() {
        zone.setForgejoImage(V15);
        assertThat(svc.availability(zone).available()).isFalse();

        svc.refreshUpdates();   // running sha256:old, the pulled tag is sha256:new
        var a = svc.availability(zone);
        assertThat(a.available()).isTrue();
        assertThat(a.patch()).isTrue();
        assertThat(a.reason()).contains("newer patch of 15.0");
        assertThat(a.target()).isEqualTo(V15);   // same tag — the image behind it is what changed
        assertThat(docker.log).contains("docker pull " + V15);

        docker.latestId = docker.runningId;      // nothing newer
        svc.refreshUpdates();
        assertThat(svc.availability(zone).available()).isFalse();
    }

    @Test
    void anEolLineIsNotCheckedForPatches() {
        svc.refreshUpdates();   // the team is on :11, which is not an LTS line we offer
        assertThat(docker.log).noneMatch(c -> c.startsWith("docker pull"));
        assertThat(svc.availability(zone).patch()).isFalse();
    }

    @Test
    void aPatchUpgradeKeepsTheTagAndSaysSo() {
        zone.setForgejoImage(V15);
        var u = patchRow();
        svc.run(u.id());
        assertThat(u.state()).isEqualTo(State.DONE);
        assertThat(u.message()).contains("newest 15.0 patch");
        assertThat(zone.forgejoImage()).isEqualTo(V15);
        assertThat(u.fromImageId()).isEqualTo("sha256:old");   // recorded before the pull moved the tag
        assertThat(idx("docker inspect -f {{.Image}}")).isLessThan(idx("docker pull"));
    }

    @Test
    void rollingBackAPatchRetagsTheExactPreviousImageAndDoesNotPullAgain() {
        zone.setForgejoImage(V15);
        forgejoVersion = "14.0.0";   // the new patch image comes up wrong
        var u = patchRow();
        svc.run(u.id());

        assertThat(u.state()).isEqualTo(State.ROLLED_BACK);
        int tagBack = idx("docker tag sha256:old " + V15);
        assertThat(tagBack).isGreaterThan(idx("tar -C /data -xpf"));
        assertThat(docker.log.subList(tagBack, docker.log.size())).contains("compose up -d --remove-orphans");
        // after the retag nothing pulls (a pull would move the tag straight back to the broken image)
        assertThat(docker.log.subList(tagBack, docker.log.size())).noneMatch(c -> c.startsWith("docker pull"));
        assertThat(docker.log.subList(tagBack, docker.log.size())).noneMatch(c -> c.equals("compose up -d"));
    }

    // --- the progress panel -----------------------------------------------------------------------

    @Test
    void aSuccessfulRunShowsEveryStepDone() {
        var u = newRow();
        svc.run(u.id());
        assertThat(stepStates(u)).containsExactly(
                java.util.Map.entry("pull", "DONE"), java.util.Map.entry("wait", "DONE"),
                java.util.Map.entry("space", "DONE"), java.util.Map.entry("stop", "DONE"),
                java.util.Map.entry("snapshot", "DONE"), java.util.Map.entry("start", "DONE"),
                java.util.Map.entry("health", "DONE"), java.util.Map.entry("verify", "DONE"));
        var p = svc.progress("qb").orElseThrow();
        assertThat(p.terminal()).isTrue();
        assertThat(p.steps()).extracting(ForgejoUpgradeService.StepView::label).contains(
                "Pulling the 15.0 image", "Waiting for CI jobs to finish", "Snapshotting the data volume",
                "Starting Forgejo 15.0 (migrates the database)", "Verifying the version and the admin API");
        assertThat(p.steps().get(7).detail()).contains("Forgejo 15.0.12");
    }

    @Test
    void aFailureMarksTheStepThatFailedSkipsTheRestAndAppendsTheRollback() {
        forgejoVersion = "11.0.16+gitea-1.22.0";   // verify fails
        var u = newRow();
        svc.run(u.id());
        var st = stepStates(u);
        assertThat(st.get("snapshot")).isEqualTo("DONE");
        assertThat(st.get("start")).isEqualTo("DONE");
        assertThat(st.get("health")).isEqualTo("DONE");
        assertThat(st.get("verify")).isEqualTo("FAILED");
        assertThat(st.get("restore")).isEqualTo("DONE");
        assertThat(st.get("restart")).isEqualTo("DONE");
        assertThat(st.get("reverify")).isEqualTo("DONE");
        assertThat(st.keySet()).containsSubsequence("verify", "restore", "restart", "reverify");   // appended after the plan
        var p = svc.progress("qb").orElseThrow();
        assertThat(p.state()).isEqualTo("ROLLED_BACK");
        assertThat(p.steps().stream().filter(x -> x.state().equals("FAILED")).findFirst().orElseThrow().detail())
                .contains("expected version 15.0");
    }

    @Test
    void aFailureBeforeAnythingChangedSkipsTheRemainingSteps() {
        docker.failOn = c -> c.startsWith("docker pull");
        var u = newRow();
        svc.run(u.id());
        var st = stepStates(u);
        assertThat(st.get("pull")).isEqualTo("FAILED");
        assertThat(st.get("wait")).isNull();   // never got that far (steps are only pre-created by start())
        assertThat(st).doesNotContainValue("RUNNING");
        assertThat(st).doesNotContainKey("restore");   // no rollback steps: nothing was changed
    }

    @Test
    void theWaitStepShowsHowManyJobsAreRunning() {
        docker.ps.add("job1\njob2\n");
        docker.ps.add("");
        svc.idleWaitMillis = 5000;
        var u = newRow();
        svc.run(u.id());
        assertThat(u.state()).isEqualTo(State.DONE);
        // the live detail was set while it waited, then replaced by the final one
        assertThat(stepRows.stream().filter(x -> x.key().equals("wait")).findFirst().orElseThrow().detail())
                .isEqualTo("no CI jobs running");
    }

    @Test
    void cancellingSkipsTheWaitAndEverythingAfterIt() throws Exception {
        docker.ps.add("job1\n");
        svc.idleWaitMillis = 10_000;
        svc.idlePollMillis = 5;
        var u = newRow();
        for (String k : List.of("pull", "wait", "space", "stop", "snapshot", "start", "health", "verify")) {
            stepRows.add(new ForgejoUpgradeStep(u.id(), stepRows.size(), k, k));
        }
        var t = new Thread(() -> svc.run(u.id()));
        t.start();
        for (int i = 0; i < 400 && u.state() != State.WAITING_FOR_JOBS; i++) {
            Thread.sleep(5);
        }
        svc.cancel("qb");
        t.join(3000);
        var st = stepStates(u);
        assertThat(st.get("pull")).isEqualTo("DONE");
        assertThat(st.get("wait")).isEqualTo("SKIPPED");
        assertThat(st.get("stop")).isEqualTo("SKIPPED");
        assertThat(svc.progress("qb").orElseThrow().state()).isEqualTo("CANCELLED");
    }

    @Test
    void okRecordsThatTheResultWasSeenButOnlyOnceFinished() {
        var u = newRow();
        svc.acknowledge("qb");                       // still running: ignored
        assertThat(u.acknowledged()).isFalse();
        svc.run(u.id());
        assertThat(svc.progress("qb").orElseThrow().acknowledged()).isFalse();
        svc.acknowledge("qb");
        assertThat(u.acknowledged()).isTrue();
    }

    // --- a run can never be left "running" with nobody working on it -------------------------------

    private static void age(ForgejoUpgrade u, java.time.Duration by) throws Exception {
        var f = ForgejoUpgrade.class.getDeclaredField("startedAt");
        f.setAccessible(true);
        f.set(u, java.time.Instant.now().minus(by));
    }

    @Test
    void anErrorThatEscapesTheRunRollsAnExecutingRunBackInsteadOfLeavingItRunning() {
        crashOnce = new StackOverflowError("boom");   // not an Exception: skips every catch (Exception) in the run
        var u = newRow();
        svc.run(u.id());
        assertThat(u.state()).isEqualTo(State.ROLLED_BACK);
        assertThat(u.state().active()).isFalse();
        assertThat(zone.forgejoImage()).isEqualTo(V11);
        assertThat(u.message()).contains("unexpected error");
    }

    @Test
    void aRunThatLostItsWorkerIsCleanedUpButARecentOneIsLeftAlone() throws Exception {
        var waiting = newRow();
        waiting.setState(State.WAITING_FOR_JOBS, "w");
        svc.reapLostRuns();                                  // started just now: someone may be about to work on it
        assertThat(waiting.state()).isEqualTo(State.WAITING_FOR_JOBS);

        age(waiting, java.time.Duration.ofMinutes(10));
        svc.reapLostRuns();                                  // old, and no worker: nothing changed yet, so just fail it
        assertThat(waiting.state()).isEqualTo(State.FAILED);
        assertThat(waiting.message()).contains("lost its worker").contains("nothing was changed");
        assertThat(svc.availability(zone).available()).isTrue();   // the team can be upgraded again
    }

    @Test
    void anExecutingRunThatLostItsWorkerIsRolledBack() throws Exception {
        var u = newRow();
        u.setState(State.UPGRADING, "x");
        u.setRestoreReady(true);
        zone.setForgejoImage(V15);
        age(u, java.time.Duration.ofMinutes(10));
        svc.reapLostRuns();
        for (int i = 0; i < 200 && u.state().active(); i++) {
            Thread.sleep(10);
        }
        assertThat(u.state()).isEqualTo(State.ROLLED_BACK);
        assertThat(zone.forgejoImage()).isEqualTo(V11);
    }
}
