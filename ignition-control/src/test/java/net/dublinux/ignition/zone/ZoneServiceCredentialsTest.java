package net.dublinux.ignition.zone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.forgejo.ForgejoClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Forgejo 15 refuses to store a secret named {@code FORGEJO_TOKEN} (400 "invalid secret name"; 11 accepted it), so
 * repos seeded after that upgrade had no registry credential and every CI push died with
 * {@code unauthorized: reqPackageAccess}. These pin the fix: a name Forgejo accepts, and a failure that is not silent.
 */
class ZoneServiceCredentialsTest {

    final JsonMapper json = JsonMapper.builder().build();
    final List<String> puts = new ArrayList<>();
    final List<String> posts = new ArrayList<>();
    ForgejoClient forgejo;
    ZoneService svc;
    Zone zone;
    boolean refuseNewName;

    @BeforeEach
    void setUp() {
        forgejo = mock(ForgejoClient.class);
        when(forgejo.put(anyString(), anyString(), any())).thenAnswer(i -> {
            String path = i.getArgument(1);
            puts.add(path);
            String name = path.substring(path.lastIndexOf('/') + 1);
            boolean reserved = !ZoneService.validSecretName(name);                   // what a real Forgejo 15 answers
            boolean refused = reserved || (refuseNewName && name.equals(ZoneService.REGISTRY_TOKEN_SECRET));
            return new ForgejoClient.Response(refused ? 400 : 201, json.readTree(refused ? "{\"message\":\"invalid secret name\"}" : "{}"));
        });
        when(forgejo.post(anyString(), anyString(), any())).thenAnswer(i -> {
            posts.add(i.getArgument(1));
            return new ForgejoClient.Response(201, json.readTree("{}"));
        });
        when(forgejo.getAsUser(anyString(), anyString(), anyString()))
                .thenReturn(new ForgejoClient.Response(200, json.readTree("[]")));   // the CI token still works
        var zones = mock(ZoneRepository.class);
        when(zones.secret(anyString(), anyString())).thenAnswer(i -> "value-of-" + i.getArgument(1));
        zone = new Zone("qb", "node-1", "ignition.example", 3, 4, "git.qb.ignition.example",
                "https://git.qb.ignition.example/", "apps.qb.ignition.example");
        when(zones.find("qb")).thenReturn(Optional.of(zone));
        var props = new IgnitionProperties();
        props.setPublicUrl("https://ignition.example");
        svc = new ZoneService(zones, null, null, null, forgejo, null, null, null, null, null, props, null);
    }

    @Test
    void theRegistryTokenIsStoredUnderANameForgejoAccepts() {
        assertThat(ZoneService.validSecretName("FORGEJO_TOKEN")).isFalse();   // the old name, refused by 15
        assertThat(ZoneService.validSecretName("GITEA_TOKEN")).isFalse();
        assertThat(ZoneService.validSecretName("GITHUB_TOKEN")).isFalse();
        assertThat(ZoneService.validSecretName(ZoneService.REGISTRY_TOKEN_SECRET)).isTrue();
        assertThat(ZoneService.validSecretName("DEPLOY_TOKEN")).isTrue();

        assertThat(svc.seedDeployConfig("qb", "web", zone)).isTrue();

        List<String> secrets = puts.stream().filter(p -> p.contains("/actions/secrets/")).toList();
        assertThat(secrets).anyMatch(p -> p.endsWith("/actions/secrets/IGNITION_FORGE_TOKEN"));
        assertThat(secrets).anyMatch(p -> p.endsWith("/actions/secrets/DEPLOY_TOKEN"));
        assertThat(secrets).noneMatch(p -> p.endsWith("/FORGEJO_TOKEN"));
        assertThat(posts).anyMatch(p -> p.endsWith("/actions/variables/REGISTRY_USER"));
    }

    @Test
    void ciIsNeverGivenTheBotsToken() {
        svc.seedDeployConfig("qb", "web", zone);

        var sent = org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        org.mockito.Mockito.verify(forgejo).put(org.mockito.ArgumentMatchers.eq("qb"),
                org.mockito.ArgumentMatchers.endsWith("/actions/secrets/IGNITION_FORGE_TOKEN"), sent.capture());
        assertThat(sent.getValue().get("data")).isEqualTo("value-of-ci_token");
    }

    @Test
    void noRegistrySecretIsStoredWhenTheCiAccountCannotBeMade() {
        when(forgejo.getAsUser(anyString(), anyString(), anyString()))
                .thenReturn(new ForgejoClient.Response(401, json.readTree("{}")));
        when(forgejo.get(anyString(), anyString())).thenReturn(new ForgejoClient.Response(404, json.readTree("{}")));
        when(forgejo.post(anyString(), anyString(), any()))
                .thenReturn(new ForgejoClient.Response(500, json.readTree("{}")));

        assertThat(svc.seedDeployConfig("qb", "web", zone)).isFalse();
        assertThat(puts).noneMatch(p -> p.endsWith("/IGNITION_FORGE_TOKEN"));
    }

    @Test
    void aSecretForgejoRefusesIsReportedNotSwallowed() {
        refuseNewName = true;
        assertThat(svc.seedDeployConfig("qb", "web", zone)).isFalse();
    }

    @Test
    void theSeededWorkflowsReadTheNewSecretFirstAndOnlyFallBackToTheOldOne() throws IOException {
        for (String wf : List.of("deploy.yml", "pr-preview.yml")) {
            String text;
            try (var in = getClass().getResourceAsStream("/scaffold/" + wf)) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            // every use of the legacy name is behind the new one — never the only credential
            var uses = Pattern.compile("secrets\\.FORGEJO_TOKEN").matcher(text);
            int n = 0;
            while (uses.find()) {
                n++;
                String before = text.substring(Math.max(0, uses.start() - 40), uses.start());
                assertThat(before).as(wf + " use #" + n).contains("secrets.IGNITION_FORGE_TOKEN ||");
            }
            assertThat(text).as(wf).contains("secrets.IGNITION_FORGE_TOKEN");
        }
        // the registry login must still end in github.token only as the very last resort
        String deploy;
        try (var in = getClass().getResourceAsStream("/scaffold/deploy.yml")) {
            deploy = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(deploy).contains("secrets.IGNITION_FORGE_TOKEN || secrets.FORGEJO_TOKEN || github.token");
    }

    @Test
    void theSeededWorkflowsNeverBuildFromOldLayers() throws IOException {
        for (String wf : List.of("deploy.yml", "pr-preview.yml")) {
            try (var in = getClass().getResourceAsStream("/scaffold/" + wf)) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).as(wf).contains("docker build --pull --no-cache ");
            }
        }
    }
}
