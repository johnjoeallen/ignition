package net.dublinux.ignition;

import net.dublinux.ignition.auth.SmtpProperties;
import net.dublinux.ignition.config.IgnitionProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Ignition control plane.
 *
 * <p>One service, two web consoles: the platform admin manages nodes and zones,
 * a zone admin manages their own zone. It also carries the CI {@code /deploy}
 * bridge. See {@code DESIGN.md} in the repo root.
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableScheduling
@EnableConfigurationProperties({IgnitionProperties.class, SmtpProperties.class})
public class IgnitionControlApplication {

    public static void main(String[] args) {
        // ForgejoClient reaches a zone on a node behind the edge at the node's Traefik with the
        // zone's Host header; java.net.http forbids setting Host unless allowed, and the list is
        // read once, before the first HttpClient is built — so it has to be set here.
        System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
        SpringApplication.run(IgnitionControlApplication.class, args);
    }
}
