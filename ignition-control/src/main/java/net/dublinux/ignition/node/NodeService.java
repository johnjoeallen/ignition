package net.dublinux.ignition.node;

import java.util.List;
import java.util.regex.Pattern;

import net.dublinux.ignition.traefik.TraefikDynamicConfig;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

@Service
public class NodeService {

    /** A valid docker-host endpoint: {@code local}, {@code unix://…}, {@code ssh://…}, {@code tcp://…}. */
    private static final Pattern ENDPOINT =
            Pattern.compile("^(local|unix://.+|ssh://.+|tcp://.+)$");
    private static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9-]{0,38}[a-z0-9]$");

    private final NodeRepository nodes;
    private final ZoneRepository zones;
    private final TraefikDynamicConfig traefik;

    /** A hostname or IP the edge can dial: no scheme, no port, no path. */
    private static final Pattern EDGE_ADDRESS = Pattern.compile("^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$");

    public NodeService(NodeRepository nodes, ZoneRepository zones, TraefikDynamicConfig traefik) {
        this.nodes = nodes;
        this.zones = zones;
        this.traefik = traefik;
    }

    private static String edge(String edgeAddress) {
        String e = edgeAddress == null ? "" : edgeAddress.strip();
        if (!e.isEmpty() && !EDGE_ADDRESS.matcher(e).matches()) {
            throw new IllegalArgumentException("edge address must be a bare host or IP (no scheme, port or path)");
        }
        return e;
    }

    public List<Node> list() {
        return nodes.findAll(Sort.by("name"));
    }

    public Node register(String name, String dockerHost, double cpus, double memGb, List<String> labels) {
        return register(name, dockerHost, cpus, memGb, labels, "");
    }

    public Node register(String name, String dockerHost, double cpus, double memGb, List<String> labels,
                         String edgeAddress) {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("node name must be [a-z0-9-], 2–40 chars");
        }
        if (!ENDPOINT.matcher(dockerHost).matches()) {
            throw new IllegalArgumentException("docker host must be local, unix://, ssh:// or tcp://");
        }
        if (cpus <= 0 || memGb <= 0) {
            throw new IllegalArgumentException("cpus and mem must be > 0");
        }
        Node node = new Node(name, dockerHost, cpus, memGb,
                labels == null ? List.of() : labels, Node.State.ACTIVE);
        node.setEdgeAddress(edge(edgeAddress));
        return nodes.save(node);
    }

    public Node get(String name) {
        return nodes.findById(name).orElseThrow(() -> new IllegalArgumentException("no such node: " + name));
    }

    /** Everything but the name (its id) is reconfigurable in place. */
    public Node update(String name, String dockerHost, double cpus, double memGb, List<String> labels) {
        return update(name, dockerHost, cpus, memGb, labels, get(name).edgeAddress());
    }

    public Node update(String name, String dockerHost, double cpus, double memGb, List<String> labels,
                       String edgeAddress) {
        Node n = get(name);
        if (!ENDPOINT.matcher(dockerHost).matches()) {
            throw new IllegalArgumentException("docker host must be local, unix://, ssh:// or tcp://");
        }
        if (cpus <= 0 || memGb <= 0) {
            throw new IllegalArgumentException("cpus and mem must be > 0");
        }
        n.setDockerHost(dockerHost);
        n.setCpus(cpus);
        n.setMemGb(memGb);
        n.setLabels(labels == null ? List.of() : labels);
        n.setEdgeAddress(edge(edgeAddress));
        Node saved = nodes.save(n);
        // the edge routers of every zone on this node follow its address
        zones.findAll().stream().filter(z -> name.equals(z.node())).forEach(traefik::syncZone);
        return saved;
    }

    public void setState(String name, Node.State state) {
        Node n = nodes.findById(name).orElseThrow(() -> new IllegalArgumentException("no such node: " + name));
        n.setState(state);
        nodes.save(n);
    }

    public void remove(String name) {
        long assigned = zones.findAll().stream().filter(z -> name.equals(z.node())).count();
        if (assigned > 0) {
            throw new IllegalStateException(assigned + " zone(s) still assigned to " + name);
        }
        nodes.deleteById(name);
    }

    /** CPU / memory / zone-count currently committed to a node (limits, not reservations). */
    public Allocation allocation(String name) {
        double cpu = 0;
        double mem = 0;
        int count = 0;
        for (Zone z : zones.findAll()) {
            if (name.equals(z.node())) {
                cpu += z.zoneCpus();
                mem += z.zoneMemGb();
                count++;
            }
        }
        return new Allocation(cpu, mem, count);
    }

    public record Allocation(double cpus, double memGb, int zones) {}
}
