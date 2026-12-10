package net.dublinux.ignition.zone;

import java.util.regex.Pattern;

/**
 * The resolved CPU / memory limits for one zone: the platform defaults with the zone's
 * overrides laid over them. Memory is a docker size such as {@code 512m} or {@code 4g}.
 */
public record ZoneLimits(double cpuForgejo, String memForgejo, double cpuDind, String memDind,
                         double cpuRunner, String memRunner, double cpuApp, String memApp,
                         double cpuSvc, String memSvc) {

    private static final Pattern MEM = Pattern.compile("^([0-9]+(\\.[0-9]+)?)([mMgG])$");

    /** The zone stack's own footprint — what the node must be able to hold (apps' limits are per app, on top). */
    public double stackCpus() {
        return cpuForgejo + cpuDind + cpuRunner + cpuApp;
    }

    public double stackMemGb() {
        return gb(memForgejo) + gb(memDind) + gb(memRunner) + gb(memApp);
    }

    /** Memory like {@code 512m} / {@code 4g} in GB; 0 if unparseable. */
    public static double gb(String mem) {
        var m = MEM.matcher(mem == null ? "" : mem.strip());
        if (!m.matches()) {
            return 0;
        }
        double v = Double.parseDouble(m.group(1));
        return m.group(3).equalsIgnoreCase("m") ? v / 1024.0 : v;
    }

    /** Throws {@link IllegalArgumentException} naming the field if any limit is not a positive number / size. */
    public ZoneLimits validated() {
        cpu("Forgejo CPU", cpuForgejo); cpu("DinD CPU", cpuDind); cpu("Runner CPU", cpuRunner);
        cpu("App CPU", cpuApp); cpu("Service CPU", cpuSvc);
        mem("Forgejo memory", memForgejo); mem("DinD memory", memDind); mem("Runner memory", memRunner);
        mem("App memory", memApp); mem("Service memory", memSvc);
        return this;
    }

    private static void cpu(String what, double v) {
        if (!(v >= 0.1 && v <= 256)) {
            throw new IllegalArgumentException(what + " must be between 0.1 and 256");
        }
    }

    private static void mem(String what, String v) {
        if (gb(v) <= 0) {
            throw new IllegalArgumentException(what + " must look like 512m or 4g");
        }
    }
}
