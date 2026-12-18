FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-alpine AS jmeter
ARG JMETER_VERSION=5.6.3
RUN apk add --no-cache bash curl python3 \
    && curl -fsSL "https://archive.apache.org/dist/jmeter/binaries/apache-jmeter-${JMETER_VERSION}.tgz" -o /tmp/jmeter.tgz \
    && tar -xzf /tmp/jmeter.tgz -C /opt \
    && rm /tmp/jmeter.tgz \
    && ln -s "/opt/apache-jmeter-${JMETER_VERSION}/bin/jmeter" /usr/local/bin/jmeter \
    && printf '%s\n' \
       '#!/usr/bin/env bash' \
       'set -euo pipefail' \
       'HOST="${JMETER_HOST:-app}"' \
       'PORT="${JMETER_PORT:-8080}"' \
       'USERS="${JMETER_USERS:-10}"' \
       'echo "Waiting for http://${HOST}:${PORT}/routes/ ..."' \
       'for _ in $(seq 1 60); do' \
       '  if curl -fsS "http://${HOST}:${PORT}/routes/" >/dev/null 2>&1; then break; fi' \
       '  sleep 1' \
       'done' \
       'curl -fsS "http://${HOST}:${PORT}/routes/" >/dev/null' \
       'rm -rf /workspace/out/run.jtl /workspace/out/jmeter.log /workspace/out/report' \
       'mkdir -p /workspace/out' \
       'jmeter -n -t /workspace/jmeter/routes-concurrency.jmx \' \
       '  -l /workspace/out/run.jtl \' \
       '  -j /workspace/out/jmeter.log \' \
       '  -Jhost="${HOST}" -Jport="${PORT}" -Jusers="${USERS}" \' \
       '  -e -o /workspace/out/report' \
       'python3 /workspace/jmeter/check_results.py /workspace/out/run.jtl' \
       'if [ "${RUN_API_CHECK:-true}" = "true" ]; then' \
       '  BASE_URL="http://${HOST}:${PORT}/routes/api" python3 /workspace/jmeter/concurrency_check.py' \
       'fi' \
       > /usr/local/bin/run-jmeter \
    && chmod +x /usr/local/bin/run-jmeter
WORKDIR /workspace
ENTRYPOINT ["/usr/local/bin/run-jmeter"]

FROM eclipse-temurin:21-jre-alpine AS app
WORKDIR /app
RUN addgroup -S routelab && adduser -S routelab -G routelab
COPY --from=build /workspace/target/routes.jar /app/routes.jar
USER routelab
EXPOSE 8080
ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-jar", "/app/routes.jar"]
