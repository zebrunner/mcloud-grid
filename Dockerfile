# Docker Official Images on ECR Public avoid Docker Hub's anonymous pull quota in CI.
FROM public.ecr.aws/docker/library/maven:3.9.16-eclipse-temurin-11 AS builder

WORKDIR /src
# dependencies are cached in their own layer while the sources change; .mvn/maven.config retries Maven Central on 429
COPY .mvn ./.mvn
COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline
COPY src ./src
# tests and linters run in CI and `make check`, the image build only packages
RUN mvn -B -ntp -DskipTests package

# The Java runtime of the hub: the modules of the jar (jdeps) and the ones it loads by reflection or as services (TLS
# with EC keys and the zip file system, JMX, sun.misc.Unsafe, the JNDI of Jetty, the HTTP client), not the whole JRE
RUN jdeps --ignore-missing-deps --multi-release 11 --print-module-deps \
      target/mcloud-grid-jar-with-dependencies.jar > /tmp/modules && \
    jlink --add-modules "$(cat /tmp/modules),jdk.crypto.ec,jdk.zipfs,java.management,jdk.management,jdk.unsupported,java.naming,java.net.http,jdk.localedata" \
      --strip-debug --no-man-pages --no-header-files --compress=2 --output /opt/jre && \
    /opt/jre/bin/java -version


# The Ubuntu of the eclipse-temurin images with the Java runtime of the builder (Temurin 11, its own time zones and CA
# certificates): curl of the healthcheck, pgrep; the UTF-8 locale of Ubuntu; the security fixes of Ubuntu
FROM public.ecr.aws/docker/library/ubuntu:26.04@sha256:d66b366dac61b575bee2aef07e9c26e8070096fbe84a3d4d3eb0da069b5d76db

ENV JAVA_HOME=/opt/java/openjdk \
    LANG=C.UTF-8
ENV PATH="${JAVA_HOME}/bin:${PATH}"

RUN export DEBIAN_FRONTEND=noninteractive && \
    apt-get update && \
    apt-get upgrade -y && \
    apt-get install -y --no-install-recommends \
        curl=8.18.0-1ubuntu2.9 ca-certificates=20261130ubuntu0.26.04.1 procps=2:4.0.4-9ubuntu1 && \
    rm -rf /var/lib/apt/lists/*

COPY --from=builder /opt/jre /opt/java/openjdk

EXPOSE 4444

ENV \
    # STF integration
    STF_URL="" \
    STF_TOKEN="" \
    STF_TIMEOUT=3600 \
    # Authentication of the users (README.md#authentication-of-the-users): the secret of stf-proxy, empty = off
    GRID_AUTH_SECRET="" \
    # Device health, s (README.md#stf-and-device-health)
    CHECK_APPIUM_STATUS=false \
    APPIUM_STATUS_TIMEOUT=10 \
    UNHEALTHY_MOBILE_TIMEOUT=60 \
    INACTIVITY_RELEASE_TIMEOUT=60 \
    STF_DEVICE_INVALID_RESPONSE_IGNORE_TIMEOUT=600 \
    STF_DEVICE_UNAUTHORIZED_IGNORE_TIMEOUT=600 \
    STF_DEVICE_UNHEALTHY_IGNORE_TIMEOUT=60 \
    STF_DEVICE_MANUALLY_RESERVED_TIMEOUT=180 \
    # Failed session starts (README.md#failed-session-starts): the limit and the percent are whole numbers, 0 = off
    FAILED_SESSION_START_LIMIT=3 \
    FAILED_SESSION_IGNORE_TIMEOUT=60 \
    FAILED_SESSION_IGNORE_MAX=900 \
    FAILED_SESSION_IGNORE_MAX_PERCENT=50 \
    FAILED_SESSION_REQUEST_DEVICES=2 \
    # Node registration (README.md#node-registration): the networks are comma separated, empty = any
    CHECK_NODE_REACHABILITY=true \
    NODE_REACHABILITY_TIMEOUT=2 \
    NODE_ALLOWED_NETWORKS="" \
    # the nodes of an earlier zebrunner/appium and the registrations without TLS and the tunnel (deprecated), true or false
    NODE_LEGACY_REGISTRATION=true \
    # the secret of the hub tokens of the nodes, at least 32 characters; empty = random at every start
    NODE_HUB_TOKEN_SECRET="" \
    # Upper limit of appium:newCommandTimeout, s; empty = no limit
    MAX_NEW_COMMAND_TIMEOUT="" \
    # Playwright sessions (README.md#playwright), an option of the farm
    PLAYWRIGHT_ENABLED=false \
    PLAYWRIGHT_IDLE_TIMEOUT=120 \
    # Prometheus metrics of the grid (README.md#metrics), an option of the farm, true or false
    METRICS_ENABLED=false \
    # Log level of the grid code (com.zebrunner)
    MCLOUD_LOG_LEVEL=INFO \
    # A hub unhealthy for it is stopped, the container exits with 2 (README.md#exit-codes-and-health), s; 0 = never
    UNHEALTHY_HUB_TIMEOUT=300 \
    # Grid settings
    # As a boolean, maps to "throwOnCapabilityNotPresent"
    GRID_THROW_ON_CAPABILITY_NOT_PRESENT=true \
    # As an integer
    GRID_JETTY_MAX_THREADS=-1 \
    # GRID_NEW_SESSION_WAIT_TIMEOUT and GRID_CLEAN_UP_CYCLE in milliseconds, GRID_BROWSER_TIMEOUT and GRID_TIMEOUT in seconds
    GRID_NEW_SESSION_WAIT_TIMEOUT=600000 \
    GRID_CLEAN_UP_CYCLE=5000 \
    GRID_BROWSER_TIMEOUT=900 \
    GRID_TIMEOUT=150 \
    # Debug
    GRID_DEBUG=false \
    # Capability matcher
    GRID_CAPABILITY_MATCHER=com.zebrunner.mcloud.grid.MobileCapabilityMatcher \
    # JVM heap of the hub, the other JVM options and the extra options of the hub
    JAVA_HEAP_OPTS="-Xms1G -Xmx4G" \
    JAVA_OPTS="" \
    SE_OPTS=""

# the hub writes its config.json on start, so /opt/selenium belongs to the unprivileged 'ubuntu' user of the base image
# (COPY --chown: a chown -R of its own layer would copy the jar again)
COPY --from=builder --chown=1000:1000 /src/target/mcloud-grid-jar-with-dependencies.jar /opt/selenium/
COPY generate_config entrypoint.sh /opt/bin/
COPY --chown=1000:1000 logger.properties /opt/selenium/
USER 1000:1000

ARG VERSION=dev
# the version of the image in the first log line
ENV IMAGE_VERSION="${VERSION}"
LABEL authors=Zebrunner \
      org.opencontainers.image.title="Zebrunner MCloud Grid" \
      org.opencontainers.image.description="The Selenium 3 hub of the Appium nodes of Zebrunner MCloud" \
      org.opencontainers.image.source="https://github.com/zebrunner/mcloud-grid" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.version="${VERSION}"

# the health of the hub (README.md#exit-codes-and-health): answered by a thread of Jetty like the requests of the users
# and the nodes, without a user, asking no node and no STF; 503 while a registration of a node hangs or the registry is
# locked. Docker only marks the container unhealthy, it does not restart it
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD ["curl", "-sf", "--max-time", "4", "-o", "/dev/null", "http://localhost:4444/grid/api/health"]

CMD ["/opt/bin/entrypoint.sh"]
