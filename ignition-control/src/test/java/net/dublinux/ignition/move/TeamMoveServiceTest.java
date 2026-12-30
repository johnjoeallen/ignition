package net.dublinux.ignition.move;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import net.dublinux.ignition.app.AppRepository;
import net.dublinux.ignition.app.AppService;
import net.dublinux.ignition.app.Channel;
import net.dublinux.ignition.app.DeployedApp;
import net.dublinux.ignition.app.DevDeploymentRepository;
import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.move.TeamMove.State;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.provisioning.ProvisioningService;
import net.dublinux.ignition.templates.RenderService;
import net.dublinux.ignition.traefik.TraefikDynamicConfig;
import net.dublinux.ignition.upgrade.ForgejoUpgradeService;
import net.dublinux.ignition.zone.QuotaService;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class TeamMoveServiceTest {

    public static final String OLD = "ssh://old";
    public static final String NEW = "ssh://new";

    /** Two nodes' Docker, as far as a move can see: containers (id = name) and volumes with their content. */
    public static class FakeDocker extends DockerCli {
        public record C(String project, boolean[] running) {}
        public final Map<String, Map<String, C>> containers = new LinkedHashMap<>(Map.of(OLD, new LinkedHashMap<>(), NEW, new LinkedHashMap<>()));
        public final Map<String, Map<String, String>> volumes = new LinkedHashMap<>(Map.of(OLD, new LinkedHashMap<>(), NEW, new LinkedHashMap<>()));
        public final List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
        public Predicate<String> failOn = c -> false;
        boolean corrupt;
        String newVersion = "15.0.14";
        public String mounts = "";

        public void add(String host, String name, String project, boolean running) {
            containers.get(host).put(name, new C(project, new boolean[] {running}));
        }

        public List<String> running(String host) {
            return containers.get(host).entrySet().stream().filter(e -> e.getValue().running()[0]).map(Map.Entry::getKey).toList();
        }

        private static Result ok(String out) { return new Result(0, out, ""); }

        @Override public Result docker(String host, List<String> a) {
            String cmd = String.join(" ", a);
            log.add(host + " " + cmd);
            if (failOn.test(host + " " + cmd)) {
                return new Result(1, "", "boom");
            }
            var cs = containers.get(host);
            var vs = volumes.get(host);
            String last = a.getLast();
            if (a.getFirst().equals("info")) { return ok(host + "\tlinux/x86_64\n"); }
            if (cmd.startsWith("volume ls") && cmd.contains("label=")) { return ok(String.join("\n", vs.keySet())); }
            if (cmd.startsWith("volume ls")) {
                return ok(vs.keySet().stream().filter(v -> cmd.endsWith("name=^" + v + "$")).collect(Collectors.joining("\n")));
            }
            if (cmd.startsWith("volume inspect")) {
                return ok(a.subList(2, a.size()).stream().map(v -> "{\"Name\":\"" + v + "\",\"Driver\":\"local\",\"Options\":null,"
                        + "\"Labels\":{\"com.docker.compose.project\":\"" + v.substring(0, v.startsWith("zone-") ? 7 : v.indexOf('_')) + "\"}}")
                        .collect(Collectors.joining(",", "[", "]")));
            }
            if (cmd.startsWith("volume create")) { vs.put(last, ""); return ok(last); }
            if (cmd.startsWith("volume rm")) { vs.remove(last); return ok(""); }
            if (cmd.startsWith("ps -a --no-trunc")) {
                return ok(cs.entrySet().stream().map(e -> e.getKey() + "\t" + e.getKey() + "\t" + e.getValue().project() + "\t"
                        + (e.getValue().running()[0] ? "running" : "exited")).collect(Collectors.joining("\n")));
            }
            if (cmd.startsWith("stop")) { cs.get(last).running()[0] = false; return ok(""); }
            if (cmd.startsWith("start")) { a.subList(1, a.size()).forEach(c -> cs.get(c).running()[0] = true); return ok(""); }
            if (cmd.startsWith("rm")) { a.forEach(cs::remove); return ok(""); }
            if (cmd.contains("State.Health")) { return ok(cs.containsKey(last) && cs.get(last).running()[0] ? "healthy" : "starting"); }
            if (cmd.contains(".Mounts")) { return ok(mounts); }
            if (cmd.contains("du -sk")) {
                StringBuilder b = new StringBuilder();
                for (int i = 0; i < a.stream().filter("-v"::equals).count(); i++) { b.append("100\t/v/").append(i).append('\n'); }
                return ok(b.toString());
            }
            if (cmd.contains("df -Pk")) { return ok("99999999\n"); }
            if (cmd.contains("sha256sum")) {
                String v = a.get(a.indexOf("-v") + 1).split(":")[0];
                return ok("3 meta " + vs.get(v));
            }
            if (cmd.endsWith("--version")) { return ok("forgejo version " + (host.equals(NEW) ? newVersion : "15.0.14") + "+gitea"); }
            return ok("");
        }

        @Override public Result compose(String host, String project, String file, String... args) {
            String cmd = "compose " + String.join(" ", args);
            log.add(host + " " + cmd);
            if (failOn.test(host + " " + cmd)) {
                return new Result(1, "", "boom");
            }
            add(host, project + "-forgejo", project, true);
            if (args.length == 2) {
                add(host, project + "-runner", project, true);
            }
            return ok("");
        }

        @Override public Result pipe(String fromHost, List<String> from, String toHost, List<String> to, LongConsumer p, Duration stall) {
            log.add(fromHost + " pipe " + String.join(" ", from));
            if (failOn.test(fromHost + " pipe " + String.join(" ", from))) {
                return new Result(1, "", "boom");
            }
            String v = from.get(from.indexOf("-v") + 1).split(":")[0];
            volumes.get(toHost).put(v, corrupt ? "garbage" : volumes.get(fromHost).get(v));
            p.accept(1024);
            return ok("");
        }
    }

    static class MemoryStore extends MoveStore {
        final List<TeamMove> moves = new ArrayList<>();
        final List<TeamMoveStep> steps = new ArrayList<>();
        final Zone[] zone;
        MemoryStore(Zone[] zone) { super(null, null, null, null); this.zone = zone; }
        @Override public void save(TeamMove m) { if (!moves.contains(m)) { moves.add(m); } }
        @Override public Optional<TeamMove> find(UUID id) { return moves.stream().filter(m -> m.id().equals(id)).findFirst(); }
        @Override public Optional<TeamMove> last(String slug) { return moves.isEmpty() ? Optional.empty() : Optional.of(moves.getLast()); }
        @Override public List<TeamMove> active() { return moves.stream().filter(m -> m.state().active()).toList(); }
        @Override public void switchNode(String slug, String node) { zone[0] = zoneOn(node); }
        @Override public boolean backedUpSince(String slug, java.time.Instant since) { return true; }
        @Override public List<TeamMoveStep> steps(UUID move) { return steps.stream().filter(s -> s.moveId().equals(move)).toList(); }
        @Override public void saveStep(TeamMoveStep s) { if (!steps.contains(s)) { steps.add(s); } }
    }

    public static Zone zoneOn(String node) {
        return new Zone("qb", node, "ignition.example", 3, 4, "git.qb.ignition.example",
                "https://git.qb.ignition.example/", "apps.qb.ignition.example");
    }

    final Zone[] zone = {zoneOn("old")};
    final FakeDocker docker = new FakeDocker();
    final MemoryStore store = new MemoryStore(zone);
    final MoveLock lock = MoveLock.none();
    final AppService appService = mock(AppService.class);
    final TraefikDynamicConfig traefik = mock(TraefikDynamicConfig.class);
    int gitStatus = 200;
    TeamMoveService svc;

    @BeforeEach
    void setUp() {
        docker.add(OLD, "zone-qb-forgejo", "zone-qb", true);
        docker.add(OLD, "zone-qb-dind", "zone-qb", true);
        docker.add(OLD, "zone-qb-runner", "zone-qb", true);
        docker.add(OLD, "web", "app-qb-shop", true);
        docker.add(OLD, "db", "app-qb-shop", true);
        docker.add(OLD, "asleep", "app-qb-idle", false);
        docker.add(OLD, "other", "zone-zz", true);   // someone else's
        docker.volumes.get(OLD).putAll(Map.of("zone-qb-forgejo-data", "repos", "zone-qb-dind-data", "cache",
                "app-qb-shop_db", "rows", "app-qb-gone_db", "orphan", "app-zz-x_db", "not ours"));

        var zones = mock(ZoneRepository.class);
        when(zones.find("qb")).thenAnswer(i -> Optional.of(zoneOn(zone[0].node())));   // a fresh copy each time, like JPA
        when(zones.findAll()).thenAnswer(i -> List.of(zone[0], new Zone("zz", "old", "b", 1, 1, "g", "f", "a")));
        var nodes = mock(NodeRepository.class);
        when(nodes.findById("old")).thenReturn(Optional.of(new Node("old", OLD, 8, 16, List.of(), Node.State.ACTIVE)));
        when(nodes.findById("new")).thenReturn(Optional.of(new Node("new", NEW, 8, 16, List.of(), Node.State.ACTIVE)));
        var apps = mock(AppRepository.class);
        var idle = new DeployedApp("qb", "idle", "old", "i:v1", 8080, "d");
        idle.markStopped();
        when(apps.findByZone("qb")).thenReturn(List.of(new DeployedApp("qb", "shop", "old", "s:v1", 8080, "d"), idle));
        var forgejo = mock(ForgejoClient.class);
        when(forgejo.get(any(), any())).thenAnswer(i -> new ForgejoClient.Response(
                zone[0].node().equals("new") ? gitStatus : 200, null));
        when(appService.canRehome(any(), any(), any())).thenReturn(true);
        when(appService.liveStates("qb")).thenReturn(Map.of("shop", true));
        var render = mock(RenderService.class);
        when(render.zoneCompose(any())).thenReturn(Path.of("/tmp/z.yml"));
        var quotas = mock(QuotaService.class);
        when(quotas.limits("qb")).thenReturn(new QuotaService(new IgnitionProperties(), null, null, null, null, null).defaults());

        var copier = new VolumeCopier(docker, "helper");
        var devApps = mock(DevDeploymentRepository.class);
        var stack = new TeamStack(copier, docker, zones, apps, devApps, forgejo);
        stack.pollMillis = 1;
        stack.tries = 3;
        svc = new TeamMoveService(store, lock, copier, docker, zones, nodes, apps, devApps, appService, render, traefik, forgejo,
                mock(ForgejoUpgradeService.class), mock(ProvisioningService.class), quotas, stack);
        svc.pollMillis = 1;
        svc.idlePollMillis = 1;
        svc.tries = 3;
    }

    TeamMove move() {
        svc.start("qb", "new");
        return settle();
    }

    TeamMove settle() {
        TeamMove m = store.moves.getLast();
        for (int i = 0; i < 5000 && m.state().active(); i++) {
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        assertThat(m.state().active()).as("still " + m.state()).isFalse();
        return m;
    }

    /** The promise: whatever happens, the node a team leaves loses no container and no volume before a confirm. */
    void nothingWasDeletedFromTheOldNode() {
        assertThat(docker.volumes.get(OLD)).containsEntry("zone-qb-forgejo-data", "repos").containsEntry("app-qb-shop_db", "rows")
                .containsEntry("zone-qb-dind-data", "cache").containsEntry("app-qb-gone_db", "orphan").containsEntry("app-zz-x_db", "not ours");
        assertThat(docker.containers.get(OLD)).hasSize(7);
        assertThat(docker.log).noneMatch(c -> c.startsWith(OLD) && (c.contains(" rm ") || c.contains("down") || c.contains("prune")));
        // and its volumes were never mounted writable
        assertThat(docker.log).noneMatch(c -> c.startsWith(OLD) && c.contains("-v ") && !c.contains(":ro"));
    }

    @Test
    void aMoveCopiesEverythingSwitchesAndLeavesTheOldNodeWhole() {
        TeamMove m = move();
        assertThat(m.state()).as(m.message()).isEqualTo(State.MOVED);
        assertThat(m.keptNode()).isEqualTo("old");
        assertThat(zone[0].node()).isEqualTo("new");
        // git, the app's database and the volume no container uses; not the build cache, not another team's
        assertThat(docker.volumes.get(NEW)).containsOnly(Map.entry("zone-qb-forgejo-data", "repos"),
                Map.entry("app-qb-shop_db", "rows"), Map.entry("app-qb-gone_db", "orphan"));
        assertThat(docker.running(OLD)).containsExactly("other");
        verify(appService).rehome("qb", "shop", Channel.RELEASE, true);
        verify(appService).rehome("qb", "idle", Channel.RELEASE, false);   // a stopped app stays stopped
        verify(traefik).syncZone(any());
        assertThat(lock.locked("qb")).isFalse();
        nothingWasDeletedFromTheOldNode();
    }

    @ParameterizedTest
    @ValueSource(strings = {"stop -t 60 db", "volume create", "pipe", "sha256sum", "compose up -d forgejo", "State.Health"})
    void aFailureBeforeTheSwitchPutsTheTeamBack(String step) {
        // the health check fails on the new node only; the rest fail wherever they run
        docker.failOn = c -> c.contains(step) && !(step.equals("State.Health") && c.startsWith(OLD));
        TeamMove m = move();
        assertThat(m.state()).as(m.message()).isEqualTo(State.ROLLED_BACK);
        assertThat(zone[0].node()).isEqualTo("old");
        assertThat(docker.running(OLD)).containsExactlyInAnyOrder("zone-qb-forgejo", "zone-qb-dind", "zone-qb-runner", "web", "db", "other");
        assertThat(docker.volumes.get(NEW)).isEmpty();
        assertThat(docker.containers.get(NEW)).isEmpty();
        assertThat(m.keptNode()).isNull();
        assertThat(lock.locked("qb")).isFalse();
        verify(appService, never()).rehome(any(), any(), any(), anyBoolean());
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void aCopyThatDiffersIsNeverSwitchedTo() {
        docker.corrupt = true;
        TeamMove m = move();
        assertThat(m.state()).isEqualTo(State.ROLLED_BACK);
        assertThat(m.message()).contains("differs from the original");
        assertThat(zone[0].node()).isEqualTo("old");
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void gitNotAnsweringOnTheNewNodeSwitchesBack() {
        gitStatus = 401;
        TeamMove m = move();
        assertThat(m.state()).isEqualTo(State.ROLLED_BACK);
        assertThat(zone[0].node()).isEqualTo("old");
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void anAppThatWontStartIsReportedButTheMoveStands() {
        org.mockito.Mockito.doThrow(new IllegalStateException("no image")).when(appService).rehome(any(), eq("shop"), any(), anyBoolean());
        TeamMove m = move();
        assertThat(m.state()).isEqualTo(State.MOVED);
        assertThat(m.message()).contains("with problems").contains("no image");
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void blockersStopAMoveBeforeAnythingIsTouched() {
        docker.newVersion = "15.0.9";
        assertThat(move().message()).contains("older than the team's 15.0.14").contains("nothing was changed");

        docker.newVersion = "15.0.14";
        docker.volumes.get(NEW).put("app-qb-shop_db", "precious");
        assertThat(move().message()).contains("never overwritten");
        assertThat(docker.volumes.get(NEW)).containsEntry("app-qb-shop_db", "precious");

        docker.volumes.get(NEW).clear();
        docker.mounts = "/web\tbind\t\t/data\n";
        assertThat(move().message()).contains("web mounts a host path at /data");
        assertThat(docker.running(OLD)).hasSize(6);
        assertThat(docker.log).noneMatch(c -> c.contains(" stop "));
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void anUnnamedVolumeIsAWarningTheAdminSeesFirst() {
        docker.mounts = "/db\tvolume\t" + "a".repeat(64) + "\t/var/lib/x\n";
        var p = svc.preflight("qb", "new");
        assertThat(p.blockers()).isEmpty();
        assertThat(p.warnings()).anyMatch(w -> w.contains("unnamed volume"));
        assertThat(p.running()).containsExactly("shop");
        assertThat(p.stopped()).containsExactly("idle");
    }

    @Test
    void theSandboxesUnusedVolumeIsNotWarnedAbout() {
        String id = "a".repeat(64);
        docker.mounts = "/zone-qb-dind\tvolume\t" + id + "\t/var/lib/docker\n";
        assertThat(svc.preflight("qb", "new").warnings()).noneMatch(w -> w.contains("unnamed volume"));
        // anything else unnamed there, or an app's own /var/lib/docker, is still said
        docker.mounts = "/zone-qb-dind\tvolume\t" + id + "\t/srv\n/web\tvolume\t" + id + "\t/var/lib/docker\n";
        assertThat(svc.preflight("qb", "new").warnings()).filteredOn(w -> w.contains("unnamed volume")).hasSize(2);
    }

    @Test
    void theCheckSeesAContainerStillRunningOnTheOldNodeAndAnAppThatDoesNotAnswer() {
        move();
        var good = svc.check("qb");
        assertThat(good.oldStopped()).isTrue();
        assertThat(good.kept()).isEqualTo("old");
        assertThat(good.items()).filteredOn(i -> i.label().equals("shop")).allMatch(TeamMoveService.CheckItem::ok);

        docker.containers.get(OLD).values().iterator().next().running()[0] = true;
        when(appService.liveStates("qb")).thenReturn(Map.of("shop", false));
        var bad = svc.check("qb");
        assertThat(bad.oldStopped()).isFalse();
        assertThat(bad.items()).filteredOn(i -> !i.ok()).extracting(TeamMoveService.CheckItem::label)
                .contains("Nothing of the team is running on old", "shop");
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void onlyATypedConfirmDeletesAndOnlyWhatWasMoved() {
        move();
        assertThatThrownBy(() -> svc.confirm("qb", "")).hasMessageContaining("type the team's name");
        assertThatThrownBy(() -> svc.start("qb", "old")).hasMessageContaining("isn't confirmed");
        nothingWasDeletedFromTheOldNode();

        svc.confirm("qb", "qb");
        TeamMove m = settle();
        assertThat(m.state()).as(m.message()).isEqualTo(State.CONFIRMED);
        assertThat(m.keptNode()).isNull();
        assertThat(docker.volumes.get(OLD)).containsOnlyKeys("app-zz-x_db");
        assertThat(docker.containers.get(OLD)).containsOnlyKeys("other");
        assertThat(docker.volumes.get(NEW)).containsEntry("zone-qb-forgejo-data", "repos");
    }

    @Test
    void confirmIsRefusedWhileTheLiveGitIsBrokenOrTheOldCopyIsRunning() {
        move();
        gitStatus = 500;
        assertThatThrownBy(() -> svc.confirm("qb", "qb")).hasMessageContaining("isn't answering");
        gitStatus = 200;
        docker.containers.get(OLD).get("db").running()[0] = true;
        svc.confirm("qb", "qb");
        TeamMove m = settle();
        assertThat(m.state()).isEqualTo(State.MOVED);
        assertThat(m.message()).contains("refusing: running on old");
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void goingBackRunsTheOldStackAndKeepsTheNewCopy() {
        move();
        svc.revert("qb");
        TeamMove m = settle();
        assertThat(m.state()).as(m.message()).isEqualTo(State.REVERTED);
        assertThat(m.keptNode()).isEqualTo("new");
        assertThat(zone[0].node()).isEqualTo("old");
        assertThat(docker.running(OLD)).hasSize(6).doesNotContain("asleep");
        assertThat(docker.running(NEW)).isEmpty();
        assertThat(docker.volumes.get(NEW)).hasSize(3);
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void aRestartRollsBackBeforeTheSwitchAndCarriesOnAfterIt() {
        TeamMove early = new TeamMove("qb", "old", "new");
        early.setFromContainers(List.of("zone-qb-forgejo", "web"));
        early.setCreatedVolumes(List.of("app-qb-shop_db"));
        early.setState(State.COPYING, "");
        docker.containers.get(OLD).get("zone-qb-forgejo").running()[0] = false;
        docker.volumes.get(NEW).put("app-qb-shop_db", "half");
        store.save(early);
        svc.recoverInterrupted();
        assertThat(settle().state()).isEqualTo(State.ROLLED_BACK);
        assertThat(docker.running(OLD)).contains("zone-qb-forgejo", "web");
        assertThat(docker.volumes.get(NEW)).isEmpty();

        TeamMove late = new TeamMove("qb", "old", "new");
        late.setKeptNode("old");
        late.setState(State.FINISHING, "");
        store.save(late);
        zone[0] = zoneOn("new");
        svc.recoverInterrupted();
        assertThat(settle().state()).isEqualTo(State.MOVED);
        assertThat(zone[0].node()).isEqualTo("new");
        nothingWasDeletedFromTheOldNode();
    }

    @Test
    void whileATeamIsLockedNothingElseGetsInAndRunningWorkIsWaitedFor() {
        var hold = lock.enter("qb");
        assertThat(lock.lock("qb", MoveLock.MOVE, Duration.ofMillis(20))).isFalse();
        hold.close();
        assertThat(lock.lock("qb", MoveLock.MOVE, Duration.ofMillis(20))).isTrue();
        assertThatThrownBy(() -> lock.enter("qb")).hasMessageContaining("being moved");
        lock.enter("zz").close();
        lock.asOwner("qb", () -> lock.enter("qb").close());
    }

    @Test
    void aProjectBelongsToTheTeamWithTheLongestMatchingName() {
        var slugs = List.of("red", "red-fox");
        assertThat(TeamStack.ownerOf("app-red-fox-web", slugs, Map.of())).isEqualTo("red-fox");
        assertThat(TeamStack.ownerOf("app-red-fox-web", slugs, Map.of("app-red-fox-web", "red"))).isEqualTo("red");
        assertThat(TeamStack.ownerOf("zone-red", slugs, Map.of())).isEqualTo("red");
        assertThat(TeamStack.ownerOf("zone-red-foxes", slugs, Map.of())).isNull();
        assertThat(TeamStack.ownerOf("jellyfin", slugs, Map.of())).isNull();
    }
}
