package net.dublinux.ignition.web;

import java.util.Map;

import net.dublinux.ignition.app.AppService;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The CI bridge. Bearer = the zone's {@code deploy-token} (enforced by
 * {@code SecurityConfig}: {@code POST /deploy|/undeploy} needs {@code DEPLOY}).
 * Contract preserved from {@code ign-control.py}:
 * {@code POST /deploy {app, image, port}}, {@code POST /undeploy {app}}.
 */
@RestController
public class DeployController {

    private final AppService apps;

    private final net.dublinux.ignition.release.DeployGate gate;

    public DeployController(AppService apps, net.dublinux.ignition.release.DeployGate gate) {
        this.apps = apps;
        this.gate = gate;
    }

    @PostMapping("/deploy")
    public ResponseEntity<?> deploy(@RequestBody Map<String, Object> body) {
        String slug = zoneOr403();
        String app = str(body.get("app"));
        String image = str(body.get("image"));
        int port = intOr(body.get("port"), 8080);
        var channel = net.dublinux.ignition.app.Channel.fromPayload(str(body.get("channel")));
        String ref = str(body.get("ref"));
        if (ref.isEmpty()) {
            ref = "main";
        }
        String repo = str(body.get("repo"));   // preview deploys as <repo>-pr-N from <repo>
        if (channel == net.dublinux.ignition.app.Channel.RELEASE) {
            String refused = gate.refusal(slug, app, repo.isEmpty() ? app : repo, image, ref);
            if (refused != null) {
                return err(HttpStatus.FORBIDDEN, refused);
            }
        }
        try {
            AppService.DeployResult r = apps.deploy(slug, app, image, port, channel, ref,
                    repo.isEmpty() ? app : repo);
            return ResponseEntity.ok(Map.of(
                    "ok", true, "zone", r.zone(), "app", r.app(),
                    "deploy_id", r.deployId(), "url", r.url()));
        } catch (net.dublinux.ignition.move.MoveLock.TeamIsMoving e) {
            return ResponseEntity.status(503).body(Map.of("error", e.getMessage()));   // CI's curl retries a 503
        } catch (net.dublinux.ignition.app.ComposeSpecException e) {
            return err(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        } catch (IllegalArgumentException e) {
            return err(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (AppService.DeployException e) {
            return err(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
    }

    @PostMapping("/undeploy")
    public ResponseEntity<?> undeploy(@RequestBody Map<String, Object> body) {
        String slug = zoneOr403();
        String app = str(body.get("app"));
        var channel = net.dublinux.ignition.app.Channel.fromPayload(str(body.get("channel")));
        try {
            apps.undeploy(slug, app, channel);
            return ResponseEntity.ok(Map.of("ok", true, "removed", app));
        } catch (IllegalArgumentException e) {
            return err(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    private static String zoneOr403() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        boolean deploy = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_DEPLOY"));
        if (!deploy) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return auth.getName();   // the zone slug (set by DeployTokenFilter)
    }

    private static ResponseEntity<Map<String, Object>> err(HttpStatus status, String msg) {
        return ResponseEntity.status(status).body(Map.of("error", msg == null ? "" : msg));
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().strip();
    }

    private static int intOr(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? fallback : Integer.parseInt(o.toString().strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** A deploy refused while the app is being moved to another team: CI gets the reason, not a bare 500. */
    @org.springframework.web.bind.annotation.ExceptionHandler(net.dublinux.ignition.move.MoveLock.ProjectIsMoving.class)
    public org.springframework.http.ResponseEntity<java.util.Map<String, Object>> projectIsMoving(
            net.dublinux.ignition.move.MoveLock.ProjectIsMoving e) {
        return org.springframework.http.ResponseEntity.status(409)
                .body(java.util.Map.of("ok", false, "error", e.getMessage()));
    }
}
