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

/** Renders {@code routes.html} as a platform admin. */
class RoutesPageRenderTest {

    private static String render(List<ProxyRoute> routes, Map<String, Boolean> reachable) {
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
        ctx.setVariable("reachable", reachable);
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
        String html = render(List.of(acl, open), Map.of("grafana", true, "docs", false));
        assertThat(html).contains("grafana.proxy.ignition.example").contains("https://10.0.4.7:3000")
                .contains("10.0.0.0/8").contains("reachable").contains("unreachable").contains("public")
                .contains("/routes/grafana/delete");
    }

    @Test
    void anEmptyListSaysSo() {
        assertThat(render(List.of(), Map.of())).contains("No routes yet");
    }
}
