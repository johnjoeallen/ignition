package net.dublinux.ignition.web;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import static org.assertj.core.api.Assertions.assertThat;

/** Renders the team page's app list: a description is markdown source, escaped, for the script to render. */
class ZonePageRenderTest {

    @Test
    void appDescriptionsAreMarkdownBlocksAndTheBoxIsMultiline() {
        var resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);

        var servletContext = new MockServletContext();
        var exchange = JakartaServletWebApplication.buildApplication(servletContext)
                .buildExchange(new MockHttpServletRequest(servletContext), new MockHttpServletResponse());
        var ctx = new WebContext(exchange);
        ctx.setVariable("param", Map.of());
        ctx.setVariable("isPlatformAdmin", false);
        ctx.setVariable("principal", "alice@example.com");
        ctx.setVariable("buildVersion", "test");
        ctx.setVariable("buildCommit", "");
        ctx.setVariable("zoneSlug", "acme");
        ctx.setVariable("canManageMembers", false);
        ctx.setVariable("canAllowMirror", false);
        ctx.setVariable("zone", org.mockito.Mockito.mock(net.dublinux.ignition.zone.Zone.class));
        ctx.setVariable("gitUsernames", Map.of());
        ctx.setVariable("mirrorProblems", List.of());
        ctx.setVariable("mirrorTeam", null);
        ctx.setVariable("stack", null);
        ctx.setVariable("currentUserId", null);
        ctx.setVariable("myGitUsername", null);
        ctx.setVariable("myGitPassword", null);
        ctx.setVariable("myGitPat", null);
        ctx.setVariable("apps", List.of(
                new ZoneConsoleController.AppRow("cards", "Cards", "# Cards\n<img src=x>", "v1.0.0", false,
                        false, null, null, null, null, null),
                new ZoneConsoleController.AppRow("empty", "Empty", "", "v1.0.0", false,
                        false, null, null, null, null, null)));
        ctx.setVariable("devs", List.of());
        ctx.setVariable("members", List.of());

        String html = engine.process("zone", ctx);

        assertThat(html).contains("data-md-editor").contains("/js/md-editor.js")
                .contains("# Cards\n&lt;img src=x&gt;").doesNotContain("<img src=x>");
        assertThat(html.split("class=\"md-view\"", -1)).hasSize(2);
    }
}
