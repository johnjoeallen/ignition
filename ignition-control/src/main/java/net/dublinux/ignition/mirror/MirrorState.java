package net.dublinux.ignition.mirror;

import java.util.Locale;

/**
 * What a repo's GitHub mirror is doing, as the console shows it. {@link #problem()} states are the ones
 * that need a person: the push is not happening and will not fix itself.
 */
public enum MirrorState {
    OFF(false, "not mirrored"),
    PENDING(false, "waiting for the first push"),
    OK(false, "up to date"),
    /** Forgejo's push was refused: the token is wrong, revoked or has expired. */
    CREDENTIALS_INVALID(true, "GitHub rejected the token — it is invalid or has expired"),
    /** The token is accepted but may not write to this repo. */
    NO_WRITE_ACCESS(true, "the token cannot write to this GitHub repo"),
    TARGET_MISSING(true, "the GitHub repo was not found"),
    /** The team's recorded expiry date has passed (GitHub has not necessarily said so yet). */
    TOKEN_EXPIRED(true, "the token's recorded expiry date has passed"),
    FAILED(true, "the last push failed"),
    /** Switched on for the repo, but the platform, the team or the token isn't in place. */
    BLOCKED(false, "waiting — see the team's mirror settings");

    private final boolean problem;
    private final String label;

    MirrorState(boolean problem, String label) {
        this.problem = problem;
        this.label = label;
    }

    public boolean problem() { return problem; }
    public String label() { return label; }

    /** Is it specifically a token problem (as opposed to the repo or a transient failure)? */
    public boolean tokenProblem() {
        return this == CREDENTIALS_INVALID || this == TOKEN_EXPIRED || this == NO_WRITE_ACCESS;
    }

    /**
     * Reads Forgejo's {@code last_error} for a push mirror. GitHub's wording for a bad or expired token
     * varies by transport ("Invalid username or token", "Authentication failed", Forgejo's own
     * "Credentials are incorrect or have expired"), so match the stable fragments. Null = no error.
     */
    public static MirrorState classify(String lastError) {
        if (lastError == null || lastError.isBlank()) {
            return OK;
        }
        String e = lastError.toLowerCase(Locale.ROOT);
        if (e.contains("credentials are incorrect") || e.contains("have expired") || e.contains("authentication failed")
                || e.contains("invalid username or token") || e.contains("bad credentials")
                || e.contains("could not read username") || e.contains("401")) {
            return CREDENTIALS_INVALID;
        }
        if (e.contains("permission to") && e.contains("denied") || e.contains("write access to repository not granted")
                || e.contains("403")) {
            return NO_WRITE_ACCESS;
        }
        if (e.contains("repository not found") || e.contains("not found")) {
            return TARGET_MISSING;
        }
        return FAILED;
    }

    /** Two or three pushes in quick succession can collide; Forgejo clears it on the next sync. */
    public static boolean transientCollision(String lastError) {
        return lastError != null && lastError.contains("reference already exists");
    }
}
