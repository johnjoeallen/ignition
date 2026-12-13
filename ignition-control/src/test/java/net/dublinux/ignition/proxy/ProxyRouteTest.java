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
}
