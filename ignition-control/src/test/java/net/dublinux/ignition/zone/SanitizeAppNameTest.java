package net.dublinux.ignition.zone;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SanitizeAppNameTest {

    @Test
    void lowercasesAndDashesSpacesAndPunctuation() {
        assertThat(ZoneService.sanitizeAppName("My Cool App!")).isEqualTo("my-cool-app");
        assertThat(ZoneService.sanitizeAppName("  --Foo__Bar--  ")).isEqualTo("foo-bar");
    }

    @Test
    void stripsAccents() {
        assertThat(ZoneService.sanitizeAppName("Café Münch")).isEqualTo("cafe-munch");
    }

    @Test
    void capsAt40WithoutTrailingDash() {
        String s = ZoneService.sanitizeAppName("a".repeat(39) + " b");
        assertThat(s).hasSize(39).doesNotEndWith("-");
    }

    @Test
    void emptyWhenNothingUsable() {
        assertThat(ZoneService.sanitizeAppName("!!! ???")).isEmpty();
        assertThat(ZoneService.sanitizeAppName(null)).isEmpty();
    }
}
