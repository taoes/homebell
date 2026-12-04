# =======================================================
# HomeBell Backend Dockerfile — Multi-stage build
# =======================================================
# Stage 1: Maven build (downloads deps + compiles)
# Stage 2: JRE Alpine run image (just the fat jar)
#
# To build:
#   cd backend && docker build -t homebell-backend:latest .
# Or with compose:
#   docker compose -f backend/docker-compose.yml build backend
# =======================================================

# ============ BUILD STAGE ============
FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /app

# Cache dependency layer — copy pom first, run dependency:go-offline
# This avoids re-downloading every time we change source files
COPY pom.xml .
RUN mvn dependency:go-offline -B -DskipTests

# Now copy source and build
COPY src ./src
RUN mvn clean package -DskipTests -B

# ============ RUN STAGE ============
FROM eclipse-temurin:21-jre-alpine

WORKDIR /app

# Optional: ADB client (if ReviveService runs from inside Docker)
# Uncomment only if you need ADB inside the container
# apk add --no-cache android-tools

# Copy the fat jar from builder stage
COPY --from=builder /app/target/*.jar app.jar

# Run as non-root user for security
RUN addgroup -S appgroup && adduser -S appuser -G appgroup
RUN chown -R appuser:appgroup /app
USER appuser

EXPOSE 8080

# Spring profile override via env var (default: prod)
ENTRYPOINT ["sh", "-c", "java -jar /app/app.jar --spring.profiles.active=${SPRING_PROFILES_ACTIVE:-prod}"]
