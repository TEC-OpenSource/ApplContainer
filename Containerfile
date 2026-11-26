ARG TEMURIN_IMAGE=docker.io/library/eclipse-temurin:25.0.5.1_2-jdk-noble
FROM ${TEMURIN_IMAGE} AS build
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
WORKDIR /project
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY frontend/ frontend/
COPY src/ src/
RUN ./mvnw --batch-mode --no-transfer-progress -Dmaven.test.skip=true package && \
    cp target/*.jar /app.jar

FROM ${TEMURIN_IMAGE}
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /opt/application
COPY --from=build /app.jar /opt/application/app.jar
ENV HOME=/tmp
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/opt/application/app.jar"]
