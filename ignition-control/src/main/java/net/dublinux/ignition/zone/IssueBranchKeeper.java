package net.dublinux.ignition.zone;

import java.util.concurrent.atomic.AtomicBoolean;

import net.dublinux.ignition.move.MoveLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Creates the branch for any open issue that has none, so one opened outside the console gets it too. A pass runs
 * on its own thread: scheduled jobs share one, and a team whose Forgejo doesn't answer must not hold up the rest.
 */
@Component
public class IssueBranchKeeper {

    private static final Logger log = LoggerFactory.getLogger(IssueBranchKeeper.class);

    private final ZoneRepository zones;
    private final ZoneService zoneService;
    private final MoveLock moveLock;
    private final AtomicBoolean running = new AtomicBoolean();

    public IssueBranchKeeper(ZoneRepository zones, ZoneService zoneService, MoveLock moveLock) {
        this.zones = zones;
        this.zoneService = zoneService;
        this.moveLock = moveLock;
    }

    @Scheduled(fixedDelayString = "${ignition.issues.branch-interval:10s}", initialDelay = 60_000)
    public void tick() {
        if (running.compareAndSet(false, true)) {
            Thread.ofVirtual().name("issue-branches").start(() -> {
                try {
                    pass();
                } finally {
                    running.set(false);
                }
            });
        }
    }

    void pass() {
        for (Zone z : zones.findAll()) {
            try (var hold = moveLock.enter(z.slug())) {
                zoneService.createMissingIssueBranches(z.slug());
            } catch (MoveLock.TeamIsMoving e) {
                // picked up on a later pass
            } catch (RuntimeException e) {
                log.debug("zone {}: checking issue branches failed: {}", z.slug(), e.toString());
            }
        }
    }
}
