package net.dublinux.ignition.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.auth.AppUserRepository;
import org.junit.jupiter.api.Test;

class McpKeyServiceTest {

    private final Map<String, McpKey> saved = new HashMap<>();
    private final AppUser alice = new AppUser("alice@example.com", AppUser.Status.ACTIVE, false, true);
    private final McpKeyService service = service();

    private McpKeyService service() {
        var keys = mock(McpKeyRepository.class);
        when(keys.save(any())).thenAnswer(i -> {
            McpKey k = i.getArgument(0);
            saved.put(k.getKeyHash(), k);
            return k;
        });
        when(keys.findByKeyHash(any())).thenAnswer(i -> Optional.ofNullable(saved.get(i.<String>getArgument(0))));
        when(keys.findById(any())).thenAnswer(i -> saved.values().stream()
                .filter(k -> k.getId().equals(i.getArgument(0))).findFirst());
        var users = mock(AppUserRepository.class);
        when(users.findById(alice.id())).thenReturn(Optional.of(alice));
        return new McpKeyService(keys, users);
    }

    @Test
    void aKeyActsAsItsOwnerAndIsNotStored() {
        String key = service.create(alice.id(), "laptop", 90);

        assertThat(service.authenticate(key)).contains(alice);
        assertThat(saved).doesNotContainKey(key);
        assertThat(service.authenticate(key + "x")).isEmpty();
        assertThat(service.authenticate(null)).isEmpty();
    }

    @Test
    void revokedExpiredAndDisabledKeysAreRefused() {
        String key = service.create(alice.id(), "laptop", 90);
        McpKey row = saved.values().iterator().next();

        assertThat(row.usable(Instant.now().plusSeconds(91L * 86400))).isFalse();
        assertThat(service.revoke(UUID.randomUUID(), row.getId())).isFalse();   // someone else's
        assertThat(service.authenticate(key)).isPresent();

        alice.setStatus(AppUser.Status.DISABLED);
        assertThat(service.authenticate(key)).isEmpty();
        alice.setStatus(AppUser.Status.ACTIVE);

        assertThat(service.revoke(alice.id(), row.getId())).isTrue();
        assertThat(service.authenticate(key)).isEmpty();
    }
}
