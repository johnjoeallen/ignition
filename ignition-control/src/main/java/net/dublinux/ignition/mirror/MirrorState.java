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
    /** GitHub accepted the credentials but refused the push itself: secret scanning, a branch rule, a non-fast-forward. */
    PUSH_REJECTED(true, "GitHub refused the push"),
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
        if (e.contains("gh013") || e.contains("push protection") || e.contains("repository rule violations")
                || e.contains("non-fast-forward") || e.contains("[rejected]") || e.contains("[remote rejected]")
                || e.contains("fetch first") || e.contains("pre-receive hook declined")) {
            return PUSH_REJECTED;
        }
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

    private static final java.util.regex.Pattern SECRET_KIND = java.util.regex.Pattern.compile("[—-]{2,}\\s*(.+?)\\s*[—-]{3,}");
    private static final java.util.regex.Pattern SECRET_PATH = java.util.regex.Pattern.compile("path:\\s*(\\S+)");
    private static final java.util.regex.Pattern CREDS_IN_URL = java.util.regex.Pattern.compile("(://)[^/@\\s]+@");

    /** Git's output as stored: no "remote: " noise, no blank runs, no credentials in a URL, capped. */
    public static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\\R")) {
            String l = line.replaceFirst("^\\s*(remote:\\s?)+", "").stripTrailing();
            l = CREDS_IN_URL.matcher(l).replaceAll("$1");
            if (l.isBlank() && (sb.length() == 0 || sb.charAt(sb.length() - 1) == '\n'
                    && sb.length() > 1 && sb.charAt(sb.length() - 2) == '\n')) {
                continue;
            }
            sb.append(l).append('\n');
        }
        String t = sb.toString().strip();
        return t.length() > 6000 ? t.substring(0, 6000) + "\n…(truncated)" : t;
    }

    /** One line saying what happened, taken from the cleaned git output. */
    public static String headline(String cleaned) {
        if (cleaned == null || cleaned.isBlank()) {
            return null;
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if (lower.contains("push cannot contain secrets") || lower.contains("push protection")) {
            var kind = SECRET_KIND.matcher(cleaned);
            var path = SECRET_PATH.matcher(cleaned);
            String what = kind.find() ? kind.group(1) : "a secret";
            String where = path.find() ? " in " + path.group(1) : "";
            return "GitHub push protection blocked the push: it found " + what + where
                    + " in the commit history";
        }
        if (lower.contains("gh013") || lower.contains("repository rule violations")) {
            return "GitHub blocked the push: a repository rule was violated";
        }
        if (lower.contains("non-fast-forward") || lower.contains("fetch first")) {
            return "GitHub has commits Forgejo doesn't, so the push is not a fast-forward";
        }
        for (String l : cleaned.split("\\R")) {
            if (!l.isBlank() && !l.startsWith("error: failed to push")) {
                return l.length() > 240 ? l.substring(0, 240) + "…" : l;
            }
        }
        String first = cleaned.lines().findFirst().orElse("");
        return first.length() > 240 ? first.substring(0, 240) + "…" : first;
    }
}
