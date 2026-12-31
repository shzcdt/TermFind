FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY src src
RUN ./gradlew --no-daemon bootJar

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl fontconfig fonts-dejavu-core \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system termfind && useradd --system --gid termfind termfind \
    && mkdir -p /app/uploads /app/books /app/images \
    && chown -R termfind:termfind /app
WORKDIR /app
COPY --from=build /src/build/libs/*SNAPSHOT.jar app.jar
USER termfind
ENV JAVA_TOOL_OPTIONS="-Djava.awt.headless=true -XX:MaxRAMPercentage=60"
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "app.jar"]
