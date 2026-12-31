package net.dublinux.ignition.app;

import java.util.Map;

import net.dublinux.ignition.config.IgnitionProperties;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The router labels for an app that has LAN names (LAN-ACCESS-DESIGN.md). */
class LanLabelsTest {

    private static AppComposeBuilder builder(String lanDomain) {
        var p = new IgnitionProperties();
        p.setBaseDomain("ignition.example");
        p.getLan().setDomain(lanDomain);
        return new AppComposeBuilder(p);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> labels(String lanDomain, Channel ch, boolean internalOnly, boolean lanOnly) {
        String out = builder(lanDomain).build("z", "tokens", ch, "git.z.ignition.example/z/tokens:v1", 8080,
                null, null, Map.of(), internalOnly, "app-z-tokens" + ch.projectSuffix(), lanOnly);
        var root = (Map<String, Object>) new Yaml().load(out);
        var web = (Map<String, Object>) ((Map<String, Object>) root.get("services")).get("web");
        return (Map<String, Object>) web.get("labels");
    }

    private static final String P = "traefik.http.routers.app-z-tokens";

    @Test
    void withNoLanDomainNothingChanges() {
        var l = labels("", Channel.RELEASE, false, false);
        assertThat(l.get(P + ".rule")).isEqualTo("Host(`tokens.apps.z.ignition.example`)");
        assertThat(l.get(P + ".entrypoints")).isEqualTo("websecure");
        assertThat(l.keySet()).noneMatch(k -> k.contains("_lan"));
    }

    @Test
    void anOrdinaryAppKeepsItsPublicRouterAndGainsALanRouterOnTheLanEntrypointOnly() {
        var l = labels("lan.example", Channel.RELEASE, false, false);
        assertThat(l.get(P + ".rule")).isEqualTo("Host(`tokens.apps.z.ignition.example`)");
        assertThat(l.get(P + ".entrypoints")).isEqualTo("websecure");
        assertThat(l.get(P + "_lan.rule")).isEqualTo("Host(`tokens.apps.z.lan.example`)");
        assertThat(l.get(P + "_lan.entrypoints")).isEqualTo("lan");
        assertThat(l.get(P + "_lan.tls.certresolver")).isEqualTo("le");
        assertThat(l.get(P + "_lan.tls.domains[0].main")).isEqualTo("apps.z.lan.example");
        assertThat(l.get(P + "_lan.tls.domains[0].sans")).isEqualTo("*.apps.z.lan.example");
        assertThat((String) l.get(P + "_lan.middlewares")).endsWith(",lan-only@file");
        assertThat(l.get(P + "_lan.service")).isEqualTo("app-z-tokens");
    }

    @Test
    void aLanOnlyAppHasNoPublicRouterAtAll() {
        var l = labels("lan.example", Channel.RELEASE, false, true);
        assertThat(l.keySet()).noneMatch(k -> k.startsWith(P + ".rule") || k.startsWith(P + ".entrypoints"));
        assertThat(l.keySet()).noneMatch(k -> k.startsWith(P + ".tls") || k.startsWith(P + ".middlewares"));
        assertThat(l.toString()).doesNotContain("tokens.apps.z.ignition.example");
        assertThat(l.get(P + "_lan.rule")).isEqualTo("Host(`tokens.apps.z.lan.example`)");
        assertThat(l.get(P + "_lan.entrypoints")).isEqualTo("lan");
    }

    @Test
    void theDevHostFollowsTheSamePattern() {
        var l = labels("lan.example", Channel.DEV, false, true);
        assertThat(l.get("traefik.http.routers.app-z-tokens-dev_lan.rule")).isEqualTo("Host(`tokens.dev.z.lan.example`)");
        assertThat(l.get("traefik.http.routers.app-z-tokens-dev_lan.tls.domains[0].main")).isEqualTo("dev.z.lan.example");
    }

    @Test
    void behindTheEdgeTheNodeRouterKnowsBothNamesOrOnlyTheLanOne() {
        var both = labels("lan.example", Channel.RELEASE, true, false);
        assertThat(both.get(P + ".rule"))
                .isEqualTo("Host(`tokens.apps.z.ignition.example`) || Host(`tokens.apps.z.lan.example`)");
        assertThat(both.get(P + ".entrypoints")).isEqualTo("web");
        assertThat(both.keySet()).noneMatch(k -> k.contains("_lan"));

        var only = labels("lan.example", Channel.RELEASE, true, true);
        assertThat(only.get(P + ".rule")).isEqualTo("Host(`tokens.apps.z.lan.example`)");
        assertThat(only.toString()).doesNotContain("ignition.example`");
    }

    @Test
    void anAppKeptOffTheLocalNetworkHasNoLanName() {
        for (boolean internalOnly : new boolean[] {false, true}) {
            String out = builder("lan.example").build("z", "tokens", Channel.RELEASE,
                    "git.z.ignition.example/z/tokens:v1", 8080, null, null, Map.of(), internalOnly,
                    "app-z-tokens", false, true);
            assertThat(out).contains("tokens.apps.z.ignition.example").doesNotContain("lan.example", "_lan");
        }
    }

    /** A move re-routes the stack that was deployed: the same result as deploying it on the other node. */
    @Test
    void relabellingForAnotherNodeEqualsDeployingThere() {
        String yaml = "services:\n  web:\n    build: .\n    ports: ['3000']\n    labels: {ignition.web: 'true', ignition.health.path: /up}\n"
                + "  db:\n    image: postgres:17\n    volumes: ['pg:/var/lib/postgresql/data']\n";
        for (boolean lanOnly : new boolean[] {false, true}) {
            String[] on = new String[2];
            for (int i = 0; i < 2; i++) {
                on[i] = builder("lan.example").build("z", "tokens", Channel.RELEASE, "git.z.ignition.example/z/tokens:v1", 8080,
                        yaml, "A=b", Map.of("S", "x"), i == 1, "app-z-old", lanOnly);
            }
            for (int i = 0; i < 2; i++) {
                String moved = builder("lan.example").relabel(on[i], "z", "tokens", Channel.RELEASE, i == 0, "app-z-old", lanOnly, false);
                assertThat((Object) new Yaml().load(moved)).isEqualTo(new Yaml().load(on[1 - i]));
            }
        }
    }

    /** A router naming a middleware its Traefik lacks is switched off, so only the controller's node may name it. */
    @Test
    void onlyAppsOnTheControllersOwnTraefikNameTheUpdatingMiddleware() {
        var zones = org.mockito.Mockito.mock(net.dublinux.ignition.zone.ZoneRepository.class);
        var nodes = org.mockito.Mockito.mock(net.dublinux.ignition.node.NodeRepository.class);
        var zone = org.mockito.Mockito.mock(net.dublinux.ignition.zone.Zone.class);
        var node = org.mockito.Mockito.mock(net.dublinux.ignition.node.Node.class);
        org.mockito.Mockito.when(zones.find("z")).thenReturn(java.util.Optional.of(zone));
        org.mockito.Mockito.when(zone.node()).thenReturn("n");
        org.mockito.Mockito.when(nodes.findById("n")).thenReturn(java.util.Optional.of(node));
        var builder = builder("lan.example");
        builder.setNodes(zones, nodes);
        for (var at : new String[][] {{"local", "yes"}, {"unix:///var/run/docker.sock", "yes"}, {"ssh://u@10.0.0.2", "no"}}) {
            org.mockito.Mockito.when(node.dockerHost()).thenReturn(at[0]);
            String out = builder.build("z", "tokens", Channel.RELEASE, "git.z.ignition.example/z/tokens:v1", 8080,
                    null, null, Map.of(), false, "app-z-tokens", false);
            assertThat(out.contains("ign-updating@file")).as(at[0]).isEqualTo(at[1].equals("yes"));
        }
        // behind the edge the edge applies it
        org.mockito.Mockito.when(node.dockerHost()).thenReturn("local");
        assertThat(builder.build("z", "tokens", Channel.RELEASE, "git.z.ignition.example/z/tokens:v1", 8080,
                null, null, Map.of(), true, "app-z-tokens", false)).doesNotContain("ign-updating");
    }

    @Test
    void lanOnlyWithNoLanDomainIsRefusedNotSilentlyPublic() {
        assertThatThrownBy(() -> labels("", Channel.RELEASE, false, true))
                .isInstanceOf(ComposeSpecException.class).hasMessageContaining("no LAN domain");
    }

    @Test
    void lanRouterNameCanNeverBeAnotherAppsProject() {
        // app names are [a-z0-9-]; the suffix has an underscore
        assertThat(AppComposeBuilder.LAN_ROUTER_SUFFIX).contains("_");
    }

    @Test
    void aPreviewsSourceRepoIsItsRepo() {
        assertThat(LanAccess.sourceRepo("tokens-pr-12")).isEqualTo("tokens");
        assertThat(LanAccess.sourceRepo("tokens")).isEqualTo("tokens");
        assertThat(LanAccess.sourceRepo("pr-12")).isEqualTo("pr-12");
    }
}
