package net.dublinux.ignition.web;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import net.dublinux.ignition.auth.AccountService;
import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.auth.AppUserRepository;
import net.dublinux.ignition.auth.CurrentUser;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Platform-wide account management: everyone with an Ignition login, their
 * status, and the platform-admin flag. Team membership (who's a member/admin
 * of a given team) is on that team's own console instead — see
 * {@link ZoneConsoleController}.
 */
@Controller
public class UsersController {

    private final AppUserRepository users;
    private final AccountService accounts;
    private final CurrentUser currentUser;
    private final net.dublinux.ignition.auth.PasskeyService passkeys;

    private final net.dublinux.ignition.mcp.McpKeyService mcpKeys;

    public UsersController(AppUserRepository users, AccountService accounts, CurrentUser currentUser,
                           net.dublinux.ignition.auth.PasskeyService passkeys,
                           net.dublinux.ignition.mcp.McpKeyService mcpKeys) {
        this.mcpKeys = mcpKeys;
        this.passkeys = passkeys;
        this.users = users;
        this.accounts = accounts;
        this.currentUser = currentUser;
    }

    @GetMapping("/users")
    public String users(Model model) {
        List<AppUser> all = users.findAll().stream()
                .sorted(Comparator.comparing(AppUser::email))
                .toList();
        model.addAttribute("users", all);
        model.addAttribute("currentUserId", currentUser.get().map(AppUser::id).orElse(null));
        model.addAttribute("passkeyCounts", passkeys.counts());
        model.addAttribute("mcpKeyCounts", mcpKeys.liveCounts());
        return "users";
    }

    @PostMapping("/users/{id}/mcp-keys/revoke")
    public String revokeMcpKeys(@PathVariable UUID id) {
        mcpKeys.revokeAll(id);
        return redirect("MCP keys revoked");
    }

    @PostMapping("/users/invite")
    public String invite(@RequestParam String email) {
        try {
            AppUser u = accounts.invite(email);
            return redirect(u.email() + " invited — they'll get an activation email");
        } catch (RuntimeException e) {
            return redirect(e.getMessage());
        }
    }

    @PostMapping("/users/{id}/approve")
    public String approve(@PathVariable UUID id) {
        return act(id, () -> accounts.approve(id), "approved — activation email sent");
    }

    @PostMapping("/users/{id}/activation/resend")
    public String resendActivation(@PathVariable UUID id) {
        return act(id, () -> {
            if (!accounts.resendActivation(id)) {
                throw new IllegalStateException("user is already activated or not ready for activation");
            }
        }, "activation link resent");
    }

    @PostMapping("/users/{id}/admin")
    public String setAdmin(@PathVariable UUID id, @RequestParam boolean value) {
        UUID actingUserId = currentUser.get().map(AppUser::id).orElse(null);
        return act(id, () -> accounts.setPlatformAdmin(id, value, actingUserId),
                value ? "made a platform admin" : "platform admin revoked");
    }

    /** For someone who has lost their devices and their mailbox: their password works again. */
    @PostMapping("/users/{id}/passkeys/clear")
    public String clearPasskeys(@PathVariable UUID id) {
        return act(id, () -> passkeys.removeAll(users.findById(id).orElseThrow().email()), "passkeys cleared");
    }

    @PostMapping("/users/{id}/disable")
    public String setDisabled(@PathVariable UUID id, @RequestParam boolean value) {
        return act(id, () -> accounts.setDisabled(id, value), value ? "disabled" : "re-enabled");
    }

    @PostMapping("/users/{id}/delete")
    public String delete(@PathVariable UUID id) {
        UUID actingUserId = currentUser.get().map(AppUser::id).orElse(null);
        return act(id, () -> accounts.deleteUser(id, actingUserId), "user deleted");
    }

    private String act(UUID id, Runnable action, String okMsg) {
        try {
            action.run();
            return redirect(okMsg);
        } catch (RuntimeException e) {
            return redirect(e.getMessage());
        }
    }

    private static String redirect(String msg) {
        return "redirect:/users?m=" + java.net.URLEncoder.encode(msg, java.nio.charset.StandardCharsets.UTF_8);
    }
}
