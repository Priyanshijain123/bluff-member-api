FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml Load.java ./
COPY src src
RUN mvn -B -ntp clean verify

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN mkdir /data && chown 10001:10001 /data
COPY --from=build /build/target/member-api-1.0.0.jar /app/api.jar
ENV HOST=0.0.0.0 PORT=8080 DB_PATH=/data/members.sqlite
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","/app/api.jar"]
