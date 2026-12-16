# Multi-stage: build the jar, then a JRE image that also carries the docker CLI
# + compose plugin + an ssh client — compose operations against local and
# ssh:// nodes are shelled out (see ../DESIGN.md "Docker engine access").

FROM maven:3.9-eclipse-temurin-21 AS build
# Set by the CI build (see ../.github/workflows/image.yml) to the commit
# being built — baked into build-info.properties, shown small in the
# sidebar, so "did my redeploy actually take" is a glance, not a
# docker-inspect session. Defaults to "unknown" for a manual/local build.
ARG GIT_SHA=unknown
WORKDIR /src
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 \
    mvn -q -B -e -DskipTests dependency:go-offline
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -q -B -e -DskipTests -Dgit.commit=${GIT_SHA} package && cp target/ignition-control.jar /ignition-control.jar

FROM eclipse-temurin:21-jre
# The release tag without the v (1.2.3), or main-<sha> for a non-tag build — set by CI
# (see ../.github/workflows/image.yml). Shown in the sidebar and polled by pages to spot
# a newer deploy. Empty for a local build: falls back to the Maven version.
ARG VERSION=
ENV APP_VERSION=$VERSION
ARG DOCKER_CLI_VERSION=27.3.1
ARG COMPOSE_VERSION=2.29.7
RUN set -eux; \
    apt-get update; \
    apt-get install -y --no-install-recommends curl ca-certificates openssh-client; \
    rm -rf /var/lib/apt/lists/*; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in amd64) d=x86_64; c=x86_64;; arm64) d=aarch64; c=aarch64;; *) echo "arch $arch"; exit 1;; esac; \
    curl -fsSL "https://download.docker.com/linux/static/stable/${d}/docker-${DOCKER_CLI_VERSION}.tgz" \
      | tar -xz --strip-components=1 -C /usr/local/bin docker/docker; \
    mkdir -p /usr/local/lib/docker/cli-plugins; \
    curl -fsSL "https://github.com/docker/compose/releases/download/v${COMPOSE_VERSION}/docker-compose-linux-${c}" \
      -o /usr/local/lib/docker/cli-plugins/docker-compose; \
    chmod +x /usr/local/lib/docker/cli-plugins/docker-compose; \
    docker --version; docker compose version

# ssh:// nodes: use the key ignition-control generates under /work/control/ssh at
# startup (NodeSshKey) — /root/.ssh may be a read-only mount. Host keys are trusted
# on first use and remembered in the same persistent dir; keys/known_hosts mounted
# at /root/.ssh still apply too.
RUN printf '%s\n' \
      'Host *' \
      '  IdentityFile /work/control/ssh/id_ed25519' \
      '  UserKnownHostsFile /work/control/ssh/known_hosts ~/.ssh/known_hosts' \
      '  StrictHostKeyChecking accept-new' \
      > /etc/ssh/ssh_config.d/ignition.conf

WORKDIR /app
COPY --from=build /ignition-control.jar /app/ignition-control.jar

ENV IGN_WORK_DIR=/work IGN_CONTROL_ADDR=0.0.0.0 IGN_CONTROL_PORT=8790
EXPOSE 8790
HEALTHCHECK --interval=15s --timeout=3s --start-period=30s \
  CMD curl -fsS http://localhost:8790/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "/app/ignition-control.jar"]
