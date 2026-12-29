package net.dublinux.ignition.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Records who signed in, or tried to, and forgets it after {@link #KEEP}. */
@Service
public class LoginAudit {

    public static final Duration KEEP = Duration.ofDays(30);
    private static final Logger log = LoggerFactory.getLogger(LoginAudit.class);

    private final LoginEventRepository events;

    public LoginAudit(LoginEventRepository events) {
        this.events = events;
    }

    public void success(String method, String email, HttpServletRequest req) {
        record(method, email, true, null, req);
    }

    public void failure(String method, String email, String reason, HttpServletRequest req) {
        record(method, email, false, reason, req);
    }

    /** Never fails the sign-in it describes. */
    private void record(String method, String email, boolean success, String reason, HttpServletRequest req) {
        try {
            events.save(new LoginEvent(cut(email, 254), method, success, cut(reason, 200), clientIp(req),
                    cut(req.getHeader("User-Agent"), 300)));
        } catch (RuntimeException e) {
            log.warn("could not record a {} sign-in for {}", method, email, e);
        }
    }

    /**
     * The edge proxy appends the address it saw to {@code X-Forwarded-For}, so only the last entry is its word;
     * anything before it came from the caller.
     */
    static String clientIp(HttpServletRequest req) {
        String forwarded = req.getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank()) {
            return req.getRemoteAddr();
        }
        return cut(forwarded.substring(forwarded.lastIndexOf(',') + 1).strip(), 64);
    }

    public List<LoginEvent> search(String email, boolean failedOnly, int limit) {
        return events.search(Instant.now().minus(KEEP), email == null ? "" : email.strip(), failedOnly,
                PageRequest.of(0, limit));
    }

    public List<LoginEvent> of(String email, Instant since, int limit) {
        return events.findByEmailIgnoreCaseAndAtAfterOrderByAtDesc(email, since, PageRequest.of(0, limit));
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1H")
    public void prune() {
        events.deleteOlderThan(Instant.now().minus(KEEP));
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        String clean = s.replace("\u0000", ""); // Postgres refuses it, and the row would be lost
        return clean.length() <= max ? clean : clean.substring(0, max);
    }
}
