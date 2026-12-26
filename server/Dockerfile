# syntax=docker/dockerfile:1
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY src/main src/main
# 내려받은 Gradle과 라이브러리는 이미지에 남기지 않고 다음 빌드에서 다시 쓴다.
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --console=plain bootJar

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
COPY --from=build /src/build/libs/point-recall-*.jar app.jar
USER 1000
EXPOSE 8100
# 메모리가 바닥나면 스레드 몇 개만 죽은 채 남지 말고 아예 죽는다. 하던 일은 다른 서버가 이어서 한다.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
