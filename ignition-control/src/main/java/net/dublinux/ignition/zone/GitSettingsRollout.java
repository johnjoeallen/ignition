package net.dublinux.ignition.zone;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The platform admin's "Apply git settings": a change to the Forgejo part of the zone compose (LFS, say) reaches
 * teams that already exist, one at a time, in the background. The last run's outcome is kept in memory only.
 */
@Component
public class GitSettingsRollout {

    private static final Logger log = LoggerFactory.getLogger(GitSettingsRollout.class);

    public record Status(boolean running, int done, int total, List<String> failed) {}

    private final ZoneRepository zones;
    private final ZoneService zoneService;
    private Status status;

    public GitSettingsRollout(ZoneRepository zones, ZoneService zoneService) {
        this.zones = zones;
        this.zoneService = zoneService;
    }

    /** {@code null} until a run has been started. */
    public synchronized Status status() {
        return status;
    }

    /** False if a run is already going. Teams matching {@code skip} are reported, not touched. */
    public synchronized boolean start(Predicate<String> skip) {
        if (status != null && status.running()) {
            return false;
        }
        List<Zone> all = zones.findAll();
        status = new Status(true, 0, all.size(), List.of());
        Thread.ofVirtual().name("git-settings").start(() -> run(all, skip));
        return true;
    }

    void run(List<Zone> all, Predicate<String> skip) {
        List<String> failed = new ArrayList<>();
        int done = 0;
        for (Zone zone : all) {
            try {
                if (skip.test(zone.slug())) {
                    failed.add(zone.slug() + " (git upgrade running)");
                } else {
                    zoneService.applyForgejoSettings(zone);
                    done++;
                }
            } catch (RuntimeException e) {
                log.warn("zone {}: applying git settings failed", zone.slug(), e);
                failed.add(zone.slug());
            }
            update(new Status(true, done, all.size(), List.copyOf(failed)));
        }
        update(new Status(false, done, all.size(), List.copyOf(failed)));
    }

    private synchronized void update(Status now) {
        status = now;
    }
}
