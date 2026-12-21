# Reproducing nettest CPU measurements

Use `tools/nettest-loopback.py` to compare two FDT builds on the same local
machine. It starts separate sender and receiver JVMs, records their payload
counters and process CPU time, and stops both at the end of the run. Results
include each endpoint's Gb/s, CPU cores used and core-seconds per TiB. Lower
core-seconds per TiB is better, provided throughput meets the required target.

For sender copy avoidance with the normal memory receiver, or real file copies,
see [sender zero-copy experiments](sender-zero-copy.md). The kernel-discard
receiver described below is a separate workload.

The script uses `FDT-COORDINATOR/1` payload counters, not rounded console rates.
It interpolates process CPU samples at each endpoint's actual byte-counter
window boundaries. Linux reads CPU ticks from `/proc/PID/stat`; macOS uses
`ps`. JVM user and system CPU are included in the endpoint figures. Linux also
records a separate whole-host/VM active CPU delta and softirq CPU from
`/proc/stat`. That figure includes unrelated processes on the Linux host, so do
not add it to endpoint CPU. Hypervisor and macOS host overhead are **not**
included in Linux VM figures. Collect CPU on both physical transfer hosts for
final acceptance.

## Local comparison

Save the unchanged JAR before rebuilding. Use the same native-architecture
JDK, stream count, block size, socket settings and rate limit for both builds.
The script fixes `ActiveProcessorCount=4` to make JVM housekeeping comparable;
this does not pin threads or impose a four-core CPU quota.

```sh
python3 tools/nettest-loopback.py --java "$JAVA_HOME/bin/java" \
  --jar /absolute/path/before.jar --out /tmp/fdt-before-1 \
  --streams 4 --block 1M --mode bio --warmup 10 --duration 60

python3 tools/nettest-loopback.py --java "$JAVA_HOME/bin/java" \
  --jar target/fdt.jar --out /tmp/fdt-after-1 \
  --streams 4 --block 1M --mode bio --warmup 10 --duration 60
```

Run at least three trials of each build, alternating their order. Every output
directory must be new. Keep all trials, including slow ones. Repeat with `nbio`,
different stream counts and block sizes, and a matched `--limit` below the
slower build's throughput ceiling. `--send-buffer` and `--receive-buffer` set
the existing FDT socket controls; omitting them preserves the kernel defaults.
Avoid concurrent builds, profilers, other benchmarks or VM startup during the
acceptance measurements.

Each directory contains `config.json` with the JAR SHA-256 and host information,
`java.txt`, the exact endpoint commands, endpoint logs, raw `cpu.json` samples,
and `result.json`. On cgroup v2 Linux it also records quota/CPU placement and
CPU statistics to expose throttling. Cgroup statistics cover the entire run,
including startup and cleanup, rather than just the measurement window.

For a separate diagnostic run, add `--jfr-settings profile`. This records both
JVMs after the warmup. Use `jfr view thread-cpu-load`, `hot-methods`,
`native-methods` and `allocation-by-site` on the recordings. Native-method
sampling includes time waiting in syscalls; its percentage is not a percentage
of CPU consumed. Socket events with zero thresholds can measure small reads,
but materially perturb the workload and may not cover every gathering-I/O
implementation. Do not mix profiled runs into the acceptance trials.

## Linux link testing without the receive copy

The default `-nettest` reads TCP payload into reusable direct buffers. For a
link-status test that only needs byte counts, the receiving JVM can instead use
Linux `recv(MSG_TRUNC)` to consume payload without copying it into userspace:

```sh
java --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
  -Dfdt.nettestSkipRxCopy=true -jar target/fdt.jar -bio
```

Connect a normal FDT sender with `-nettest`, or enable the JVM flag on both
peers to support either direction. This requires 64-bit Linux and OpenJDK.
It works with blocking and nonblocking TCP sessions, including rate-limited
senders. An explicit unsupported request fails the receiving benchmark stream.
Startup logs identify the kernel-discard receiver when active.

This mode measures a different receive path: payload reaches the TCP stack and
is counted when consumed, but no application payload buffer is populated. It is
useful for identifying a network ceiling and avoiding needless copies in a
link-status test. It does not validate file contents or demonstrate that file
copies have the same CPU cost. Ordinary file transfers never use this sink.
The kernel sink follows the same principle as iperf3's `--skip-rx-copy`.
See [Linux TCP MSG_TRUNC](https://man7.org/linux/man-pages/man7/tcp.7.html)
and the [iperf3 options](https://software.es.net/iperf/invoking.html).

The worker owns a close-on-exec duplicate of the socket descriptor so concurrent
Java-channel cancellation cannot recycle a descriptor used by the native call.
Receives are nonblocking and idle waits are bounded to 100 ms. Only successful
payload consumption updates counters; EOF, idle polls and the data cookie do not.
No custom shared library is required; the existing JNA dependency provides
direct-mapped libc calls without argument-array allocation in the receive loop.

To exercise its native socket and two-JVM regressions on Linux:

```sh
mvn test -Dfdt.test.skipRxCopy=true \
  -DargLine=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED
```

For the benchmark script, add both JVM arguments:

```sh
--jvm-arg=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
--jvm-arg=-Dfdt.nettestSkipRxCopy=true
```

## Docker on a development machine

Docker Desktop needs a build compatible with the host CPU. On a Mac, containers
run inside a Linux VM. This exercises the Linux TCP/JVM code but cannot establish
physical 400 Gb/s throughput, NIC IRQ costs, RDMA or physical NUMA placement.
See [Docker Desktop networking](https://docs.docker.com/desktop/features/networking/)
and [Mac installation](https://docs.docker.com/desktop/setup/install/mac-install/).

The image includes a native JDK 21, Python and iperf3. Both FDT JVMs run inside
one container and communicate over Linux loopback, avoiding host port forwarding
and the Desktop network proxy. No privileged container is needed.

```sh
docker build -t fdt-nettest -f tools/nettest.Dockerfile tools
mkdir -p /tmp/fdt-jars /tmp/fdt-results
cp /absolute/path/before.jar /tmp/fdt-jars/before.jar
cp target/fdt.jar /tmp/fdt-jars/after.jar

docker run --rm --network none \
  --user "$(id -u):$(id -g)" \
  -v /tmp/fdt-jars:/jars:ro -v /tmp/fdt-results:/results \
  fdt-nettest --jar /jars/before.jar --out /results/before-1 \
  --streams 4 --block 1M --mode bio --warmup 10 --duration 60

docker run --rm --network none \
  --user "$(id -u):$(id -g)" \
  -v /tmp/fdt-jars:/jars:ro -v /tmp/fdt-results:/results \
  fdt-nettest --jar /jars/after.jar --out /results/after-1 \
  --streams 4 --block 1M --mode bio --warmup 10 --duration 60
```

Record the built image ID and keep the same image, VM CPU/memory allocation,
container CPU settings and network mode for both builds. Alternating trials
matters because host scheduling and VM load can move the bottleneck. CPU quotas
can throttle the JVMs; use the saved cgroup counters to identify this.

For final tests between native Linux machines, containers may use
[`--network host`](https://docs.docker.com/engine/network/drivers/host/) to avoid
NAT. Use the physical data addresses, consistent CPU/memory placement, iperf3,
and endpoint host CPU counters including softirq. Desktop's host network mode
does not provide equivalent physical interface access.
