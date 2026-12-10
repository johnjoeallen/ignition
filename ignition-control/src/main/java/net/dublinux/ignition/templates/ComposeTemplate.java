package net.dublinux.ignition.templates;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * Renders the bundled zone compose template. Substitution is <b>explicit</b> —
 * only {@code ${KEY}} for a {@code KEY} present in the supplied map is replaced;
 * anything else (a stray {@code $x}, a compose var we don't own) is left
 * verbatim. Same discipline as {@code envsubst "$VARLIST"} in the shell
 * scripts, so a literal {@code $} in a compose file is never clobbered.
 *
 * <p>App compose files are no longer templated — they come from the app repo's
 * own {@code compose.yaml} (or a synthesised default) and are built by
 * {@link net.dublinux.ignition.app.AppComposeBuilder}.
 */
@Component
public class ComposeTemplate {

    private static final Pattern VAR = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    private final String zoneTemplate = load("/compose/zone-compose.yml.tmpl");

    /** Vars {@code zone-compose.yml.tmpl} references. */
    public static final java.util.Set<String> ZONE_VARS = java.util.Set.of(
            "ZONE_SLUG", "BASE_DOMAIN", "CPU_FORGEJO", "MEM_FORGEJO",
            "CPU_DIND", "MEM_DIND", "CPU_RUNNER", "MEM_RUNNER",
            "GIT_ENTRYPOINT", "GIT_TLS_LABELS", "GIT_REQUIRE_SIGNIN", "GIT_PUSH_CREATE_PRIVATE",
            "FORGEJO_IMAGE", "RUNNER_IMAGE");

    public String renderZone(Map<String, String> vars) {
        return substitute(zoneTemplate, vars);
    }

    static String substitute(String template, Map<String, String> vars) {
        Matcher m = VAR.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String replacement = vars.containsKey(key) ? vars.get(key) : m.group(0);
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String load(String resource) {
        try (InputStream in = ComposeTemplate.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("missing template " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("reading " + resource, e);
        }
    }
}
