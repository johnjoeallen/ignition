package net.dublinux.ignition.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** On a real Tomcat: errors reach the page through the container's error dispatch, which a mock does not do. */
class ErrorPageTest {

    @SpringBootConfiguration
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class})
    @Import({ErrorPageController.class, Broken.class})
    static class App {

        @Bean
        FilterRegistrationBean<Filter> brokenFilter() {
            var bean = new FilterRegistrationBean<Filter>((req, res, chain) -> {
                throw new IllegalStateException("secret detail from a filter");
            });
            bean.addUrlPatterns("/filtered");
            return bean;
        }
    }

    @RestController
    static class Broken {
        @GetMapping("/boom")
        String boom() {
            throw new IllegalStateException("secret detail");
        }

        @PostMapping("/post-only")
        String postOnly() {
            return "ok";
        }
    }

    private static ConfigurableApplicationContext context;

    @BeforeAll
    static void start() {
        context = SpringApplication.run(App.class, "--server.port=0", "--spring.config.location=optional:classpath:/none/");
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    private static HttpResponse<String> get(String path, String accept) throws IOException, InterruptedException {
        String port = context.getEnvironment().getProperty("local.server.port");
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Accept", accept).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void everyKindOfFailureGetsTheBombAndAReference() throws Exception {
        for (var expected : new Object[][] {{"/boom", 500}, {"/filtered", 500}, {"/post-only", 405}, {"/nothing", 404}}) {
            var res = get((String) expected[0], "text/html");
            assertThat(res.statusCode()).as((String) expected[0]).isEqualTo(expected[1]);
            assertThat(res.body()).containsPattern("<code>IGN-[2-9A-Z]{8}</code>").contains("aria-label=\"bomb\"")
                    .doesNotContain("Whitelabel").doesNotContain("secret detail");
        }
    }

    @Test
    void aProgramGetsJsonWithTheReference() throws Exception {
        var res = get("/boom", "*/*");
        assertThat(res.statusCode()).isEqualTo(500);
        assertThat(res.body()).containsPattern("\"ref\":\"IGN-[2-9A-Z]{8}\"").doesNotContain("secret detail");
    }
}
