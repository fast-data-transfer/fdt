# FDT launch examples: server A and server B

Direct, one-line commands for each performance case in this checkout. **Python is optional.** For a real link, run one Java process on each physical host. For local Mac loopback, use two terminals on the same Mac.

The presentation follows the two-server style of the [Internet2 FDT tutorial](https://fast-data-transfer.github.io/internet2-demo.html). These commands target the current modified build, not that tutorial's old release. Installation, firewalls, CPU measurement and storage preparation are in the [step-by-step setup README](README-performance-testing.md).

## Setup once

Normally **A sends** and **B receives/listens**. Start B first, then A. Reverse/pull cases explicitly say otherwise. Run **one case at a time**, stop both old JVMs before the next case, and keep the same JAR/JDK on both sides. Use JDK 21 with the host's native CPU architecture.

Set these on **both hosts**, replacing the example data IPs and JAR path:

```bash
export A=192.0.2.10 B=192.0.2.20 JAR="$HOME/fdt-test/fdt.jar"
```

For **two terminals on one Mac**, set this in each terminal from the checkout root instead:

```bash
export A=127.0.0.1 B=127.0.0.1 JAR="$PWD/target/fdt.jar"
```

`java` must be the selected JDK (`java -version`). The JAR must come from this modified checkout. Run JVM options (`-D...`, `--add-opens=...`) **before** `-jar`; FDT options follow the JAR. No shell functions, Python scripts or hidden arrays are needed for the pairs below.

Except for the automatic-port example, TCP examples use **54321 for discovery/control and 55000 for the session's transfer listener**. Allow both from A to B in the host and network firewalls. One session's P1/P4/P8 streams share a listener; one explicit transfer port does not restrict the stream count. For concurrent sessions, use a longer `-tp` list or automatic allocation.

Nettests run until cancelled: press **Ctrl+C on the sender**, then stop the listener with Ctrl+C. These one-liners show live throughput; they do not calculate a warmup-excluded CPU/TiB result. For measurements use the [timed two-host meter](README-performance-testing.md#6-start-a-timed-two-host-fdt-nettest), or the optional local harness explained below. Do not cancel a file transfer to measure successful completion.

Navigation: [basic network cases](#basic-network-cases) · [memory-sendfile and receive variants](#memory-sendfile-and-receive-variants-on-linux) · [files](#regular-file-cases) · [iperf](#matching-iperf-cases) · [combinations](#useful-combinations-on-linux) · [native prototypes](#experimental-native-transports-on-linux) · [what Python does](#what-python3-toolsnettest-loopbackpy-does-and-why).

## Basic network cases

### N01. Ordinary memory nettest, one stream

Mac or Linux. Start here on Mac loopback. `-genb` fills the reusable sender payload once; the receiver reads into a Java direct buffer.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 1 -bs 1M -bio
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 1 -bs 1M -bio
```

### N02. Ordinary memory nettest, four streams

Mac or Linux. Compare with N01 to measure P1/P4 scaling. Use `-P 2` or `-P 8` on both sides for additional stream counts.

On Mac loopback, this build automatically gives the blocking sender streams fair turns for socket writes. All four TCP streams carry data. See the [CPU investigation and repeated comparison](mac-nettest-single-stream.md). For an A/B diagnostic of the old concurrency behavior, add `-Dfdt.nettestConcurrentWrites=true` before `-jar` on A. P1 uses its existing send loop.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -bio
```

### N03. Ordinary memory nettest, nonblocking

Mac or Linux. Same P4/1 MiB workload, using nonblocking TCP. This does not enable zero-copy.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio
```

### N04. Automatic transfer port

Mac or Linux. Omit `-tp` on B: the OS chooses a transfer listener per session. Keep control port 54321 reachable and allow the receiver’s actual ephemeral port range. A learns the transfer port during setup.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio
```

### N05. Bind the outgoing data address

Mac or Linux. `-dataBind` chooses A’s local data IP. B listens on its data IP through `-FDT_LISTEN`. These are address bindings, not CPU/NUMA bindings.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio -dataBind "$A"
```

### N06. Explicit 16 MiB socket buffers

Mac or Linux. Compare separately with N03. Kernel limits must allow the request; check effective sizes. Leave these options out for autotuning. Application block size remains 1 MiB.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio -tcpSendBuffer 16M -tcpReceiveBuffer 16M
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio -tcpSendBuffer 16M -tcpReceiveBuffer 16M
```

### N07. Rate limit ordinary nettest to 8 GiB/s

Mac or Linux, provided the link is fast enough. `-limit 8G` is the aggregate payload rate, about 68.72 Gb/s. It is not 8 Gb/s and not a per-stream rate.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio -limit 8G
```

### N08. Reverse direction: B sends to A

Mac or Linux. Here A is the listener/receiver. Allow 54321/55000 inbound on A from B. This starts a new reverse test; it does not reuse the forward listener.

**Server A — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$A" -P 4 -bs 1M -nbio
```

**Server B — start second:**

```bash
java -jar "$JAR" -noupdates -c "$A" -p 54321 -dataBind "$B" -nettest -genb -P 4 -bs 1M -nbio
```

## Memory sendfile and receive variants on Linux

N09–N13 use Linux-specific sender or receiver facilities. Use 64-bit Linux/OpenJDK on the endpoint enabling a native property. No custom `.so` is needed for these modes; JNA is in the assembled JAR. Huge pages require working `MADV_COLLAPSE` (normally Linux 6.1+), and allocate a larger RAM snapshot. Explicit unsupported requests fail. These properties are not the regular-file `-sendfile` switch.

### N09. RAM sendfile → ordinary memory receiver

Avoid the sender’s normal userspace-to-socket copy. B still receives payload into application memory. Compare with N03.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -Dfdt.nettestMemorySendfile=true -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio
```

### N10. Huge-page RAM sendfile → ordinary memory receiver

Same receive behavior as N09. Only A’s sealed RAM snapshot gains huge-page backing. At 1 MiB blocks the tested Linux kernel used a 2 MiB snapshot per stream plus its original direct buffer.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -Dfdt.nettestMemorySendfile=true -Dfdt.nettestHugePages=true -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio
```

### N11. Ordinary sender → skip-rx-copy receiver

Isolate the receiver-copy change. B consumes and counts TCP bytes without populating an application payload buffer. This is a link-status/discard test, not file reception.

**Server B — start first:**

```bash
java --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestSkipRxCopy=true -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio
```

### N12. RAM sendfile → skip-rx-copy receiver

Sender copy avoidance and receiver discard together. This is the FDT counterpart to iperf `-Z --skip-rx-copy`.

**Server B — start first:**

```bash
java --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestSkipRxCopy=true -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -Dfdt.nettestMemorySendfile=true -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio
```

### N13. Huge-page RAM sendfile → skip-rx-copy receiver

The retained sender optimization combined with the discard receiver. Compare N12/N13 with identical streams, blocks, rate and placement to isolate the huge-page change.

**Server B — start first:**

```bash
java --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestSkipRxCopy=true -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -Dfdt.nettestMemorySendfile=true -Dfdt.nettestHugePages=true -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio
```

## Regular file cases

These cases use the normal file receiver. Do **not** put `-nettest` on the server and do not reuse a nettest JVM with native benchmark properties.

Before F01–F07, set these variables on both hosts. `SOURCE` is an existing regular file on A; `DEST` is an absolute writable destination root on B. Choose your actual mounted filesystems. Each case creates its own new destination directory and refuses to launch if that directory already exists.

```bash
export SOURCE=/data/source.bin DEST=/data/fdt-received
```

On B, create the parent once:

```bash
mkdir -p "$DEST"
```

Choose a new `DEST` for repetitions. Start B, run A, wait for successful file completion, then stop B. Before/after hashing is outside the timed transfer. Commands use buffered `nosync` unless stated; that includes page-cache effects and does not promise durable writeback at completion.

### F01. Buffered regular-file copy

Mac or Linux. Baseline with ordinary file reads and TCP writes.

**Server B — start first:**

```bash
mkdir "$DEST/f01" && java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio -wCount 4 -diskIO buffered -writeMode nosync
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -dataBind "$A" -P 4 -bs 1M -bio -diskIO buffered -d "$DEST/f01" "$SOURCE"
```

### F02. Regular-file sendfile

Linux, or macOS where the JDK/filesystem supports it. `-sendfile` attempts `FileChannel.transferTo()` for eligible buffered files; fallback is possible. Keep the source immutable until completion.

**Server B — start first:**

```bash
mkdir "$DEST/f02" && java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio -wCount 4 -diskIO buffered -writeMode nosync
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -dataBind "$A" -P 4 -bs 1M -bio -diskIO buffered -sendfile -d "$DEST/f02" "$SOURCE"
```

### F03. Buffered reads with depth eight

Mac or Linux. More outstanding positional reads for an eligible single large file. Compare with F01. Ordered digests and incompatible providers stay sequential. Do not add `-sendfile` when measuring read-depth effects.

**Server B — start first:**

```bash
mkdir "$DEST/f03" && java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio -wCount 4 -diskIO buffered -writeMode nosync
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -dataBind "$A" -P 4 -bs 1M -bio -diskIO buffered -readDepth 8 -d "$DEST/f03" "$SOURCE"
```

### F04. Direct disk I/O on both endpoints

Linux/JDK 21+, supported POSIX filesystem and alignment. B writes a real file; no discard sink is involved. Start with 1 MiB blocks, verify the final tail and exact length. Unsupported direct requests fail. Do not add `-sendfile`.

**Server B — start first:**

```bash
mkdir "$DEST/f04" && java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio -wCount 4 -diskIO direct -writeMode nosync
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -dataBind "$A" -P 4 -bs 1M -bio -diskIO direct -d "$DEST/f04" "$SOURCE"
```

### F05. Buffered files with synchronous data writes

Mac or Linux. Compare durability-matched runs: `dsync` costs can dominate. Use `-writeMode sync` instead if metadata synchronization is also required. This is not comparable to `nosync` as a pure CPU optimization.

**Server B — start first:**

```bash
mkdir "$DEST/f05" && java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio -wCount 4 -diskIO buffered -writeMode dsync
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -dataBind "$A" -P 4 -bs 1M -bio -diskIO buffered -d "$DEST/f05" "$SOURCE"
```

### F06. Recursive directory copy

Mac or Linux. `/data/dataset` must exist on A. Uses a new destination on B; inspect the resulting tree and verify your dataset manifest.

**Server B — start first:**

```bash
mkdir "$DEST/f06" && java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio -wCount 4 -diskIO buffered -writeMode nosync
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -dataBind "$A" -P 4 -bs 1M -bio -diskIO buffered -r -d "$DEST/f06" /data/dataset
```

### F07. Copy an explicit file list

Mac or Linux. `/data/files.txt` is on A, one source path per line. Create the list explicitly rather than globbing unrelated files.

**Server B — start first:**

```bash
mkdir "$DEST/f07" && java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio -wCount 4 -diskIO buffered -writeMode nosync
```

**Server A — start second:**

```bash
java -jar "$JAR" -noupdates -c "$B" -p 54321 -dataBind "$A" -P 4 -bs 1M -bio -diskIO buffered -fl /data/files.txt -d "$DEST/f07"
```

### F08. Pull a file from B onto A

Mac or Linux. B is the server and **file source**. A initiates the connection and **receives** `/data/source-on-b.bin` into a new local directory. This destination is on A, unlike F01–F07.

**Server B — start first:**

```bash
java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio
```

**Server A — start second:**

```bash
mkdir "$HOME/fdt-pull-f08" && java -jar "$JAR" -noupdates -c "$B" -p 54321 -pull -P 4 -bs 1M -bio -d "$HOME/fdt-pull-f08" /data/source-on-b.bin
```

For a Linux single-file case such as F02, verify on **A**:

```bash
sha256sum "$SOURCE"; stat -c '%s' "$SOURCE"
```

Then on **B** (same `SOURCE` basename configured there):

```bash
sha256sum "$DEST/f02/$(basename "$SOURCE")"; stat -c '%s' "$DEST/f02/$(basename "$SOURCE")"
```

Both hash and length must match. On Mac use `shasum -a 256` and `stat -f '%z'`. Change `f02` to the actual case. For large-file timing, make the source large enough to cover warmup plus measurement; the setup README includes a bounded local file test and fio commands.

## Matching iperf cases

Use the same iperf3 version on both hosts (3.22 was used in the report), same stream count and CPU placement. B exits after one iperf client because of `-1`; restart B for every run. These commands omit 10 seconds, then run the 60-second measured period. Ordinary iperf is the comparison for ordinary FDT, not iperf with all optimizations enabled.

### I01. Ordinary iperf

Mac or Linux. Compare with N02/N03; use P1 in both tools for a one-stream comparison. Allow TCP 5201 on B.

**Server B — start first:**

```bash
iperf3 -s -1 -B "$B" -p 5201
```

**Server A — start second:**

```bash
iperf3 -c "$B" -B "$A" -p 5201 -P 4 -l 1048576 -O 10 -t 60 -i 1
```

### I02. iperf sender zero-copy, ordinary receiver

Linux counterpart to N09. TMPDIR is on tmpfs so the sendfile source is RAM-backed. Verify `/dev/shm` is writable and has space.

**Server B — start first:**

```bash
TMPDIR=/dev/shm iperf3 -s -1 -B "$B" -p 5201
```

**Server A — start second:**

```bash
TMPDIR=/dev/shm iperf3 -c "$B" -B "$A" -p 5201 -P 4 -l 1048576 -O 10 -t 60 -i 1 -Z
```

### I03. iperf receive-copy skipping only

Linux counterpart to N11. B discards rather than delivering payload into an application buffer.

**Server B — start first:**

```bash
iperf3 -s -1 -B "$B" -p 5201
```

**Server A — start second:**

```bash
iperf3 -c "$B" -B "$A" -p 5201 -P 4 -l 1048576 -O 10 -t 60 -i 1 --skip-rx-copy
```

### I04. iperf sender zero-copy and receive-copy skipping

Linux counterpart to N12/N13. N13 additionally changes RAM page backing; record that memory tradeoff rather than describing all internals as identical.

**Server B — start first:**

```bash
TMPDIR=/dev/shm iperf3 -s -1 -B "$B" -p 5201
```

**Server A — start second:**

```bash
TMPDIR=/dev/shm iperf3 -c "$B" -B "$A" -p 5201 -P 4 -l 1048576 -O 10 -t 60 -i 1 -Z --skip-rx-copy
```

For reverse iperf, add `-R` to A’s client command; B then sends. For exact byte/CPU-window accounting, see the setup README. Console rates and iperf's built-in CPU summary alone do not reproduce the harness's CPU/TiB calculation.

## Useful combinations on Linux

These build on the isolated cases above. Establish each component first. More switches are not inherently faster.

For NUMA cases, set `NODE` **locally on each host**, after checking NIC topology with `numactl --hardware` and `/sys/class/net/INTERFACE/device/numa_node`. A’s node number can differ from B’s:

```bash
export NODE=0
```

`numactl --cpunodebind --membind` places CPU and memory before Java starts. It does not change NIC IRQ placement. Apply the same placement to iperf when comparing CPU. The simpler `./fdt --numa-node N ...` launcher is available for ordinary FDT arguments; direct `numactl java ...` below also handles JVM `-D` options explicitly.

### C01. NUMA + bound data IP + huge-page sender + ordinary receiver

Preserves delivery into B’s application buffer. Use this to test sender CPU without a discard receiver.

**Server B — start first:**

```bash
numactl --cpunodebind="$NODE" --membind="$NODE" java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
numactl --cpunodebind="$NODE" --membind="$NODE" java -Dfdt.nettestMemorySendfile=true -Dfdt.nettestHugePages=true -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio -dataBind "$A"
```

### C02. NUMA + huge pages + skip-rx-copy + matched rate

Combined link-status test at 8 GiB/s aggregate. To test uncapped throughput, remove `-limit 8G` from A only. Keep all other settings unchanged.

**Server B — start first:**

```bash
numactl --cpunodebind="$NODE" --membind="$NODE" java --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestSkipRxCopy=true -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
numactl --cpunodebind="$NODE" --membind="$NODE" java -Dfdt.nettestMemorySendfile=true -Dfdt.nettestHugePages=true -jar "$JAR" -noupdates -c "$B" -p 54321 -nettest -genb -P 4 -bs 1M -nbio -dataBind "$A" -limit 8G
```

### C03. Matched iperf for the capped NUMA combination

P4: `-b 17179869184` is per stream, totaling 8 GiB/s. When changing P, use `aggregate_bytes_per_second * 8 / P`. FDT and iperf still have different pacing shapes.

**Server B — start first:**

```bash
TMPDIR=/dev/shm numactl --cpunodebind="$NODE" --membind="$NODE" iperf3 -s -1 -B "$B" -p 5201
```

**Server A — start second:**

```bash
TMPDIR=/dev/shm numactl --cpunodebind="$NODE" --membind="$NODE" iperf3 -c "$B" -B "$A" -p 5201 -P 4 -l 1048576 -O 10 -t 60 -i 1 -Z --skip-rx-copy -b 17179869184
```

### C04. NUMA + regular-file sendfile + synchronous receiver

A real-file combination. Establish its throughput with the same `dsync` durability on the baseline; compare with a corresponding buffered sender. Benchmark-only JVM properties are absent.

**Server B — start first:**

```bash
mkdir "$DEST/c04" && numactl --cpunodebind="$NODE" --membind="$NODE" java -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -P 4 -bs 1M -bio -wCount 4 -diskIO buffered -writeMode dsync
```

**Server A — start second:**

```bash
numactl --cpunodebind="$NODE" --membind="$NODE" java -jar "$JAR" -noupdates -c "$B" -p 54321 -dataBind "$A" -P 4 -bs 1M -bio -diskIO buffered -sendfile -d "$DEST/c04" "$SOURCE"
```

Combinations to avoid:

- Huge-page RAM sendfile requires `fdt.nettestMemorySendfile`; it does not accelerate regular files or default Java-buffer nettest.
- `-sendfile` plus `-diskIO direct` does not produce direct-disk zero-copy; sendfile eligibility is buffered-file-only.
- `-readDepth` does not improve a sendfile path that bypasses buffered reader tasks.
- `fdt.nettestSkipRxCopy` is a benchmark discard sink, not a file-write or NIC-assisted zero-copy receive option.
- RAM sendfile and `-transport uring` are alternative senders; do not enable both.
- Do not combine RDMA with TCP RAM-sendfile/receive-discard properties.

## Experimental native transports on Linux

These are **prototype** examples, not prerequisites for N01–N13 or F01–F08. They have not been validated on your fabric. TCP remains the default. Explicit unavailable native modes fail setup.

Build on each host for its own architecture from a source checkout. Install development packages (Ubuntu example); the io_uring headers must expose SEND_ZC, with liburing 2.8 used in the prior Docker prototype:

```bash
sudo apt-get install -y build-essential liburing-dev librdmacm-dev libibverbs-dev rdma-core ibverbs-utils
```

Build both libraries and select their directory in each shell:

```bash
make -C native && export NATIVE="$PWD/native"
```

Keep `JAR` set to the tested assembled JAR. If you copy these libraries elsewhere on the **same architecture**, update `NATIVE`; JNA loads them through `-Djna.library.path`. See [prototype limitations](doc-system-tuning.md) and the [zero-copy scope](sender-zero-copy.md#current-zero-copy-scope).

### E01. io_uring SEND_ZC, ordinary TCP receiver

Requires a kernel supporting SEND_ZC and permission to use io_uring. The receiver still uses normal TCP reads. This prototype permits one outstanding send per stream and waits for reuse; copied completions are reported and a zero-copy API does not guarantee actual copy avoidance.

**Server B — start first:**

```bash
java -Djna.library.path="$NATIVE" --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -transport uring -P 4 -bs 1M -nbio
```

**Server A — start second:**

```bash
java -Djna.library.path="$NATIVE" --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -jar "$JAR" -noupdates -c "$B" -p 54321 -transport uring -nettest -genb -P 4 -bs 1M -nbio
```

### E02. RDMA memory benchmark, single queue pair

Requires operational RDMA devices, drivers, suitable memlock allowance and a configured RDMA fabric on both hosts. A/B must be RDMA-reachable interface addresses. Check `ibv_devices` and `ibv_devinfo` first. This prototype supports P1, blocks up to 16 MiB and no rate limit; control stays on TCP. Its RDMA data endpoint is separately negotiated: `-tp` is not a RoCE fabric/firewall configuration.

**Server B — start first:**

```bash
java -Djna.library.path="$NATIVE" -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$B" -transport rdma -P 1 -bs 1M
```

**Server A — start second:**

```bash
java -Djna.library.path="$NATIVE" -jar "$JAR" -noupdates -c "$B" -p 54321 -transport rdma -nettest -genb -P 1 -bs 1M
```

## What `python3 tools/nettest-loopback.py` does and why

It is a **local test controller and measurement script**, not FDT itself. It does not carry the payload: Java handles all socket data transfer. You do not need Python to run the A/B commands above.

When invoked once, the script:

1. Chooses an available local control port, starts a receiving JVM bound to `127.0.0.1`, and waits for it to listen.
2. Starts a separate sending JVM with `-c 127.0.0.1 -nettest`. Both processes are on the **same machine** (or in the same container if run there).
3. Requests structured FDT progress and samples each JVM's user+system CPU every 250 ms. It reads `/proc` on Linux or `ps` on Mac. Python never sits between their data sockets.
4. Excludes the requested warmup and calculates payload Gb/s, average CPU cores and core-seconds/TiB from byte deltas and CPU samples over the same boundaries. The timing starts after sender launch; inadequate startup/progress coverage fails rather than inventing a rate.
5. Saves JAR SHA-256, JDK version/architecture, settings, exact Java commands, endpoint logs, raw CPU samples and `result.json` in a new output directory. Linux also records whole-host/VM CPU and softirq; other host activity affects those figures.
6. Stops its two JVMs at the end or on failure. Nettest is intentionally cancelled; this is not a file-integrity test.

It exists so baseline/candidate runs use a repeatable duration and accounting method instead of manually reading rounded console rates and guessing CPU usage. It sets `-XX:ActiveProcessorCount=4` for JVM housekeeping. That setting **does not pin CPUs, bind NUMA memory or impose a four-core quota**. Use the direct Java commands for normal JVM processor detection.

**It does not:** SSH to A/B, test a physical link, benchmark disks, run iperf, automatically pause background applications, or turn a Mac into a native Linux receiver. Running it in Docker on Mac tests Linux VM loopback. For two physical hosts use the A/B commands plus the setup README's endpoint meter. `tools/zero-copy-comparison.py` is the separate local Linux runner that interleaves FDT and iperf trials.

### Local Mac or Linux: timed ordinary P1 test

Run once from the repository root; it launches both ends automatically. The output directory must not already exist.

```bash
python3 tools/nettest-loopback.py --java "$JAVA_HOME/bin/java" --jar target/fdt.jar --out /tmp/fdt-local-p1-r1 --streams 1 --block 1M --mode bio --warmup 10 --duration 60
```

### Local Linux: huge-page sender with ordinary memory receiver

```bash
python3 tools/nettest-loopback.py --java "$JAVA_HOME/bin/java" --jar target/fdt.jar --out /tmp/fdt-local-huge-memory-r1 --streams 4 --block 1M --mode nbio --random-payload --warmup 10 --duration 60 --jvm-arg=-Dfdt.nettestMemorySendfile=true --jvm-arg=-Dfdt.nettestHugePages=true
```

### Local Linux: huge-page sender plus discard receiver

```bash
python3 tools/nettest-loopback.py --java "$JAVA_HOME/bin/java" --jar target/fdt.jar --out /tmp/fdt-local-huge-discard-r1 --streams 4 --block 1M --mode nbio --random-payload --warmup 10 --duration 60 --jvm-arg=-Dfdt.nettestMemorySendfile=true --jvm-arg=-Dfdt.nettestHugePages=true --jvm-arg=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED --jvm-arg=-Dfdt.nettestSkipRxCopy=true
```

`--jvm-arg` is passed to both local JVMs; each property only acts in its relevant sender/receiver branch. No corresponding native option should be passed for the ordinary Mac test. Change `--streams`, `--mode`, `--block` or `--limit` one at a time, choose a new output path, and run at least three repetitions. Use the same native JDK and background-load conditions for both builds.

To inspect the result and see the actual Java launches:

```bash
python3 -m json.tool /tmp/fdt-local-p1-r1/result.json
```

```bash
cat /tmp/fdt-local-p1-r1/sender.command.json /tmp/fdt-local-p1-r1/receiver.command.json
```

The result's sender/receiver CPU costs should remain separately visible even when reporting their sum. A higher throughput result that increases CPU/TiB is not automatically a CPU-efficiency improvement. Full build, port, timing, topology and integrity instructions remain in the [setup README](README-performance-testing.md).

Validation on November 15, 2026: all 76 shell examples passed syntax and single-line checks. Native Mac smoke tests passed N01, N04, F01, F07 and F08; Linux Docker smoke tests passed N10, N11, N13 and F02. Network checks verified byte progress at both ends, and file checks verified exact length and SHA-256. Smoke tests used temporary paths/ports and added structured progress for observation. They are not performance measurements. External-host, NUMA, direct-storage and RDMA/io_uring examples have not been executed on your target hardware. Evidence is saved under `target/launch-examples-validation/` locally.
