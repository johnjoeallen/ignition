package net.dublinux.ignition.mirror;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import net.dublinux.ignition.config.IgnitionProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Asks GitHub's API whether a token can see and write a repo, and decides by HTTP status rather than by
 * the wording of git's error. Used only when a mirror reports a failure. Disabled (returns
 * {@link Result#UNKNOWN}) when {@code ignition.mirror.api-url} is blank, e.g. for a non-GitHub host.
 */
@Component
public class GithubProbe {

    private static final Logger log = LoggerFactory.getLogger(GithubProbe.class);

    /** {@code state} null = the probe could not tell; {@code tokenExpires} is GitHub's own date, when it sends one. */
    public record Result(MirrorState state, LocalDate tokenExpires) {
        static final Result UNKNOWN = new Result(null, null);
    }

    private final IgnitionProperties props;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();

    public GithubProbe(IgnitionProperties props) {
        this.props = props;
    }

    public Result probe(String target, String token) {
        String api = props.getMirror().getApiUrl();
        if (api == null || api.isBlank()) {
            return Result.UNKNOWN;
        }
        try {
            var req = HttpRequest.newBuilder(URI.create(api.replaceAll("/+$", "") + "/repos/" + target))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .GET().build();
            var res = http.send(req, HttpResponse.BodyHandlers.ofString());
            LocalDate expires = expiry(res.headers().firstValue("github-authentication-token-expiration").orElse(null));
            return new Result(decide(res.statusCode(),
                    res.headers().firstValue("x-ratelimit-remaining").orElse(null), res.body(), json), expires);
        } catch (java.io.IOException | RuntimeException e) {
            log.info("GitHub probe for {} could not run: {}", target, e.getMessage());   // never the token
            return Result.UNKNOWN;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.UNKNOWN;
        }
    }

    /** Pure: status (plus rate-limit header and body) to a state; null when GitHub's answer doesn't settle it. */
    static MirrorState decide(int status, String rateRemaining, String body, ObjectMapper json) {
        switch (status) {
            case 401:
                return MirrorState.CREDENTIALS_INVALID;
            case 403:
                return "0".equals(rateRemaining) ? null : MirrorState.NO_WRITE_ACCESS;
            case 404:
                return MirrorState.TARGET_MISSING;
            case 200:
                try {
                    var perms = json.readTree(body).path("permissions");
                    if (perms.has("push") && !perms.path("push").asBoolean()) {
                        return MirrorState.NO_WRITE_ACCESS;
                    }
                } catch (RuntimeException e) {
                    return null;
                }
                return null;   // the token is fine: whatever failed was not the credentials
            default:
                return null;
        }
    }

    /** {@code 2026-03-01 12:00:00 UTC} → the date. Null for none, or a format we don't know. */
    static LocalDate expiry(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(header.replace(" UTC", "Z").replace(' ', 'T'),
                    DateTimeFormatter.ISO_DATE_TIME).toLocalDate();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
