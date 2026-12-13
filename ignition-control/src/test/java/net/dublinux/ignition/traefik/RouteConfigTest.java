package net.dublinux.ignition.traefik;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import net.dublinux.ignition.proxy.ProxyRoute;

class RouteConfigTest {

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> parse(String y) {
        return new Yaml(new SafeConstructor(new LoaderOptions())).load(y);
    }

    @Test
    void anAllowListRouteHasTheSharedWildcardCertAndAnAclMiddleware() {
        ProxyRoute r = new ProxyRoute("grafana", "https", "10.0.4.7", 3000);
        r.setAccess(ProxyRoute.Access.IP_ALLOWLIST);
        r.setAllowCidrs("10.0.0.0/8,203.0.113.7/32");
        r.setInsecureTls(true);
        String y = TraefikDynamicConfig.routeConfig(r, "ignition.example");
        assertThat(parse(y)).containsKey("http");
        assertThat(y).contains("Host(`grafana.proxy.ignition.example`)")
                .contains("main: \"proxy.ignition.example\"").contains("*.proxy.ignition.example")
                .contains("ipAllowList").contains("203.0.113.7/32")
                .contains("url: \"https://10.0.4.7:3000\"")
                .contains("insecureSkipVerify: true").contains("passHostHeader: false");
    }

    @Test
    void aPublicRouteHasNoMiddleware() {
        ProxyRoute r = new ProxyRoute("docs", "http", "docs.corp.example", 80);
        r.setAccess(ProxyRoute.Access.PUBLIC);
        String y = TraefikDynamicConfig.routeConfig(r, "ignition.example");
        assertThat(parse(y)).containsKey("http");
        assertThat(y).doesNotContain("middlewares").doesNotContain("serversTransport");
    }

    @Test
    void aBasicRouteCarriesOnlyTheHash() {
        ProxyRoute r = new ProxyRoute("wiki", "http", "10.0.0.9", 8080);
        r.setAccess(ProxyRoute.Access.BASIC);
        r.setBasic("alice", "$2a$10$abcdefghijklmnopqrstuuAbCdEfGhIjKlMnOpQrStUvWxYz01234");
        String y = TraefikDynamicConfig.routeConfig(r, "ignition.example");
        assertThat(parse(y)).containsKey("http");
        assertThat(y).contains("basicAuth").contains("alice:$2a$10$");
    }
}
