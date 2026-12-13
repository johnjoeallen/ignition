package net.dublinux.ignition.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

class ProxyRouteTest {

    private final TargetGuard guard = new TargetGuard(List.of("10.99.0.0/16"), List.of());

    @Test
    void refusesWhatWouldReachTheControllerItself() {
        for (String bad : List.of("127.0.0.1", "localhost", "169.254.169.254", "0.0.0.0", "::1",
                "ignition-control", "traefik", "host.docker.internal", "10.99.3.4", "[::1]")) {
            assertThatThrownBy(() -> guard.check(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void acceptsAnOrdinaryPrivateOrPublicAddress() {
        guard.check("10.0.4.7");
        guard.check("192.168.1.20");
        guard.check("8.8.8.8");
    }

    @Test
    void anAllowListRestrictsToItsRanges() {
        TargetGuard g = new TargetGuard(List.of(), List.of("10.0.0.0/8"));
        g.check("10.1.2.3");
        assertThatThrownBy(() -> g.check("192.168.1.1")).hasMessageContaining("outside");
    }

    @Test
    void cidrMatchingHonoursThePrefixLength() {
        var c = TargetGuard.Cidr.parse("10.99.0.0/20");
        assertThat(c.contains(addr("10.99.15.255"))).isTrue();
        assertThat(c.contains(addr("10.99.16.0"))).isFalse();
        assertThatThrownBy(() -> TargetGuard.Cidr.parse("10.0.0.0/40")).isInstanceOf(IllegalArgumentException.class);
    }

    private static java.net.InetAddress addr(String s) {
        try {
            return java.net.InetAddress.getByName(s);
        } catch (java.net.UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void targetsParseIntoSchemeHostAndPort() {
        var t = ProxyRouteService.parseTarget("https://Grafana.Corp.example:8443/");
        assertThat(t.scheme()).isEqualTo("https");
        assertThat(t.host()).isEqualTo("grafana.corp.example");
        assertThat(t.port()).isEqualTo(8443);
        assertThat(ProxyRouteService.parseTarget("10.0.0.5").port()).isEqualTo(80);
        assertThat(ProxyRouteService.parseTarget("https://10.0.0.5").port()).isEqualTo(443);
        assertThat(ProxyRouteService.parseTarget("[fd00::5]:9000").host()).isEqualTo("fd00::5");
        for (String bad : List.of("ftp://x.example", "http://u@x.example", "http://x.example/path", "http://x.example:99999", "")) {
            assertThatThrownBy(() -> ProxyRouteService.parseTarget(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aProbeSaysWhyATargetFails() throws Exception {
        // a closed local port: refused (loopback is fine for this test — the guard is not involved in probe)
        int closed;
        try (var s = new java.net.ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        var refused = ProxyRouteService.probe(new ProxyRoute("t", "http", "127.0.0.1", closed));
        assertThat(refused.reachable()).isFalse();
        assertThat(refused.detail()).contains("refused");

        var unresolved = ProxyRouteService.probe(new ProxyRoute("t", "http", "no-such-host.invalid", 80));
        assertThat(unresolved.reachable()).isFalse();
        assertThat(unresolved.detail()).contains("does not resolve");

        try (var server = new java.net.ServerSocket(0)) {
            var t = new Thread(() -> {
                // the first connection is the probe's bare TCP connect, the second its HTTP request
                for (int i = 0; i < 2; i++) {
                    try (var c = server.accept()) {
                        c.getOutputStream().write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n".getBytes());
                        c.getOutputStream().flush();
                        Thread.sleep(100);
                    } catch (java.io.IOException | InterruptedException ignored) {
                        // test server
                    }
                }
            });
            t.start();
            var ok = ProxyRouteService.probe(new ProxyRoute("t", "http", "127.0.0.1", server.getLocalPort()));
            assertThat(ok.reachable()).isTrue();
            assertThat(ok.detail()).contains("HTTP 204");
            t.join();
        }
    }

    @Test
    void theEdgeLogIsFilteredToOneRoutesRouter() {
        String logs = String.join("\n",
                "10.0.0.1 - - [13/Dec/2026:10:00:00 +0000] \"GET / HTTP/2.0\" 504 15 \"-\" \"-\" 7 \"route-obsinity@file\" \"http://10.0.0.5:3086\" 30001ms",
                "10.0.0.1 - - [13/Dec/2026:10:00:01 +0000] \"GET / HTTP/2.0\" 200 9 \"-\" \"-\" 8 \"route-other@file\" \"http://x\" 3ms",
                "ERR Error during proxy request routerName=route-obsinity@file error=\"dial tcp 10.0.0.5:3086: i/o timeout\"",
                "route-obsinity2@file does not match the other name");
        var hit = ProxyRouteService.filterEdge(logs, "obsinity", 80);
        assertThat(hit).hasSize(2);
        assertThat(hit.get(1)).contains("i/o timeout");
        assertThat(ProxyRouteService.filterEdge(logs, "obsinity", 1)).hasSize(1);
    }
}
