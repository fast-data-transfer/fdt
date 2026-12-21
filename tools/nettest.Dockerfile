FROM eclipse-temurin:21-jdk-jammy

RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends python3 procps iperf3 \
    && rm -rf /var/lib/apt/lists/*

COPY nettest-loopback.py /opt/fdt/nettest-loopback.py
ENTRYPOINT ["python3", "/opt/fdt/nettest-loopback.py"]
