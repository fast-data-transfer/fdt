# Build tools/nettest-zero-copy.Dockerfile as fdt-zero-copy first.
ARG BASE_IMAGE=fdt-zero-copy
FROM ${BASE_IMAGE}
RUN curl -fsSL https://downloads.es.net/pub/iperf/iperf-3.22.tar.gz -o /tmp/iperf.tar.gz \
    && tar -C /tmp -xf /tmp/iperf.tar.gz \
    && cd /tmp/iperf-3.22 && ./configure --prefix=/opt/iperf-3.22 --without-openssl \
    && make -j4 && make install && rm -rf /tmp/iperf*
ENV PATH="/opt/iperf-3.22/bin:${PATH}"
