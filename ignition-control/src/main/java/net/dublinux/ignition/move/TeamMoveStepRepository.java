package net.dublinux.ignition.move;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface TeamMoveStepRepository extends JpaRepository<TeamMoveStep, UUID> {

    List<TeamMoveStep> findByMoveIdOrderBySeq(UUID moveId);
}
