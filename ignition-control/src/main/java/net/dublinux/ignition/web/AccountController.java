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

    public AccountController(CurrentUser currentUser, PasskeyService passkeys) {
        this.currentUser = currentUser;
        this.passkeys = passkeys;
    }

    @GetMapping("/account")
    public String account(Model model) {
        AppUser u = currentUser.get().orElseThrow();
        model.addAttribute("passkeys", passkeys.list(u.email()));
        model.addAttribute("passwordOff", passkeys.passwordRefused(u));
        model.addAttribute("adminMinimum", PasskeyService.ADMIN_MINIMUM);
        return "account";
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
