package net.dublinux.ignition.move;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface TeamMoveRepository extends JpaRepository<TeamMove, UUID> {

    Optional<TeamMove> findFirstByZoneOrderByStartedAtDesc(String zone);

    List<TeamMove> findByStateIn(Collection<TeamMove.State> states);
}
