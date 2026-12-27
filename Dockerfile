# syntax=docker/dockerfile:1
# Stage 1: build the SPA.
FROM node:22 AS frontend
# The bundled npm 10 crashes on the npm 11 lockfile.
RUN npm install -g npm@11
WORKDIR /frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

# Stage 2: package the Spring Boot jar with the SPA in classpath:/static.
FROM eclipse-temurin:21-jdk AS backend
WORKDIR /backend
COPY backend/ ./
COPY --from=frontend /frontend/dist/ ./src/main/resources/static/
RUN ./mvnw -B -DskipTests package && cp target/relay-backend-*.jar /app.jar

# Stage 3: runtime.
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 relay
WORKDIR /app
COPY --from=backend /app.jar app.jar
USER relay
ENV SPRING_PROFILES_ACTIVE=prod
EXPOSE 8080
# server.port reads $PORT (default 8080).
CMD ["java", "-jar", "app.jar"]
