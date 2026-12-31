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

        assertThat((String) router.get("rule")).isEqualTo("Host(`git.triplej.ignition.example`)");
        // only the apps get the updating page: git's own bad gateway is left alone
        assertThat(router.get("middlewares")).isNull();
        var apps = (Map<String, Object>) ((Map<String, Object>) http.get("routers")).get("zone-triplej-edge-apps");
        assertThat((String) apps.get("rule"))
                .isEqualTo("HostRegexp(`^[a-z0-9-]+[.](apps|dev)[.]triplej[.]ignition[.]example$`)");
        assertThat(apps.get("middlewares")).isEqualTo(List.of("ign-updating"));
        assertThat(apps.get("service")).isEqualTo("zone-triplej-node");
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

    @SuppressWarnings("unchecked")
    @Test
    void lanRoutersSitOnlyOnTheLanEntrypointAndCarryTheSourceCheck() {
        for (boolean edge : new boolean[] {false, true}) {
            String yaml = TraefikDynamicConfig.zoneLanConfig("triplej", "lan.example", "lan", edge);
            var http = (Map<String, Object>) ((Map<String, Object>) new Yaml().load(yaml)).get("http");
            var r = (Map<String, Object>) ((Map<String, Object>) http.get("routers")).get("zone-triplej-lan");
            assertThat(r.get("entryPoints")).isEqualTo(List.of("lan"));
            assertThat(r.get("middlewares")).isEqualTo(edge ? List.of("lan-only", "ign-updating") : List.of("lan-only"));
            assertThat((String) r.get("rule")).contains("[.]triplej[.]lan[.]example$").doesNotContain("ignition");
            // a zone on the controller's own node answers a stopped app with the wake page; behind the edge it goes on to the node
            assertThat(r.get("service")).isEqualTo(edge ? "zone-triplej-node" : "ign-control");
            assertThat(r.get("priority")).isEqualTo(edge ? 100 : 1);
            var doms = (List<Map<String, Object>>) ((Map<String, Object>) r.get("tls")).get("domains");
            assertThat(doms).extracting(d -> d.get("main")).containsExactly("apps.triplej.lan.example", "dev.triplej.lan.example");
            assertThat((List<String>) doms.get(0).get("sans")).containsExactly("*.apps.triplej.lan.example");
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void theLanSourceCheckListsTheConfiguredRanges() {
        var mw = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) new Yaml()
                .load(TraefikDynamicConfig.lanMiddleware("10.0.0.0/24, 192.168.5.0/24,"))).get("http")).get("middlewares");
        var allow = (Map<String, Object>) ((Map<String, Object>) mw.get("lan-only")).get("ipAllowList");
        assertThat((List<String>) allow.get("sourceRange")).containsExactly("10.0.0.0/24", "192.168.5.0/24");
    }
}
