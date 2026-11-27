FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /project
COPY pom.xml .
COPY src ./src
RUN mvn -q package dependency:copy-dependencies

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /project/target/classes ./classes
COPY --from=build /project/target/dependency ./lib
ENV PORT=10000
EXPOSE 10000
CMD ["java","-Djava.awt.headless=true","-cp","classes:lib/*","attendance.App"]
