# Zero-copy CPU profile and controlled rerun — 2026-11-14

Follow-up: [sender page backing, Mac stream scaling, and regression comparisons](stream-scaling-cpu.md).

This follows [the previous combined zero-copy comparison](zero-copy-comparison.md). The original JAR was preserved and rerun alongside the revised JAR and iperf. All acceptance runs were unprofiled and sequential.

The retained receiver change averaged **4.0% more uncapped throughput and 4.2% less combined CPU per TiB** than the original JAR; receiver CPU per TiB fell **7.8%**. Revised FDT still averaged **5.2% more CPU per TiB than iperf**. The combined CPU reduction was 6.9% in the first pass and 1.4% with FDT run positions exchanged; five of six original/revised pairs favored the revision. The wide overlapping ranges and remaining host activity make the size of the gain provisional. At the matched rate, the 0.3% change is within the observed variation.

Both benchmark containers were removed, and media analysis was resumed and verified in a non-stopped state after the final pass.

## Results

Arithmetic means of six uncapped trials and three limited trials per tool. The second uncapped pass swaps the original and revised FDT positions to check the observed time trend. CPU is sender plus receiver process CPU, including their user and kernel time, normalized to payload TiB. Whole-VM CPU also includes kernel/softirq work outside those processes.

| Load | Build/tool | Received Gb/s (mean; range) | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB | Whole-VM core-s/TiB |
|---|---|---:|---:|---:|---:|---:|
| unlimited | Original FDT | 849.165; 722.520–969.263 | 34.666 | 7.139 | 41.805 | 41.821 |
| unlimited | Revised FDT | 883.230; 782.531–978.979 | 33.479 | 6.583 | 40.061 | 40.076 |
| unlimited | iperf 3.22 | 926.465; 858.400–995.229 | 32.849 | 5.229 | 38.078 | 38.103 |
| limited | Original FDT | 68.693; 68.670–68.722 | 60.250 | 13.921 | 74.171 | 75.192 |
| limited | Revised FDT | 68.788; 68.715–68.875 | 60.096 | 13.841 | 73.937 | 74.840 |
| limited | iperf 3.22 | 68.719; 68.718–68.719 | 151.194 | 32.859 | 184.053 | 194.654 |

### Every uncapped trial

| Trial | Tool | Received Gb/s | Combined core-s/TiB |
|---|---|---:|---:|
| 1 | baseline | 969.263 | 36.270 |
| 1 | fdt | 978.979 | 35.930 |
| 1 | iperf | 995.229 | 35.349 |
| 2 | baseline | 831.907 | 42.262 |
| 2 | fdt | 942.975 | 37.306 |
| 2 | iperf | 886.842 | 39.661 |
| 3 | baseline | 722.520 | 48.316 |
| 3 | fdt | 782.531 | 44.887 |
| 3 | iperf | 858.400 | 40.975 |
| 4 | baseline | 966.457 | 36.381 |
| 4 | fdt | 911.344 | 38.551 |
| 4 | iperf | 986.753 | 35.648 |
| 5 | baseline | 828.070 | 42.392 |
| 5 | fdt | 876.959 | 40.113 |
| 5 | iperf | 925.465 | 38.010 |
| 6 | baseline | 776.771 | 45.210 |
| 6 | fdt | 806.592 | 43.582 |
| 6 | iperf | 906.101 | 38.825 |

## Findings and changes

CPU sampling showed that both tools spend most of their time in kernel page lookup/splicing, TCP packet release and memory-cgroup accounting. In the original FDT sender, `filemap_get_entry` accounted for 10.78% of samples. On its receiver, `skb_release_data`, `refill_stock` and `page_counter_cancel` accounted for 13.94%, 10.24% and 7.05%. These are sample shares within each profiled process, not percentages of a CPU core.

The JDK RAM-sendfile path made one `fstat` and one failing `copy_file_range` attempt per `sendfile`: 109,577, 109,575 and 109,573 calls respectively in the baseline trace. A direct JNA sendfile prototype removed the general JDK transfer path and was evaluated in exploratory CPU/throughput screens. With the same native-poll receiver, the existing sender achieved 1040.11/970.81 Gb/s versus 995.53/881.64 for the prototype in forward/reverse test order. The prototype was reverted because a reliable benefit was not established. These exploratory screens predate discovery of the host interference and cannot establish a sender regression. The JDK probes remain; fewer calls alone did not justify retaining extra native code.

The retained change updates `NetTestTask` to use the Linux kernel sink’s existing bounded native poll instead of opening and permanently registering a Java selector. The baseline had 106,222 `epoll_pwait` calls in the five-second trace; the candidate had 4, with 106,744 `ppoll` calls. Nonblocking receive, a 100 ms maximum idle wait, exact byte accounting, rate limits and socket ownership remain intact. Ordinary memory receivers and real file transfers use their existing paths. No new FDT parameter was added.

This is still the explicit RAM-sendfile plus **discard-receive** benchmark. It does not establish an improvement in real file copies or default memory-to-memory reception. Iperf uses `sendfile` and `MSG_TRUNC` for the corresponding options; see [iperf 3.22 TCP implementation](https://github.com/esnet/iperf/blob/3.22/src/iperf_tcp.c).

## Method and limits

- Same image, four allowed Linux vCPUs (`0-3`), four streams, 1 MiB blocks, loopback inside one network-isolated container, and OS socket-buffer defaults.
- Ten-second warmup and sixty-second measurement. Iperf runs two extra guard seconds so external CPU samples bracket the selected measurement window.
- Unlimited first, then 8 GiB/s aggregate. Trial orders rotate original/revised/iperf, revised/iperf/original, iperf/original/revised. After the limited trials, a second uncapped pass exchanges original and revised FDT positions while iperf keeps its positions. All completed runs are included.
- CPU is sampled externally from `/proc/PID/stat`; whole-VM active CPU and softirq come from `/proc/stat`. These are Linux guest CPU seconds; macOS hypervisor/background CPU is logged separately. Each endpoint uses its own byte-delta measurement window. Combined values sum endpoint-normalized CPU costs.
- FDT’s `-limit 8G` and iperf’s per-stream `-b 17179869184` match average rate, not burst shape. Their pacing implementations differ.
- An initial acceptance series was stopped and excluded after macOS mediaanalysisd was observed using 156–214% CPU. With explicit user approval, that process was suspended throughout this rerun and resumed afterward. Host load was sampled every five seconds; control events and samples are archived. The excluded series is under host-interference.
- Brief Chrome/Codex UI, backupd and mobileassetd CPU spikes remained on the shared desktop. They are logged and included in the results. Suspending mediaanalysisd did not eliminate the time trend; CPU frequency and physical-core placement were not measured. Treat small end-to-end differences cautiously.
- Docker runs on macOS/AArch64. Linux vCPU affinity does not pin physical macOS cores or fix their clock frequency. Reported rates varied across trials; loopback results do not demonstrate physical 400G NIC, RDMA or disk performance.
- Profiling was separate: perf cpu-clock at 499 Hz for 20 seconds after 15 seconds warmup, then a five-second strace count sample. Strace wall-time percentages include blocked waits and are not CPU utilization.

## Commands to reproduce

The exact executed commands and all endpoint command arrays are retained under `target/zero-copy-hotspots/`. From this checkout, repeat the full comparison into a **new** output directory:

```sh
docker run --rm --network none --cpuset-cpus=0-3 \
  --tmpfs /tmp:rw,nosuid,size=256m -e TMPDIR=/tmp \
  -v "$PWD/tools:/tools:ro" -v "$PWD/target/zero-copy-hotspots:/work" \
  --entrypoint python3 fdt-iperf-3.22 /tools/zero-copy-comparison.py \
  --jar /work/file-candidate.jar --baseline-jar /work/baseline.jar \
  --out /work/repeat-1 --warmup 10 --duration 60 --trials 3
```

Then repeat the uncapped pass with original/revised FDT positions exchanged:

```sh
docker run --rm --network none --cpuset-cpus=0-3 \
  --tmpfs /tmp:rw,nosuid,size=256m -e TMPDIR=/tmp \
  -v "$PWD/tools:/tools:ro" -v "$PWD/target/zero-copy-hotspots:/work" \
  --entrypoint python3 fdt-iperf-3.22 /tools/zero-copy-comparison.py \
  --jar /work/file-candidate.jar --baseline-jar /work/baseline.jar \
  --out /work/repeat-2 --warmup 10 --duration 60 --trials 3 \
  --load unlimited --swap-fdt-order
```

Actual endpoint commands from the first revised uncapped trial (inside Docker):

```sh
# FDT receiver
/opt/java/openjdk/bin/java -XX:ActiveProcessorCount=4 --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestMemorySendfile=true -Dfdt.nettestSkipRxCopy=true -Djava.io.tmpdir=/work/acceptance/unlimited-1-fdt -jar /work/file-candidate.jar -noupdates -p 43537 -P 4 -bs 1M -sn 2 -reportDelay 1 -nbio -coordinatorOutput -sessionDirectory /work/acceptance/unlimited-1-fdt/receiver.sessions -FDT_LISTEN 127.0.0.1
# FDT sender
/opt/java/openjdk/bin/java -XX:ActiveProcessorCount=4 --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestMemorySendfile=true -Dfdt.nettestSkipRxCopy=true -Djava.io.tmpdir=/work/acceptance/unlimited-1-fdt -jar /work/file-candidate.jar -noupdates -p 43537 -P 4 -bs 1M -sn 2 -reportDelay 1 -nbio -coordinatorOutput -sessionDirectory /work/acceptance/unlimited-1-fdt/sender.sessions -c 127.0.0.1 -nettest -transport tcp -genb
# iperf receiver
iperf3 -s -1 -B 127.0.0.1 -p 50745 --json-stream --forceflush
# iperf sender
iperf3 -c 127.0.0.1 -p 50745 -P 4 -l 1048576 -O 10 -t 62 -i 1 -Z --skip-rx-copy --json-stream --forceflush
```

For the limited trials the FDT sender adds `-limit 8G`; iperf adds `-b 17179869184` (per stream). The harness supplies timed shutdown, CPU sampling and measurement-window selection; manual endpoint commands alone do not reproduce that accounting.

Validation commands:

```sh
JAVA_HOME=/tmp/fdt-cpu-tuning/jdk-21.0.12.1+1/Contents/Home mvn -o -q verify
# In the Linux build container, with its extracted source and offline Maven cache:
/inputs/maven/bin/mvn -o -B -Dmaven.repo.local=/tmp/m2/repository \
  -Daether.syncContext.named.factory=noop verify -Dfdt.test.skipRxCopy=true \
  -DargLine=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED
```

## Verification and artifacts

- macOS Maven verify: 20 passed, 9 skipped, no failures/errors. Linux Maven verify: 33 passed, 2 skipped, no failures/errors.
- Added combined RAM-sendfile/discard lifecycle coverage, nonblocking snapshot-content/offset coverage, and empty-write/socket-close accounting coverage. Existing tests cover ordinary file copy, backpressure, partial writes, rate limiting, EOF and descriptor release.
- All twenty-seven accepted trials passed positive byte/CPU counts, complete measurement windows and endpoint-throughput consistency. Iperf aggregate interval counts are checked against stream sums and selected window bytes. The native mode startup messages are checked for every FDT trial.
- `python3 -m py_compile tools/zero-copy-comparison.py` and `git diff --check` passed.

The machine-readable results are in [zero-copy-hotspots.json](zero-copy-hotspots.json). Raw profiles, source snapshots, rejected candidates, test reports, exact command arrays, CPU samples, logs and pinned JARs are retained in `target/zero-copy-hotspots/`.

JAR/image identities:

- Original JAR: `2de2c70530e8b81fdf27f34c413ee2585713b10e34491fb9cc020eead00a552c`.
- Revised measured JAR: `0dffb9d89274391d1b06fef66f97d3aa386a62359536d6e2078f0a5987026d52`.
- Docker image: `sha256:729a076f23f455daa64b4df899053c3ed200fe4e99cc3d1e8248de3c3a150365`.
