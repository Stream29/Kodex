# syntax=docker/dockerfile:1
# Build the Fat JAR first from the Kodex root:
#   ./gradlew :app-cloud-backend:cloudBackendFatJar
# Then build the image from Kodex/app/cloud-backend:
#   docker build -t kodex-cloud-backend:latest .

FROM eclipse-temurin:25-jre-alpine AS runtime

RUN addgroup -g 10001 -S kodex \
    && adduser -u 10001 -S kodex -G kodex \
    && mkdir -p /app /var/lib/kodex/home /var/lib/kodex/codex /var/lib/kodex/agents /workspace \
    && chown -R kodex:kodex /app /var/lib/kodex /workspace

WORKDIR /app

ARG FAT_JAR=build/libs/kodex-cloud-backend-*-all.jar
COPY --chown=kodex:kodex ${FAT_JAR} /app/kodex-cloud-backend.jar

USER kodex

ENV KODEX_HOST=0.0.0.0 \
    KODEX_PORT=8080 \
    KODEX_HOME=/var/lib/kodex/home \
    KODEX_CODEX_HOME=/var/lib/kodex/codex \
    KODEX_AGENTS_HOME=/var/lib/kodex/agents \
    KODEX_WORKING_DIRECTORY=/workspace \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0"

EXPOSE 8080 8443

HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=3 \
    CMD wget --no-check-certificate -qO- "${KODEX_HEALTHCHECK_URL:-http://127.0.0.1:${KODEX_PORT}/healthz}" >/dev/null 2>&1 || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/kodex-cloud-backend.jar \"$@\"", "--"]
CMD ["serve"]
