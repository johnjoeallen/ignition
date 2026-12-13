package net.dublinux.ignition.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import net.dublinux.ignition.proxy.ProxyRoute;
import net.dublinux.ignition.proxy.ProxyRouteService;

/** Renders {@code routes.html} as a platform admin. */
class RoutesPageRenderTest {

    private static String render(List<ProxyRoute> routes, Map<String, ProxyRouteService.Check> checks) {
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
        ctx.setVariable("baseDomain", "ignition.example");
        ctx.setVariable("routes", routes);
        ctx.setVariable("checks", checks);
        ctx.setVariable("hostOf", (Function<String, String>) n -> n + ".proxy.ignition.example");
        return engine.process("routes", ctx);
    }

    @Test
    void listsEachRouteWithItsAddressTargetAndAccess() {
        var acl = new ProxyRoute("grafana", "https", "10.0.4.7", 3000);
        acl.setAccess(ProxyRoute.Access.IP_ALLOWLIST);
        acl.setAllowCidrs("10.0.0.0/8");
        var open = new ProxyRoute("docs", "http", "docs.corp.example", 80);
        open.setAccess(ProxyRoute.Access.PUBLIC);
        String html = render(List.of(acl, open), Map.of("grafana", new ProxyRouteService.Check(true, "connects (3 ms); GET / answers HTTP 200 in 9 ms"),
                "docs", new ProxyRouteService.Check(false, "refused the connection — nothing is listening there")));
        assertThat(html).contains("grafana.proxy.ignition.example").contains("https://10.0.4.7:3000")
                .contains("10.0.0.0/8").contains("reachable").contains("unreachable").contains("answers HTTP 200").contains("nothing is listening").contains("public")
                .contains("/routes/grafana/delete");
    }

    @Test
    void anEmptyListSaysSo() {
        assertThat(render(List.of(), Map.of())).contains("No routes yet");
    }

    @Test
    void theLogsPageShowsTheFindingTheEdgeLogAndTheEvents() {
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
        ctx.setVariable("route", new ProxyRoute("obsinity", "https", "tornado.dublinux.lan", 3086));
        ctx.setVariable("host", "obsinity.proxy.ignition.example");
        ctx.setVariable("check", new ProxyRouteService.Check(false, "no answer from 10.0.0.5:3086 in 2s"));
        ctx.setVariable("edge", List.of("GET / 504 route-obsinity@file 30001ms"));
        ctx.setVariable("events", List.of("2026-12-13T10:00:00Z  UNREACHABLE: no answer"));
        String html = engine.process("route-logs", ctx);
        assertThat(html).contains("obsinity.proxy.ignition.example").contains("no answer from 10.0.0.5:3086")
                .contains("504 route-obsinity@file 30001ms").contains("UNREACHABLE");
    }
}
