package net.dublinux.ignition.forgejo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.junit.jupiter.api.Test;

/** A zone on a node behind the edge is reached at the node's Traefik, with the zone's Host header. */
class ForgejoClientEdgeTest {

    static {
        // main() sets this in production, before any HttpClient exists
        System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
    }

    @Test
    void zoneBehindTheEdgeIsCalledAtTheNodeTraefikWithTheGitHostHeader() throws Exception {
        AtomicReference<String> host = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            host.set(ex.getRequestHeaders().getFirst("Host"));
            path.set(ex.getRequestURI().getPath());
            byte[] body = "{\"ok\":true}".getBytes();
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            // the edge address is a bare host, port 80 fixed — point it at the test server instead
            // by using a node whose edge address is the loopback and the client's port override
            ZoneRepository zones = mock(ZoneRepository.class);
            NodeRepository nodes = mock(NodeRepository.class);
            Zone zone = new Zone("triplej", "spitfire", "ignition.example", 1, 1,
                    "git.triplej.ignition.example", "https://git.triplej.ignition.example/", "apps.triplej.ignition.example");
            Node node = new Node("spitfire", "ssh://x@y", 4, 8, List.of(), Node.State.ACTIVE);
            node.setEdgeAddress("127.0.0.1:" + server.getAddress().getPort());
            when(zones.find("triplej")).thenReturn(Optional.of(zone));
            when(zones.secret("triplej", "forgejo_token")).thenReturn("tok");
            when(nodes.findById("spitfire")).thenReturn(Optional.of(node));

            var client = new ForgejoClient(new IgnitionProperties(), zones, nodes);
            var res = client.get("triplej", "/orgs/triplej");

            assertThat(res.status()).isEqualTo(200);
            assertThat(path.get()).isEqualTo("/api/v1/orgs/triplej");
            assertThat(host.get()).isEqualTo("git.triplej.ignition.example");
        } finally {
            server.stop(0);
        }
    }
}
