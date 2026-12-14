FROM clojure:temurin-21-tools-deps-alpine AS builder
WORKDIR /app
COPY deps.edn .
RUN clojure -P && clojure -P -T:build
COPY . .
RUN clojure -T:build uber

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=builder /app/target/protokin.jar /app/protokin.jar
ENV PORT=8080
ENV JAVA_TOOL_OPTIONS="-XX:+UseSerialGC -Xmx256m -XX:TieredStopAtLevel=1"
EXPOSE 8080
CMD ["java", "-jar", "/app/protokin.jar"]
