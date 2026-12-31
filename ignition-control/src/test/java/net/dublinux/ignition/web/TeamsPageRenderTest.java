package net.dublinux.ignition.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import net.dublinux.ignition.auth.ZoneMember;
import net.dublinux.ignition.upgrade.ForgejoUpgrade;
import net.dublinux.ignition.upgrade.ForgejoUpgradeService.Availability;
import net.dublinux.ignition.zone.Zone;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

/** Renders {@code teams.html} as a platform admin: the Forgejo version cell and the Upgrade button. */
class TeamsPageRenderTest {

    private static String render(Zone zone, Availability a, ForgejoUpgrade last) {
        return render(zone, a, last, "");
    }

    private static String render(Zone zone, Availability a, ForgejoUpgrade last, String open) {
        return render(zone, a, last, open, List.of("node-1", "node-2"));
    }

    private static String render(Zone zone, Availability a, ForgejoUpgrade last, String open, List<String> nodes) {
        var resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);

        var servletContext = new MockServletContext();
        var app = JakartaServletWebApplication.buildApplication(servletContext);
        var ctx = new WebContext(app.buildExchange(new MockHttpServletRequest(servletContext), new MockHttpServletResponse()));
        ctx.setVariable("param", Map.of());
        ctx.setVariable("isPlatformAdmin", true);
        ctx.setVariable("principal", "admin@example.com");
        ctx.setVariable("buildVersion", "test");
        ctx.setVariable("buildCommit", "");
        ctx.setVariable("zones", List.of(zone));
        ctx.setVariable("myRoles", Map.<String, ZoneMember.Role>of());
        ctx.setVariable("provisioning", Map.of());
        ctx.setVariable("nodeNames", nodes);
        ctx.setVariable("nodeRows", nodes.stream().map(n -> new net.dublinux.ignition.web.PlatformConsoleController.NodeRow(
                new net.dublinux.ignition.node.Node(n, "local", 8, 16, List.of(), net.dublinux.ignition.node.Node.State.ACTIVE), 3, 4, 1)).toList());
        ctx.setVariable("openUpgrade", open);
        ctx.setVariable("upgradable", Map.of(zone.slug(), a));
        ctx.setVariable("lastUpgrade", last == null ? Map.<String, ForgejoUpgrade>of() : Map.of(zone.slug(), last));
        return engine.process("teams", ctx);
    }

    private static Zone zone(String image) {
        var z = new Zone("qb", "node-1", "ignition.example", 3, 4, "git.qb.ignition.example",
                "https://git.qb.ignition.example/", "apps.qb.ignition.example");
        z.setForgejoImage(image);
        return z;
    }

    @Test
    void theUpgradeButtonIsEnabledOnlyWhenAnUpgradeIsAvailable() {
        String on = render(zone("codeberg.org/forgejo/forgejo:11"),
                new Availability(true, "upgrade 11 → 15.0", "x:11", "codeberg.org/forgejo/forgejo:15.0"), null);
        assertThat(on).contains("Upgrade git").contains("upgrade 11 → 15.0").contains("data-git-version=\"qb\"");
        assertThat(on).containsPattern("<button[^>]*title=\"upgrade 11[^\"]*\"[^>]*>Upgrade git");
        assertThat(on).doesNotContainPattern("<button[^>]*disabled[^>]*>Upgrade git");
        assertThat(on).contains("restores the previous version itself");   // the confirm text

        String off = render(zone("codeberg.org/forgejo/forgejo:15.0"),
                new Availability(false, "up to date (15.0)", "x", "y:15.0"), null);
        assertThat(off).containsPattern("<button[^>]*disabled[^>]*>Upgrade git");
        assertThat(off).contains("up to date (15.0)");
    }

    /** The main line says where git stands in plain words, not the last run's state name. */
    @Test
    void theRowSaysUpToDateUpgradeAvailableOrUpgradeInProgress() {
        String upToDate = render(zone("a:15.0"), new Availability(false, "up to date (15.0)", "x", "y"), null);
        assertThat(upToDate).contains("· Up to date").doesNotContain("Upgrade available").doesNotContain("Upgrade in progress");

        String available = render(zone("a:11"), new Availability(true, "upgrade 11 → 15.0", "a:11", "a:15.0"), null);
        assertThat(available).contains("· Upgrade available").doesNotContain("· Up to date");

        var running = new ForgejoUpgrade("qb", "a:11", "a:15.0", "vol");
        running.setState(ForgejoUpgrade.State.UPGRADING, "starting 15.0");
        String inProgress = render(zone("a:11"), new Availability(false, "an upgrade is running", "a:11", "a:15.0"), running);
        assertThat(inProgress).contains("Upgrade in progress").doesNotContain("· Up to date").doesNotContain("· Upgrade available");

        var done = new ForgejoUpgrade("qb", "a:11", "a:15.0", "vol");
        done.setState(ForgejoUpgrade.State.DONE, "upgraded 11 → 15.0");
        String after = render(zone("a:15.0"), new Availability(false, "up to date (15.0)", "x", "y"), done);
        assertThat(after).contains("· Up to date").doesNotContain(">DONE<");

        var stuck = new ForgejoUpgrade("qb", "a:11", "a:15.0", "vol");
        stuck.setState(ForgejoUpgrade.State.ROLLBACK_FAILED, "could not restore");
        String attention = render(zone("a:11"), new Availability(false, "needs attention", "a:11", "a:15.0"), stuck);
        assertThat(attention).contains("· Needs attention").doesNotContain("· Up to date");
    }

    @Test
    void aFailedAttemptStaysInTheTooltipWithoutBeingTheHeadline() {
        var u = new ForgejoUpgrade("qb", "a:11", "a:15.0", "vol");
        u.setState(ForgejoUpgrade.State.ROLLED_BACK, "upgrade failed: boom — restored 11");
        String html = render(zone("a:11"), new Availability(true, "upgrade 11 → 15.0", "a:11", "a:15.0"), u);
        assertThat(html).contains("· Upgrade available").contains("last attempt: upgrade failed: boom");
        assertThat(html).doesNotContain(">ROLLED_BACK<");
    }

    @Test
    void aPatchUpdateSaysPatchAndAWaitingUpgradeOffersCancel() {
        String patch = render(zone("codeberg.org/forgejo/forgejo:15.0"),
                new Availability(true, "a newer patch of 15.0 is available", "x:15.0", "codeberg.org/forgejo/forgejo:15.0", true), null);
        assertThat(patch).contains("newest Forgejo 15.0 patch").contains("a newer patch of 15.0 is available");
        assertThat(patch).doesNotContain("/git-upgrade/cancel\"");   // the row has no cancel form unless one is waiting

        var u = new ForgejoUpgrade("qb", "a:11", "a:15.0", "vol");
        u.setState(ForgejoUpgrade.State.WAITING_FOR_JOBS, "waiting for 2 running CI job containers to finish");
        String waiting = render(zone("a:11"), new Availability(false, "an upgrade is running", "a:11", "a:15.0"), u);
        assertThat(waiting).contains("/teams/qb/git-upgrade/cancel\"").contains("Cancel upgrade");
        assertThat(waiting).doesNotContain(">Upgrade git<");
        assertThat(waiting).contains("waiting for 2 running CI job containers");
    }

    @Test
    void thereIsAButtonToCheckForUpdates() {
        String html = render(zone("a:15.0"), new Availability(false, "up to date", "a", "b"), null);
        assertThat(html).contains("action=\"/upgrades/check\"").contains("Check for git updates");
    }

    @Test
    void theProgressPanelIsOnThePageAndReopensForAnUnseenResult() {
        var done = new ForgejoUpgrade("qb", "a:11", "a:15.0", "vol");
        done.setState(ForgejoUpgrade.State.DONE, "upgraded 11 → 15.0");   // finished, but nobody pressed OK
        String html = render(zone("a:15.0"), new Availability(false, "up to date", "a", "b"), done, "qb");
        assertThat(html).contains("id=\"gitUpgradeModal\"").contains("data-open=\"qb\"").contains("id=\"ugOk\"")
                .contains("/js/git-upgrade.js").contains("data-upgrade-form").contains("data-ug-open=\"qb\"");

        done.setAcknowledged(true);
        String seen = render(zone("a:15.0"), new Availability(false, "up to date", "a", "b"), done, "");
        assertThat(seen).doesNotContain("data-ug-open=\"qb\"");   // nothing to look at any more
    }

    /**
     * Regression: git-upgrade.js sits inside {@code <main>}, but the shell loads bootstrap.bundle.js after the
     * page content. Run at once, the script found no {@code bootstrap}, quit silently, and Upgrade git did a
     * plain form post instead of opening the progress panel. It must wait for the document to load.
     */
    @Test
    void theProgressScriptWaitsForBootstrapToLoad() throws Exception {
        String html = render(zone("a:11"), new Availability(true, "r", "a:11", "a:15.0"), null);
        assertThat(html.indexOf("/js/git-upgrade.js")).isLessThan(html.indexOf("bootstrap.bundle.min.js"));   // why it matters

        String js = new String(TeamsPageRenderTest.class.getResourceAsStream("/static/js/git-upgrade.js").readAllBytes());
        assertThat(js).contains("DOMContentLoaded");
        assertThat(js.indexOf("DOMContentLoaded")).isLessThan(js.indexOf("new bootstrap.Modal")
                + js.length());   // sanity: both present
        // `bootstrap` is only touched inside init(), never at the top level of the file
        int init = js.indexOf("function init()");
        assertThat(init).isPositive();
        assertThat(js.indexOf("window.bootstrap")).isGreaterThan(init);
        assertThat(js.indexOf("new bootstrap.Modal")).isGreaterThan(init);
        assertThat(js.indexOf("document.readyState")).isGreaterThan(js.indexOf("new bootstrap.Modal"));
    }

    /** The confirm dialog comes from git-upgrade.js alone; an inline onsubmit confirm too would ask twice. */
    @Test
    void theUpgradeFormAsksForConfirmationOnlyOnce() throws Exception {
        String html = render(zone("a:11"), new Availability(true, "r", "a:11", "a:15.0"), null);
        int form = html.indexOf("data-upgrade-form");
        String tag = html.substring(html.lastIndexOf("<form", form), html.indexOf(">", form));
        assertThat(tag).contains("data-confirm=").doesNotContain("onsubmit");
    }

    /** Controls live in a per-team collapsible row; Move opens a dialog that lists every node but the current one. */
    @Test
    void controlsLiveInAnExpandablePanelAndMoveListsTheOtherNodes() throws Exception {
        String html = render(zone("a:11"), new Availability(true, "r", "a:11", "a:15.0"), null);
        assertThat(html).contains("data-bs-target=\"#ctl-qb\"").contains("id=\"ctl-qb\"");
        assertThat(html).doesNotContain("Manage");
        assertThat(html.indexOf("team-expander\" data-team-toggle")).isLessThan(html.indexOf("fw-semibold"));   // expander left of the name
        int panel = html.indexOf("id=\"ctl-qb\"");
        assertThat(html.indexOf("Upgrade git")).isGreaterThan(panel);
        assertThat(html.indexOf("Destroy")).isGreaterThan(panel);
        assertThat(html.indexOf("/teams/qb/apps/reseed")).isGreaterThan(panel);
        // the strip shows more than buttons
        assertThat(html.substring(panel)).contains("code.forgejo.org/forgejo/runner:13").contains("apps.qb.ignition.example");
        // no inline node drop-down any more; one shared dialog carries every node, the page script hides the current one
        assertThat(html).doesNotContain("data-move-form");
        assertThat(html).containsPattern("data-move-open[^>]*data-move-team=\"qb\"[^>]*data-move-from=\"node-1\"");
        assertThat(html).contains("id=\"moveModal\"").contains("data-node=\"node-1\"").contains("data-node=\"node-2\"");
        assertThat(html).containsPattern("<input[^>]*name=\"node\"[^>]*value=\"node-2\"");
    }

    @Test
    void moveIsDisabledWhenThereIsNoOtherNode() throws Exception {
        // the fixture has two nodes; a single one must leave Move off
        String html = render(zone("a:11"), new Availability(true, "r", "a:11", "a:15.0"), null, "", List.of("node-1"));
        assertThat(html).containsPattern("data-move-open[^>]*disabled");
    }
}
