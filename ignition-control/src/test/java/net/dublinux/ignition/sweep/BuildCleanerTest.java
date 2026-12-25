package net.dublinux.ignition.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import tools.jackson.databind.ObjectMapper;
import net.dublinux.ignition.app.AppRepository;
import net.dublinux.ignition.app.DeployedApp;
import net.dublinux.ignition.app.DevDeploymentRepository;
import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.move.MoveLock;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.junit.jupiter.api.Test;

class BuildCleanerTest {

    private static final String SHA = "a".repeat(40);
    private static final String DEPLOYED_SHA = "b".repeat(40);
    private static final String NEW_SHA = "c".repeat(40);

    private static String version(String tag, int daysOld) {
        return "{\"name\":\"shop\",\"version\":\"%s\",\"created_at\":\"%s\"}"
                .formatted(tag, Instant.now().minus(daysOld, ChronoUnit.DAYS));
    }

    @Test
    void removesOnlyOldPipelineImagesThatNothingRunsFrom() throws Exception {
        var zones = mock(ZoneRepository.class);
        var zone = mock(Zone.class);
        when(zone.slug()).thenReturn("red");
        when(zone.node()).thenReturn("n1");
        when(zone.gitHost()).thenReturn("git.red.example");
        when(zones.findAll()).thenReturn(List.of(zone));
        var nodes = mock(NodeRepository.class);
        when(nodes.findById("n1")).thenReturn(Optional.empty());
        var apps = mock(AppRepository.class);
        when(apps.findByZone("red")).thenReturn(List.of(
                new DeployedApp("red", "shop", "n1", "git.red.example/red/shop:v1.0.0", 8080, "d1"),
                new DeployedApp("red", "shop-pr-1", "n1", "git.red.example/red/shop:" + DEPLOYED_SHA, 8080, "d2")));

        var page = new ObjectMapper().readTree("[" + String.join(",",
                version("v1.0.0", 60), version("v1.1.0", 50), version("v1.2.0", 40),
                version(SHA, 30), version(DEPLOYED_SHA, 30), version(NEW_SHA, 1),
                version("pr-4", 30), version("latest", 30), version("my-tag", 30)) + "]");
        var forgejo = mock(ForgejoClient.class);
        when(forgejo.get(anyString(), contains("page=1"))).thenReturn(new ForgejoClient.Response(200, page));
        when(forgejo.get(anyString(), contains("page=2")))
                .thenReturn(new ForgejoClient.Response(200, new ObjectMapper().readTree("[]")));
        List<String> deleted = new ArrayList<>();
        doAnswer(c -> {
            String path = c.getArgument(1);
            deleted.add(path.substring(path.lastIndexOf('/') + 1));
            return new ForgejoClient.Response(204, null);
        }).when(forgejo).delete(anyString(), anyString());

        List<String> commands = new ArrayList<>();
        var docker = mock(DockerCli.class);
        when(docker.docker(any(), any())).thenAnswer(c -> {
            String args = String.join(" ", c.<List<String>>getArgument(1));
            commands.add(args);
            return new DockerCli.Result(0, args.startsWith("image ls")
                    ? "git.red.example/red/shop:v1.0.0\ngit.red.example/red/shop:v1.1.0\nnginx:1.27\n" : "", "");
        });

        var props = new IgnitionProperties();
        props.getCleanup().setKeepReleases(1);
        new BuildCleaner(props, zones, nodes, apps, mock(DevDeploymentRepository.class), forgejo, docker,
                MoveLock.none()).cleanNow();

        assertThat(deleted).containsExactlyInAnyOrder("v1.1.0", SHA);
        assertThat(commands).contains("exec zone-red-dind docker builder prune -af --filter until=24h");
        assertThat(commands).filteredOn(c -> c.startsWith("image rm"))
                .containsExactly("image rm git.red.example/red/shop:v1.1.0");
    }
}
