# Sender CPU and stream-count investigation — 2026-11-14

The retained change adds an explicit `-Dfdt.nettestHugePages=true` option to the existing Linux RAM-sendfile benchmark. It promotes the immutable RAM snapshot to PMD-sized huge pages during setup, then uses the existing JDK sendfile path. Network block size, payload contents, partial-write state, rate allowances and framing are unchanged. No custom native library or global kernel setting is required.

A separate direct-JNI sendfile experiment was rejected after 27 long comparison trials: removing the JDK's extra system calls did not produce a reliable CPU benefit. Its source, JAR, profiles and results remain in the artifacts; that native backend is not in the implementation.

## Repeated Docker comparison

Each value below is the mean of three unprofiled trials with 10 seconds warmup and 60 seconds measurement. Both endpoints share four Linux vCPUs, four streams, 1 MiB network blocks and default socket buffers. All tools run sequentially inside one network-isolated container. FDT uses RAM sendfile plus skip-rx-copy; iperf3 3.22 uses `-Z --skip-rx-copy`. These receivers discard payload, so this table is a link-status test.

The candidate differs in RAM backing: each 1 MiB snapshot occupies 2 MiB on this kernel, in addition to its 1 MiB direct buffer. Baseline FDT and iperf retain their ordinary small-page backing. This memory tradeoff is explicit; network block sizes remain matched.

| Load | Tool | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB |
|---|---|---:|---:|---:|---:|
| unlimited | Baseline FDT | 921.614 | 32.231 | 5.983 | 38.214 |
| unlimited | Huge-page FDT | 1068.340 | 26.430 | 6.569 | 32.998 |
| unlimited | iperf3 | 945.264 | 32.117 | 5.104 | 37.221 |
| limited | Baseline FDT | 68.720 | 61.075 | 14.318 | 75.393 |
| limited | Huge-page FDT | 68.655 | 52.281 | 14.516 | 66.797 |
| limited | iperf3 | 68.718 | 146.885 | 28.075 | 174.960 |

Against baseline FDT, mean uncapped throughput increased 15.9%, sender CPU per TiB fell 18.0%, and combined CPU fell 13.6%. Receiver CPU per TiB increased 9.8%; this is not a uniform endpoint improvement.

At the matched rate, sender CPU fell 14.4% and combined CPU fell 11.4%. Receiver CPU changed by +1.4%. The optimization is opt-in; ordinary memory and file paths retain their prior behavior.

Endpoint CPU is user+system CPU normalized to each endpoint's payload bytes. Whole-VM CPU and softirq are recorded separately in the JSON; they already include the endpoints. Guest measurements exclude macOS/hypervisor CPU. The capped comparison targets 8 GiB/s aggregate, but the tools retain different pacing and burst shapes. Do not attribute the capped FDT/iperf gap solely to copy avoidance.

## Default and real-file regressions

The following before/after checks use no huge-page or receive-discard property. Each mean includes three trials with 5 seconds warmup and 20 seconds measurement. File trials use a 4 GiB file plus a 15-byte unaligned tail on Docker's Linux filesystem, four streams, 1 MiB blocks, `nosync` and a matched 128 MiB/s aggregate limit. Every destination's exact size and SHA-256 is checked. This verifies file processing and integrity at a controlled rate; it is not a cold-storage ceiling measurement.

| Workload | Build | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB |
|---|---|---:|---:|---:|---:|
| default-P1 | baseline | 170.325 | 51.729 | 42.074 | 93.804 |
| default-P1 | candidate | 168.488 | 52.292 | 42.345 | 94.637 |
| default-P4 | baseline | 206.348 | 50.237 | 120.247 | 170.484 |
| default-P4 | candidate | 255.349 | 52.076 | 95.657 | 147.733 |
| file-buffered | baseline | 1.070 | 1503.313 | 2020.003 | 3523.316 |
| file-buffered | candidate | 1.068 | 1444.337 | 1832.881 | 3277.218 |
| file-sendfile | baseline | 1.069 | 286.311 | 2468.638 | 2754.949 |
| file-sendfile | candidate | 1.071 | 283.822 | 2581.879 | 2865.700 |

Default Linux P1 throughput differed by -1.1% and combined CPU by +0.9%. Default P4 included one 357.6 Gb/s candidate outlier, with the other candidate runs near 198–210 Gb/s; the higher candidate mean is not credited to this feature. Buffered file combined CPU averaged 7.0% lower, while file-sendfile averaged 4.0% higher. File throughput stayed within 0.2%. These short controlled-rate trials do not establish CPU equivalence or a file-path optimization.

A class-by-class comparison of the baseline and candidate JARs confirms that every file-transfer class is identical and source review confirms that the default-buffer hot loop is unchanged. Only `MemoryFileSender`, its libc mapping, and `NetTestTask` changed; `MemoryFileSender$HugeLibC` was added. The `NetTestTask` change is a startup log inside the opt-in RAM-sendfile branch. The file CPU differences therefore do not demonstrate a changed file implementation; environmental and kernel variation remain. The raw results retain every trial.


## RAM sendfile with an ordinary memory receiver

These three paired 5/20-second trials enable RAM sendfile on both builds and huge-page backing only on the candidate. The receiver reads into a reusable direct buffer; skip-rx-copy is disabled. Four streams, 1 MiB blocks, nonblocking mode and socket defaults match.

| Build | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB |
|---|---:|---:|---:|---:|
| baseline | 503.355 | 20.131 | 49.770 | 69.901 |
| candidate | 575.709 | 12.046 | 49.057 | 61.103 |

## MacBook stream scaling

Native macOS 27.0.1, Apple M5, ARM64 Microsoft JDK 21.0.12.1, default memory-to-memory reception, 1 MiB blocks, default socket buffers, no rate limit. Two sequential passes in forward/reverse stream order (1,2,4 then 4,2,1), each 5 s warmup and 20 s measurement. Native iperf3 3.22 was built from the official source and used ordinary send/receive, not its Linux-only receive-discard option.

| Streams | FDT Gb/s mean | FDT combined core-s/TiB mean | iperf Gb/s mean | iperf combined core-s/TiB mean |
|---:|---:|---:|---:|---:|
| 1 | 136.18 | 122.45 | 127.27 | 130.07 |
| 2 | 106.79 | 203.54 | 100.66 | 219.79 |
| 4 | 57.91 | 414.29 | 55.83 | 422.32 |

The user's observation is reproduced: FDT P1 was 2.35 times faster than P4. Native iperf suffered nearly the same collapse. This is evidence against an FDT-specific Java lock being the cause. It does not prove a particular macOS kernel lock: these profiles did not sample kernel CPU stacks.

Separate JFR and macOS sample diagnostics put FDT data workers in SocketDispatcher.write0/read0. Sender socket-write events lasting at least 1 ms rose from 78 at P1 to 14,578 at P4 in 20-second JFR recordings. No Java monitor-enter or thread-park events were observed for the data workers. Native-method stack samples include blocked time; they are not CPU percentages.

The collapse also reproduced on ARM64 OpenJDK 27.0.1 (128.88 versus 52.54 Gb/s at P1/P4). Smaller blocks (64/128/256 KiB) and 1 MiB socket buffers did not recover P4. Nonblocking P4 reached 63.35 Gb/s but cost 440.18 core-s/TiB, so it did not improve CPU efficiency over blocking P4. For this Mac loopback workload, use `-P 1 -bs 1M` and the default blocking mode. Do not generalize this recommendation to two physical transfer hosts or automatically override user stream counts.


### Fresh Mac default-nettest regression pairs

Three paired 5/20-second trials per stream count; no RAM sendfile, huge-page or discard property. These and the original Mac scaling runs use JDK 21 with `-XX:ActiveProcessorCount=4` for JVM sizing, without OS CPU affinity.

| Workload | Build | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB |
|---|---|---:|---:|---:|---:|
| P1 | baseline | 134.523 | 65.444 | 58.361 | 123.805 |
| P1 | candidate | 133.939 | 65.740 | 58.744 | 124.484 |
| P4 | baseline | 51.784 | 198.291 | 257.396 | 455.687 |
| P4 | candidate | 49.632 | 198.832 | 268.131 | 466.963 |

In these fresh Mac pairs, P1 mean throughput changed by -0.4% and combined CPU by +0.5%; P4 changed by -4.2% and +2.5%, respectively. The code change does not run on this default path. These results show the persistent stream-count problem and ordinary run-to-run variation; they do not establish strict performance equivalence or a default-path improvement.

### Mac user-JVM check without processor-count override

Single additional 5/20-second checks use the installed ARM JDK 27 and normal JVM processor detection, without `ActiveProcessorCount`, RAM sendfile or skip-rx-copy. These confirm stream scaling; they are not repeated acceptance trials.

| Streams | Received Gb/s | Combined core-s/TiB |
|---|---:|---:|
| 1 | 129.621 | 127.947 |
| 4 | 53.796 | 435.170 |

## Linux stream-count screens

These are exploratory single 5/20-second runs per configuration, not repeated acceptance measurements. The ordinary copy path peaked at two streams in the initial four-vCPU screen; four streams create eight data workers across the two endpoints. The Linux zero-copy paths scale differently from native Mac loopback. Do not automatically override user-selected stream counts.

| Mode | Streams | Received Gb/s | Combined core-s/TiB |
|---|---:|---:|---:|
| copy-bio | 1 | 173.860 | 92.175 |
| copy-bio | 2 | 277.514 | 114.726 |
| copy-bio | 4 | 210.344 | 167.197 |
| both-nbio | 1 | 157.818 | 81.097 |
| both-nbio | 2 | 310.157 | 77.379 |
| both-nbio | 4 | 913.336 | 38.492 |
| iperf-both | 1 | 170.148 | 68.597 |
| iperf-both | 2 | 254.349 | 96.504 |
| iperf-both | 4 | 943.810 | 37.278 |
| Huge-page FDT + discard | 1 | 197.723 | 65.746 |
| Huge-page FDT + discard | 2 | 398.864 | 60.489 |
| Huge-page FDT + discard | 4 | 1079.481 | 32.501 |

## Profiling, implementation and limits

Separate Linux profiles use perf cpu-clock sampling at 499 Hz for 20 seconds after 15 seconds warmup, followed by a five-second syscall-count trace. The profiles and maps are under `target/stream-scaling-cpu/huge-profile-*`. Profile percentages are sample shares within a process, not CPU cores; strace elapsed time is not CPU utilization.

In the confirming profile, `filemap_get_entry` accounted for 11.14% of baseline sender samples and `shmem_get_folio_gfp` for 3.75%; both fell below the report's 0.5% threshold with huge-page backing. `splice_folio_into_pipe` fell from 3.87% to 1.77%. These are relative sample shares, corroborated by the separately measured CPU reduction. Receiver samples remained dominated by packet release and memory accounting.

The original sender's hot kernel work included RAM-file page lookup, splicing and TCP processing. The huge-page option changes backing pages during setup only. It reserves its own address range before placing an aligned shared mapping, calls `MADV_COLLAPSE`, unmaps before sealing, and never transmits the padding. Explicit failures propagate. The extra native mappings are loaded only when the option is requested.

[`MADV_COLLAPSE`](https://man7.org/linux/man-pages/man2/madvise.2.html) is process-local and can work even when automatic THP is disabled. No sysfs settings were changed. The [kernel can split huge pages under memory pressure](https://www.kernel.org/doc/html/latest/admin-guide/mm/transhuge.html), so a successful setup does not guarantee permanent huge-page backing. The tested environment is Linux 7.0.14/AArch64 with JDK 21 inside Docker Desktop on an Apple M5 MacBook. Physical 400G NICs, remote-host TCP, RDMA, NUMA placement and storage ceilings are not established by these loopback measurements.

The rejected JNI prototype eliminated per-send `fstat` and failing `copy_file_range` calls, but six uncapped trials per tool averaged 905.814 Gb/s and 38.953 combined core-s/TiB for baseline versus 901.221 and 39.182 for JNI. Sender cost was 32.908 versus 32.899, effectively unchanged. At the matched rate, JNI averaged 76.569 versus 73.743 combined core-s/TiB. It was removed rather than retaining complexity without a measured benefit. The earlier JNA screen also failed to establish a benefit.

The authorized mediaanalysisd process was suspended when present and resumed after each owning wrapper. Host load was sampled every five seconds. Other desktop activity, physical-core scheduling and clock variation remain; no completed slow trials were discarded. A read-only `pmset -g therm` query did not expose usable thermal/CPU-limit data. Both tool order and endpoint CPU costs are retained in the raw results. The idle regression coordinator waited while the comparison ran; no builds, profilers or other transfer workloads overlapped performance measurements.

## Validation

- linux: 34 passed, 2 skipped, 0 failures, 0 errors.
- mac: 20 passed, 10 skipped, 0 failures, 0 errors.
- huge-unit: 5 passed, 0 skipped, 0 failures, 0 errors.

The huge-page progress/cancellation test first failed on the old sender and then passed. Snapshot tests cover exact randomized contents and offsets, short/zero writes, closed sockets, descriptor cleanup and release of temporary writable mappings. Standard file-copy and nettest lifecycle tests also passed. Skipped platform/opt-in tests are not counted as passed.

## Commands

Run from the repository root. Use a fresh output directory for each repetition. The exact command arrays for every trial are in the accompanying [JSON](stream-scaling-cpu.json) and raw artifact directories.

```sh
# Native Mac default-nettest check (repeat with --streams 4).
python3 tools/nettest-loopback.py --jar target/fdt.jar \
  --java /tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home/bin/java \
  --out /tmp/fdt-mac-repeat-p1 --streams 1 --block 1M --mode bio \
  --warmup 5 --duration 20

# Reproduce the full Linux comparison using the archived baseline and candidate.
docker run --rm --network none --cpuset-cpus=0-3 \
  --tmpfs /tmp:rw,nosuid,size=256m -e TMPDIR=/tmp \
  -v "$PWD/tools:/tools:ro" -v "$PWD/target/stream-scaling-cpu:/work" \
  --entrypoint python3 fdt-iperf-3.22 /tools/zero-copy-comparison.py \
  --jar /work/candidate.jar --baseline-jar /work/baseline.jar \
  --out /work/repeat-huge --streams 4 --block-bytes 1048576 --mode nbio \
  --warmup 10 --duration 60 --trials 3 \
  --candidate-jvm-arg=-Dfdt.nettestHugePages=true
```

The existing image recipe is `tools/iperf-skip-rx-copy.Dockerfile`, built on `tools/nettest-zero-copy.Dockerfile`. This experiment does not require the rejected JNI helper image. The new runner options are `--streams`, `--block-bytes`, `--mode`, and repeatable `--candidate-jvm-arg`; only the latter is cleared for baseline FDT. The new FDT JVM property is `-Dfdt.nettestHugePages=true`, used with `-Dfdt.nettestMemorySendfile=true`. It is off by default and has no effect on ordinary file transfers.

The Linux Maven build used `package -Dfdt.test.hugePages=true -Dfdt.nettestHugePages=true`; the separate snapshot check used `-Dtest=MemoryFileSenderTest -Dfdt.nettestHugePages=true test`. Both used offline Maven with the prepared dependency cache. Native Mac used `package` without Linux-only properties. The exact build wrappers are archived as `run-tests.sh`, `run-huge-unit.sh` and `run-mac-tests.sh` with their logs and Surefire XML.

For the regular-file regressions, the archived `regressions.py` creates a 4 GiB patterned source plus the tail on `/data`, then invokes:

```sh
python3 /work/file-transfer-benchmark.py --jar /work/candidate.jar --out /work/regressions/file-sendfile-3-candidate --source /data/source.bin --destination /data/file-sendfile-3-candidate --streams 4 --mode bio --block 1M --limit 128M --warmup 5 --duration 20 --jvm-arg=-XX:ActiveProcessorCount=4 --sendfile
```

Omit `--sendfile` for the buffered variant and use a fresh output/destination for each run. Full profile commands and JVM arguments are archived in `huge-profile.py` and `mac-profile.py`; profile runs are separate from the timing trials.

Actual commands from the first full candidate and iperf trial:

```sh
# fdt receiver
/opt/java/openjdk/bin/java -XX:ActiveProcessorCount=4 --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestMemorySendfile=true -Dfdt.nettestSkipRxCopy=true -Dfdt.nettestHugePages=true -Djava.io.tmpdir=/work/huge-acceptance/unlimited-1-fdt -jar /work/candidate.jar -noupdates -p 42115 -P 4 -bs 1048576 -sn 2 -reportDelay 1 -nbio -coordinatorOutput -sessionDirectory /work/huge-acceptance/unlimited-1-fdt/receiver.sessions -FDT_LISTEN 127.0.0.1
# fdt sender
/opt/java/openjdk/bin/java -XX:ActiveProcessorCount=4 --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestMemorySendfile=true -Dfdt.nettestSkipRxCopy=true -Dfdt.nettestHugePages=true -Djava.io.tmpdir=/work/huge-acceptance/unlimited-1-fdt -jar /work/candidate.jar -noupdates -p 42115 -P 4 -bs 1048576 -sn 2 -reportDelay 1 -nbio -coordinatorOutput -sessionDirectory /work/huge-acceptance/unlimited-1-fdt/sender.sessions -c 127.0.0.1 -nettest -transport tcp -genb
# iperf receiver
iperf3 -s -1 -B 127.0.0.1 -p 47755 --json-stream --forceflush
# iperf sender
iperf3 -c 127.0.0.1 -p 47755 -P 4 -l 1048576 -O 10 -t 62 -i 1 -Z --skip-rx-copy --json-stream --forceflush
```
