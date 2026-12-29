package net.dublinux.ignition.web;

import net.dublinux.ignition.auth.LoginAudit;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** Who signed in, or tried to. Platform admins only, by the security chain's catch-all. */
@Controller
public class SignInsController {

    private static final int SHOWN = 500;

    private final LoginAudit audit;

    public SignInsController(LoginAudit audit) {
        this.audit = audit;
    }

    @GetMapping("/sign-ins")
    public String signIns(@RequestParam(defaultValue = "") String email,
                          @RequestParam(defaultValue = "false") boolean failed, Model model) {
        model.addAttribute("events", audit.search(email, failed, SHOWN));
        model.addAttribute("email", email);
        model.addAttribute("failed", failed);
        model.addAttribute("shown", SHOWN);
        model.addAttribute("days", LoginAudit.KEEP.toDays());
        return "sign-ins";
    }
}
