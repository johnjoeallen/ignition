package net.dublinux.ignition.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class AppSecretOverlayTest {

    @Test
    void anEnvironmentsOwnSecretWinsOverTheSharedOne() {
        var shared = Map.of("API_KEY", "shared", "DB_URL", "shared-db");
        var dev = Map.of("DB_URL", "dev-db", "DEBUG", "1");
        assertThat(AppSecretService.overlay(shared, dev))
                .containsEntry("API_KEY", "shared")
                .containsEntry("DB_URL", "dev-db")
                .containsEntry("DEBUG", "1")
                .hasSize(3);
    }

    @Test
    void sharedAloneAndEmptyWork() {
        assertThat(AppSecretService.overlay(Map.of("A", "1"), Map.of())).containsOnly(Map.entry("A", "1"));
        assertThat(AppSecretService.overlay(Map.of(), Map.of())).isEmpty();
    }

    @Test
    void sharedIsAScopeTheDatabaseKnows() {
        assertThat(SecretScope.parse("shared")).isEqualTo(SecretScope.SHARED);
        assertThat(SecretScope.SHARED.key()).isEqualTo("shared");
    }
}
