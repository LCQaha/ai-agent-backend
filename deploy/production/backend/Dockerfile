ARG RUNTIME_IMAGE=eclipse-temurin:21-jre-jammy
FROM ${RUNTIME_IMAGE}
WORKDIR /app
COPY --chmod=0644 app.jar /app/app.jar
COPY --chmod=0555 entrypoint.sh /app/entrypoint.sh
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["/app/entrypoint.sh"]
