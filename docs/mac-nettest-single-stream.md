# Mac nettest: P1 profiling and the P4 sender fix

November 15, 2026. Native Mac memory-to-memory TCP, with normal receive copying. This investigation found no repeatable P1 win from removing Java bookkeeping. It did find a large P4 improvement by giving blocking loopback sender streams fair turns for socket writes. All four TCP streams remain active.

The implementation is in `NetTestWriteGate`, selected once during `NetTestTask` setup by `TCPTransportProvider`. It applies automatically to blocking, multi-stream default nettest on macOS when the remote address is a loopback address. Rate-limit waits remain outside the gate. Partial-write positions, exact byte accounting, payload buffers and cleanup remain with the existing stream/task code. Closing a channel never waits for the gate.

P1, nonblocking sockets, non-loopback peers, Linux, native sendfile/uring paths and ordinary file-transfer workers retain their existing I/O paths. The benchmark below is IPv4 loopback on this Mac; it does not establish a physical-NIC or 400G improvement. `-Dfdt.nettestConcurrentWrites=true`, placed before `-jar` on the sender, restores the previous concurrent-write behavior for diagnosis.

## Final repeated comparison with Downloads

Same native ARM64 Microsoft OpenJDK 21.0.12.1 for both JARs, P1/P4, blocking TCP, 1 MiB application blocks, default socket buffers, no rate limit and no `-genb`. Normal JVM processor detection; no affinity or `ActiveProcessorCount` override. No RAM sendfile, receive-copy skipping or profiler is enabled. Both processes run on this Mac.

Three trials per build/configuration, 10-second warmup after both endpoints first publish bytes, then at least 60 seconds between measured byte-counter samples. Build order is Downloads/fixed, fixed/Downloads, Downloads/fixed. The final block was run under `caffeinate -i -s`, with AC power checked every five seconds and rejection of CPU-sampling gaps longer than three seconds. All completed final trials are included. Means:

| Streams | Build | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB |
|---|---|---:|---:|---:|---:|
| 1 | downloads | 122.64 | 71.85 | 63.70 | 135.56 |
| 1 | fixed | 122.66 | 71.83 | 63.90 | 135.73 |
| 4 | downloads | 42.77 | 230.35 | 300.45 | 530.80 |
| 4 | fixed | 100.40 | 87.35 | 82.70 | 170.05 |

Fixed versus Downloads (negative CPU cost is better):

| Streams | Throughput | Sender CPU/TiB | Receiver CPU/TiB | Combined CPU/TiB |
|---|---:|---:|---:|---:|
| 1 | +0.02% | -0.03% | +0.31% | +0.13% |
| 4 | +134.77% | -62.08% | -72.48% | -67.96% |

Ranges matter, particularly for small P1 differences:

| Streams | Build | Gb/s min–max | Combined core-s/TiB min–max |
|---|---|---:|---:|
| 1 | downloads | 114.95–130.43 | 126.90–144.33 |
| 1 | fixed | 110.94–128.54 | 128.72–149.24 |
| 4 | downloads | 40.16–45.33 | 503.70–555.16 |
| 4 | fixed | 97.65–102.11 | 166.75–174.85 |

Individual final trials:

| Trial | Received Gb/s | Combined core-s/TiB |
|---|---:|---:|
| p1-r1-downloads | 130.43 | 126.90 |
| p1-r1-fixed | 128.54 | 128.72 |
| p1-r2-downloads | 122.54 | 135.43 |
| p1-r2-fixed | 128.50 | 129.23 |
| p1-r3-downloads | 114.95 | 144.33 |
| p1-r3-fixed | 110.94 | 149.24 |
| p4-r1-downloads | 45.33 | 503.70 |
| p4-r1-fixed | 101.44 | 168.54 |
| p4-r2-downloads | 42.80 | 533.54 |
| p4-r2-fixed | 102.11 | 166.75 |
| p4-r3-downloads | 40.16 | 555.16 |
| p4-r3-fixed | 97.65 | 174.85 |

## Additional P1/P2 check against the pre-fix current build

Two short repetitions per build/configuration, forward/reverse order, 5-second warmup and 20-second measurement, also on monitored AC under `caffeinate`. These compare the frozen pre-fix current JAR (`baseline`), not Downloads, with the final build. They are supplemental checks, not the long-run acceptance table. Small P1 differences remain within the observed variation; no P1 optimization is claimed.

| Streams | Build | Received Gb/s | Combined core-s/TiB |
|---|---|---:|---:|
| 1 | baseline | 124.98 | 133.31 |
| 1 | fixed | 128.33 | 129.58 |
| 2 | baseline | 66.54 | 338.23 |
| 2 | fixed | 84.36 | 203.23 |

## Why the smaller P1 loop did not help

JIT inlining output shows that `NetTestStream.write`, accounting, cancellation checks and the rate-limit accessor become inlined in the hot sender. Counting source-level method calls overstates their runtime cost.

In a separate 10-second Instruments Time Profiler run with waiting-thread sampling disabled, 99.7% of sender samples were at native `write`, and 99.1% of receiver samples were at `read`. A kernel-enabled P1 sender trace put 99.3% of sampled CPU under `sosend`, including 35.4% under `copyin`. These are approximate sampled CPU shares, with inclusive stack percentages that must not be added together.

The P4 receiver trace likewise put about 97.5% under `read`, with kernel receive, copying and scheduling work. Some kernel frames lack symbols. The P4 sender kernel trace timed out while saving and is not used as evidence. The successful sender-concurrency intervention shows that simultaneous blocking writes were expensive for this workload; it does not identify one particular XNU lock as the cause.

The source cross-check used Apple's [socket send/receive implementation](https://github.com/apple-oss-distributions/xnu/blob/main/bsd/kern/uipc_socket.c) and [traffic-class implementation](https://github.com/apple-oss-distributions/xnu/blob/main/bsd/netinet/in_tclass.c). The measured kernel is the installed macOS build; those source files are context, not an exact symbol map for every sampled address.

## Experiments and retained change

Short screens used two repetitions in forward/reverse order, 5-second warmup and 20-second measurement. They are hypothesis tests, not substitutes for the final long comparison. Each row shows the candidate mean against its own contemporaneous baseline mean. The socket-buffer group swept baseline, 512 KiB, 1 MiB, 4 MiB, then reversed that order. Run-to-run speed drift was visible. No completed screening trial was removed.

| Experiment | Streams | Baseline / candidate Gb/s | Baseline / candidate combined core-s/TiB | Decision |
|---|---:|---:|---:|---|
| One-vector gathering write | 1 | 134.22 / 132.47 | 123.88 / 125.57 | Not retained |
| OS-default IP traffic class | 1 | 133.01 / 131.02 | 125.31 / 127.20 | Not retained |
| Eight-view write batching | 1 | 133.10 / 132.31 | 125.04 / 126.08 | Not retained |
| Minimal unlimited blocking sender loop | 1 | 131.17 / 128.68 | 126.89 / 129.49 | Not retained |
| 64 KiB receive low-water mark | 1 | 126.37 / 74.71 | 132.04 / 158.67 | Not retained |
| 1 MiB socket buffers | 1 | 121.56 / 112.62 | 137.80 / 147.71 | Not retained |
| 4 MiB socket buffers | 1 | 121.56 / 119.42 | 137.80 / 140.02 | Not retained |
| 512 KiB socket buffers | 1 | 121.56 / 100.29 | 137.80 / 158.34 | Not retained |
| 16 KiB buffer alignment | 1 | 133.50 / 132.41 | 124.67 / 125.60 | Not retained |
| Fair turns for sender writes | 4 | 47.86 / 116.92 | 475.45 / 146.69 | Implemented with Mac loopback scope |

The production change uses a per-session fair lock around the socket write only. It has no global session lock/map, no per-byte allocation, and no spin loop. The preliminary serialization prototype was broader; only the scoped implementation is in `target/fdt.jar` and the `fixed.jar` snapshot. The other experimental JARs are not deployment builds.

A separate read-only per-stream sampler verified four advancing counters at each endpoint. Sender shares were exactly 25% in that sampled window, and receiver shares were within 0.002 percentage points of 25%. The diagnostic sample is not included in the long-run performance table. The opt-out was also exercised on the identical built JAR and restored concurrent writes.

## Correctness and measurement checks

The focused tests first failed for overlapping socket writes and allowing an interrupted waiter to reach the socket. After implementation they passed. The full native Mac Maven package run passed: **37 tests, 27 passed, 10 Linux-only skips, zero failures/errors**. Coverage includes short/zero writes, failure handoff, interruption, closing without waiting for the gate, platform/address/stream-count scope, P4 push and pull with `-genb` and `-limit`, peer disconnection, default/nonblocking progress, and the existing ordinary file-copy regression. This is not a new real-file throughput benchmark.

Both JARs in the final comparison load the same read-only counter agent. It reads existing transport byte counters once per second; it does not transform classes or carry payload data. Downloads includes its legacy nettest header in its transport byte count, so these are TCP data-stream bytes rather than a claim of identical useful-payload framing. Warmup excludes setup cookies and handshakes. CPU comes from external JVM user+system `ps` samples every 250 ms, interpolated at each endpoint's own counter-window boundaries. TiB is 2^40 bytes. Kernel work charged outside the processes is not comprehensively included.

The runner records host load and temporarily suspends only the previously authorized, user-owned `mediaanalysisd`, resuming it in cleanup. Earlier unprotected trials encountered host idle sleep and a battery-to-AC transition; that entire incomplete `fixed-downloads/` block is retained as diagnostic data and excluded from the final table. The replacement `fixed-downloads-ac/` block requires AC power throughout and temporarily prevents idle/system sleep while its controller runs. No persistent power settings are changed. `pmset` did not expose usable thermal/CPU power data; thermal or frequency effects are not eliminated, and no particular thermal cause is asserted. There were no profiler/build workloads during the final measurements.

An earlier six-trial P1 comparison of the pre-fix current JAR is retained separately in `downloads-repeat/`. Its pending P4 block was stopped before completing a measurement so the concurrency hypothesis could be tested. The recorded scope decision and incomplete artifacts are retained. The final `fixed-downloads-ac/` replacement is separate. Its sleep/power exclusion decision was recorded before the replacement started.

## Reproduce the measurements

From the checkout root, the final command actually used was:

```sh
caffeinate -i -s python3 target/mac-single-stream/compare-ac.py --out fixed-downloads-ac --builds downloads fixed --warmup 10 --duration 60 --trials 3 --streams 1 4
```

Use a new output directory (for example `--out verify-1`) to repeat it. The runner uses frozen `downloads.jar` and `fixed.jar` next to the script, not a subsequently rebuilt JAR. Its default JVM is `/tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home/bin/java`; pass `--java /absolute/path/to/native-jdk/bin/java` when needed and use the same JVM for both builds. Keep other load-generating jobs stopped and keep power state consistent. The runner includes the authorized mediaanalysisd suspension behavior described above. Keep the `caffeinate -i -s` wrapper when rerunning on Mac; its assertions end automatically with the controller.

All actual sender/receiver command arrays, CSV counters, CPU samples and logs are retained per trial under `target/mac-single-stream/`. `summary.json` and the JSON companion to this report collect the commands, individual results, audit and hashes. The original Downloads JAR is unchanged.

The short screening commands used `--warmup 5 --duration 20 --trials 2 --streams 1` with build pairs `baseline gather`, `baseline tos`, `baseline batch`, `baseline lean`, and `baseline aligned`. `compare-lowat.py` tested `baseline lowat` with the same module-open option on both builds. `compare-buffers.py` swept `baseline buffers512K buffers1M buffers4M`. The P4 concurrency screen used:

```sh
python3 target/mac-single-stream/compare.py --out serial-screen --builds baseline serial --warmup 5 --duration 20 --trials 2 --streams 4
python3 target/mac-single-stream/compare-streams.py --out streams-smoke --builds fixed --warmup 2 --duration 5 --trials 1 --streams 4
python3 target/mac-single-stream/compare-concurrent.py --out concurrent-smoke --builds fixed --warmup 2 --duration 5 --trials 1 --streams 4
caffeinate -i -s python3 target/mac-single-stream/compare-ac.py --out regressions-ac --builds baseline fixed --warmup 5 --duration 20 --trials 2 --streams 1 2
```

Profiling scripts actually used, in separate diagnostic runs:

```sh
python3 target/mac-single-stream/profile.py
python3 target/mac-single-stream/cpu-profile.py
python3 target/mac-single-stream/kernel-profile.py
```

They use the frozen pre-fix baseline and retain exact JVM launches plus JFR/JIT or Instruments output. Their output directories already exist; use a fresh artifact root when repeating rather than overwriting the evidence. `kernel-profile.py` completed P1 and the P4 receiver capture, but its P4 sender capture timed out as described above.

The full build/test command was:

```sh
JAVA_HOME=/tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home /tmp/fdt-cpu-tuning/maven/bin/mvn -o -B -Dmaven.repo.local=/tmp/fdt-stream-cpu/mac-m2/repository -Daether.syncContext.named.factory=noop package
```

For ordinary interactive P4 verification, start B before A in two Mac terminals. Set `JAVA` to your native JDK 21 executable and `JAR` to this checkout's `target/fdt.jar` on both sides:

```sh
# B — receiver
"$JAVA" -jar "$JAR" -noupdates -p 54321 -tp 55000 -FDT_LISTEN 127.0.0.1 -P 4 -bs 1M -bio
# A — sender
"$JAVA" -jar "$JAR" -noupdates -c 127.0.0.1 -p 54321 -nettest -P 4 -bs 1M -bio
```

Use `-P 1` on both sides for the single-stream case. To disable the new coordination for an A/B diagnostic, replace A's launch with:

```sh
"$JAVA" -Dfdt.nettestConcurrentWrites=true -jar "$JAR" -noupdates -c 127.0.0.1 -p 54321 -nettest -P 4 -bs 1M -bio
```

Stop both JVMs before switching cases. These interactive commands do not calculate warmup-excluded CPU/TiB; use the timed runner for that. [Server A/B examples](README-launch-examples.md) and the [full setup guide](README-performance-testing.md) cover real two-host launches.

## Frozen artifacts

- `target/mac-single-stream/downloads.jar`: SHA-256 `213468ced6c8f76c5b38346f16c91eb7bb24cda4094a915098c02b4c01e3fe1e`.
- `target/mac-single-stream/fixed.jar`: SHA-256 `5dfeeb6b2d55a5dbd7b277a981624cb535a0a5679bdc7c52e497917fc7ecc49e`.
- Pre-fix current baseline: SHA-256 `f84c314bfff797fa1dceed4eeb707989760814cea27f376d0e39b1450174ea79`.
- `cpu-profile-P1/`, `kernel-profile-P1/`, `kernel-profile-P4/`, and `mac-profile-P1/`: Instruments/JFR/JIT evidence. Rejected candidate source and patches remain under the artifact directory.

See [machine-readable results and commands](mac-nettest-single-stream.json).
