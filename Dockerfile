# Fluxo — quadro Kanban (Kotlin + Ktor + SQLite)
# Build da imagem NÃO validável nesta VM (sem Docker); validar na
# máquina/CI antes do primeiro deploy (ver README).
FROM gradle:8.14-jdk17 AS build
WORKDIR /app
COPY build.gradle.kts settings.gradle.kts ./
COPY src ./src
RUN gradle installDist --no-daemon -x test

FROM eclipse-temurin:17-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl util-linux \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /data /app \
    && groupadd -r fluxo && useradd -r -g fluxo fluxo
WORKDIR /app
COPY --from=build /app/build/install/fluxo /app
COPY docker/entrypoint.sh /app/entrypoint.sh
RUN chmod +x /app/entrypoint.sh
ENV DB_PATH=/data/fluxo.db
ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD curl -fsS http://localhost:${PORT:-8080}/health || exit 1
ENTRYPOINT ["/app/entrypoint.sh"]
