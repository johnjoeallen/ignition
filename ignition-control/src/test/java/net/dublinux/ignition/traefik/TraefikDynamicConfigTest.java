package net.dublinux.ignition.traefik;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class TraefikDynamicConfigTest {

    @SuppressWarnings("unchecked")
    @Test
    void edgeRouteSendsTheZonesHostsToTheNodesInternalTraefikAndAsksForTheCerts() {
        String yaml = TraefikDynamicConfig.zoneEdgeConfig("triplej", "ignition.example", "10.44.0.12");
        var http = (Map<String, Object>) ((Map<String, Object>) new Yaml().load(yaml)).get("http");
        var router = (Map<String, Object>) ((Map<String, Object>) http.get("routers")).get("zone-triplej-edge");

        assertThat((String) router.get("rule"))
                .contains("Host(`git.triplej.ignition.example`)")
                .contains("HostRegexp(`^[a-z0-9-]+[.](apps|dev)[.]triplej[.]ignition[.]example$`)");
        assertThat(router.get("entryPoints")).isEqualTo(List.of("websecure"));
        // above the wake-page catch-all (priority 1)
        assertThat(router.get("priority")).isEqualTo(100);

        var tls = (Map<String, Object>) router.get("tls");
        assertThat(tls.get("certResolver")).isEqualTo("le");
        var dom = ((List<Map<String, Object>>) tls.get("domains")).get(0);
        assertThat(dom.get("main")).isEqualTo("triplej.ignition.example");
        assertThat((List<String>) dom.get("sans")).containsExactly(
                "*.triplej.ignition.example", "*.apps.triplej.ignition.example", "*.dev.triplej.ignition.example");

        var svc = (Map<String, Object>) ((Map<String, Object>) http.get("services")).get("zone-triplej-node");
        var lb = (Map<String, Object>) svc.get("loadBalancer");
        assertThat(lb.get("passHostHeader")).isEqualTo(true);
        assertThat(((List<Map<String, Object>>) lb.get("servers")).get(0).get("url")).isEqualTo("http://10.44.0.12:80");
    }
}
