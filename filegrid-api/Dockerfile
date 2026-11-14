# ---- build -------------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q dependency:go-offline || true
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q package -DskipTests \
 && cp target/filegrid-api.jar /filegrid-api.jar

# ---- runtime -----------------------------------------------------------------
FROM eclipse-temurin:21-jre
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --system --gid 999 filegrid \
 && useradd --system --uid 999 --gid filegrid --home-dir /app --shell /usr/sbin/nologin filegrid \
 && mkdir -p /app /data/staging \
 && chown -R filegrid:filegrid /app /data
WORKDIR /app
COPY --from=build /filegrid-api.jar /app/filegrid-api.jar
# Numeric id: Kubernetes runAsNonRoot cannot verify a user given by name. 999 is
# the id the system user already had, so existing Compose volumes stay writable.
USER 999:999
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/filegrid-api.jar"]
