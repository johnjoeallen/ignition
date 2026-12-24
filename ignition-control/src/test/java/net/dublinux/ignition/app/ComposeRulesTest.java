package net.dublinux.ignition.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import net.dublinux.ignition.config.IgnitionProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

/** A team's compose.yaml runs on the node's own Docker daemon: these are ways out of the app that must stay shut. */
class ComposeRulesTest {

    private static final String WEB = "services:\n  web:\n    labels: {ignition.web: 'true'}\n";

    private static String build(String yaml, String env) {
        var p = new IgnitionProperties();
        p.setBaseDomain("ignition.example");
        return new AppComposeBuilder(p).build("red", "shop", Channel.RELEASE, "git.red.ignition.example/red/shop:v1",
                8080, yaml, env);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> service(String rendered, String name) {
        Map<String, Object> root = new Yaml().load(rendered);
        return (Map<String, Object>) ((Map<String, Object>) root.get("services")).get(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "privileged: true", "use_api_socket: true", "post_start: [{command: id, privileged: true}]",
            "pre_stop: [{command: id}]", "cgroup_parent: /", "uts: host", "cgroup: host", "runtime: runc",
            "group_add: [root]", "device_cgroup_rules: ['b 8:0 r']", "gpus: all", "external_links: [x]",
            "links: [x]", "provider: {type: model}", "label_file: /run/secrets/db_password", "network_mode: host",
            "volumes_from: [x]", "extends: {service: x}",
            "volumes: [{type: bind, source: /, target: /h}]", "volumes: ['/:/h']", "volumes: [{source: /, target: /h}]",
            "volumes: ['.:/h']" })
    void aServiceKeyThatReachesOutsideTheAppIsRejected(String line) {
        assertThatThrownBy(() -> build(WEB + "    " + line + "\n", null)).isInstanceOf(ComposeSpecException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "include: [/etc/hostname]", "secrets: {s: {file: /run/secrets/db_password}}",
            "networks: {other: {external: true, name: zone-blue}}", "networks: {other: {name: zone-blue}}",
            "networks: {other: {external: true}}" })
    void aTopLevelEntryThatReachesOutsideTheAppIsRejected(String top) {
        assertThatThrownBy(() -> build(WEB + top + "\n", null)).isInstanceOf(ComposeSpecException.class);
    }

    @Test
    void variablesComeOnlyFromTheAppsOwnValuesAndNothingIsLeftForComposeToFillIn() {
        String out = build(WEB + """
                    environment:
                      LEAK: ${IGN_SECRET_KEY}
                      BARE: $HOME
                      MINE: ${GREETING}-${MISSING:-fallback}
                      LITERAL: a$$b
                      IGN_USER_SECRET_PEPPER:
                """, "GREETING=hi\nPRICE=$5 ${IGN_SECRET_KEY}");
        @SuppressWarnings("unchecked")
        var env = (Map<String, Object>) service(out, "web").get("environment");
        assertThat(env).containsEntry("LEAK", "").containsEntry("BARE", "").containsEntry("MINE", "hi-fallback")
                .containsEntry("LITERAL", "a$$b").containsEntry("PRICE", "$$5 $${IGN_SECRET_KEY}")
                .doesNotContainKey("IGN_USER_SECRET_PEPPER");
    }

    @Test
    void aTeamsOwnRoutingAndUpdaterLabelsAndNamesOnTheSharedNetworkAreRemoved() {
        String out = build("""
                services:
                  web:
                    hostname: postgres
                    labels:
                      ignition.web: "true"
                      ignition.health.path: /health
                      team.note: keep
                      traefik.http.routers.steal.rule: Host(`git.blue.ignition.example`)
                      Traefik.http.routers.steal2.rule: Host(`ignition.example`)
                      com.docker.compose.project: zone-blue
                    networks:
                      traefik-public: {aliases: [ignition-control]}
                  db:
                    image: postgres:16
                    labels: {com.centurylinklabs.watchtower.enable: "true"}
                """, null);
        assertThat(out).contains("team.note", "ignition.health.path")
                .doesNotContain("steal", "git.blue", "zone-blue", "aliases", "hostname");
        assertThat(service(out, "db").get("labels")).isEqualTo(Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = { "postgres", "ignition-control", "forgejo", "smtp.example.com" })
    void theWebServiceCannotTakeANameThePlatformLooksUp(String name) {
        assertThatThrownBy(() -> build("services:\n  " + name + ":\n    labels: {ignition.web: 'true'}\n", null))
                .hasMessageContaining("can't be called");
    }

    @Test
    void aSidecarCannotPullFromAnotherTeamsRegistry() {
        assertThatThrownBy(() -> build(WEB + "  x:\n    image: GIT.blue.ignition.example.:443/blue/app:v1\n", null))
                .hasMessageContaining("another team");
        build(WEB + "  x:\n    image: git.red.ignition.example/red/other:v1\n  y:\n    image: ghcr.io/a/b:1\n", null);
    }

    @Test
    void anAppsOwnPrivateNetworkStillWorks() {
        build(WEB + "    networks: [back]\n  db:\n    image: postgres:16\n    networks: [back]\nnetworks: {back: {internal: true}}\n", null);
    }
}
