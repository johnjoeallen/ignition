package net.dublinux.ignition.docker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class DockerCliEnvironmentTest {

    @Test
    void dockerIsNotGivenThePlatformsSettings() {
        assertThat(DockerCli.process(List.of("docker", "compose", "config")).environment().keySet())
                .allMatch(DockerCli::dockerMayRead);
        for (String secret : List.of("IGN_SECRET_KEY", "IGN_USER_SECRET_PEPPER", "SPRING_DATASOURCE_PASSWORD", "BASE_DOMAIN")) {
            assertThat(DockerCli.dockerMayRead(secret)).as(secret).isFalse();
        }
        assertThat(DockerCli.dockerMayRead("DOCKER_API_VERSION")).isTrue();
    }
}
