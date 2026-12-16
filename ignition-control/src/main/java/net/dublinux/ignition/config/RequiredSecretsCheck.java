package net.dublinux.ignition.config;

import java.util.ArrayList;
import java.util.List;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Refuses to start when {@code ignition.secret-key} or {@code ignition.user-secret-pepper}
 * is blank, unless the {@code dev} or {@code test} profile is active (where the ciphers
 * fall back to a fixed development value). Never logs or echoes the values.
 */
@Component
public class RequiredSecretsCheck {

    public RequiredSecretsCheck(IgnitionProperties props, Environment env) {
        validate(props, env.acceptsProfiles(Profiles.of("dev", "test")));
    }

    static void validate(IgnitionProperties props, boolean devOrTest) {
        if (devOrTest) {
            return;
        }
        List<String> missing = new ArrayList<>();
        if (isBlank(props.getSecretKey())) {
            missing.add("ignition.secret-key (file /run/secrets/ign_secret_key or IGN_SECRET_KEY)");
        }
        if (isBlank(props.getUserSecretPepper())) {
            missing.add("ignition.user-secret-pepper (file /run/secrets/ign_user_secret_pepper or IGN_USER_SECRET_PEPPER)");
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Required secrets are not set: " + String.join("; ", missing)
                    + ". Only the 'dev' and 'test' profiles may start without them.");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
