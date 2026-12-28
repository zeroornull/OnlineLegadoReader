# Stage 1: Build Vue 3 SPA
FROM --platform=$BUILDPLATFORM node:24-alpine AS web-builder
WORKDIR /src/web
COPY web/package.json web/package-lock.json* ./
RUN if [ -f package-lock.json ]; then npm ci; else npm install; fi
COPY web/ ./
RUN npm run build

# Stage 2: Build Kotlin/Ktor fat jar on JDK 25 LTS
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk AS server-builder
WORKDIR /src/server
COPY server/gradlew server/gradlew.bat server/settings.gradle.kts server/build.gradle.kts server/gradle.properties ./
COPY server/gradle ./gradle
RUN chmod +x gradlew
COPY server/core-db ./core-db
COPY server/core-source ./core-source
COPY server/core-crawler ./core-crawler
COPY server/core-cache ./core-cache
COPY server/core-localbook ./core-localbook
COPY server/app-api ./app-api
RUN ./gradlew :app-api:shadowJar --no-daemon

# Stage 3: Minimal non-root JDK 25 runtime
FROM eclipse-temurin:25-jre AS runtime
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 reader \
    && useradd --uid 10001 --gid reader --home-dir /app --shell /sbin/nologin reader \
    && mkdir -p /app/web /data \
    && chown -R reader:reader /app /data

WORKDIR /app
COPY --from=server-builder --chown=reader:reader /src/server/app-api/build/libs/online-reader-server-all.jar /app/app.jar
COPY --from=web-builder --chown=reader:reader /src/web/dist /app/web

ENV HOST=0.0.0.0 \
    PORT=8080 \
    DATA_DIR=/data \
    STATIC_WEB_DIR=/app/web \
    JAVA_OPTS="-XX:+UseCompactObjectHeaders -XX:+UseG1GC --enable-native-access=ALL-UNNAMED -Xmx512m"

EXPOSE 8080
VOLUME ["/data"]
USER reader

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD curl -fsS "http://127.0.0.1:${PORT:-8080}/api/health" || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
