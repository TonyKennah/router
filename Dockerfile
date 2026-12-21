FROM maven:3.9-eclipse-temurin-25-alpine AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -q package -DskipTests

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-Xmx384m", "-Dsun.net.httpserver.maxReqTime=15", "-Dsun.net.httpserver.maxRspTime=30", "-Dsun.net.httpserver.maxReqHeaders=50", "-cp", "app.jar", "com.kennah.router.RouteServer", "8080"]
