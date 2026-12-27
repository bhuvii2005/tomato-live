# ---- Build Stage ----
FROM maven:3.9.6-eclipse-temurin-17-alpine AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -DskipTests package

# ---- Runtime Stage ----
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
COPY --from=build /app/target/tomato-live-1.0.0.jar app.jar
EXPOSE 8080
ENV PORT=8080 \
    APP_MODE=all \
    ENABLE_EVAL_HOOKS=true \
    PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test \
    RATE_LIMIT_ENABLED=true
HEALTHCHECK --interval=15s --timeout=5s --start-period=25s --retries=3 \
    CMD wget -qO- http://localhost:${PORT}/health || exit 1
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:InitialRAMPercentage=25.0", "-XX:MaxRAMPercentage=55.0", "-Xss256k", "-jar", "/app/app.jar"]
