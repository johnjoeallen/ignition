package net.dublinux.ignition.zone;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Keeps every repo's {@code main} and release tags protected, including repos made straight in git. */
@Component
class ProtectionSweep {

    private static final Logger log = LoggerFactory.getLogger(ProtectionSweep.class);

    private final ZoneRepository zones;
    private final ZoneService zoneService;

    ProtectionSweep(ZoneRepository zones, ZoneService zoneService) {
        this.zones = zones;
        this.zoneService = zoneService;
    }

    @Scheduled(initialDelay = 1, fixedDelay = 60, timeUnit = TimeUnit.MINUTES)
    void sweep() {
        for (Zone zone : zones.findAll()) {
            try {
                zoneService.protectRepos(zone.slug());
            } catch (RuntimeException e) {
                log.warn("zone {}: protecting its repos failed: {}", zone.slug(), e.getMessage());
            }
        }
    }
}
