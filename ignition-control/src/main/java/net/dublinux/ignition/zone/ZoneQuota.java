package net.dublinux.ignition.zone;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** A zone's overrides of the platform-default limits. A null field = use the default. Row in {@code zone_quota}. */
@Entity
@Table(name = "zone_quota")
public class ZoneQuota {

    @Id
    @Column(name = "zone_slug")
    private String zoneSlug;
    @Column(name = "cpu_forgejo") private Double cpuForgejo;
    @Column(name = "mem_forgejo") private String memForgejo;
    @Column(name = "cpu_dind") private Double cpuDind;
    @Column(name = "mem_dind") private String memDind;
    @Column(name = "cpu_runner") private Double cpuRunner;
    @Column(name = "mem_runner") private String memRunner;
    @Column(name = "cpu_app") private Double cpuApp;
    @Column(name = "mem_app") private String memApp;
    @Column(name = "cpu_svc") private Double cpuSvc;
    @Column(name = "mem_svc") private String memSvc;

    protected ZoneQuota() {
    }

    public ZoneQuota(String zoneSlug) {
        this.zoneSlug = zoneSlug;
    }

    /** Copy every override from {@code l}, storing null where it equals the platform default {@code d}. */
    void set(ZoneLimits l, ZoneLimits d) {
        cpuForgejo = l.cpuForgejo() == d.cpuForgejo() ? null : l.cpuForgejo();
        memForgejo = l.memForgejo().equals(d.memForgejo()) ? null : l.memForgejo();
        cpuDind = l.cpuDind() == d.cpuDind() ? null : l.cpuDind();
        memDind = l.memDind().equals(d.memDind()) ? null : l.memDind();
        cpuRunner = l.cpuRunner() == d.cpuRunner() ? null : l.cpuRunner();
        memRunner = l.memRunner().equals(d.memRunner()) ? null : l.memRunner();
        cpuApp = l.cpuApp() == d.cpuApp() ? null : l.cpuApp();
        memApp = l.memApp().equals(d.memApp()) ? null : l.memApp();
        cpuSvc = l.cpuSvc() == d.cpuSvc() ? null : l.cpuSvc();
        memSvc = l.memSvc().equals(d.memSvc()) ? null : l.memSvc();
    }

    /** The defaults {@code d} with this row's overrides laid over them. */
    ZoneLimits over(ZoneLimits d) {
        return new ZoneLimits(
                cpuForgejo != null ? cpuForgejo : d.cpuForgejo(), memForgejo != null ? memForgejo : d.memForgejo(),
                cpuDind != null ? cpuDind : d.cpuDind(), memDind != null ? memDind : d.memDind(),
                cpuRunner != null ? cpuRunner : d.cpuRunner(), memRunner != null ? memRunner : d.memRunner(),
                cpuApp != null ? cpuApp : d.cpuApp(), memApp != null ? memApp : d.memApp(),
                cpuSvc != null ? cpuSvc : d.cpuSvc(), memSvc != null ? memSvc : d.memSvc());
    }
}
