package net.dublinux.ignition.zone;

import java.nio.file.Path;

import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.templates.RenderService;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

/** Per-zone CPU / memory limits: the platform defaults, plus whatever a platform admin set for one team. */
@Service
public class QuotaService {

    private final IgnitionProperties props;
    private final ZoneQuotaRepository quotas;
    private final ZoneRepository zones;
    private final NodeRepository nodes;
    private final RenderService render;
    private final DockerCli docker;

    public QuotaService(IgnitionProperties props, ZoneQuotaRepository quotas, ZoneRepository zones,
                        NodeRepository nodes, @Lazy RenderService render, DockerCli docker) {
        this.props = props;
        this.quotas = quotas;
        this.zones = zones;
        this.nodes = nodes;
        this.render = render;
        this.docker = docker;
    }

    private net.dublinux.ignition.move.MoveLock moveLock = net.dublinux.ignition.move.MoveLock.none();

    @org.springframework.beans.factory.annotation.Autowired
    void setMoveLock(net.dublinux.ignition.move.MoveLock moveLock) {
        this.moveLock = moveLock;
    }

    /** The platform-wide defaults ({@code ignition.quotas.*}). */
    public ZoneLimits defaults() {
        var q = props.getQuotas();
        return new ZoneLimits(q.getCpuForgejo(), q.getMemForgejo(), q.getCpuDind(), q.getMemDind(),
                q.getCpuRunner(), q.getMemRunner(), q.getCpuApp(), q.getMemApp(), q.getCpuSvc(), q.getMemSvc());
    }

    /** This zone's effective limits. */
    public ZoneLimits limits(String slug) {
        ZoneLimits d = defaults();
        return quotas.findById(slug).map(q -> q.over(d)).orElse(d);
    }

    /**
     * Sets the zone's limits, updates the footprint the scheduler counts, re-renders the zone
     * compose and {@code up -d}s it so Forgejo / DinD / the runner pick the new limits up
     * (a brief restart of whichever changed). Apps already running keep their old limits until
     * their next deploy. Rejected if the zone's stack alone would not fit its node.
     */
    public void apply(String slug, ZoneLimits wanted) {
        wanted.validated();
        try (var hold = moveLock.enter(slug)) {
            doApply(slug, wanted);
        }
    }

    private void doApply(String slug, ZoneLimits wanted) {
        Zone zone = zones.find(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
        Node node = nodes.findById(zone.node()).orElseThrow(() -> new IllegalStateException("node missing: " + zone.node()));
        if (wanted.stackCpus() > node.cpus() || wanted.stackMemGb() > node.memGb()) {
            throw new IllegalArgumentException("%s's stack would need %.1f cpu / %.1fg, more than node %s has (%.1f cpu / %.1fg)"
                    .formatted(slug, wanted.stackCpus(), wanted.stackMemGb(), node.name(), node.cpus(), node.memGb()));
        }
        ZoneQuota row = quotas.findById(slug).orElseGet(() -> new ZoneQuota(slug));
        row.set(wanted, defaults());
        quotas.save(row);
        zone.setFootprint(wanted.stackCpus(), wanted.stackMemGb());
        zones.save(zone);

        Path compose = render.zoneCompose(zone);
        var r = docker.compose(node.dockerHost(), "zone-" + slug, compose.toString(), "up", "-d");
        if (!r.ok()) {
            throw new IllegalStateException("limits saved, but applying them failed: " + r.stderr());
        }
    }

    /** Back to the platform defaults. */
    public void reset(String slug) {
        apply(slug, defaults());
    }
}
