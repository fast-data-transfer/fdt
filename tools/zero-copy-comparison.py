#!/usr/bin/env python3
"""Linux loopback: FDT RAM sendfile + discard versus iperf -Z --skip-rx-copy.

Reuses nettest-loopback.py for FDT and process CPU accounting. Run in an isolated
Docker cpuset. Each tool gets fresh processes; no trials overlap. No dependencies.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import platform
import socket
import subprocess
import threading
import time

spec = importlib.util.spec_from_file_location('net', Path(__file__).with_name('nettest-loopback.py'))
net = importlib.util.module_from_spec(spec)
spec.loader.exec_module(net)


def save(path, value):
    path.write_text(json.dumps(value, indent=2) + '\n')


def listener_ready(port, process):
    # Read listening sockets instead of opening an unwanted iperf control session.
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError('Server exited before listening')
        for table in ['/proc/net/tcp', '/proc/net/tcp6']:
            if any(row.split()[1].endswith(':%04X' % port) and row.split()[3] == '0A'
                   for row in Path(table).read_text().splitlines()[1:]):
                return
        time.sleep(.02)
    raise RuntimeError('Server did not listen')


def iperf_trial(args, out, limited):
    streams = getattr(args, 'streams', 4)
    block = getattr(args, 'block_bytes', 1048576)
    out.mkdir()
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    server_cmd = ['iperf3', '-s', '-1', '-B', '127.0.0.1', '-p', str(port), '--json-stream', '--forceflush']
    # Two guard seconds let /proc sampling bracket the last measured boundary.
    client_cmd = ['iperf3', '-c', '127.0.0.1', '-p', str(port), '-P', str(streams), '-l', str(block),
                  '-O', str(args.warmup), '-t', str(args.duration + 2), '-i', '1',
                  '-Z', '--skip-rx-copy', '--json-stream', '--forceflush']
    if limited:
        client_cmd += ['-b', str(8 * 2**30 * 8 // streams)]
    save(out/'sender.command.json', client_cmd)
    save(out/'receiver.command.json', server_cmd)
    events = {'sender': [], 'receiver': []}
    errors = []
    threads = []
    records = []
    sender = receiver = None

    def capture(process, role):
        with (out/(role+'.jsonl')).open('w') as log:
            for line in process.stdout:
                timestamp = time.time()
                log.write(line)
                log.flush()
                try:
                    event = json.loads(line)
                    events[role].append(dict(received_at=timestamp, event=event))
                except json.JSONDecodeError:
                    errors.append(role + ': non-JSON output: ' + line)

    def launch(command, role):
        process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        thread = threading.Thread(target=capture, args=(process, role), daemon=True)
        thread.start()
        threads.append(thread)
        return process

    try:
        receiver = launch(server_cmd, 'receiver')
        listener_ready(port, receiver)
        sender = launch(client_cmd, 'sender')
        deadline = time.monotonic() + args.warmup + args.duration + 30
        while sender.poll() is None:
            if time.monotonic() > deadline:
                raise RuntimeError('iperf timed out')
            if receiver.poll() not in (None, 0):
                raise RuntimeError('iperf receiver exited')
            before = time.time()
            try:
                used = net.process_cpu([sender, receiver]) + net.linux_host_cpu()
            except FileNotFoundError:
                break
            records.append([(before + time.time())/2] + used)
            time.sleep(.25)
        if sender.wait(timeout=5):
            raise RuntimeError('iperf client failed')
        if receiver.wait(timeout=5):
            raise RuntimeError('iperf receiver failed')
    finally:
        net.stop(sender)
        net.stop(receiver)
        for thread in threads:
            thread.join(timeout=5)
        save(out/'cpu.json', records)
        save(out/'events.json', events)
    if errors:
        raise RuntimeError(errors)
    result = {}
    boundaries = {}
    for column, role in enumerate(['sender', 'receiver'], 1):
        if any(e['event']['event'] == 'error' for e in events[role]):
            raise RuntimeError('iperf reported an error')
        total = 0
        samples = []
        for event in events[role]:
            if event['event']['event'] != 'interval':
                continue
            interval = event['event']['data']['sum']
            total += interval['bytes']
            if not interval['omitted']:
                samples.append((event['received_at'], total))
        if len(samples) < args.duration + 1:
            raise RuntimeError('Insufficient iperf intervals')
        first, last = samples[0], samples[args.duration]
        seconds, size = last[0]-first[0], last[1]-first[1]
        if size <= 0 or abs(seconds-args.duration) > 1:
            raise RuntimeError('Invalid iperf CPU measurement window')
        def metric(col):
            used = net.interpolate_cpu(records, last[0], col)-net.interpolate_cpu(records, first[0], col)
            return dict(bytes=size, seconds=seconds, gbps=size*8/1e9/seconds,
                        cpu_seconds=used, cores=used/seconds, cpu_seconds_per_TiB=used*2**40/size)
        result[role] = metric(column)
        boundaries[role] = dict(first=first, last=last)
        if role == 'receiver':
            result['linux_host'] = metric(3)
            result['linux_host']['softirq_cpu_seconds'] = metric(4)['cpu_seconds']
        end = [e['event']['data'] for e in events[role] if e['event']['event'] == 'end']
        if not end:
            raise RuntimeError('Missing iperf final result')
        save(out/(role+'.end.json'), end[-1])
    result['combined_cpu_seconds_per_TiB'] = sum(result[r]['cpu_seconds_per_TiB'] for r in ['sender','receiver'])
    result['profiled'] = False
    save(out/'boundaries.json', boundaries)
    save(out/'result.json', result)
    return result


def fdt_trial(args, out, limited):
    command = ['python3', str(Path(__file__).with_name('nettest-loopback.py')),
               '--jar', str(args.jar), '--out', str(out), '--streams', str(getattr(args, 'streams', 4)),
               '--block', str(getattr(args, 'block_bytes', 1048576)),
               '--mode', getattr(args, 'mode', 'nbio'), '--random-payload', '--warmup', str(args.warmup),
               '--duration', str(args.duration),
               '--jvm-arg=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED',
               '--jvm-arg=-Dfdt.nettestMemorySendfile=true', '--jvm-arg=-Dfdt.nettestSkipRxCopy=true']
    command += ['--jvm-arg=' + value for value in getattr(args, 'candidate_jvm_arg', [])]
    if limited:
        command += ['--limit', '8G']
    subprocess.run(command, check=True, stdout=subprocess.DEVNULL)
    assert 'Memory sendfile nettest sender enabled' in (out/'sender.log').read_text()
    assert 'Kernel-discard nettest receiver enabled' in (out/'receiver.log').read_text()
    return json.loads((out/'result.json').read_text())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--baseline-jar', type=Path, help='Also interleave the previous FDT build')
    parser.add_argument('--streams', type=int, default=4)
    parser.add_argument('--block-bytes', type=int, default=1048576)
    parser.add_argument('--mode', choices=['bio', 'nbio'], default='nbio')
    parser.add_argument('--candidate-jvm-arg', action='append', default=[],
                        help='Extra JVM argument for candidate FDT only; use --candidate-jvm-arg=-Dname=value')
    parser.add_argument('--load', choices=['both', 'unlimited', 'limited'], default='both')
    parser.add_argument('--swap-fdt-order', action='store_true', help='Exchange baseline and revised FDT positions')
    parser.add_argument('--warmup', type=int, default=10)
    parser.add_argument('--duration', type=int, default=60)
    parser.add_argument('--trials', type=int, default=3)
    args = parser.parse_args()
    if platform.system() != 'Linux' or args.warmup < 1 or args.duration < 2 or args.trials < 1 or args.streams < 1 or args.block_bytes < 1:
        parser.error('Linux and positive intervals/trials required')
    if args.swap_fdt_order and args.baseline_jar is None:
        parser.error('--swap-fdt-order requires --baseline-jar')
    args.jar = args.jar.resolve()
    if args.baseline_jar is not None:
        args.baseline_jar = args.baseline_jar.resolve()
    args.out.mkdir(parents=True, exist_ok=False)
    metadata = dict(platform=platform.platform(), affinity=sorted(os.sched_getaffinity(0)),
                    jar_sha256=hashlib.sha256(args.jar.read_bytes()).hexdigest(),
                    warmup=args.warmup, duration=args.duration, trials=args.trials, streams=args.streams, mode=args.mode,
                    block_bytes=args.block_bytes, limited_aggregate_bytes_per_second=8*2**30,
                    candidate_jvm_args=args.candidate_jvm_arg,
                    socket_buffers='OS defaults/autotuning', profiled=False,
                    load=args.load, swap_fdt_order=args.swap_fdt_order,
                    cgroup={n:Path('/sys/fs/cgroup',n).read_text() for n in ['cpu.max','cpuset.cpus.effective']})
    if args.baseline_jar is not None:
        metadata['baseline_jar_sha256'] = hashlib.sha256(args.baseline_jar.read_bytes()).hexdigest()
    save(args.out/'environment.json', metadata)
    for program, command in [('java',['java','-version']),('iperf',['iperf3','--version'])]:
        (args.out/(program+'.txt')).write_text(subprocess.check_output(command,stderr=subprocess.STDOUT,text=True))
    for limited in [False, True]:
        if args.load != 'both' and args.load != ('limited' if limited else 'unlimited'):
            continue
        for trial in range(1, args.trials + 1):
            order = ['fdt', 'iperf'] if trial % 2 else ['iperf', 'fdt']
            if args.baseline_jar is not None:
                variants = ['baseline', 'fdt', 'iperf']
                shift = (trial - 1) % len(variants)
                order = variants[shift:] + variants[:shift]
            if args.swap_fdt_order:
                order = [{'baseline': 'fdt', 'fdt': 'baseline'}.get(tool, tool) for tool in order]
            for tool in order:
                name = f'{"limited" if limited else "unlimited"}-{trial}-{tool}'
                print('START', name, flush=True)
                out = args.out/name
                trial_args = argparse.Namespace(**vars(args))
                if tool == 'baseline':
                    trial_args.jar = args.baseline_jar
                    trial_args.candidate_jvm_arg = []
                result = (iperf_trial if tool == 'iperf' else fdt_trial)(trial_args, out, limited)
                print(json.dumps(dict(name=name, **result)), flush=True)


if __name__ == '__main__':
    main()
