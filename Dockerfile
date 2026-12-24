# Stage 1: Maven compiles Java and packages the dependencies into one JAR.
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -B clean package

# Stage 2: Run only the application and a smaller Java runtime.
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/target/orbit.jar ./orbit.jar
ENV HOST=0.0.0.0
ENV PORT=10000
EXPOSE 10000
CMD ["java", "-XX:MaxRAMPercentage=65", "-jar", "orbit.jar"]
