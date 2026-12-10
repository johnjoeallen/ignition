package net.dublinux.ignition.upgrade;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ForgejoUpgradeRepository extends JpaRepository<ForgejoUpgrade, UUID> {

    Optional<ForgejoUpgrade> findFirstByZoneOrderByStartedAtDesc(String zone);

    List<ForgejoUpgrade> findByStateIn(Collection<ForgejoUpgrade.State> states);

    boolean existsByZoneAndStateIn(String zone, Collection<ForgejoUpgrade.State> states);

    List<ForgejoUpgrade> findByRestoreKeptTrueAndFinishedAtBefore(Instant before);
}
