package net.dublinux.ignition.mcp;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface McpKeyRepository extends JpaRepository<McpKey, UUID> {

    Optional<McpKey> findByKeyHash(String keyHash);

    List<McpKey> findByUserId(UUID userId);
}
