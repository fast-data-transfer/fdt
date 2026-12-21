# Optional Linux profiling image. Build with the repository root as context.
FROM eclipse-temurin:21-jdk-jammy
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
       python3 procps iperf3 linux-tools-generic strace build-essential curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*
# Jammy's liburing predates SEND_ZC. Use the tested upstream release.
RUN curl -fsSL https://github.com/axboe/liburing/archive/refs/tags/liburing-2.8.tar.gz -o /tmp/liburing.tar.gz \
    && tar -C /tmp -xf /tmp/liburing.tar.gz \
    && cd /tmp/liburing-liburing-2.8 \
    && ./configure --prefix=/usr && make -j4 && make install \
    && rm -rf /tmp/liburing*
COPY native/uring_send.c /tmp/uring_send.c
RUN cc -O3 -Wall -Wextra -Werror -fPIC -shared -o /usr/lib/libfdt_uring.so /tmp/uring_send.c -luring \
    && rm /tmp/uring_send.c
COPY tools/nettest-loopback.py tools/file-transfer-benchmark.py /opt/fdt/
ENTRYPOINT ["python3", "/opt/fdt/nettest-loopback.py"]
