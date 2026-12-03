# camunda-eval: the rules UI and its service in one image.
# 1. the frontend is built with node into backend/build/frontend/static (vite's outDir)
# 2. the service jar is built with gradle, picking those files up as static resources
FROM node:22-bookworm-slim AS frontend
WORKDIR /src/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npx vite build

FROM eclipse-temurin:17-jdk AS backend
WORKDIR /src
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
# the wrapper's download in a layer of its own, so a change to the sources does not fetch it again
RUN ./gradlew --version --no-daemon -q > /dev/null
COPY evaluator evaluator
COPY evaluator-test evaluator-test
COPY backend/build.gradle backend/build.gradle
COPY backend/src backend/src
COPY --from=frontend /src/backend/build/frontend/static backend/build/frontend/static
# the frontend is already built: skip the npm step the local build runs
RUN ./gradlew :backend:bootJar -x installFrontend -x buildFrontend --no-daemon -q

FROM eclipse-temurin:17-jre
# The service runs as this user; the entrypoint starts as root only to hand it the volumes.
RUN useradd --system --uid 10001 --home-dir /app --shell /usr/sbin/nologin rules
WORKDIR /app
COPY --from=backend /src/backend/build/libs/backend-1.0-SNAPSHOT.jar /app/rules.jar
COPY docker/entrypoint.sh /app/entrypoint.sh
RUN chmod +x /app/entrypoint.sh
VOLUME /data
EXPOSE 7070
ENTRYPOINT ["/app/entrypoint.sh"]
