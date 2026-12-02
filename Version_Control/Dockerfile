# CD supplies the exact executable JAR produced by the successful CI run.
# Multi-stage Spring Boot layered extraction caches stable dependency layers across rollouts.
FROM eclipse-temurin:21-jre-jammy AS extractor
WORKDIR /extract
COPY target/*.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
ENV SERVER_PORT=8080
COPY --from=extractor --chown=1000:1000 /extract/extracted/dependencies/ ./
COPY --from=extractor --chown=1000:1000 /extract/extracted/spring-boot-loader/ ./
COPY --from=extractor --chown=1000:1000 /extract/extracted/snapshot-dependencies/ ./
COPY --from=extractor --chown=1000:1000 /extract/extracted/application/ ./
USER 1000:1000
EXPOSE 8080
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
