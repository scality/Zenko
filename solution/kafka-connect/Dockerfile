# syntax=docker/dockerfile:1

ARG JMX_JAVAAGENT_IMAGE
ARG JMX_JAVAAGENT_TAG
ARG KAFKA_IMAGE
ARG KAFKA_TAG

# Get prometheus jmx exporter from the jmx-javaagent image
FROM ${JMX_JAVAAGENT_IMAGE}:${JMX_JAVAAGENT_TAG} AS jmx-exporter

# Build the mongodb connector from the vendored source. The Kafka image is a
# Java 21 JRE: the connector's Gradle 7.3.1 needs a JDK no newer than 17.
FROM eclipse-temurin:17.0.21.1_2-jdk-noble AS mongodb-connector

ARG MONGODB_CONNECTOR_TAG
# Gradle names the project, and so the jar, after its directory
WORKDIR /mongo-kafka
COPY mongo-kafka/ ./
RUN grep -qx "version = \"${MONGODB_CONNECTOR_TAG}\"" build.gradle.kts || \
    { echo "mongo-kafka is not version ${MONGODB_CONNECTOR_TAG}" >&2; exit 1; }
RUN ./gradlew --console=plain --no-daemon -PconnectorVersion=${MONGODB_CONNECTOR_TAG} allJar test && \
    mv build/libs/mongo-kafka-connect-${MONGODB_CONNECTOR_TAG}-all.jar /tmp/mongo-kafka-connect.jar

# Use Kafka base image
FROM ${KAFKA_IMAGE}:${KAFKA_TAG}

ARG JMX_JAVAAGENT_TAG
COPY kafka-connect.yaml /etc/jmx-exporter/config.yaml
COPY --from=jmx-exporter /opt/jmx_exporter/jmx_prometheus_javaagent-${JMX_JAVAAGENT_TAG}.jar \
     /opt/jmx-exporter/jmx_prometheus.jar

COPY connect-log4j.properties ${KAFKA_HOME}/config/
ENV KAFKA_OPTS=-javaagent:/opt/jmx-exporter/jmx_prometheus.jar=9020:/etc/jmx-exporter/config.yaml

# mongodb ingestor
COPY --from=mongodb-connector /tmp/mongo-kafka-connect.jar /usr/local/share/kafka/plugins/
