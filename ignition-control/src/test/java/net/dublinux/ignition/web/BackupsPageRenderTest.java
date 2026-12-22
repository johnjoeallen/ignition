package net.dublinux.ignition.web;

import static org.assertj.core.api.Assertions.assertThat;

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

import net.dublinux.ignition.backup.BackupFiles;
import net.dublinux.ignition.backup.BackupStore;

/** Renders {@code backups.html} as a platform admin. */
class BackupsPageRenderTest {

    @Test
    void aDatabaseBackupSaysHowItIsRestoredAndHasNoRestoreButton() {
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
        ctx.setVariable("settings", new BackupStore.Settings(null, "bk@nas", "/srv/bk", null, 7, null));
        ctx.setVariable("nodes", List.of());
        ctx.setVariable("teams", List.of("qb"));
        ctx.setVariable("runs", List.of());
        ctx.setVariable("serverZone", "UTC");
        ctx.setVariable("stored", List.of(new BackupFiles.Stored("_platform/20260101-020000-nightly",
                new BackupFiles.Manifest(1, "_platform", "nightly", "", "", "", 1024, List.of()))));

        String html = engine.process("backups", ctx);

        assertThat(html).contains("scripts/restore-ignition.sh").contains("Ignition database").doesNotContain("Restore…");
    }
}
