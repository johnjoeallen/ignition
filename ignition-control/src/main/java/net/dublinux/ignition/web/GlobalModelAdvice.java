package net.dublinux.ignition.web;

import net.dublinux.ignition.auth.PasskeyPrompt;
import net.dublinux.ignition.auth.PasskeyService;
import java.util.Optional;

import net.dublinux.ignition.config.IgnitionProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

@ControllerAdvice(assignableTypes = {PlatformConsoleController.class, ZoneConsoleController.class,
        RosterController.class, UsersController.class,
        AccountController.class, ProxyRoutesController.class, BackupsController.class,
        ProjectMovesController.class})
public class GlobalModelAdvice {

    private final IgnitionProperties props;
    private final Optional<BuildProperties> buildProperties;
    private final String assignedVersion;
    private final PasskeyService passkeys;

    public GlobalModelAdvice(IgnitionProperties props, Optional<BuildProperties> buildProperties,
                             @org.springframework.beans.factory.annotation.Value("${APP_VERSION:}") String assignedVersion,
                             PasskeyService passkeys) {
        this.passkeys = passkeys;
        this.props = props;
        this.buildProperties = buildProperties;
        this.assignedVersion = assignedVersion == null ? "" : assignedVersion.strip();
    }

    /**
     * What's actually running, shown small in the sidebar — the exact question
     * "did my redeploy take" keeps coming up (an old cached image, a pinned
     * IGN_CONTROL_VERSION, a CI build that hadn't finished yet), and eyeballing
     * a version string beats re-deriving it from docker inspect every time.
     * Empty outside a real container build (dev, tests) — no build-info.properties
     * on the classpath then, so there's nothing false to show instead.
     */
    @ModelAttribute("buildVersion")
    public String buildVersion() {
        return runningVersion(assignedVersion, buildProperties.map(BuildProperties::getVersion).orElse("dev"));
    }

    /** The version CI assigned (the tag, or main-&lt;sha&gt;), else the Maven one. Also what {@code /api/version} reports. */
    static String runningVersion(String assigned, String fallback) {
        return assigned == null || assigned.isBlank() ? fallback : assigned.strip();
    }

    @ModelAttribute("buildCommit")
    public String buildCommit() {
        return buildProperties.map(bp -> bp.get("git.commit")).filter(s -> s != null && !s.isBlank())
                .map(s -> s.length() > 7 ? s.substring(0, 7) : s)
                .orElse("");
    }

    @ModelAttribute("mirrorFeatureOn")
    public boolean mirrorFeatureOn() {
        return props.getMirror().isEnabled();
    }

    @ModelAttribute("baseDomain")
    public String baseDomain() {
        return props.getBaseDomain();
    }

    /** The offer to set up a passkey, after a password or emailed-link sign-in by someone with none. */
    @ModelAttribute("passkeyPrompt")
    public boolean passkeyPrompt(jakarta.servlet.http.HttpServletRequest req, java.security.Principal who) {
        return who != null && PasskeyPrompt.armed(req) && passkeys.count(who.getName()) == 0;
    }

    @ModelAttribute("principal")
    public String principal() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? "" : auth.getName();
    }

    /** Nodes/Teams/Users are platform-admin only — the shell hides them from a plain team member. */
    @ModelAttribute("isPlatformAdmin")
    public boolean isPlatformAdmin() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("PLATFORM_ADMIN"));
    }
}
