package net.dublinux.ignition.upgrade;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ForgejoUpgradeStepRepository extends JpaRepository<ForgejoUpgradeStep, UUID> {

    List<ForgejoUpgradeStep> findByUpgradeIdOrderBySeq(UUID upgradeId);

    Optional<ForgejoUpgradeStep> findByUpgradeIdAndKey(UUID upgradeId, String key);

    int countByUpgradeId(UUID upgradeId);
}
