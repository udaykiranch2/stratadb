FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /source
COPY . .
RUN mvn -B -ntp -pl server,client -am -DskipTests package

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
RUN mkdir /data && chown 10001:10001 /data
COPY --from=build /source/server/target/stratadb-server.jar /app/stratadb-server.jar
COPY --from=build /source/server/target/lib /app/lib
COPY --from=build /source/client/target/client-0.1.0-SNAPSHOT.jar /app/stratadb-client.jar
ENV STRATADB_HOST=0.0.0.0 STRATADB_PORT=7075 STRATADB_DATA_DIR=/data
USER 10001:10001
EXPOSE 7075
ENTRYPOINT ["java", "-jar", "/app/stratadb-server.jar"]
