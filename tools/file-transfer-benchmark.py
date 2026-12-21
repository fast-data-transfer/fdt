#!/usr/bin/env python3
"""Measure an ordinary FDT file copy, then verify exact size and SHA-256.

Linux and macOS process CPU accounting. Source must exist and destination must be new.
Use a rate limit/file size long enough to cover warmup + duration. Measurements
exclude startup, final drain, hash verification and subsequent disk writeback.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import platform
import shutil
import socket
import subprocess
import time

spec = importlib.util.spec_from_file_location("nettest", Path(__file__).with_name("nettest-loopback.py"))
net = importlib.util.module_from_spec(spec)
spec.loader.exec_module(net)


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(8 * 1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--jar", type=Path, required=True)
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--source", type=Path, required=True)
    p.add_argument("--destination", type=Path, required=True)
    p.add_argument("--java", default="java")
    p.add_argument("--streams", type=int, default=4)
    p.add_argument("--block", default="1M")
    p.add_argument("--mode", choices=["bio", "nbio"], default="bio")
    p.add_argument("--sendfile", action="store_true")
    p.add_argument("--limit", default="128M")
    p.add_argument("--limit-delay", type=int, help="Sender pacing interval in milliseconds")
    p.add_argument("--warmup", type=int, default=10)
    p.add_argument("--duration", type=int, default=60)
    p.add_argument("--timeout", type=int, default=300)
    p.add_argument("--write-mode", choices=["nosync", "dsync", "sync"], default="nosync")
    p.add_argument("--external-profiler", help="Label a diagnostic run, e.g. perf")
    p.add_argument("--writers", type=int, default=4)
    p.add_argument("--jvm-arg", action="append", default=[])
    p.add_argument("--receiver-jvm-arg", action="append", default=[])
    p.add_argument("--jfr-settings", help="Diagnostic run only: profile, or a .jfc path")
    args = p.parse_args()
    if platform.system() not in ("Linux", "Darwin") or args.duration < 2 or args.warmup < 1 or args.writers < 1:
        p.error("Requires Linux/macOS and positive measurement intervals/writer count")
    args.java = shutil.which(args.java)
    if not args.java or not args.source.is_file() or not args.jar.is_file():
        p.error("Java, JAR and source file must exist")
    for field in ["jar", "out", "source", "destination"]:
        setattr(args, field, getattr(args, field).resolve())
    args.out.mkdir(parents=True, exist_ok=False)
    args.destination.mkdir(parents=True, exist_ok=False)
    source_size = args.source.stat().st_size
    source_hash = digest(args.source)
    args.send_buffer = args.receive_buffer = None
    metadata = vars(args).copy()
    metadata.update(platform=platform.platform(), source_size=source_size,
                    source_sha256=source_hash, jar_sha256=digest(args.jar), cgroup={})
    for name in ["cpu.max", "cpuset.cpus.effective"]:
        path = Path("/sys/fs/cgroup", name)
        if path.exists(): metadata["cgroup"][name] = path.read_text().strip()
    (args.out / "config.json").write_text(json.dumps(metadata, default=str, indent=2))
    (args.out / "java.txt").write_text(subprocess.check_output([args.java, "-version"], stderr=subprocess.STDOUT, text=True))
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    sender = receiver = None
    records = []
    try:
        sender_jvm = args.jvm_arg
        args.jvm_arg = sender_jvm + args.receiver_jvm_arg
        receiver = net.launch(args, port, "receiver", ["-FDT_LISTEN", "127.0.0.1", "-notmp", "-wCount", str(args.writers), "-writeMode", args.write_mode])
        args.jvm_arg = sender_jvm
        for _ in range(100):
            if receiver.poll() is not None: raise RuntimeError("Receiver exited")
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=0.2): break
            except OSError: time.sleep(0.1)
        else: raise RuntimeError("Receiver did not start")
        options = ["-c", "127.0.0.1", "-limit", args.limit, "-d", str(args.destination), str(args.source)]
        if args.sendfile: options.append("-sendfile")
        if args.limit_delay is not None: options += ["-limitDelay", str(args.limit_delay)]
        sender_launched = time.time()
        sender = net.launch(args, port, "sender", options)
        (args.out / "pids.json").write_text(json.dumps(dict(sender=sender.pid, receiver=receiver.pid)))
        deadline = time.monotonic() + args.timeout
        while sender.poll() is None:
            if time.monotonic() >= deadline: raise RuntimeError("File transfer timed out")
            t0 = time.time()
            try:
                used = net.process_cpu([sender, receiver])
                if platform.system() == "Linux": used += net.linux_host_cpu()
            except FileNotFoundError: break
            records.append([(t0 + time.time()) / 2] + used)
            time.sleep(0.1)
        if sender.wait(timeout=10) != 0: raise RuntimeError("File transfer failed; see sender.log")
        destination = args.destination / args.source.name
        actual_size = destination.stat().st_size
        actual_hash = digest(destination)
        if actual_size != source_size or actual_hash != source_hash:
            raise RuntimeError("Transferred file size or SHA-256 differs")
        samples = {role: net.progress(args.out / (role + ".log")) for role in ["sender", "receiver"]}
        start = max(samples[role][0][0] for role in samples) + args.warmup
        result = {role: net.measure(records, samples[role], start, args.duration, col)
                  for col, role in enumerate(["sender", "receiver"], 1)}
        result["combined_cpu_seconds_per_TiB"] = sum(result[role]["cpu_seconds_per_TiB"] for role in samples)
        if platform.system() == "Linux":
            result["linux_host"] = net.measure(records, samples["receiver"], start, args.duration, 3)
        result["startup_seconds_to_first_progress"] = {
            role: next(t for t, count in samples[role] if count > 0) - sender_launched
            for role in samples}
        result["verified_sha256"] = actual_hash
        result["verified_size"] = actual_size
        result["profiled"] = bool(args.external_profiler or args.jfr_settings)
        result["durability"] = args.write_mode
        (args.out / "result.json").write_text(json.dumps(result, indent=2))
        print(json.dumps(result), flush=True)
    finally:
        (args.out / "cpu.json").write_text(json.dumps(records))
        net.stop(sender)
        net.stop(receiver)


if __name__ == "__main__":
    main()
