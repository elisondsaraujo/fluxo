# Fluxo — quadro Kanban (Kotlin + Ktor + Postgres via DATABASE_URL)
# Imagem para a Vercel (Container preset): a Vercel detecta este
# Dockerfile na raiz do repo (não há outro framework aqui), constrói
# a imagem e roda o servidor como Function no Fluid compute. O
# servidor escuta em $PORT (padrão 8080 do app; a Vercel injeta PORT).
# O banco de produção é externo (Neon/Postgres via DATABASE_URL);
# sem ela o app usa SQLite local, que é efêmero na Vercel.
# Build da imagem NÃO validável nesta VM (sem Docker); validar na
# máquina/CI antes do primeiro deploy (ver README).
FROM gradle:8.14-jdk17 AS build
WORKDIR /app
COPY build.gradle.kts settings.gradle.kts ./
COPY src ./src
RUN gradle installDist --no-daemon -x test

FROM eclipse-temurin:17-jre
RUN groupadd -r fluxo && useradd -r -g fluxo fluxo
WORKDIR /app
COPY --from=build /app/build/install/fluxo /app
RUN chown -R fluxo:fluxo /app
USER fluxo
ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"
EXPOSE 8080
CMD ["/app/bin/fluxo"]
