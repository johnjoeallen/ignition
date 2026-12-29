package net.dublinux.ignition.web;

import jakarta.servlet.http.HttpServletRequest;
import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.auth.CurrentUser;
import net.dublinux.ignition.auth.PasskeyPrompt;
import net.dublinux.ignition.auth.PasskeyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** The signed-in person's own account: their passkeys. */
@Controller
public class AccountController {

    private static final Logger log = LoggerFactory.getLogger(AccountController.class);

    private final CurrentUser currentUser;
    private final PasskeyService passkeys;

    private final net.dublinux.ignition.mcp.McpKeyService mcpKeys;
    private final net.dublinux.ignition.config.IgnitionProperties props;

    public AccountController(CurrentUser currentUser, PasskeyService passkeys,
                             net.dublinux.ignition.mcp.McpKeyService mcpKeys,
                             net.dublinux.ignition.config.IgnitionProperties props) {
        this.mcpKeys = mcpKeys;
        this.props = props;
        this.currentUser = currentUser;
        this.passkeys = passkeys;
    }

    @GetMapping("/account")
    public String account(Model model) {
        AppUser u = currentUser.get().orElseThrow();
        model.addAttribute("passkeys", passkeys.list(u.email()));
        model.addAttribute("passwordOff", passkeys.passwordRefused(u));
        model.addAttribute("adminMinimum", PasskeyService.ADMIN_MINIMUM);
        model.addAttribute("mcpKeys", mcpKeys.list(u.id()));
        model.addAttribute("mcpUrl", publicUrl() + "/mcp");
        return "account";
    }

    /** The new key is carried to the next page load only, and shown there once. */
    @PostMapping("/account/mcp-keys")
    public String createMcpKey(@RequestParam String name, @RequestParam(defaultValue = "90") int days,
                               org.springframework.web.servlet.mvc.support.RedirectAttributes flash) {
        AppUser u = currentUser.get().orElseThrow();
        try {
            flash.addFlashAttribute("newMcpKey", mcpKeys.create(u.id(), name, days));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("mcpError", e.getMessage());
        }
        return "redirect:/account";
    }

    @PostMapping("/account/mcp-keys/revoke")
    public String revokeMcpKey(@RequestParam java.util.UUID id) {
        AppUser u = currentUser.get().orElseThrow();
        if (mcpKeys.revoke(u.id(), id)) {
            log.info("MCP key revoked by {}", u.email());
        }
        return "redirect:/account";
    }

    private String publicUrl() {
        String url = props.getPublicUrl() == null || props.getPublicUrl().isBlank()
                ? "https://" + props.getBaseDomain() : props.getPublicUrl();
        return url.replaceAll("/+$", "");
    }

    @PostMapping("/account/passkeys/remove")
    public String remove(@RequestParam String id) {
        AppUser u = currentUser.get().orElseThrow();
        if (passkeys.remove(u.email(), id)) {
            log.info("passkey removed by {}", u.email());
        }
        return "redirect:/account?removed";
    }

    /** The passkey offer was answered, either way: not made again until the next sign-in. */
    @PostMapping("/account/passkey-prompt/dismiss")
    public ResponseEntity<Void> dismissPrompt(HttpServletRequest req) {
        PasskeyPrompt.clear(req);
        return ResponseEntity.noContent().build();
    }
}
