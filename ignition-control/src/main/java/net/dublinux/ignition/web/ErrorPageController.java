package net.dublinux.ignition.web;

import java.security.SecureRandom;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Every unhandled error ends here instead of Spring's Whitelabel page. The visitor gets a reference code; the log
 * gets the same code with what was asked for and, where there is one, the stack trace. Nothing about the failure is
 * shown. The page is built here with no template, stylesheet or model, so it cannot fail the way the page it stands
 * in for did.
 */
@RestController
public class ErrorPageController implements ErrorController {

    private static final Logger log = LoggerFactory.getLogger(ErrorPageController.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    /** No 0/O or 1/I/L: the code gets read aloud and typed into a search. */
    private static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";

    @RequestMapping("/error")
    public ResponseEntity<String> error(HttpServletRequest request) {
        int status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) instanceof Integer code ? code : 404;
        String ref = newRef();
        record(request, status, ref);
        String accept = String.valueOf(request.getHeader(HttpHeaders.ACCEPT));
        boolean browser = accept.contains(MediaType.TEXT_HTML_VALUE);
        return ResponseEntity.status(status)
                .contentType(browser ? MediaType.valueOf("text/html;charset=UTF-8") : MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(browser ? page(status, ref)
                        : "{\"error\":\"" + title(status) + "\",\"ref\":\"" + ref + "\"}");
    }

    /** No query string: sign-in and activation links carry their token there. */
    private static void record(HttpServletRequest request, int status, String ref) {
        Object uri = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        Object method = request.getAttribute("jakarta.servlet.error.method");
        Throwable cause = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION) instanceof Throwable t ? t
                : request.getAttribute("org.springframework.web.servlet.DispatcherServlet.EXCEPTION")
                        instanceof Throwable resolved ? resolved : null;
        String line = "error ref %s: %d on %s %s, user %s".formatted(ref, status,
                method == null ? request.getMethod() : method, clean(uri), clean(request.getRemoteUser()));
        if (status >= 500) {
            log.error(line, cause);
        } else {
            log.warn("{}{}", line, cause == null ? "" : ": " + clean(cause.getMessage()));
        }
    }

    /** What a visitor sent must not be able to start a new log line. */
    private static String clean(Object value) {
        return value == null ? "-" : value.toString().replaceAll("\\p{Cntrl}", "?");
    }

    static String newRef() {
        StringBuilder ref = new StringBuilder("IGN-");
        for (int i = 0; i < 8; i++) {
            ref.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return ref.toString();
    }

    private static String title(int status) {
        return switch (status) {
            case 403 -> "You are not allowed to do that";
            case 404 -> "There is nothing here";
            case 405 -> "That address cannot be opened like this";
            default -> status >= 500 ? "Something blew up" : "That did not work";
        };
    }

    private static String page(int status, String ref) {
        return """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Ignition · %2$s</title>
                <style>
                  :root { color-scheme: light dark; }
                  body { font-family: system-ui, sans-serif; display: grid; place-items: center; min-height: 100vh;
                         margin: 0; text-align: center; }
                  main { padding: 2rem; max-width: 34rem; }
                  svg { width: 12rem; height: 12rem; }
                  code { font-size: 1.6rem; font-weight: 700; user-select: all; }
                </style></head>
                <body><main>
                <svg viewBox="0 0 120 120" role="img" aria-label="bomb">
                  <circle cx="52" cy="72" r="38" fill="#2b2f36" stroke="#8a919c" stroke-width="2"/>
                  <path d="M30 62 a24 24 0 0 1 18 -16" fill="none" stroke="#fff" stroke-width="5" stroke-linecap="round" opacity=".5"/>
                  <rect x="70" y="32" width="18" height="16" rx="3" transform="rotate(45 79 40)" fill="#5b616b"/>
                  <path d="M84 35 Q92 16 104 22" fill="none" stroke="#a9743f" stroke-width="4" stroke-linecap="round"/>
                  <path d="M104 8 l3 9 9 -4 -5 9 8 6 -10 1 1 10 -7 -8 -7 7 2 -10 -9 -2 9 -5 -3 -9 7 6z" fill="#ff9d00"/>
                  <circle cx="104" cy="22" r="4" fill="#ffe14d"/>
                </svg>
                <h1>%2$s</h1>
                <p>Error %1$d. If you need help, quote this reference:</p>
                <p><code>%3$s</code></p>
                <p><a href="/">Back to the start</a></p>
                </main></body></html>
                """.formatted(status, title(status), ref);
    }
}
