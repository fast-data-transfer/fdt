# Sender CPU measurements — 2026-11-14

These experiments retained normal TCP receive processing. Nettest receivers
read payload into Java direct buffers; file receivers wrote complete destination
files. **None of these measurements enabled the kernel-discard receiver.**

Two changes were retained:

- The ordinary buffered file sender now uses block-sized rate allowances,
  preserving unspent credit through partial/zero writes. In these rate-limited
  file tests, median sender CPU fell **44.8%**, combined endpoint CPU **36.1%**,
  and whole-VM CPU **52.1%**.
- An opt-in RAM-backed sendfile source for memory-to-memory nettest reduced
  median sender CPU **59.6%** and combined endpoint CPU **36.1%** at matched
  throughput. The receiving JVM still consumes every payload byte normally.

The existing file `-sendfile` path reduced combined CPU **58.4%** versus the
original buffered sender. Receiver CPU increased in the file comparisons;
these are sender and aggregate improvements, not evidence that both transfer
hosts will use less CPU independently. See the endpoint columns below.

## Environment and measurement

Docker Desktop on Apple Silicon, Linux `7.0.14-linuxkit` AArch64, Docker 29.9.3,
Temurin JDK `21.0.13+9`, Ubuntu 22.04. The Linux VM has 10 CPUs and about 8 GiB
RAM. Each benchmark container used `--network none` and Linux loopback, with
both JVMs restricted to CPUs 0–3 and no CPU quota. JVM housekeeping used
`-XX:ActiveProcessorCount=4`. No concurrent builds or other benchmarks ran
during acceptance measurements.

The native image used liburing 2.8 and the existing `native/uring_send.c`
prototype. Its image ID was
`sha256:68965e88a0bad838fa471489cbfd849a64018a87297fe59d955f265db98ca4ac`.
Docker's upstream default seccomp policy was extended only to allow
`io_uring_setup`, `io_uring_enter` and `io_uring_register`. Ordinary TCP and
RAM-sendfile trials used the same environment. Perf diagnostics were separate
from acceptance trials.

Each fixed-rate configuration has **three trials**, with **10 seconds warmup
and 60 seconds measurement**. Actual counter windows are saved individually
(approximately 59.5–59.9 seconds). CPU is user plus system time, aligned by
interpolation to each endpoint's payload-counter window. Combined cost is the
per-trial sum of the two endpoint costs. Whole-VM CPU additionally includes
other Linux tasks and interrupt work; it excludes macOS/hypervisor overhead.
Do not add whole-VM CPU to endpoint CPU. TiB is 2^40 bytes; Gb/s is decimal.

Each table column is its own median. Consequently, the median sender and
receiver columns need not sum to the median combined column. The
[machine-readable report](sender-cpu-results.json) includes every trial,
configuration, byte count and CPU result, including the slower trials.

## Memory-to-memory, normal receiver

Four streams, 1 MiB randomized payloads (`-genb`), nonblocking sockets, default
socket buffers, `-limit 8G` (8 GiB/s). Trial order was copy/uring/memfd,
memfd/copy/uring, then uring/memfd/copy.

| Sender | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB | Whole-VM core-s/TiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| Ordinary socket write | 68.666 | 79.142 | 87.546 | 166.688 | 167.091 |
| io_uring SEND_ZC | 68.611 | 77.063 | 76.470 | 153.533 | 153.437 |
| Anonymous RAM sendfile | 68.835 | 32.005 | 74.916 | 106.447 | 106.972 |

The RAM sender snapshots each stream's initialized payload into a sealed Linux
`memfd`, then uses `FileChannel.transferTo()` to send the same bytes repeatedly.
It does not enumerate source files or start disk workers. It needs one additional
payload-sized RAM snapshot per stream. The option is explicit:
`-Dfdt.nettestMemorySendfile=true` on the sender; it is not enabled automatically.

At the matched rate, io_uring reduced combined CPU about 7.9%, but sender CPU
only 2.6%. Its completion logs reported hundreds of thousands of copied sends
per run. The prototype remains experimental; it was not promoted to the default.

## Full CPU load, normal memory receiver

A separate uncapped comparison used the final JAR, the same four CPUs, four
streams, 1 MiB randomized payloads and nonblocking sockets. Each mode ran three
times in alternating order, with 10 seconds warmup and a shorter **20-second**
measurement window. These are repeated full-load checks; they are separate
from the 60-second fixed-rate acceptance trials above.

| Sender | Received Gb/s, median | Whole-VM active cores, median | Combined core-s/TiB, median |
| --- | ---: | ---: | ---: |
| Ordinary socket write | 242.141 | 3.999 | 145.235 |
| Anonymous RAM sendfile | 447.388 | 4.003 | 78.625 |

At essentially the same CPU consumption, throughput increased **84.8%** and
combined CPU per TiB fell **45.9%**. These are Linux VM loopback payload rates;
they do not measure a physical 400G interface. The receiver still used ordinary
Java socket reads, with no kernel-discard property.

## Real file transfers

Each copy transferred **10 GiB + 15 bytes**, using four TCP streams, 1 MiB
blocks, blocking sockets, four disk writers, default socket buffers and
`-limit 128M` (128 MiB/s). Buffered `nosync` durability was identical in all
variants, with no forced flush on completion. Trial order was
before/buffered/sendfile, sendfile/before/buffered, then buffered/sendfile/before.

The source and destination were real files on a Docker volume backed by the
Linux VM filesystem. The source exceeds the VM's RAM; it contains deterministic
pseudorandom data with chunk markers and an unaligned tail. Source hashing before
each trial touches its pages, and the macOS host cache was not controlled. This
is not a physical NVMe ceiling or cold-host-storage benchmark.

| Sender | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB | Whole-VM core-s/TiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| Original buffered | 1.072 | 4786.738 | 681.386 | 5780.883 | 8252.419 |
| Fixed buffered | 1.074 | 2640.240 | 1134.978 | 3696.959 | 3955.610 |
| File sendfile | 1.074 | 398.714 | 2002.093 | 2404.114 | 2868.632 |

All **nine** copies completed with length **10,737,418,255 bytes** and SHA-256
`fe3a31176aecd7264e4de2170cfcad0329fb1599436b6ba6588f0be515c81544`.
The integrity check covers the entire file after completion, not just sampled
blocks or byte counters. Hashing and final cleanup are outside the CPU window.

Receiver process CPU rose approximately **67%** with the buffered fix and
**194%** with file sendfile versus the original sender. Meanwhile, total and
whole-VM CPU fell substantially. Loopback scheduling and batching can change
where work is charged; these measurements do not establish the cause of every
endpoint change. Validate receiver CPU separately on the physical hosts,
especially when the receiver is already the bottleneck.

The buffered fix specifically addresses the `-limit` path. Previously it capped
each payload write to the configured network segment size (1,460 bytes here),
repeatedly acquiring the shared limiter lock and issuing small writes. It now
lets TCP segment a block-sized write and deducts only the payload bytes actually
accepted. Unlimited buffered writes already used larger writes; these results
do not establish a new improvement for that unchanged workload.

## Profiles and remaining costs

Separate Linux `perf` runs used `cpu-clock`, 199 Hz and call graphs, delayed past
startup. The matched-rate ordinary nettest profile attributed **31.12%** of
sampled CPU to sender `__arch_copy_from_user`, and **45.06%** to receive
`__arch_copy_to_user`. With the RAM sender, sender copying no longer appeared
among symbols consuming at least 1%; stacks show `do_sendfile` and kernel page
references. Receive copying remained the largest cost, at **54.77%** of samples.
That increased share reflects a smaller total, not receive-data discarding.

The io_uring profile showed **25.23%** in kernel memcpy beneath
`skb_copy_ubufs`, confirming deferred copies. Its single outstanding submission
per stream and synchronous reuse wait also need redesign before it can fill
a high-RTT 400G path. A zero-copy API request alone is not proof of copy avoidance.

File profiles showed repeated futex wakeups in the original TCP writer. That
hotspot disappeared from the top profile entries after the rate-allowance fix.
The remaining file costs are principally receiver copies and buffered disk
writes. File diagnostic profiles also include the harness's hashing phase;
only the unprofiled, windowed measurements above are acceptance results.

## Builds, regressions and artifacts

JAR SHA-256 values:

- Original file baseline:
  `9a7fddd90c92436a95cfba59c2e9bbb9c26113744a746b501421476981be41cb`.
- Matched-rate nettest comparisons, same JAR in all modes:
  `a428204195131e105e07f32e8b4a5262d8a5e678a720680c4d47e7b520763cf2`.
- Final file sender build:
  `0290ef7ea46c28f42cc176e17418095c49b587dfd830c0ade6afa761b95ab273`.

The 13 nettest-related class files are byte-for-byte identical between the
measured nettest candidate and the final file sender build. The final measured
JAR is `target/fdt.jar`; the earlier nettest candidate is retained in
`target/sender-cpu/net-candidate.jar`, and the original baseline in
`target/nettest-cpu/fdt-receive-benchmark.jar`.

New tests were observed failing before implementation, then passing:
block-sized credit requests, header-versus-payload accounting, partial/zero
writes, rate-limit changes, exact RAM snapshot contents, nonblocking
backpressure and descriptor release. Integration tests cover normal receivers,
blocking/nonblocking RAM sending, disconnects, and rate-limited real-file copies.

- Linux JDK 21: `mvn verify -Dfdt.test.skipRxCopy=true
  -DargLine=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED`:
  **23 passed, 2 skipped**, no failures/errors. Skips require direct disk I/O
  explicitly enabled or a non-Linux platform.
- Native AArch64 macOS JDK 21: `mvn -o -B verify`:
  **14 passed, 7 skipped** as reported by Surefire; disabled native classes count
  as single skipped entries. No failures/errors.
- The checked-in zero-copy Docker recipe built successfully. Python syntax/help
  and diff whitespace checks passed.

Raw results, commands, JVM versions, CPU samples, profiler data/text and test
logs are saved under `target/sender-cpu/`. Externally profiled runs have explicit
profiler annotations; their original unannotated metadata is also retained.
Large generated source/destination fixtures are disposable Docker-volume data.
The generated benchmark volume was removed after all integrity checks finished.
See [the reproduction guide](sender-zero-copy.md) for commands and options.

These Docker results validate the sender changes and their CPU tradeoffs in
this VM. They do not validate physical 400G throughput, NIC/RDMA behavior, NUMA
placement or CPU savings on two independent transfer hosts.
