# Sender copy avoidance and ordinary file CPU

These options preserve normal TCP receive behavior: the receiving JVM reads
payload into its buffers, and file sessions write it to the destination.
Do not set `fdt.nettestSkipRxCopy` for these comparisons.

Measured results and retained changes are recorded in
[the sender CPU report](sender-cpu-results.md).

## File transfers

Use the existing `-sendfile` option on the source JVM to send eligible local
buffered file extents with `FileChannel.transferTo()`. The TCP framing remains
compatible with the ordinary receiver. The source file must remain unchanged
until the transfer completes, as for any concurrent file copy.

```sh
java -jar target/fdt.jar -c RECEIVER -P 4 -bs 1M -sendfile \
  -d /destination /source/large-file
```

Sendfile eligibility excludes direct disk I/O, ordered MD5 processing, fixed
frames, loop mode, stable-load throttling and providers without positional file
reads. Other file transfers use buffered reads and normal socket writes.
`FileChannel.transferTo()` may itself fall back on platforms/filesystems without
native support; a method call alone does not prove copy avoidance.

The buffered sender now requests a block-sized rate allowance instead of
restricting each limited write to an MTU-sized chunk. TCP performs segmentation.
The per-stream allowance survives partial and zero-progress writes, and only
accepted payload bytes consume it; protocol headers do not. Unlimited transfers
continue to bypass rate-limiter locking.

## Memory-to-memory nettest

For an explicit Linux sender-copy experiment, add the following property on the
**sending** JVM:

```sh
java -Dfdt.nettestMemorySendfile=true -jar target/fdt.jar \
  -nettest -c RECEIVER -P 4 -bs 1M -genb
```

Each stream snapshots its initialized payload into an anonymous Linux `memfd`,
seals it against modification/resizing, then sends ranges using
`FileChannel.transferTo()`. No source path or disk worker is used. The receiver
uses the normal Java memory receive path, without discarding payload in the
kernel. `-genb`, partial-write state, byte counters and rate limits are retained.
The sender closes its own memory file without closing the transport socket.

This opt-in mode needs Linux `memfd_create`, libc support and `/proc/self/fd`.
It uses the existing JNA dependency for setup; no custom shared library or
`--add-opens` is needed. It allocates **one additional payload-sized anonymous
RAM snapshot per stream**, outside the direct-buffer pool budget. It is not
compatible with `-transport uring`. Explicit setup failures are reported;
ordinary TCP remains available by omitting the property.

On 64-bit Linux with [`MADV_COLLAPSE` support](https://man7.org/linux/man-pages/man2/madvise.2.html)
(Linux 6.1+), an explicit huge-page snapshot can reduce the RAM sender's page
lookup and accounting costs:

```sh
java -Dfdt.nettestMemorySendfile=true -Dfdt.nettestHugePages=true \
  -jar target/fdt.jar -nettest -c RECEIVER -P 4 -bs 1M -genb
```

This still uses JDK `FileChannel.transferTo()` and the existing JNA dependency;
no custom native library is required. Only the sender's sealed RAM snapshot is
rounded up to the kernel's PMD huge-page size. On the tested kernel, a 1 MiB
network block uses a 2 MiB snapshot per stream, in addition to its original
direct buffer. Padding is never transmitted. The temporary writable mapping is
released before sealing, and no system-wide huge-page setting is changed.
Explicit requests fail with a reason when allocation or promotion is unavailable.
The [kernel may later split huge pages under memory pressure](https://www.kernel.org/doc/html/latest/admin-guide/mm/transhuge.html);
setup success does not guarantee permanent huge-page backing. This option does not apply to regular
file copies or the default Java-buffer nettest.

The receiver can use its ordinary memory buffer. To compare against iperf's
discarding receiver, separately enable `-Dfdt.nettestSkipRxCopy=true` and
`--add-opens=java.base/sun.nio.ch=ALL-UNNAMED` on the receiving JVM. That mode
discards payload in the kernel and is only a link-status benchmark.

See [sender CPU and stream-count measurements](stream-scaling-cpu.md) for
measured results, limitations and exact comparison commands. On the tested Mac
loopback, default nettest was fastest and most CPU-efficient with `-P 1 -bs 1M`;
native iperf showed the same slowdown with additional streams.

The io_uring prototype remains a separate `-nettest -transport uring -nbio`
experiment. It retains each direct buffer until its reuse notification and
logs copied completions on shutdown. A copied completion means the kernel
used a fallback, not that it avoided the copy. Kernel documentation specifically
describes deferred copying for local TCP zero-copy sends. Do not enable this
prototype by default on the strength of an uncapped loopback throughput result.
The current io_uring prototype also waits for reuse after every send, with one
outstanding submission per stream. This can sharply limit a high-RTT path; the
Docker result does not validate a pipelined 400G transmitter.

References: [Java transferTo](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileChannel.html),
[Linux memfd](https://man7.org/linux/man-pages/man2/memfd_create.2.html),
[Linux zero-copy caveats](https://www.kernel.org/doc/html/latest/networking/msg_zerocopy.html),
[liburing reuse notifications](https://github.com/axboe/liburing/blob/master/man/io_uring_prep_send_zc.3).

## Docker reproduction

Build `tools/nettest-zero-copy.Dockerfile` with a minimal context to avoid sending
JARs, benchmark artifacts or unrelated workspace files into the image build:

```sh
tar -cf - tools/nettest-zero-copy.Dockerfile tools/nettest-loopback.py \
  tools/file-transfer-benchmark.py native/uring_send.c |
  docker build -t fdt-zero-copy -f tools/nettest-zero-copy.Dockerfile -
```

Use the [nettest procedure](nettest-cpu-benchmark.md) and the same image, CPU
affinity, rate limit, block size and JVM for every variant. Add `--transport
uring --mode nbio --jvm-arg=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED` for
io_uring, or `--jvm-arg=-Dfdt.nettestMemorySendfile=true` for RAM sendfile.
The default run uses `--transport tcp` without either property.

Docker's default seccomp policy may reject io_uring. For that test only, use a
copy of the upstream Docker default policy with `io_uring_setup`,
`io_uring_enter` and `io_uring_register` added to its allowed syscall rules.
Pass it with `--security-opt seccomp=/absolute/path/seccomp-uring.json`.
The memory-file sender does not need that exception. Privileged containers
are unnecessary. Perf diagnostics additionally used `--cap-add PERFMON
--cap-add SYSLOG`; keep diagnostic runs separate from CPU acceptance runs.
Pass `--external-profiler perf` to either harness for an externally profiled run
so its metadata cannot be mistaken for an unprofiled acceptance trial.

For real files, create the source and destination on a Docker volume backed by
the Linux VM filesystem. Desktop bind mounts into the macOS filesystem measure
an additional file-sharing path. The harness requires an existing source and
a new destination directory:

```sh
python3 tools/file-transfer-benchmark.py --jar target/fdt.jar \
  --source /data/source.bin --destination /data/new-destination \
  --out /results/new-trial --streams 4 --block 1M --limit 128M \
  --warmup 10 --duration 60
```

Add `--sendfile` for the file-copy variant. Size the source so the transfer lasts
longer than warmup plus measurement. The harness checks the complete destination
length and SHA-256 after transfer, saves commands/configuration/logs and samples
endpoint user+system CPU plus whole-Linux-host CPU. Its default `nosync` mode
matches FDT's default buffered durability; measurements do not include final
hashing or post-transfer writeback. Use matching durability for every variant.
The first 10 seconds are excluded from CPU comparisons, and the saved byte
counter boundaries define the actual measurement interval.

Docker Desktop loopback cannot establish physical 400G throughput, NUMA/NIC
behavior, or the CPU cost of a remote receiver. Repeat the accepted comparisons
on the actual Linux transfer hosts before changing deployment defaults.

A repeated comparison of RAM sendfile **together with** receive-copy skipping
against iperf3 with both corresponding flags is recorded in the
[combined zero-copy report](zero-copy-comparison.md). It separates matched-rate
CPU efficiency from uncapped throughput and excludes the interrupted run with
user-reported background traffic.

## Current zero-copy scope

The implementation includes file `transferTo`/sendfile, a Linux sealed-memfd
nettest sender, and an experimental `io_uring SEND_ZC` sender. The latter has
one outstanding send per stream and waits for the buffer-reuse notification;
it does not yet pipeline registered-buffer sends. Completion diagnostics can
report copied sends, so selecting this transport does not guarantee zero-copy.
See the [liburing SEND_ZC API](https://github.com/axboe/liburing/blob/master/man/io_uring_prep_send_zc.3).

The optional `fdt.nettestSkipRxCopy` receiver uses Linux `MSG_TRUNC`, the same
mechanism as [iperf3 --skip-rx-copy](https://software.es.net/iperf/invoking.html).
This is a discard/counting benchmark, not zero-copy delivery into application
memory, and is never used for file transfers.

NIC-assisted `io_uring` zero-copy receive is **not implemented**. It requires
header/data split, dedicated receive queues and flow steering, as described in
the [kernel documentation](https://www.kernel.org/doc/html/latest/networking/iou-zcrx.html).
Docker loopback and native macOS cannot validate those NIC requirements.

## Rejected mapped-file receiver experiment

A prototype read TCP payload directly into mapped destination-file pages and
acknowledged completed ranges without a second `pwrite` copy. File integrity,
blocking/nonblocking reads, tails, range ordering, completion flush and a Linux
disk-full failure test passed. However, two native Mac trials used roughly
four to five times the receiver CPU, and the Linux trial did not improve
receiver CPU. It was removed from production sources; `fdt.fileReceiveMmap`
is **not a supported option** in the final build.

Avoiding a copy is not sufficient evidence of CPU efficiency: mapping and
page-fault/writeback costs also matter. See the
[receiver CPU report](receiver-cpu-results.md) for measured results and retained
experimental artifacts. The prototype used the page cache, not `O_DIRECT` or
NIC-assisted zero-copy receive.

For the iperf receive-discard comparison, extend the profiling image with the
pinned, tested iperf3 3.22 release (the distribution package is older):

```sh
tar -cf - tools/iperf-skip-rx-copy.Dockerfile |
  docker build -t fdt-iperf-3.22 -f tools/iperf-skip-rx-copy.Dockerfile -
docker run --rm --entrypoint iperf3 fdt-iperf-3.22 --version
```

Pass `--skip-rx-copy` on the iperf client to request receive-copy skipping,
and `-Z` for sender sendfile.
Keep ordinary receive as a separate baseline. These switches do not measure
real file reception or application-memory delivery.
