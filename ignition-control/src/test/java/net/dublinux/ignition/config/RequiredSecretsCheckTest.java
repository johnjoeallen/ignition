package net.dublinux.ignition.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class RequiredSecretsCheckTest {

    private static IgnitionProperties props(String key, String pepper) {
        IgnitionProperties p = new IgnitionProperties();
        p.setSecretKey(key);
        p.setUserSecretPepper(pepper);
        return p;
    }

    @Test
    void blankKeyOrPepperRefusesToStart() {
        assertThrows(IllegalStateException.class, () -> RequiredSecretsCheck.validate(props("", "x"), false));
        assertThrows(IllegalStateException.class, () -> RequiredSecretsCheck.validate(props("x", "  "), false));
        assertThrows(IllegalStateException.class, () -> RequiredSecretsCheck.validate(props(null, null), false));
    }

    @Test
    void bothSetStarts() {
        assertDoesNotThrow(() -> RequiredSecretsCheck.validate(props("k", "p"), false));
    }

    @Test
    void devAndTestProfilesMayBeBlank() {
        assertDoesNotThrow(() -> RequiredSecretsCheck.validate(props("", ""), true));
        for (String profile : new String[] {"dev", "test"}) {
            MockEnvironment env = new MockEnvironment();
            env.setActiveProfiles(profile);
            assertDoesNotThrow(() -> new RequiredSecretsCheck(props("", ""), env));
        }
        assertThrows(IllegalStateException.class, () -> new RequiredSecretsCheck(props("", ""), new MockEnvironment()));
    }

    @Test
    void messageNamesTheSettingsButNotTheValues() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> RequiredSecretsCheck.validate(props("", "super-secret-pepper"), false));
        assertTrue(e.getMessage().contains("ignition.secret-key"));
        assertFalse(e.getMessage().contains("super-secret-pepper"));
    }
}
