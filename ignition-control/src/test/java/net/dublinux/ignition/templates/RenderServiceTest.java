package net.dublinux.ignition.templates;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class RenderServiceTest {

    private static Map<String, Object> gitLabels(String entrypoint, String tlsLabels) throws Exception {
        String tmpl = new String(RenderServiceTest.class.getResourceAsStream("/compose/zone-compose.yml.tmpl").readAllBytes());
        String out = ComposeTemplate.substitute(tmpl, Map.ofEntries(
                Map.entry("ZONE_SLUG", "qb"), Map.entry("BASE_DOMAIN", "ignition.example"),
                Map.entry("CPU_FORGEJO", "1.0"), Map.entry("MEM_FORGEJO", "1g"),
                Map.entry("CPU_DIND", "1.0"), Map.entry("MEM_DIND", "1g"),
                Map.entry("CPU_RUNNER", "1.0"), Map.entry("MEM_RUNNER", "1g"),
                Map.entry("GIT_ENTRYPOINT", entrypoint), Map.entry("GIT_TLS_LABELS", tlsLabels),
                Map.entry("GIT_REQUIRE_SIGNIN", "true"), Map.entry("GIT_PUSH_CREATE_PRIVATE", "true"),
                Map.entry("FORGEJO_IMAGE", "codeberg.org/forgejo/forgejo:15.0"), Map.entry("RUNNER_IMAGE", "code.forgejo.org/forgejo/runner:13")));
        @SuppressWarnings("unchecked")
        var root = (Map<String, Object>) new Yaml().load(out);
        @SuppressWarnings("unchecked")
        var forgejo = (Map<String, Object>) ((Map<String, Object>) root.get("services")).get("forgejo");
        @SuppressWarnings("unchecked")
        var labels = (Map<String, Object>) forgejo.get("labels");
        return labels;
    }

    @Test
    void localNodeKeepsTlsAndWildcardCertLabels() throws Exception {
        var l = gitLabels("websecure", RenderService.gitTlsLabels("qb", "ignition.example"));
        assertThat(l.get("traefik.http.routers.zone-qb-git.entrypoints")).isEqualTo("websecure");
        assertThat(l.get("traefik.http.routers.zone-qb-git.tls")).isEqualTo("true");
        assertThat(l.get("traefik.http.routers.zone-qb-git.tls.certresolver")).isEqualTo("le");
        assertThat(l.get("traefik.http.routers.zone-qb-git.tls.domains[0].sans"))
                .isEqualTo("*.qb.ignition.example,*.apps.qb.ignition.example,*.dev.qb.ignition.example");
        assertThat(l.get("traefik.http.services.zone-qb-git.loadbalancer.server.port")).isEqualTo("3000");
    }

    @Test
    void nodeBehindTheEdgeIsPlainHttpWithNoTlsLabels() throws Exception {
        var l = gitLabels("web", "");
        assertThat(l.get("traefik.http.routers.zone-qb-git.entrypoints")).isEqualTo("web");
        assertThat(l.keySet()).noneMatch(k -> k.contains(".tls"));
        assertThat(l.get("traefik.http.services.zone-qb-git.loadbalancer.server.port")).isEqualTo("3000");
    }

    @Test
    void gitVisibilityVarsReachForgejoEnv() throws Exception {
        String tmpl = new String(RenderServiceTest.class.getResourceAsStream("/compose/zone-compose.yml.tmpl").readAllBytes());
        String out = ComposeTemplate.substitute(tmpl, Map.of("GIT_REQUIRE_SIGNIN", "false", "GIT_PUSH_CREATE_PRIVATE", "true"));
        assertThat(out).contains("FORGEJO__service__REQUIRE_SIGNIN_VIEW: \"false\"")
                .contains("FORGEJO__repository__DEFAULT_PUSH_CREATE_PRIVATE: \"true\"");
    }
}
