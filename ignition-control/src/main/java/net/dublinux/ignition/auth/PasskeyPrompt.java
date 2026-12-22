package net.dublinux.ignition.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

/**
 * The offer to set up a passkey after signing in with a password or an emailed link: a mark on the session, cleared
 * when the person answers it, so it is made once per sign-in and never after a passkey sign-in.
 */
public final class PasskeyPrompt {

    private static final String ATTR = "ignition.passkeyPrompt";

    private PasskeyPrompt() {
    }

    public static void arm(HttpServletRequest req) {
        req.getSession().setAttribute(ATTR, Boolean.TRUE);
    }

    public static boolean armed(HttpServletRequest req) {
        HttpSession s = req.getSession(false);
        return s != null && s.getAttribute(ATTR) != null;
    }

    public static void clear(HttpServletRequest req) {
        HttpSession s = req.getSession(false);
        if (s != null) {
            s.removeAttribute(ATTR);
        }
    }
}
