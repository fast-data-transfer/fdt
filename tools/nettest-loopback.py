#!/usr/bin/env python3
"""Compare FDT JARs locally using payload deltas and endpoint process CPU.

Run trials sequentially. CPU includes each JVM's user and system time, but not
unattributed host IRQ/softirq work. This is not a NIC or remote-host benchmark.
Requires Python 3, a JDK and POSIX ps. No third-party Python dependencies.
"""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import socket
import subprocess
import time


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True, help="New directory for logs and results")
    parser.add_argument("--java", default=os.path.join(os.environ["JAVA_HOME"], "bin", "java")
                        if "JAVA_HOME" in os.environ else "java")
    parser.add_argument("--streams", type=int, default=4)
    parser.add_argument("--block", default="1M")
    parser.add_argument("--mode", choices=["bio", "nbio"], default="bio")
    parser.add_argument("--transport", choices=["tcp", "uring"], default="tcp")
    parser.add_argument("--warmup", type=int, default=10)
    parser.add_argument("--duration", type=int, default=60)
    parser.add_argument("--limit", help="FDT rate limit in bytes/s, e.g. 4G")
    parser.add_argument("--random-payload", action="store_true", help="Initialize each sender buffer with -genb")
    parser.add_argument("--send-buffer")
    parser.add_argument("--receive-buffer")
    parser.add_argument("--jvm-arg", action="append", default=[], help="Use --jvm-arg=-Dname=value")
    parser.add_argument("--jfr-settings", help="Diagnostic run only: profile, or a .jfc path")
    parser.add_argument("--external-profiler", help="Label a diagnostic run, e.g. perf; not an acceptance trial")
    args = parser.parse_args()
    if args.streams < 1 or args.warmup < 1 or args.duration < 2:
        parser.error("Streams and warmup must be positive; duration must be at least 2 seconds")
    executable = shutil.which(args.java)
    if executable is None or not args.jar.is_file():
        parser.error("Java executable and JAR must exist")
    args.java = str(Path(executable).resolve())
    args.jar = args.jar.resolve()
    args.out = args.out.resolve()
    return args


def stop(process):
    if process is not None and process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=6)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def process_cpu(processes):
    if platform.system() == "Linux":
        ticks = os.sysconf("SC_CLK_TCK")
        result = []
        for process in processes:
            # comm may contain spaces or parentheses. The rest starts at field 3.
            fields = Path("/proc", str(process.pid), "stat").read_text().rsplit(")", 1)[1].split()
            result.append((int(fields[11]) + int(fields[12])) / ticks)
        return result
    output = subprocess.check_output(
        ["ps", "-o", "pid=,time=", "-p", ",".join(str(p.pid) for p in processes)], text=True)
    result = {}
    for line in output.splitlines():
        pid, value = line.split()
        match = re.fullmatch(r"(?:(\d+)-)?(?:(\d+):)?(\d+):(\d+(?:\.\d+)?)", value)
        if match is None:
            raise ValueError("Unrecognized ps CPU time: " + value)
        days, hours, minutes, seconds = match.groups()
        result[int(pid)] = (86400 * int(days or 0) + 3600 * int(hours or 0)
                            + 60 * int(minutes) + float(seconds))
    return [result[p.pid] for p in processes]


def linux_host_cpu():
    fields = Path("/proc/stat").read_text().splitlines()[0].split()[1:]
    ticks = os.sysconf("SC_CLK_TCK")
    values = [int(value) for value in fields]
    # user, nice, system, irq and softirq. Exclude idle, iowait and stolen time.
    return [sum(values[i] for i in [0, 1, 2, 5, 6]) / ticks, values[6] / ticks]


def progress(path):
    samples = []
    for line in path.read_text().splitlines():
        if not line.startswith("FDT-COORDINATOR/1 "):
            continue
        try:
            decoded = base64.b64decode(line.split()[1], validate=True).decode()
            values = dict(row.split("=", 1) for row in decoded.splitlines()
                          if "=" in row and not row.startswith("#"))
            if values.get("state") == "RUNNING":
                samples.append((int(values["sampled"]) / 1000, int(values["networkBytes"])))
        except (ValueError, KeyError, UnicodeError):
            # A concurrently written last line can be incomplete.
            continue
    return samples


def interpolate_cpu(records, timestamp, column):
    for left, right in zip(records, records[1:]):
        if left[0] <= timestamp <= right[0]:
            fraction = (timestamp - left[0]) / (right[0] - left[0])
            return left[column] + fraction * (right[column] - left[column])
    raise ValueError("CPU samples do not cover the payload measurement window")


def measure(records, samples, start, duration, column):
    window = [(t, count) for t, count in samples if start <= t <= start + duration]
    if len(window) < 2:
        raise ValueError("Insufficient payload progress; inspect endpoint logs")
    if any(b[0] <= a[0] or b[1] < a[1] for a, b in zip(window, window[1:])):
        raise ValueError("Clock or payload counter moved backwards")
    first, last = window[0], window[-1]
    elapsed, size = last[0] - first[0], last[1] - first[1]
    if size <= 0 or elapsed < duration - 1:
        raise ValueError("Transfer did not make progress for the measurement window")
    used = interpolate_cpu(records, last[0], column) - interpolate_cpu(records, first[0], column)
    return dict(bytes=size, seconds=elapsed, gbps=size * 8 / 1e9 / elapsed,
                cpu_seconds=used, cores=used / elapsed, cpu_seconds_per_TiB=used * 2**40 / size)


def launch(args, port, role, extra):
    command = [args.java, "-XX:ActiveProcessorCount=4"] + args.jvm_arg
    if args.jfr_settings:
        command.append("-XX:StartFlightRecording=settings=" + args.jfr_settings
                       + ",delay=" + str(args.warmup) + "s,duration=" + str(args.duration)
                       + "s,filename=" + str(args.out / (role + ".jfr")))
    command += ["-Djava.io.tmpdir=" + str(args.out), "-jar", str(args.jar), "-noupdates",
                "-p", str(port), "-P", str(args.streams), "-bs", args.block, "-sn", "2",
                "-reportDelay", "1", "-" + args.mode, "-coordinatorOutput",
                "-sessionDirectory", str(args.out / (role + ".sessions"))]
    for flag, value in [("-tcpSendBuffer", args.send_buffer), ("-tcpReceiveBuffer", args.receive_buffer)]:
        if value:
            command += [flag, value]
    command += extra
    (args.out / (role + ".command.json")).write_text(json.dumps(command, indent=2))
    with (args.out / (role + ".log")).open("w") as log:
        return subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)


def main():
    args = arguments()
    args.out.mkdir(parents=True, exist_ok=False)
    metadata = vars(args).copy()
    metadata.update(platform=platform.platform(), architecture=platform.machine(),
                    jar_sha256=hashlib.sha256(args.jar.read_bytes()).hexdigest())
    if platform.system() == "Linux":
        metadata["cgroup"] = {}
        for name in ["cpu.max", "cpu.stat", "cpuset.cpus.effective"]:
            path = Path("/sys/fs/cgroup", name)
            if path.exists():
                metadata["cgroup"][name] = path.read_text().strip()
    version = subprocess.run([args.java, "-version"], stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True, check=True)
    (args.out / "java.txt").write_text(version.stdout)
    settings = subprocess.run([args.java, "-XshowSettings:properties", "-version"],
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True, check=True)
    for line in settings.stdout.splitlines():
        if line.strip().startswith("os.arch = "):
            metadata["jvm_architecture"] = line.split("=", 1)[1].strip()
    (args.out / "config.json").write_text(json.dumps(metadata, default=str, indent=2))
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    sender = receiver = None
    records = []
    try:
        receiver = launch(args, port, "receiver", ["-FDT_LISTEN", "127.0.0.1"])
        for _ in range(100):
            if receiver.poll() is not None:
                raise RuntimeError("Receiver exited; inspect receiver.log")
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                    break
            except OSError:
                time.sleep(0.1)
        else:
            raise RuntimeError("Receiver did not listen within 10 seconds")
        options = ["-c", "127.0.0.1", "-nettest", "-transport", args.transport]
        if args.random_payload:
            options.append("-genb")
        if args.limit:
            options += ["-limit", args.limit]
        sender = launch(args, port, "sender", options)
        started = time.time()
        deadline = time.monotonic() + args.warmup + args.duration + 1
        while time.monotonic() < deadline:
            if any(p.poll() is not None for p in [sender, receiver]):
                raise RuntimeError("Peer exited during measurement; inspect endpoint logs")
            t0 = time.time()
            used = process_cpu([sender, receiver])
            if platform.system() == "Linux":
                used += linux_host_cpu()
            records.append([(t0 + time.time()) / 2] + used)
            time.sleep(0.25)
        results = {}
        for column, role in enumerate(["sender", "receiver"], 1):
            results[role] = measure(records, progress(args.out / (role + ".log")),
                                    started + args.warmup, args.duration, column)
        results["combined_cpu_seconds_per_TiB"] = sum(
            results[role]["cpu_seconds_per_TiB"] for role in ["sender", "receiver"])
        if platform.system() == "Linux":
            samples = progress(args.out / "receiver.log")
            results["linux_host"] = measure(records, samples, started + args.warmup, args.duration, 3)
            results["linux_host"]["softirq_cpu_seconds"] = measure(
                records, samples, started + args.warmup, args.duration, 4)["cpu_seconds"]
            results["linux_host"]["scope"] = "Whole Linux host/VM, including other processes"
        results["profiled"] = bool(args.jfr_settings or args.external_profiler)
        (args.out / "result.json").write_text(json.dumps(results, indent=2))
        print(json.dumps(dict(out=str(args.out), **results)), flush=True)
    finally:
        (args.out / "cpu.json").write_text(json.dumps(records))
        stop(receiver)
        if sender is not None and sender.poll() is None:
            try:
                sender.wait(timeout=6)
            except subprocess.TimeoutExpired:
                pass
        stop(sender)
        cgroup_stats = Path("/sys/fs/cgroup/cpu.stat")
        if cgroup_stats.exists():
            (args.out / "cgroup-cpu-after.txt").write_text(cgroup_stats.read_text())


if __name__ == "__main__":
    main()
