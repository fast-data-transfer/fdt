# Combined sendfile and receive-discard comparison — 2026-11-14

Follow-up: [CPU profiles, receiver change and 27-run comparison](zero-copy-hotspots.md), including host-load monitoring and exchanged FDT run positions.

Latest investigation: [sender page backing and Mac stream scaling](stream-scaling-cpu.md), including ordinary-memory and real-file regression checks.

This compares FDT's Linux RAM-sendfile sender plus kernel-discard receiver with
iperf3 3.22 using both `-Z` and `--skip-rx-copy`. Both receivers discard payload;
this is a link-status benchmark, not application-memory delivery or a file copy.

## Clean rerun results

All twelve trials below ran after the user confirmed that the interfering FDT
workload had stopped. Each column is an independent median of three trials.
Lower core-seconds per TiB means better CPU efficiency.

| Load | Tool (both options enabled) | Received Gb/s | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB | Whole-VM core-s/TiB | Whole-VM active cores |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 8 GiB/s target | FDT | 68.739 | 51.306 | 13.339 | 64.645 | 65.764 | 0.514 |
| 8 GiB/s target | iperf3 3.22 | 68.718 | 150.681 | 27.260 | 177.941 | 178.021 | 1.391 |
| Uncapped | FDT | 860.517 | 33.876 | 6.969 | 40.845 | 40.841 | 3.995 |
| Uncapped | iperf3 3.22 | 980.333 | 30.960 | 4.924 | 35.885 | 35.896 | 4.001 |

At the matched rate, FDT used **63.7% less combined endpoint CPU per TiB**.
Whole-VM CPU corroborated the reduction (about 0.51 versus 1.39 active cores).
This comparison includes the different default pacing costs and burst patterns;
it does not prove that FDT's unthrottled send/receive implementation is cheaper.

With limits removed, iperf delivered **13.9% more throughput** at essentially
the same four active CPU cores. FDT used **13.8% more combined CPU per TiB**.
Thus iperf won the uncapped comparison, while FDT won the default-pacing
matched-rate CPU comparison. Neither result measures a physical 400G link.

Uncapped rates declined across the series for both tools. FDT ranged from
804.9 to 899.3 Gb/s and iperf from 920.7 to 1001.4 Gb/s; the cause of that drift
was not measured. Iperf was faster in every corresponding trial pair (about
11–14%), including the pair with reversed execution order. No slower trials
were dropped. Treat these as results in this VM, not universal speed limits.

### Individual trials

| Load | Trial | Tool | Received Gb/s | Combined core-s/TiB |
| --- | ---: | --- | ---: | ---: |
| limited | 1 | fdt | 68.739 | 61.753 |
| limited | 1 | iperf | 68.718 | 174.882 |
| limited | 2 | fdt | 68.717 | 64.645 |
| limited | 2 | iperf | 68.717 | 177.941 |
| limited | 3 | fdt | 68.753 | 71.610 |
| limited | 3 | iperf | 68.718 | 188.762 |
| unlimited | 1 | fdt | 899.309 | 39.071 |
| unlimited | 1 | iperf | 1001.350 | 35.132 |
| unlimited | 2 | fdt | 860.517 | 40.845 |
| unlimited | 2 | iperf | 980.333 | 35.885 |
| unlimited | 3 | fdt | 804.901 | 43.661 |
| unlimited | 3 | iperf | 920.649 | 38.212 |

The [machine-readable results](zero-copy-comparison.json) include every clean
trial's commands, byte counts, CPU costs and configuration, plus the exclusion
of the interrupted preliminary run.

## Method

- Docker Desktop on Apple Silicon, Linux 7.0.14-linuxkit AArch64,
  Temurin OpenJDK 21.0.13+9, iperf3 3.22.
- One isolated container, `--network none`, IPv4 loopback. Both endpoints share
  CPUs 0–3 (`--cpuset-cpus=0-3`), with no CPU quota. FDT also uses
  `-XX:ActiveProcessorCount=4`, which controls JVM sizing, not CPU affinity.
- Four TCP streams, 1 MiB randomized payload buffers, default socket buffers.
  FDT uses nonblocking TCP and explicitly enables both properties.
- `/tmp` is a 256 MiB tmpfs and `TMPDIR=/tmp`, so iperf's temporary sendfile
  buffers are RAM-backed. FDT uses sealed anonymous memfds. Payload creation
  occurs before the measurement window.
- Three fresh-process trials per tool per load, sequentially, alternating order:
  FDT/iperf, iperf/FDT, FDT/iperf. No builds, profilers or other benchmarks overlap.
- First compare the same target rate: FDT `-limit 8G` = 8 GiB/s aggregate;
  iperf `-b 17179869184` bits/s **per stream**, or 68.719476736 Gb/s aggregate.
  Then repeat with no rate limit for throughput at full CPU load.
- Each trial configures ten seconds of warmup and a nominal sixty-second CPU
  window. FDT uses its existing payload progress samples, giving approximately
  59.5–60 seconds between sampled boundaries. For iperf, cumulative interval
  bytes are reconstructed separately from each endpoint's JSON stream; the
  first post-omit interval boundary starts sixty further intervals. Thus iperf
  has about eleven seconds of effective warmup. Its `-t 62` includes guard time
  after the measured window, not 62 seconds in the reported CPU result.
- Endpoint CPU is user+system time from `/proc/PID/stat` for **both tools**,
  sampled every 250 ms and interpolated to each endpoint's byte boundaries.
  iperf interval timestamps are observed when its flushed JSON lines arrive;
  FDT timestamps come from its progress records. Small reporting delays remain.
  iperf's native CPU totals are retained as a cross-check, not used in the main
  comparison. Whole-VM CPU and softirq time come from `/proc/stat`; they include
  other Linux work but exclude macOS/hypervisor overhead.
- CPU cost is core-seconds per TiB (2^40 bytes); throughput is decimal Gb/s.
  Combined cost sums separately measured sender and receiver costs. Whole-VM
  CPU already includes endpoint CPU; do not add them.

The two programs retain their own default pacing implementations and internal
threading/reporting. FDT's configured default `-limitDelay` is 300 ms; iperf
3.22 checks rate after individual sends and sleeps when ahead of its target.
These tests do not match the short-term burst shape. Matching a target rate does not make these implementations
identical. Unlimited results therefore accompany rate-limited CPU comparisons.
Loopback does not exercise a physical NIC, switch, PCIe path or remote host.

## Excluded preliminary run

The user reported running another FDT workload during the initial comparison.
That entire run was stopped and marked invalid, including all completed trials;
none of its measurements are included in the results. After the user confirmed
that the other jobs were stopped, all twelve trials were restarted in a fresh
`clean-rerun/` output directory. Smoke tests are also excluded from acceptance.

## Reproduction

Build `tools/nettest-zero-copy.Dockerfile` as `fdt-zero-copy`, then extend it with
`tools/iperf-skip-rx-copy.Dockerfile` as `fdt-iperf-3.22` (see the
[sender guide](sender-zero-copy.md)). From the FDT checkout:

```sh
mkdir -p target/both-zero-copy
cp target/fdt.jar target/both-zero-copy/fdt.jar
docker run --rm --network none --cpuset-cpus=0-3 \
  --tmpfs /tmp:rw,nosuid,size=256m -e TMPDIR=/tmp \
  -v "$PWD/tools:/tools:ro" -v "$PWD/target/both-zero-copy:/work" \
  --entrypoint python3 fdt-iperf-3.22 \
  /tools/zero-copy-comparison.py --jar /work/fdt.jar \
  --out /work/acceptance --warmup 10 --duration 60 --trials 3
```

The output directory must not exist. The harness records commands, versions,
CPU samples and payload counters. FDT startup logs must confirm both RAM
sendfile and kernel-discard operation. iperf must return successful endpoint
results and enough post-warmup intervals; insufficient samples fail the run.

The measured FDT JAR SHA-256 is
`2de2c70530e8b81fdf27f34c413ee2585713b10e34491fb9cc020eead00a552c`.
The Docker image ID is
`sha256:729a076f23f455daa64b4df899053c3ed200fe4e99cc3d1e8248de3c3a150365`.
This is the current workspace JAR, not the older JAR from the previous reports.

References: [iperf options](https://software.es.net/iperf/invoking.html),
[iperf 3.22 RAM-buffer setup and option negotiation](https://github.com/esnet/iperf/blob/3.22/src/iperf_api.c).

## Verification and retained artifacts

- All twelve clean trials completed successfully. Sender and receiver throughput
  agreed within 2%, CPU/byte counts were positive, and sampled windows covered
  59–61 seconds.
- FDT logs confirmed both RAM sendfile and kernel-discard mode in every trial.
- Every iperf interval's aggregate bytes matched the sum of its four streams;
  the selected interval bytes exactly matched the reported CPU-window bytes.
- External process CPU was cross-checked against iperf's own endpoint totals.
  Raw native totals are retained; the main tables use `/proc` for both tools.
- The harness smoke test exposed a server-cleanup reporting issue. Switching
  iperf to its normal one-off server lifecycle fixed it before the twelve-trial
  acceptance series. Smoke tests and the user-interfered series are excluded.
- Python compilation and `git diff --check` passed. No FDT production code was
  changed or rebuilt for this comparison.

Local artifacts are under `target/both-zero-copy/`: the pinned measured JAR,
benchmark scripts and hashes, actual Docker host configuration, clean endpoint
logs/JSON, CPU samples, native-CPU cross-checks, and the explicitly invalidated
preliminary run. There are no large disk-payload fixtures; the container was
removed automatically after completion.
