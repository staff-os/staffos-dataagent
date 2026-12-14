ARG JAVA_IMAGE=eclipse-temurin:21-jre
FROM ${JAVA_IMAGE}
WORKDIR /app
COPY target/staffos-dataagent.jar app.jar
USER 10001:10001
EXPOSE 21120
ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-jar", "app.jar"]
