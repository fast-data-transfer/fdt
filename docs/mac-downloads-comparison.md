# Native Mac: current FDT versus Downloads/fdt.jar — November 15, 2026

This compares two frozen, unchanged JARs on the same Mac. It is an uncapped default memory-to-memory nettest comparison, not a Docker, disk or physical-NIC test. No Linux RAM-sendfile, huge-page, receive-discard or io_uring property was enabled. The source JARs were copied before testing and not overwritten.

The new build did not demonstrate a throughput or CPU-efficiency improvement in this native Mac default-nettest comparison. It averaged 2.6% lower throughput and 2.6% higher combined CPU/TiB at P1; at P4 it averaged 4.5% lower throughput and 1.9% higher combined CPU/TiB. The run ranges overlap, so these modest differences are not proof of a general regression. P1 was about three times faster than P4 in both builds; the stream-count slowdown is present in the Downloads JAR too.

## Builds and settings

- downloads: `/Users/mac/Downloads/fdt.jar`; frozen as `target/mac-downloads-comparison/downloads.jar`; SHA-256 `213468ced6c8f76c5b38346f16c91eb7bb24cda4094a915098c02b4c01e3fe1e`.
- new: `/Users/mac/Documents/ChatGPT/FDT/fdt/target/fdt.jar`; frozen as `target/mac-downloads-comparison/new.jar`; SHA-256 `f84c314bfff797fa1dceed4eeb707989760814cea27f376d0e39b1450174ea79`.

Native ARM64 Microsoft OpenJDK 21.0.12.1 on macOS 27.0.1. Both endpoints run on this Mac, using 1 MiB blocks, blocking TCP, default socket buffers, no rate limit and no random-payload flag. JVM processor detection is normal: there is no `ActiveProcessorCount` override, CPU affinity or NUMA binding. The current JAR was built with JDK 27 according to its manifest but both JARs were executed by the same native JDK 21.

Three uncontaminated sequential trials per build at P1 and P4. The original order was old/new, new/old, old/new; the contaminated third P1 pair was repeated old/new after the P4 trials. Warmup is 10 seconds after both sides first publish positive transport counters. Each measurement spans at least 60 seconds between real counter samples (usually slightly over 60 seconds). Endpoint windows may be shifted by less than a sampling interval; all CPU calculations use the corresponding endpoint's exact byte-window boundaries. The short 2/5-second pilots are excluded from the table.

## Results

Lower core-seconds/TiB is better at an adequate throughput. Means of three trials:

| Streams | Build | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB |
|---|---|---:|---:|---:|---:|
| 1 | downloads | 129.29 | 68.06 | 60.59 | 128.65 |
| 1 | new | 125.92 | 69.77 | 62.22 | 131.99 |
| 4 | downloads | 43.41 | 226.62 | 299.85 | 526.47 |
| 4 | new | 41.45 | 229.74 | 306.87 | 536.61 |

New versus Downloads (negative CPU cost is an improvement):

| Streams | Throughput | Sender CPU/TiB | Receiver CPU/TiB | Combined CPU/TiB |
|---|---:|---:|---:|---:|
| 1 | -2.61% | +2.51% | +2.69% | +2.60% |
| 4 | -4.50% | +1.38% | +2.34% | +1.93% |

Ranges across all trials:

| Streams | Build | Received Gb/s min–max | Combined core-s/TiB min–max |
|---|---|---:|---:|
| 1 | downloads | 125.12–133.31 | 124.65–132.74 |
| 1 | new | 120.74–128.80 | 128.64–137.76 |
| 4 | downloads | 41.19–47.29 | 488.13–545.65 |
| 4 | new | 39.47–43.22 | 519.25–556.29 |

## Counter method and limits

The Downloads JAR predates the new structured progress format. An identical small `-javaagent` was loaded into both JVM builds to read their existing `TCPTransportProvider.getTotalBytes()` counters once per second. It performs no bytecode transformation, does not hook socket operations and does not carry transfer data. Both original JAR files remain unchanged. The daemon sampler's small CPU overhead is included in JVM CPU; it was not separately subtracted.

Inspection of the Downloads bytecode confirms that its blocking nettest workers add successful socket reads/writes to the transport counter. In the new build, the transport getter sums the workers' published counters. The Downloads path also sends its legacy benchmark header buffer, so these are **TCP data-stream bytes**, not a claim that the two wire formats have identical useful payload framing. Neither rate includes TCP/IP packet overhead. Setup cookies and handshakes occur before the measurement window. This is a memory-path comparison, not file integrity or application-level validation of a repeated payload.

External `ps` sampling records each JVM's user+system CPU every 250 ms. CPU is interpolated at the same counter timestamps as its transferred-byte delta. TiB means 2^40 bytes; Gb/s uses 10^9 bits. Combined cost sums the two endpoint costs. Kernel work charged outside the processes, background applications and physical-NIC costs are not comprehensively represented by these process CPU figures.

The previously authorized mediaanalysisd process was paused when present and resumed afterward. The runner logs host CPU every five seconds. WindowServer and desktop applications remained active; their effects, clock variation, thermal conditions and physical-core scheduling are not eliminated. All raw trials are retained. The original third P1 pair overlapped additional Java test workloads; the user confirmed running other tests and then stopping them. Those two runs (62.18 Gb/s Downloads and 92.25 Gb/s new) are excluded from the primary table and replaced with a fresh paired run. The exclusion decision was saved before the replacement ran, based on observed and confirmed interference, not on which build won. No other completed trials were excluded. Small differences and overlapping ranges should not be treated as proof of a durable optimization. The comparison runner launched no concurrent builds, profilers or Docker benchmarks; the user’s overlapping tests are identified above.

A read-only power query reported AC power, but `pmset` could not expose usable thermal/performance warning or CPU power status. No thermal cause is asserted.

Final audit: all 12 selected trials had monotonic byte/CPU samples and no counter-agent errors; sender/receiver rates differed by at most 0.11%. No additional high-CPU JVM workload was observed in their measurement windows. Both original source JAR hashes still matched their snapshots after testing. All benchmark JVMs exited and mediaanalysisd was resumed.

The first-positive-counter timestamps are sampled at one-second cadence and are saved for diagnosis; they are not precise first-packet startup latency measurements.

## Reproduce

Artifacts are under `target/mac-downloads-comparison/`: frozen JARs, `CounterAgent.java`, the built agent, `compare.py`, the reused counter/CPU helpers, all raw CSV/CPU samples, commands and logs. The runner contains the authorized mediaanalysisd pause/resume behavior; it does not pause arbitrary processes.

Keep other tests stopped. The runner records competing host load but does not automatically abort when another workload appears. From the repository root, use a fresh output directory:

```sh
python3 target/mac-downloads-comparison/compare.py --out repeat-1 --java /tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home/bin/java --warmup 10 --duration 60 --trials 3 --streams 1 4
```

If rebuilding only the read-only agent, the commands are:

```sh
"$JAVA_HOME/bin/javac" --release 8 -d target/mac-downloads-comparison/agent-classes target/mac-downloads-comparison/CounterAgent.java
"$JAVA_HOME/bin/jar" cfm target/mac-downloads-comparison/counter-agent.jar target/mac-downloads-comparison/agent-manifest.mf -C target/mac-downloads-comparison/agent-classes .
```

Replace the Java path with your native JDK 21 if needed, but use exactly the same JVM for both builds and record its version. This runner uses the frozen `downloads.jar` and `new.jar` next to it, not any subsequently rebuilt target JAR.

Example actual P1 launches (run the listener first; the script manages timing and cleanup):

```sh
# downloads receiver
/tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home/bin/java -javaagent:/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/counter-agent.jar=/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/acceptance/p1-r1-downloads/receiver.csv -Djava.io.tmpdir=/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/acceptance/p1-r1-downloads -jar /Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/downloads.jar -noupdates -p 62536 -P 1 -bs 1M -bio -sn 2 -reportDelay 1 -FDT_LISTEN 127.0.0.1 -tp 62537
# downloads sender
/tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home/bin/java -javaagent:/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/counter-agent.jar=/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/acceptance/p1-r1-downloads/sender.csv -Djava.io.tmpdir=/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/acceptance/p1-r1-downloads -jar /Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/downloads.jar -noupdates -p 62536 -P 1 -bs 1M -bio -sn 2 -reportDelay 1 -c 127.0.0.1 -nettest
# new receiver
/tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home/bin/java -javaagent:/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/counter-agent.jar=/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/acceptance/p1-r1-new/receiver.csv -Djava.io.tmpdir=/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/acceptance/p1-r1-new -jar /Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/new.jar -noupdates -p 62547 -P 1 -bs 1M -bio -sn 2 -reportDelay 1 -FDT_LISTEN 127.0.0.1 -tp 62548
# new sender
/tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home/bin/java -javaagent:/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/counter-agent.jar=/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/acceptance/p1-r1-new/sender.csv -Djava.io.tmpdir=/Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/acceptance/p1-r1-new -jar /Users/mac/Documents/ChatGPT/FDT/fdt/target/mac-downloads-comparison/new.jar -noupdates -p 62547 -P 1 -bs 1M -bio -sn 2 -reportDelay 1 -c 127.0.0.1 -nettest
```

Complete per-trial metrics and command arrays: [comparison JSON](mac-downloads-comparison.json).
