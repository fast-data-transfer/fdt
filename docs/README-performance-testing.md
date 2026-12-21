# FDT performance testing: macOS and separate Linux hosts

This is the operator guide for the FDT build in this checkout. Run ordinary memory nettest first, then RAM sendfile, then optional receive-copy skipping, and finally real files. The [measured results](stream-scaling-cpu.md) and [raw command/result JSON](stream-scaling-cpu.json) describe the November 14–15, 2026 investigation.

The separate [native Mac comparison against Downloads/fdt.jar](mac-downloads-comparison.md) records the actual old/current JAR results and the legacy-counter measurement method.

The commands below are reproduction instructions. They have not been run on your external Linux hosts. Local tests cannot establish your NIC, WAN or storage ceiling.

Quick navigation: [installation/build](#2-install-tools-and-prepare-the-jar) · [Mac tests](#3-mac-loopback-automated-timed-fdt-tests) · [Linux deployment/ports](#4-deploy-to-two-external-linux-hosts) · [mode selection](#5-choose-a-nettest-mode-on-both-hosts) · [two-host FDT commands](#6-start-a-timed-two-host-fdt-nettest) · [iperf](#7-iperf-between-the-same-linux-hosts) · [NUMA/sockets](#8-numa-nic-and-socket-configuration-on-linux) · [CPU/profiling](#9-cpu-accounting-and-separate-profiling) · [files/direct I/O](#10-real-file-transfers-and-direct-io) · [Docker](#11-optional-exact-docker-rerun-on-the-mac) · [parameters](#12-parameter-reference-and-results-checklist).

For direct Java launches without the measurement helper, use the [A/B one-line case reference](README-launch-examples.md). It gives a complete receiver and sender command for each mode, followed by useful combinations and an explanation of the optional Python harness.

## 1. Choose the test

| Test | macOS native | Linux native | What reaches the receiver |
|---|---|---|---|
| Default `-nettest` | Yes | Yes | Reusable Java direct buffer |
| RAM sendfile | No | Yes | Ordinary buffer unless skip-rx-copy is enabled |
| RAM sendfile with huge pages | No | 64-bit Linux with working `MADV_COLLAPSE`, normally kernel 6.1+ | Same as RAM sendfile |
| `fdt.nettestSkipRxCopy` | No | 64-bit Linux/OpenJDK | Counted and discarded in the TCP stack |
| Regular buffered files / `-sendfile` | Yes; native sendfile availability varies | Yes | Destination file, checked separately |
| `-diskIO direct` | No | JDK 21+, supported filesystem/alignment | Destination file |

**Start with JDK 21 on both endpoints.** Use a JVM matching the machine architecture: ARM64 on Apple Silicon, AArch64 or x86-64 as appropriate on Linux. Use the same JAR on both peers and record its SHA-256. JVM properties (`-D...`) go **before** `-jar`; FDT options go **after** the JAR.

For Mac loopback, the tested efficient starting point is `-P 1 -bs 1M -bio`. For the Linux RAM-sendfile experiment, start with `-P 4 -bs 1M -nbio`, then sweep stream counts. Neither is a universal setting for a physical 400G link.

This build also coordinates blocking multi-stream Mac loopback nettest writes automatically: all requested TCP streams remain active, with fair turns for socket writes to reduce kernel contention. This applies to loopback addresses such as `127.0.0.1` and `::1`. The [Mac nettest CPU investigation](mac-nettest-single-stream.md) records the repeated P1/P4 comparison and scope. To reproduce the previous concurrent-write behavior, add `-Dfdt.nettestConcurrentWrites=true` **before `-jar` on the sender**; in a pull test, that is the listening host. Use this as a diagnostic comparison, not as a general tuning recommendation.

Use Bash for the commands containing arrays or functions. On macOS, enter `bash` first if your interactive shell is zsh. Keep the same shell open so variables and functions persist. Replace example addresses and paths before running network commands.

## 2. Install tools and prepare the JAR

### Native Mac

With [Homebrew](https://brew.sh/) already installed:

```bash
brew install openjdk@21 maven python iperf3
export JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
java -version
uname -m
java -XshowSettings:properties -version 2>&1 | grep 'os.arch'
python3 --version
iperf3 --version
```

This follows the [Homebrew JDK 21 package layout](https://formulae.brew.sh/formula/openjdk@21). A global JDK symlink is not needed when `JAVA_HOME` is explicit. Homebrew's iperf version can change; use the pinned source build below for an exact 3.22 comparison.

### Native Linux: Ubuntu 24.04 or newer

Run on **both** test hosts. Other distributions need equivalent packages.

```bash
sudo apt-get update
sudo apt-get install -y openjdk-21-jdk python3 maven iperf3 \
  build-essential curl ca-certificates numactl ethtool iproute2 \
  sysstat fio pciutils
export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
export PATH="$JAVA_HOME/bin:$PATH"
java -version
uname -a
python3 --version
numactl --hardware
```

Check `java -version`: if another installed JDK is selected, set `JAVA_HOME` to the actual JDK 21 directory and update `PATH`. Maven is required only on a build machine; the test hosts can use a copied assembled JAR.

### Build this modified checkout once

On the Mac workspace, the repository root is `/Users/mac/Documents/ChatGPT/FDT/fdt`. Elsewhere use the directory containing `pom.xml`, `lib/`, `src/` and `tools/`. A public release JAR does not necessarily contain these changes.

```bash
cd /Users/mac/Documents/ChatGPT/FDT/fdt  # Replace on another machine.
# Once per new Maven repository: install the bundled legacy dependencies.
bash -e ./add-lib-to-local-maven.sh
mvn -B package
java -jar target/fdt.jar -version
```

Use `mvn package`, without `clean`, to preserve benchmark artifacts already under `target/`. The first build needs access to Maven repositories. Missing legacy artifacts usually mean the install script was skipped or `lib/` was not copied.

Record the binary identity:

```bash
# Mac:
shasum -a 256 target/fdt.jar
# Linux:
sha256sum target/fdt.jar
```

To test before/after, preserve two different JARs. The original investigation's exact pair is locally available as `target/stream-scaling-cpu/baseline.jar` and `candidate.jar`; these ignored artifacts are not guaranteed to exist in another checkout. Do not call a newly rebuilt copy of the same source a baseline.

### Pin iperf3 3.22 when reproducing the comparison

Run on each host. On the Mac, install Xcode command-line tools with `xcode-select --install` if `cc`/`make` are missing. This installs into your home directory, without replacing the system iperf.

```bash
FDT_IPERF_BUILD=$(mktemp -d)
FDT_IPERF_PREFIX="$HOME/.local/iperf-3.22"
curl -fL https://downloads.es.net/pub/iperf/iperf-3.22.tar.gz \
  -o "$FDT_IPERF_BUILD/iperf.tar.gz"
tar -xf "$FDT_IPERF_BUILD/iperf.tar.gz" -C "$FDT_IPERF_BUILD"
(
  cd "$FDT_IPERF_BUILD/iperf-3.22"
  ./configure --prefix="$FDT_IPERF_PREFIX" --without-openssl
  make -j4
  make install
)
export PATH="$FDT_IPERF_PREFIX/bin:$PATH"
iperf3 --version
# On Linux, confirm that this build exposes the comparison option:
iperf3 --help | grep -- --skip-rx-copy
```

Use `-Z --skip-rx-copy` together only for the Linux discard-receiver comparison. Use plain iperf for comparison with default FDT. The [iperf manual](https://software.es.net/iperf/invoking.html) documents these modes and the per-stream bitrate setting.

## 3. Mac loopback: automated, timed FDT tests

Keep the Mac connected to AC power throughout a comparison. Prevent idle sleep by prefixing each timed runner with `caffeinate -i -s`, for example `caffeinate -i -s python3 tools/nettest-loopback.py ...`. The sleep assertions end when the runner exits; no permanent power setting changes. A host sleep or power-source transition makes before/after measurements less comparable, so retain and label those results and repeat the affected comparison.

These tests start two JVMs on the Mac and stop both automatically. They do not use the physical NIC. Run from the repository root. Every `--out` directory must be new.

```bash
RESULTS="$PWD/results/mac-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$RESULTS"
for trial in 1 2 3; do
  for streams in 1 2 4; do
    python3 tools/nettest-loopback.py --java "$JAVA_HOME/bin/java" \
      --jar target/fdt.jar --out "$RESULTS/default-p${streams}-r${trial}" \
      --streams "$streams" --block 1M --mode bio \
      --warmup 10 --duration 60
  done
done
```

Repeat in reverse order (`4 2 1`) to check drift. To compare JARs, run baseline/candidate consecutively for each configuration and alternate their order between repetitions. Do not run them simultaneously.

The harness sets `-XX:ActiveProcessorCount=4` for JVM housekeeping; this is **not** CPU affinity. For an additional check with normal JVM processor detection, use the manual two-terminal recipe in section 6 with both addresses set to `127.0.0.1`, `STREAMS=1` or `4`, `MODE=bio`, and no Linux-only JVM properties. Its endpoint CPU helper works on Mac too; omit Linux `pidstat`/`mpstat` commands. For this manual Mac check, initialize both terminal sessions from the repository root before following section 6:

```bash
JAVA="$JAVA_HOME/bin/java"
FDT_JAR="$PWD/target/fdt.jar"
SENDER_IP=127.0.0.1
RECEIVER_IP=127.0.0.1
CONTROL_PORT=54321
DATA_PORTS=55000
STREAMS=1  # Repeat with 4, using a new CASE.
BLOCK=1M
MODE=bio
TX_JVM=()
RX_JVM=()
CASE=mac-manual-p1-r1
mkdir -p results
```

Inspect a result:

```bash
python3 -m json.tool "$RESULTS/default-p1-r1/result.json"
```

Each trial saves exact commands, JVM version, raw CPU samples, payload progress and endpoint CPU/TiB. `--random-payload` adds `-genb`. To test nonblocking mode, use a new output directory and `--mode nbio`. Test `--block 256K`, `1M`, `4M` separately; changing more than one variable makes attribution difficult.

### Native Mac iperf loopback

Run sequentially after FDT has stopped. This is an ordinary send/receive comparison, with no Linux receive-discard flag.

```bash
for trial in 1 2 3; do
  for streams in 1 2 4; do
    iperf3 -s -1 -B 127.0.0.1 -p 5201 -J \
      > "$RESULTS/iperf-p${streams}-r${trial}-server.json" &
    IPERF_PID=$!
    sleep 1
    iperf3 -c 127.0.0.1 -p 5201 -P "$streams" -l 1048576 \
      -O 10 -t 60 -i 1 -J --get-server-output \
      > "$RESULTS/iperf-p${streams}-r${trial}-client.json"
    wait "$IPERF_PID"
  done
done
```

These commands reproduce the throughput comparison. iperf's final built-in CPU summary and FDT's warmup-excluded CPU window are not automatically equivalent; use external CPU sampling for rigorous CPU/TiB comparisons (section 9). The original Mac data and diagnostic commands are archived in `target/stream-scaling-cpu/mac-*`.

## 4. Deploy to two external Linux hosts

Use host A as sender and host B as receiver. The examples use documentation-only addresses: **replace `192.0.2.10` and `192.0.2.20` with your data-interface addresses**. SSH aliases may refer to management addresses; FDT `-c` must name the receiver address reachable over the intended data path.

From the build machine, replace SSH aliases `linux-a` and `linux-b`:

```bash
for host in linux-a linux-b; do
  ssh "$host" 'mkdir -p "$HOME/fdt-test/tools" "$HOME/fdt-test/results"'
  scp target/fdt.jar "$host:fdt-test/fdt.jar"
  scp fdt "$host:fdt-test/fdt"
  scp tools/nettest-loopback.py tools/file-transfer-benchmark.py \
    "$host:fdt-test/tools/"
done
```

On **both** hosts, use Bash and set these variables (adjust `JAVA_HOME` as in section 2):

```bash
cd "$HOME/fdt-test"
chmod +x ./fdt
export FDT_JAR="$PWD/fdt.jar"
JAVA="$JAVA_HOME/bin/java"
SENDER_IP=192.0.2.10
RECEIVER_IP=192.0.2.20
CONTROL_PORT=54321
DATA_PORTS=55000,55001,55002,55003
STREAMS=4
BLOCK=1M
MODE=nbio
sha256sum "$FDT_JAR"
"$JAVA" -version
```

For old/new testing, copy both JARs and change `FDT_JAR` on **both** hosts for each paired run. Check that the chosen JAR hashes match across hosts.

### Network and ports

- `-p 54321`: known discovery/control entry point.
- Omit `-tp`: an OS-assigned transfer listener is reserved per session. This needs the receiver's ephemeral port range reachable from the sender.
- `-tp 55000,55001,...`: restrict listener allocation to this explicit list. One session's parallel streams share one listener; **P4 does not require four data ports**. Multiple simultaneous sessions require sufficient available ports.
- The examples below use explicit ports to make firewall setup reproducible. To test automatic ports, remove `-tp "$DATA_PORTS"` from the receiver command after allowing the ephemeral range.
- `-FDT_LISTEN` binds receiver listeners; `-dataBind` binds outgoing data sockets on the sender. It does not move IRQs or select a NUMA node.

On the receiver:

```bash
sysctl net.ipv4.ip_local_port_range
ip -br address
ss -lnt
```

If UFW is already the host's firewall, these example rules restrict inbound test ports to the sender. Apply equivalent source-restricted rules in any cloud/security-group or network firewall. Do not enable or replace a host firewall blindly from an SSH session.

```bash
sudo ufw allow from "$SENDER_IP" to "$RECEIVER_IP" port 54321 proto tcp
sudo ufw allow from "$SENDER_IP" to "$RECEIVER_IP" port 55000:55003 proto tcp
sudo ufw allow from "$SENDER_IP" to "$RECEIVER_IP" port 5201 proto tcp
```

For automatic ports, use the actual range printed by `sysctl`, not an assumed range. On a Mac receiver, inspect `sysctl net.inet.ip.portrange` instead. For reversed tests, exchange sender/receiver roles and firewall sources.

On the Linux sender, check routing:

```bash
ip route get "$RECEIVER_IP" from "$SENDER_IP"
ping -c 5 "$RECEIVER_IP"
```

## 5. Choose a nettest mode on both hosts

Set these Bash arrays before starting the commands in section 6. Restart both JVMs after changing the mode. All nettests use `-genb` on the sender to initialize payload once outside the measurement window.

### A. Default memory-to-memory

```bash
TX_JVM=()
RX_JVM=()
CASE=default-p4-r1
```

### B. RAM sendfile, ordinary memory receiver

```bash
TX_JVM=(-Dfdt.nettestMemorySendfile=true)
RX_JVM=()
CASE=ram-sendfile-p4-r1
```

### C. RAM sendfile with huge pages, ordinary memory receiver

```bash
TX_JVM=(-Dfdt.nettestMemorySendfile=true -Dfdt.nettestHugePages=true)
RX_JVM=()
CASE=huge-memory-rx-p4-r1
```

### D. RAM sendfile with receive-copy skipping (iperf extreme comparison)

```bash
TX_JVM=(-Dfdt.nettestMemorySendfile=true)
RX_JVM=(--add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestSkipRxCopy=true)
CASE=ram-discard-p4-r1
```

### E. Huge-page RAM sendfile with receive-copy skipping

```bash
TX_JVM=(-Dfdt.nettestMemorySendfile=true -Dfdt.nettestHugePages=true)
RX_JVM=(--add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Dfdt.nettestSkipRxCopy=true)
CASE=huge-discard-p4-r1
```

Compare D versus E to isolate huge-page backing. Compare A versus B/C to keep real delivery into receiver memory. D/E are discard/counting tests and do not represent file reception.

Huge-page setup requires readable `/proc/self/fd`, Linux THP support and successful `MADV_COLLAPSE`. Inspect, without changing global policy:

```bash
uname -r
cat /sys/kernel/mm/transparent_hugepage/hpage_pmd_size
cat /sys/kernel/mm/transparent_hugepage/enabled
cat /sys/kernel/mm/transparent_hugepage/shmem_enabled
```

On the tested kernel, a 1 MiB network buffer used an additional 2 MiB huge-page snapshot per stream, versus a 1 MiB ordinary snapshot. FDT does not require a preallocated hugetlb pool or `vm.nr_hugepages` changes. Explicit promotion can fail under memory pressure or on unsupported kernels; check logs and rerun mode B/D if necessary. Do not silently count a failed huge-page run as a successful baseline. [MADV_COLLAPSE documentation](https://man7.org/linux/man-pages/man2/madvise.2.html).

## 6. Start a timed two-host FDT nettest

### Define the endpoint CPU meter once in each Bash session

This uses the existing harness's byte-counter parser and CPU interpolation. It waits for traffic, excludes 10 seconds of warmup, measures 60 seconds, and records local process plus whole-Linux-host CPU. It does not start or stop FDT. Each endpoint uses its own local timestamps, so host clock synchronization is not needed for its rate; the endpoint windows can differ by startup/transit time. Keep the transfer steady across both windows. It is intended for one session per JVM.

```bash
measure_fdt() {
python3 - "$FDT_PID" "$RUN/fdt.log" "$RUN" <<'PY'
import importlib.util, json, platform, sys, time
from pathlib import Path
from types import SimpleNamespace
spec = importlib.util.spec_from_file_location('net', 'tools/nettest-loopback.py')
net = importlib.util.module_from_spec(spec)
spec.loader.exec_module(net)
pid, log, out = int(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
records, start = [], None
linux = platform.system() == 'Linux'
deadline = time.monotonic() + 300
try:
    while time.monotonic() < deadline:
        t = time.time()
        cpu = net.process_cpu([SimpleNamespace(pid=pid)])
        if linux:
            cpu += net.linux_host_cpu()
        records.append([(t + time.time()) / 2] + cpu)
        samples = net.progress(log) if log.exists() else []
        active = [(t, b) for t, b in samples if b > 0]
        if start is None and active:
            start = active[0][0] + 10
        if start is not None and time.time() >= start + 61:
            break
        time.sleep(0.25)
    else:
        raise RuntimeError('No complete measurement window within 300 seconds')
    result = {'process': net.measure(records, samples, start, 60, 1)}
    if linux:
        result['whole_host'] = net.measure(records, samples, start, 60, 2)
        result['softirq'] = net.measure(records, samples, start, 60, 3)
    (out / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result, indent=2))
finally:
    (out / 'cpu.json').write_text(json.dumps(records) + '\n')
PY
}
```

### Host B: receiver first

Do not add `-nettest` to a server that you later intend to use for real files; the client selects nettest here.

```bash
RUN="$PWD/results/$CASE-receiver"
mkdir "$RUN" || exit 1  # Use a new CASE if this already exists.
CMD=("$JAVA" "${RX_JVM[@]}" -jar "$FDT_JAR" -noupdates \
  -p "$CONTROL_PORT" -tp "$DATA_PORTS" -FDT_LISTEN "$RECEIVER_IP" \
  -P "$STREAMS" -bs "$BLOCK" "-$MODE" -sn 2 \
  -reportDelay 1 -coordinatorOutput -sessionDirectory "$RUN/sessions")
printf '%q ' "${CMD[@]}" > "$RUN/command.txt"
"${CMD[@]}" > "$RUN/fdt.log" 2>&1 &
FDT_PID=$!
echo "$FDT_PID" > "$RUN/pid"
measure_fdt
```

While it waits, launch host A in its terminal. After the receiver meter finishes, **leave the receiver running until the sender finishes its measurement**. Then stop only this receiver:

```bash
kill -TERM "$FDT_PID"
wait "$FDT_PID" || true
```

### Host A: sender

Use the same `CASE`, `STREAMS`, `BLOCK`, `MODE` and selected JVM arrays as host B. No source or destination path is required for nettest.

```bash
RUN="$PWD/results/$CASE-sender"
mkdir "$RUN" || exit 1
CMD=("$JAVA" "${TX_JVM[@]}" -jar "$FDT_JAR" -noupdates \
  -c "$RECEIVER_IP" -p "$CONTROL_PORT" -dataBind "$SENDER_IP" \
  -nettest -genb -P "$STREAMS" -bs "$BLOCK" "-$MODE" -sn 2 \
  -reportDelay 1 -coordinatorOutput -sessionDirectory "$RUN/sessions")
printf '%q ' "${CMD[@]}" > "$RUN/command.txt"
"${CMD[@]}" > "$RUN/fdt.log" 2>&1 &
FDT_PID=$!
echo "$FDT_PID" > "$RUN/pid"
measure_fdt
sleep 3  # Let the receiver finish its slightly later measurement window.
kill -TERM "$FDT_PID"
wait "$FDT_PID" || true
```

Timed nettest ends by cancellation; this is different from successful file-copy completion. If the meter fails, inspect `fdt.log`, stop your remaining peer, correct the problem and use a fresh `CASE`. Check startup logs for `Memory sendfile nettest sender enabled`, `huge-page snapshot=...` and, only for D/E, `Kernel-discard nettest receiver enabled`.

Repeat A–E at least three times, interleaving configurations instead of completing all old runs before all new runs. Sweep `STREAMS=1,2,4,8` by assigning one value at a time on both hosts and including it in `CASE`. First keep `BLOCK=1M` and socket defaults. Repeat in the opposite direction by exchanging host roles and addresses. For sender-only options, place them on the new sending host.

## 7. iperf between the same Linux hosts

Run after FDT stops. Keep the same CPU placement, stream count, direction, default socket sizes and 1 MiB application block. On each host, set `IPERF_TMP` to a writable directory on tmpfs for RAM-backed `-Z` input:

```bash
IPERF_TMP=$(mktemp -d /dev/shm/fdt-iperf.XXXXXX)
export TMPDIR="$IPERF_TMP"
df -h "$IPERF_TMP"
```

Host B, once for each trial:

```bash
IPERF_CASE=iperf-both-p4-r1
iperf3 -s -1 -B "$RECEIVER_IP" -p 5201 -J \
  > "results/$IPERF_CASE-receiver.json"
```

Host A, while host B listens:

```bash
IPERF_CASE=iperf-both-p4-r1
iperf3 -c "$RECEIVER_IP" -B "$SENDER_IP" -p 5201 \
  -P "$STREAMS" -l 1048576 -O 10 -t 60 -i 1 \
  -Z --skip-rx-copy -J --get-server-output \
  > "results/$IPERF_CASE-sender.json"
```

Set `IPERF_CASE` in both shells. Remove both `-Z --skip-rx-copy` for the default FDT comparison; keep only `-Z` for RAM sendfile with an ordinary memory receiver. Use fresh result names and restart the `-1` server for each trial. Add `-R` for iperf reverse direction, or exchange the host roles for a closer match with the FDT procedure. Remove the temporary directory with `rmdir "$IPERF_TMP"` after the iperf processes have exited.

### Matched-rate CPU comparisons

First find the slower tool's uncapped ceiling. Choose a common rate below that ceiling. For the prior 8 GiB/s aggregate comparison:

- FDT: add `-limit 8G` to the sender `CMD`, before launching it.
- iperf: add `-b "$((8 * 1024 * 1024 * 1024 * 8 / STREAMS))"` to the client command.

FDT's limit is aggregate **bytes/s**; iperf's `-b` is **bits/s per stream**. For P4 the iperf value is `17179869184`. Eight GiB/s is about 68.72 Gb/s, not 8 Gb/s. Pacing/burst behavior still differs between the tools. Compare capped and uncapped results separately.

## 8. NUMA, NIC and socket configuration on Linux

### Inspect before changing settings

On each host, replace the interface name. Capture the output with your results.

```bash
IFACE=enp65s0f0
ip -br address show dev "$IFACE"
ethtool "$IFACE"
ethtool -i "$IFACE"
ethtool -l "$IFACE"
ethtool -k "$IFACE"
cat "/sys/class/net/$IFACE/device/numa_node"
cat "/sys/class/net/$IFACE/device/local_cpulist"
numactl --hardware
lscpu -e=CPU,NODE,SOCKET,CORE
sysctl net.core.rmem_max net.core.wmem_max net.ipv4.tcp_rmem net.ipv4.tcp_wmem
ls "/sys/class/net/$IFACE/device/msi_irqs"
cat /proc/interrupts
ls /sys/class/nvme
```

A NUMA node value of `-1` means no specific node is reported. Virtual interfaces may have no `device` entry. For an actual NVMe device, inspect `/sys/class/nvme/nvme0/device/numa_node`. Record NIC/firmware, link speed, MTU, driver, RSS queues and offload state. Keep offloads and IRQ balancing unchanged for the first comparison; changing IRQ/RSS/XPS configuration is hardware-specific.

### Place CPU and memory before JVM startup

Select the local node separately on each host; it need not have the same number. The repository launcher supports ordinary FDT arguments:

```bash
NODE=0
FDT_JAR="$PWD/fdt.jar" ./fdt --numa-node "$NODE" \
  -noupdates -p 54321 -tp 55000 -FDT_LISTEN "$RECEIVER_IP" -P 4 -bs 1M
```

For JVM `-D` options, use `numactl` directly. The launcher does not interpret a `JAVA_OPTS` variable or JVM arguments after `-jar`:

```bash
numactl --cpunodebind="$NODE" --membind="$NODE" \
  "$JAVA" -Dfdt.nettestMemorySendfile=true -Dfdt.nettestHugePages=true \
  -jar "$FDT_JAR" -noupdates -c "$RECEIVER_IP" -p 54321 \
  -dataBind "$SENDER_IP" -nettest -genb -P 4 -bs 1M -nbio
```

For the timed recipe, insert this after constructing `CMD` and before logging/launching it on each host:

```bash
CMD=(numactl --cpunodebind="$NODE" --membind="$NODE" "${CMD[@]}")
```

Use the same `numactl --cpunodebind="$NODE" --membind="$NODE"` prefix before `iperf3` on each host. Verify while running:

```bash
grep -E 'Cpus_allowed_list|Mems_allowed_list' "/proc/$FDT_PID/status"
numastat -p "$FDT_PID"
ps -L -p "$FDT_PID" -o pid,tid,psr,pcpu,comm
```

[`numactl`](https://man7.org/linux/man-pages/man8/numactl.8.html) memory binding can fail in restricted containers/cpusets or if the selected node cannot satisfy allocations. Test unpinned first. Do not combine single-core `taskset`/iperf `-A` with a multistream run and call it equivalent to a whole-NUMA-node placement.

### Socket buffers

Start with autotuning: omit `-ss`, `-tcpSendBuffer` and `-tcpReceiveBuffer`. For a separate explicit 16 MiB experiment, add both FDT options to **both** peer commands:

```bash
# Append on both hosts, before launching CMD:
CMD+=(-tcpSendBuffer 16M -tcpReceiveBuffer 16M)
# Corresponding iperf client option:
# -w 16M
ss -tinm dst "$RECEIVER_IP"
```

Check effective sizes and retransmits in `ss`; requested values may be capped or represented differently by Linux. If limits block the experiment and you administer the hosts, this optional temporary change allows a 16 MiB request without lowering a pre-existing higher maximum. Run on both hosts and keep the saved values in the same shell:

```bash
FDT_OLD_RMEM=$(sysctl -n net.core.rmem_max)
FDT_OLD_WMEM=$(sysctl -n net.core.wmem_max)
printf 'rmem_max=%s wmem_max=%s\n' "$FDT_OLD_RMEM" "$FDT_OLD_WMEM"   > results/socket-limits-before.txt
sudo sysctl -w net.core.rmem_max="$((FDT_OLD_RMEM > 16777216 ? FDT_OLD_RMEM : 16777216))"
sudo sysctl -w net.core.wmem_max="$((FDT_OLD_WMEM > 16777216 ? FDT_OLD_WMEM : 16777216))"
```

After that experiment, restore the captured values:

```bash
sudo sysctl -w net.core.rmem_max="$FDT_OLD_RMEM"
sudo sysctl -w net.core.wmem_max="$FDT_OLD_WMEM"
```

Do not blindly copy a 400G tuning sysctl set. This optional change does not resize already-open sockets; restart both tools.

At 400 Gb/s and 50 ms RTT the raw bandwidth-delay product is 2.5 GB aggregate. A few MiB of socket buffering is not a universal WAN setting, and FDT `-bs` is an application block size, not the TCP window. NIC topology and memory bandwidth also constrain throughput.

## 9. CPU accounting and separate profiling

For FDT, section 6's `result.json` uses exact local payload-byte deltas and interpolated process CPU at the same boundaries. Add sender and receiver `process.cpu_seconds_per_TiB` to get endpoint combined cost. Keep each endpoint separately visible.

- `Gb/s = payload_bytes * 8 / seconds / 1e9`.
- `core-seconds/TiB = CPU_seconds * 2^40 / payload_bytes`.
- `cores = CPU_seconds / elapsed_seconds`; 100% of one CPU is one core, not the whole host.
- Whole-host active CPU includes process CPU and IRQ/softirq work; **do not add process CPU to it again**. Other host workloads contaminate this total.

For both tools on physical Linux hosts, collect system and per-process CPU during the transfer. In an extra terminal, use the saved FDT PID, or find the specific iperf process with `ps` (do not select all matching processes):

```bash
TEST_PID=12345  # Replace with the actual local FDT or iperf PID.
CPU_OUT="$PWD/results/cpu-example-r1"
mkdir "$CPU_OUT" || exit 1
pidstat -u -t -p "$TEST_PID" 1 90 > "$CPU_OUT/pidstat.txt" &
mpstat -P ALL 1 90 > "$CPU_OUT/mpstat.txt" &
sar -n DEV,EDEV 1 90 > "$CPU_OUT/network.txt" &
wait
```

For iperf, align external CPU intervals with the post-omit transfer intervals before computing CPU/TiB. Its final JSON has sender/receiver throughput and built-in CPU summaries; **do not treat its whole-test CPU summary as the exact same window as the FDT meter**. The precise automated FDT/iperf CPU comparison used in the prior investigation is the local Linux/Docker harness in section 11. The remote commands above provide repeatable throughput tests and external CPU evidence, but do not automatically merge remote iperf CPU samples into that harness's result schema.

Run profilers in **separate** diagnostic trials, not acceptance trials. For Linux, install the perf package matching your distribution/kernel (Ubuntu commonly uses `linux-tools-common` and `linux-tools-$(uname -r)`):

```bash
sudo perf record -e cpu-clock -F 499 -g -p "$TEST_PID" \
  -o "$CPU_OUT/perf.data" -- sleep 20
sudo perf report --stdio -i "$CPU_OUT/perf.data" > "$CPU_OUT/perf.txt"
# Optional, separate short syscall diagnostic:
sudo strace -f -c -p "$TEST_PID" -o "$CPU_OUT/strace.txt" &
TRACE_PID=$!
sleep 5
sudo kill -INT "$TRACE_PID"
wait "$TRACE_PID" || true
```

For clearer Java stacks, add `-XX:+PreserveFramePointer -XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints` **before** `-jar` in the diagnostic JVM command. Kernel stack access depends on host perf permissions; syscall elapsed percentages are not CPU percentages.

Mac diagnostics, using the JDK and a live local process:

```bash
"$JAVA_HOME/bin/jcmd" "$TEST_PID" JFR.start name=fdt settings=profile \
  duration=20s filename="$PWD/results/fdt-diagnostic.jfr"
sample "$TEST_PID" 10 -file "$PWD/results/fdt-sample.txt"
```

JFR native-method samples include blocked time. Do not infer a kernel CPU hotspot from a Java native-method percentage alone.

## 10. Real file transfers and direct I/O

Use a dedicated test directory on the filesystem you want to measure. Do not use `/dev/null`, sparse `truncate` files, or Docker Desktop Mac bind mounts as evidence of NVMe throughput. Source and destination must have enough free space. Keep the source immutable during sendfile tests.

### Local Mac/Linux integrity and CPU smoke test

From the source checkout, create a **16 GiB + 15-byte** non-sparse patterned test file. The pattern is suitable for integrity checks but can benefit from storage compression/deduplication; use representative incompressible data for a storage ceiling.

```bash
FILE_TEST=$(mktemp -d "${TMPDIR:-/tmp}/fdt-files.XXXXXX")
python3 - "$FILE_TEST/source.bin" <<'PY'
import sys
with open(sys.argv[1], 'xb') as f:
    block = bytes(range(256)) * 4096
    for _ in range(16384):
        f.write(block)
    f.write(b'unaligned-tail!')
PY
python3 tools/file-transfer-benchmark.py --java "$JAVA_HOME/bin/java" \
  --jar target/fdt.jar --source "$FILE_TEST/source.bin" \
  --destination "$FILE_TEST/received-buffered" --out "$FILE_TEST/result-buffered" \
  --streams 4 --block 1M --mode bio --limit 128M --warmup 10 --duration 60
python3 tools/file-transfer-benchmark.py --java "$JAVA_HOME/bin/java" \
  --jar target/fdt.jar --source "$FILE_TEST/source.bin" \
  --destination "$FILE_TEST/received-sendfile" --out "$FILE_TEST/result-sendfile" \
  --streams 4 --block 1M --mode bio --limit 128M --warmup 10 --duration 60 --sendfile
```

The harness checks complete destination SHA-256 and exact length. These two commands retain about **48 GiB** total. Move `FILE_TEST` onto the intended disk if `/tmp` is tmpfs; no disk ceiling is established by a tmpfs test. Use a fresh destination/result path on every repeat. The rate cap makes this file long enough for the measurement; removing it may finish before the window ends.

### Files across two hosts

Stop the nettest JVMs. Use no RAM-sendfile or skip-rx-copy properties. On receiver B, set a destination on the intended storage and start a clean server:

```bash
DEST=/data/fdt-received-r1  # Replace with your mounted destination filesystem.
mkdir "$DEST" || exit 1
"$JAVA" -jar "$FDT_JAR" -noupdates -p "$CONTROL_PORT" -tp "$DATA_PORTS" \
  -FDT_LISTEN "$RECEIVER_IP" -P 4 -bs 1M -bio -wCount 4 \
  -diskIO buffered -writeMode nosync -reportDelay 1 -coordinatorOutput \
  > results/file-receiver-r1.log 2>&1 &
FILE_SERVER_PID=$!
```

On sender A, use the destination's **absolute path on B**, not A's home expansion:

```bash
SOURCE=/data/fdt-source.bin            # Existing regular test file on A.
REMOTE_DEST=/data/fdt-received-r1      # The directory created on B.
"$JAVA" -jar "$FDT_JAR" -noupdates -c "$RECEIVER_IP" -p "$CONTROL_PORT" \
  -dataBind "$SENDER_IP" -P 4 -bs 1M -bio -diskIO buffered \
  -readDepth 1 -reportDelay 1 -coordinatorOutput \
  -d "$REMOTE_DEST" "$SOURCE" > results/file-sender-r1.log 2>&1
FILE_STATUS=$?
printf 'FDT file-copy exit status: %s\n' "$FILE_STATUS"
sha256sum "$SOURCE"
stat -c '%s' "$SOURCE"
```

On B after successful completion, hash the actual received basename, compare both values with A, and stop this server:

```bash
sha256sum "$DEST/fdt-source.bin"
stat -c '%s' "$DEST/fdt-source.bin"
kill -TERM "$FILE_SERVER_PID"
wait "$FILE_SERVER_PID" || true
```

Use `shasum -a 256` and `stat -f '%z'` on Mac. Do not time-limit a finite file copy and call cancellation success. For CPU measurements, use section 6's `measure_fdt` with an asynchronous launch and a file large enough to cover the window; then **wait for natural file completion**, without its nettest `kill` step.

Repeat into fresh destination directories with these controlled changes:

| Variant | Sender change | Receiver change |
|---|---|---|
| Buffered baseline | `-diskIO buffered -readDepth 1` | `-diskIO buffered` |
| Buffered sendfile | Add `-sendfile` | None |
| More outstanding reads | `-readDepth 4`, then `8` (omit `-sendfile`) | None |
| Direct I/O | `-diskIO direct`, omit `-sendfile` | `-diskIO direct` |
| Synchronous durability | Keep same data path | Replace `-writeMode nosync` with `dsync` or `sync` |

`nosync` measures buffered completion and can leave writeback work after the transfer. `O_DIRECT` does not by itself promise durable completion. Compare identical durability settings. The direct path requires POSIX storage, JDK 21+, `STATX_DIOALIGN` and compatible buffer/file alignment; this implementation rejects alignment requirements above 4096 bytes. Use 1 MiB blocks and verify unaligned tails by hash and length. Explicit unsupported direct I/O fails; do not use the old `LD_PRELOAD` shim.

Sendfile is eligible for buffered local regular-file extents and may fall back. It is not combined with direct I/O, ordered MD5, fixed frames or incompatible providers. Post-copy SHA-256 avoids putting ordered digest work in the transfer hot path.

### Optional fio storage ceiling

On each Linux host, select a **new dedicated regular file**, never a raw device or existing data. This writes 64 GiB; enlarge it beyond RAM/page-cache capacity if needed and provision the space first.

```bash
FIO_FILE=/data/fdt-fio-test.bin
# Run in a subshell so a failed guard cannot fall through to fio.
(
set -e
test ! -e "$FIO_FILE" || { printf 'Choose a new FIO_FILE\n'; exit 1; }
fio --name=fdt-create --filename="$FIO_FILE" --size=64G --rw=write \
  --bs=1M --ioengine=libaio --iodepth=16 --direct=1 --end_fsync=1 \
  --group_reporting --output=results/fio-write.txt
fio --name=fdt-read --filename="$FIO_FILE" --size=64G --rw=read \
  --bs=1M --ioengine=libaio --iodepth=16 --direct=1 \
  --time_based=1 --runtime=60 --group_reporting --output=results/fio-read.txt
)
```

Run fio separately from transfers. Record its I/O mode and durability; its direct queue-depth result is not automatically the ceiling of a buffered `nosync` FDT copy. Keep post-transfer hashing and cache/writeback effects outside throughput windows and document warm versus cold datasets.

## 11. Optional exact Docker rerun on the Mac

This reproduces the prior **Linux VM loopback** comparison, not an external NIC path. Start Docker Desktop with enough memory and at least four available vCPUs; keep its allocation identical between runs. Do not run native Mac tests simultaneously.

From the repository root, build the two existing image recipes:

```bash
tar -cf - tools/nettest-zero-copy.Dockerfile tools/nettest-loopback.py \
  tools/file-transfer-benchmark.py native/uring_send.c |
  docker build -t fdt-zero-copy -f tools/nettest-zero-copy.Dockerfile -
tar -cf - tools/iperf-skip-rx-copy.Dockerfile |
  docker build -t fdt-iperf-3.22 -f tools/iperf-skip-rx-copy.Dockerfile -
```

With the archived original pair present, run all three repetitions, uncapped and capped:

```bash
docker run --rm --network none --cpuset-cpus=0-3 \
  --tmpfs /tmp:rw,nosuid,size=256m -e TMPDIR=/tmp \
  -v "$PWD/tools:/tools:ro" -v "$PWD/target/stream-scaling-cpu:/work" \
  --entrypoint python3 fdt-iperf-3.22 /tools/zero-copy-comparison.py \
  --jar /work/candidate.jar --baseline-jar /work/baseline.jar \
  --out /work/repeat-huge --streams 4 --block-bytes 1048576 --mode nbio \
  --warmup 10 --duration 60 --trials 3 \
  --candidate-jvm-arg=-Dfdt.nettestHugePages=true
```

Choose another `--out` if it exists. The runner enables RAM sendfile and skip-rx-copy for FDT and `-Z --skip-rx-copy` for iperf. The extra huge-page property is candidate-only. It records the same byte-window/process-CPU accounting used in the report, plus whole-VM CPU and softirq. Hypervisor/macOS CPU is outside those guest counters. No privileged container is needed for these nettests.

## 12. Parameter reference and results checklist

| Setting | Meaning / placement |
|---|---|
| `-nettest` | Client selects indefinite memory benchmark; paths ignored |
| `-genb` | Initialize sender payload randomly once per stream |
| `-P N` | Parallel data streams; default 4 |
| `-bs 1M` | Application payload block; binary suffix, not socket window |
| `-bio` / `-nbio` | Blocking (default) / nonblocking TCP workers |
| `-p PORT` | Known control/discovery port; default 54321 |
| `-tp LIST` | Receiver transfer-port restriction; omitted means automatic |
| `-FDT_LISTEN IP` | Bind receiver listeners |
| `-dataBind IP` | Bind outgoing TCP data connections |
| `-limit 8G` | Aggregate FDT byte rate; omit for uncapped |
| `-tcpSendBuffer`, `-tcpReceiveBuffer` | Explicit socket buffers; omit for defaults |
| `-ss` | Compatibility send-buffer option; explicit new send option wins locally |
| `-diskIO buffered\|direct` | Local file provider mode; set on each relevant endpoint |
| `-sendfile` | Sender's eligible regular-file `transferTo` path |
| `-readDepth 1..64` | Outstanding positional reads; default 1 |
| `-rCount`, `-wCount` | Disk reader/writer workers per partition |
| `-writeMode nosync\|dsync\|sync` | Receiver file durability mode |
| `./fdt --numa-node N ...` | Linux launcher binds CPU and memory before JVM startup |
| `-Dfdt.nettestMemorySendfile=true` | JVM property: Linux RAM-file sender |
| `-Dfdt.nettestHugePages=true` | JVM property: huge-page RAM snapshot; requires RAM sendfile |
| `-Dfdt.nettestSkipRxCopy=true` | JVM property: Linux discard/counting receiver; requires the `--add-opens` shown above |
| `-Dfdt.nettestConcurrentWrites=true` | Sender JVM diagnostic opt-out of automatic fair write turns for blocking multi-stream Mac loopback nettest; default false |
| `-reportDelay 1 -coordinatorOutput` | Structured progress needed by the endpoint meter |
| `-noupdates` | Avoid update checks in reproducible runs |

The experimental `-transport uring` and `rdma` are separate native prototypes, not enabled by any command above. NIC-assisted zero-copy reception is not implemented. No `fdt.fileReceiveMmap` or rejected direct-JNI sendfile switch is supported. See [current zero-copy scope](sender-zero-copy.md#current-zero-copy-scope) before testing those prototypes.

For every accepted comparison save: JAR hashes, commands, JDK/iperf versions, host/kernel/NIC details, CPU/memory placement, socket settings, direction, stream/block count, warmup/window, endpoint CPU and whole-host softirq, and all trial results. Keep slow trials. Run at least three repeats and compare throughput alongside CPU/TiB. At matched throughput, lower CPU/TiB is the desired outcome; at matched CPU, higher throughput is useful. Also report receiver CPU separately when an optimization favors the sender.

Stop competing transfers, builds and profilers before measurements. Do not automatically suspend arbitrary system processes. The previous investigation paused `mediaanalysisd` only with explicit authorization; this guide does not do that.

Afterward stop only PIDs you launched, remove temporary firewall rules you added if no longer needed, and delete only your identified test files when you no longer need them. Preserve results and baseline/candidate JARs. No sysctl, huge-page policy, IRQ or NIC offload changes are required for the initial baseline.

If you added exactly the UFW rules in section 4 for this test, remove them on the receiver with the same address variables:

```bash
sudo ufw delete allow from "$SENDER_IP" to "$RECEIVER_IP" port 54321 proto tcp
sudo ufw delete allow from "$SENDER_IP" to "$RECEIVER_IP" port 55000:55003 proto tcp
sudo ufw delete allow from "$SENDER_IP" to "$RECEIVER_IP" port 5201 proto tcp
```

Do not remove a pre-existing/shared rule. Cloud security-group changes must also be reversed through the system that manages them.

Documentation validation on November 15, 2026: shell examples were syntax-checked, and the manual receiver/sender recipe plus endpoint CPU meter passed short native-Mac and Linux-Docker loopback smoke tests. The smoke tests shortened the meter to 2 seconds warmup and 4 seconds measurement; they verify command/counter behavior, not performance. Installation, firewall, NUMA, NIC and external-host commands must still be checked on the target hosts. No external-host performance results are claimed here.
