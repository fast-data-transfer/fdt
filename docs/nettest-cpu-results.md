# Nettest CPU investigation — 2026-11-14

Linux Docker loopback tests found receive copying to be the largest CPU cost.
An opt-in kernel-discard receiver reduced combined endpoint CPU per TiB by
**48.0% at essentially unchanged throughput (34.37 Gb/s)** in three repeated
trials. Receiver CPU per TiB fell **88.3%**. This is a link-test mode that avoids
delivering payload to userspace; it is not evidence of lower CPU for ordinary
file copies or the default memory-to-memory receiver.

## Environment and method

- Apple Silicon host running Docker Desktop; Linux `7.0.14-linuxkit`, AArch64.
- Docker Engine 29.9.3, Linux VM with 10 CPUs and approximately 8 GiB memory.
- Temurin OpenJDK `21.0.13+9`, native AArch64, Ubuntu 22.04 container.
- Both JVMs in one container, `--network none` (Linux loopback), CPU affinity
  `--cpuset-cpus=0-3`, no CPU quota (`cpu.max = max 100000`).
- Four TCP streams, blocking mode, 1 MiB payload buffers, default socket sizes.
- Sender `-limit 4G` (4 GiB/s, approximately 34.36 Gb/s), 10-second warmup and
  nominal 60-second measurement window. Counter sample boundaries yield actual
  windows of approximately 59.6–59.9 seconds, recorded individually.
- Three trials per mode, sequential order: memory 1, kernel 1, kernel 2,
  memory 2, memory 3, kernel 3. No profiler during these six trials.
- Same JAR in both modes, SHA-256:
  `9a7fddd90c92436a95cfba59c2e9bbb9c26113744a746b501421476981be41cb`.
- Benchmark image ID:
  `sha256:6305a677f8d779aa2ebd5a3f7eb5f169fecd5e8676826cbdd36735055d2f8865`.

Both modes used `--add-opens=java.base/sun.nio.ch=ALL-UNNAMED`; kernel trials
add `-Dfdt.nettestSkipRxCopy=true`. CPU is JVM user plus system time, sampled
from `/proc/PID/stat` and interpolated to the actual payload-counter window.
Combined cost is the sum of each endpoint's CPU divided by its own byte delta.
Sender and receiver windows are sampled independently, so their byte deltas
need not match exactly. TiB means 2^40 bytes; Gb/s uses decimal bits.

## Repeated measurements

| Mode | Receiver Gb/s, median | Sender core-s/TiB, median | Receiver core-s/TiB, median | Combined core-s/TiB, median | Whole-VM core-s/TiB, median |
| --- | ---: | ---: | ---: | ---: | ---: |
| Default memory receive | 34.370 | 110.130 | 139.840 | 249.970 | 247.593 |
| Kernel-discard receive | 34.368 | 113.504 | 16.300 | 129.924 | 129.709 |

Medians are calculated independently per column. Sender cost did not improve;
the gain came from the receiver. Whole-VM active CPU, including softirq,
decreased **47.6%**, supporting that the gain was not just work moving outside
the JVM's CPU accounting. That VM metric includes other Linux processes and
excludes macOS/hypervisor overhead; do not add it to endpoint CPU.

| Trial | Receiver Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB |
| --- | ---: | ---: | ---: | ---: |
| Memory 1 | 34.380 | 100.072 | 125.401 | 225.473 |
| Kernel 1 | 34.281 | 113.504 | 16.420 | 129.924 |
| Kernel 2 | 34.368 | 115.277 | 16.300 | 131.577 |
| Memory 2 | 34.370 | 110.130 | 139.840 | 249.970 |
| Memory 3 | 34.164 | 121.368 | 142.201 | 263.569 |
| Kernel 3 | 34.465 | 110.387 | 15.559 | 125.947 |

[Machine-readable configurations and results](nettest-cpu-results.json) preserve
all six trials. Raw endpoint logs, commands, CPU samples and counter output are
saved locally under `target/nettest-cpu/acceptance-*` (build artifacts, not Git).

## iperf3 reference

A separate, single reference run of the image's iperf3 **3.9** used the same
CPU affinity, four streams, 1 MiB writes and aggregate rate target:

```sh
iperf3 -s -1 -B 127.0.0.1 -J
iperf3 -c 127.0.0.1 -P 4 -l 1M -b 8589934592 -O 10 -t 60 -J
```

The rate is per stream for this iperf invocation. Received throughput was
**34.360 Gb/s**; iperf reported sender CPU of **43.94%** and receiver CPU of
**44.69%** (100% represents one CPU). This confirms that the chosen rate is
reachable by an independent TCP tool in the same VM. It is a reference, not a
repeated CPU acceptance comparison: this older iperf has a different thread
model, its CPU accounting window differs, and it does not provide the modern
`--skip-rx-copy` option. Raw client/server JSON and version output are under
`target/nettest-cpu/iperf-*`.

## Hotspots and retained changes

Separate uncapped diagnostic runs used Linux `perf record -e cpu-clock -F 199
-g`, with profiling delayed past startup. The original JAR's profile attributed
**60.16%** of sampled CPU to `__arch_copy_to_user` through TCP receive, and
**24.63%** to `__arch_copy_from_user` through TCP send. This points to kernel
payload copies, rather than Java GC or a Java monitor, as the dominant cost in
this local workload.

The new kernel-discard receiver uses Linux TCP `recv(MSG_TRUNC | MSG_DONTWAIT)`
via the existing JNA dependency. It counts consumed bytes without a userspace
payload copy, uses bounded readiness waits, and owns a duplicate descriptor to
avoid close/reuse races. It leaves the TCP control handshake and sender payload
format intact. Default nettest and ordinary file transfers keep their receive
behavior. See [the implementation and invocation guide](nettest-cpu-benchmark.md#linux-link-testing-without-the-receive-copy).

In the subsequent uncapped diagnostic profile, `__arch_copy_to_user` no longer
appeared among symbols at or above 1% of sampled CPU. Sender
`__arch_copy_from_user` became the largest cost at **53.87%**. These are profile
shares at different uncapped throughput, not a matched-throughput CPU comparison;
use the six unprofiled trials above to assess CPU savings. Profile text/data are
saved locally as `target/nettest-cpu/kernel-{before,after}.{txt,data}`.

Gather-write batching, larger send batches and a raised receive low-water mark
were explored, then removed because their Linux results did not show a reliable
CPU benefit. No automatic switch to a more CPU-intensive batching path remains.

## Verification and limits

Linux JDK 21 `mvn verify -Dfdt.test.skipRxCopy=true
-DargLine=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED` succeeded: **16 tests,
14 passed, 2 skipped, zero failures/errors**. Coverage includes partial/zero
progress, retained rate allowances, exact counters, blocking/nonblocking
kernel-sink sessions, randomized payload setup, disconnects, descriptor release,
and an ordinary file copy. The skipped tests require explicitly enabled direct
disk I/O or a non-Linux platform. Logs/reports are under
`target/nettest-cpu/final-linux-*`.

Default-path verification also succeeded on native AArch64 macOS JDK
`21.0.12.1+1`: `mvn -o -B verify`, **10 passed, 4 skipped** as reported by
Surefire (the disabled Linux-native test class counts as one skipped entry).
The log is `target/nettest-cpu/final-macos-verify.log`. Python syntax/help and
`git diff --check` passed. The measured JAR is retained as
`target/nettest-cpu/fdt-receive-benchmark.jar`; `target/fdt.jar` may contain later
sender optimizations described in [the sender CPU report](sender-cpu-results.md).

Docker Desktop exercises Linux TCP and the native JVM code. Loopback does not
exercise a physical NIC, switch, PCIe path, remote memory, storage, RDMA, IRQ
placement or physical NUMA topology. These results establish a useful CPU
reduction for link-status nettest in this VM; they do not validate 400 Gb/s on
transfer hosts, file-copy CPU savings, or a universal default block size.

The remaining sender-copy hotspot motivates measured native zero-copy send
experiments on the real Linux hosts. Completion-notification overhead, buffer
lifetime and NIC behavior must be included before accepting such a change.
Use [the reproduction procedure](nettest-cpu-benchmark.md), matching throughput,
stream count, buffer sizes, direction and CPU placement on both endpoints.
