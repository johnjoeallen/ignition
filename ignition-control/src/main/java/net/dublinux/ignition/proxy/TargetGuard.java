package net.dublinux.ignition.proxy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Decides whether the edge may be pointed at a target. A route makes the controller —
 * which holds every token and drives every node's Docker daemon — open connections to an
 * address an operator typed, so this is the SSRF boundary.
 *
 * <p>Always refused: loopback, link-local (the cloud metadata address {@code 169.254.169.254}),
 * unspecified and multicast addresses, and any host that is not a dotted name or an IP literal
 * (a bare {@code ignition-control} or {@code localhost} would reach a container on the edge's own
 * Docker network). Anything else listed in {@code deny} (the WireGuard range, say) is refused too.
 * If {@code allow} is non-empty, only addresses inside it are accepted.
 *
 * <p>A host <i>name</i> is resolved here and every address it returns is checked — but Traefik
 * resolves it again per request, so a name that later resolves elsewhere (DNS rebinding) is not
 * caught. Use an IP literal, or an {@code allow} list, where that matters.
 */
public final class TargetGuard {

    private static final Pattern NAME = Pattern.compile(
            "^(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");

    private final List<Cidr> deny;
    private final List<Cidr> allow;

    public TargetGuard(List<String> deny, List<String> allow) {
        this.deny = parse(deny);
        this.allow = parse(allow);
    }

    /** @throws IllegalArgumentException with the reason the target is refused */
    public void check(String host) {
        String h = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) {
            throw new IllegalArgumentException("a target host is required");
        }
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        List<InetAddress> addrs;
        if (isIpLiteral(h)) {
            addrs = List.of(literal(h));
        } else {
            if (!NAME.matcher(h).matches()) {
                throw new IllegalArgumentException(
                        "'" + host + "' is not an IP address or a fully-qualified host name");
            }
            if (h.equals("localhost") || h.endsWith(".localhost") || h.equals("host.docker.internal")) {
                throw new IllegalArgumentException("'" + host + "' is not an allowed target");
            }
            try {
                addrs = List.of(InetAddress.getAllByName(h));
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("'" + host + "' does not resolve");
            }
        }
        for (InetAddress a : addrs) {
            refuseUnsafe(a, host);
            for (Cidr d : deny) {
                if (d.contains(a)) {
                    throw new IllegalArgumentException(
                            a.getHostAddress() + " is in a range the edge may not reach (" + d + ")");
                }
            }
            if (!allow.isEmpty() && allow.stream().noneMatch(c -> c.contains(a))) {
                throw new IllegalArgumentException(
                        a.getHostAddress() + " is outside the ranges targets are allowed in");
            }
        }
    }

    private static void refuseUnsafe(InetAddress a, String shown) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress() || a.isMulticastAddress()) {
            throw new IllegalArgumentException(
                    "'" + shown + "' is a loopback, link-local or unspecified address — not allowed");
        }
    }

    static boolean isIpLiteral(String h) {
        return h.matches("^[0-9.]+$") || h.contains(":");
    }

    private static InetAddress literal(String h) {
        try {
            if (h.matches("^\\d{1,3}(\\.\\d{1,3}){3}$") || h.contains(":")) {
                return InetAddress.getByName(h);
            }
        } catch (UnknownHostException ignored) {
            // falls through to the message below
        }
        throw new IllegalArgumentException("'" + h + "' is not a valid IP address");
    }

    private static List<Cidr> parse(List<String> in) {
        List<Cidr> out = new ArrayList<>();
        if (in != null) {
            for (String s : in) {
                if (s != null && !s.isBlank()) {
                    out.add(Cidr.parse(s.trim()));
                }
            }
        }
        return out;
    }

    /** An IPv4 or IPv6 network. */
    public record Cidr(byte[] net, int bits, String text) {

        public static Cidr parse(String s) {
            String[] p = s.split("/", 2);
            try {
                if (!isIpLiteral(p[0])) {
                    throw new IllegalArgumentException("not an IP address");
                }
                byte[] b = InetAddress.getByName(p[0]).getAddress();
                int bits = p.length == 2 ? Integer.parseInt(p[1]) : b.length * 8;
                if (bits < 0 || bits > b.length * 8) {
                    throw new IllegalArgumentException("bad prefix length");
                }
                return new Cidr(b, bits, s);
            } catch (UnknownHostException | RuntimeException e) {
                throw new IllegalArgumentException("'" + s + "' is not a valid CIDR range (e.g. 10.0.0.0/8)");
            }
        }

        public boolean contains(InetAddress a) {
            byte[] x = a.getAddress();
            if (x.length != net.length) {
                return false;
            }
            int full = bits / 8;
            for (int i = 0; i < full; i++) {
                if (x[i] != net[i]) {
                    return false;
                }
            }
            int rem = bits % 8;
            if (rem == 0) {
                return true;
            }
            int mask = 0xFF << (8 - rem) & 0xFF;
            return (x[full] & mask) == (net[full] & mask);
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
