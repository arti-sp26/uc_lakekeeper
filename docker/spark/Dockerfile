ARG SPARK_IMAGE=apache/spark:3.5.7-scala2.12-java17-python3-ubuntu
FROM ${SPARK_IMAGE}

ARG ICEBERG_VERSION=1.12.0
USER root
# Iceberg Spark runtime + AWS bundle (S3FileIO) from Maven Central
RUN set -eux; \
    base=https://repo1.maven.org/maven2/org/apache/iceberg; \
    for a in iceberg-spark-runtime-3.5_2.12 iceberg-aws-bundle; do \
      curl -fsSL -o /opt/spark/jars/${a}-${ICEBERG_VERSION}.jar \
        ${base}/${a}/${ICEBERG_VERSION}/${a}-${ICEBERG_VERSION}.jar; \
    done; \
    mkdir -p /home/spark && chown spark /home/spark
# Keep demo output readable: only warnings and errors from Spark itself.
COPY log4j2.properties /opt/spark/conf/log4j2.properties
ENV HOME=/home/spark \
    PATH=/opt/spark/bin:${PATH} \
    AWS_REGION=local-01
USER spark
WORKDIR /opt/demo
