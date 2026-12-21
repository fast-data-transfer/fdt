# Receiver CPU and startup investigation — 2026-11-14

Retained changes: automatic TCP data ports and prompt control-message sending.
Neither mapped receive nor a smaller disk queue met the cross-platform CPU and
throughput criteria, so neither is enabled in the final production build.

Native macOS did not reproduce the earlier Docker receiver CPU regression.
The original and revised real-file receiver class files are byte-identical;
the changed classes in the measured JARs are sender/frame/nettest-sender code.
This matters when interpreting an increase in receiver process CPU: it is not
evidence that a receiver implementation change caused it.

## Native macOS comparison

ARM64 Microsoft OpenJDK 21.0.12.1+1, macOS 27.0.1, 16 GiB physical RAM.
Three alternating trials per mode, four TCP streams, 1 MiB blocks, blocking
sockets, four disk writers, default socket buffers, `-limit 128M`, `nosync`,
no forced flush. Each trial uses a 10-second warmup and 60-second measurement
window. CPU includes JVM user and system time; it excludes unattributed host
work. No builds or other benchmarks ran during the measurement windows.

Each transfer copied **10 GiB + 15 bytes** to a new local destination and
verified SHA-256 `fe3a31176aecd7264e4de2170cfcad0329fb1599436b6ba6588f0be515c81544`.
This Mac dataset is smaller than physical RAM; cache state was not forced.
These are matched-rate CPU comparisons, not cold-storage throughput ceilings.

| Sender | Sender core-s/TiB | Receiver core-s/TiB | Combined core-s/TiB |
| --- | ---: | ---: | ---: |
| Original small-write limiter | 6336.38 | 4764.29 | 11100.67 |
| Revised buffered sender | 828.18 | 1202.99 | 2031.17 |
| Revised sendfile sender | 623.33 | 1221.76 | 1843.83 |

Every column is its own median. Payload throughput was approximately 1.07 Gb/s.
The buffered sender reduced receiver CPU about 74.7% on this Mac relative to
the original; sendfile was similar to the revised buffered sender at the receiver.
The receiver remained the ordinary application-buffer/file-writing path.

## Disk queue tuning: original default retained

The existing `-Dfdt.wQueueM=N` property controls pending blocks per writer.
A candidate reduced the default from 20 to 1. On the same candidate JAR,
three native Mac 10/60-second trials at `128M` measured:

| Queue multiplier | Receiver core-s/TiB | Combined core-s/TiB | Receiver Gb/s |
| --- | ---: | ---: | ---: |
| 20 (explicit control) | 1307.59 | 2008.01 | 1.074 |
| 1 (candidate default) | 1271.83 | 1963.25 | 1.071 |

The 2.7% receiver difference is small relative to variation across runs. More
importantly, a higher-rate screen found a throughput regression. Three trials
per depth requested `-limit 1G`, with one second of warmup and a five-second
sample window, and still copied and hashed the full 10 GiB + 15-byte file:

| Mac queue multiplier | Receiver core-s/TiB | Receiver Gb/s |
| --- | ---: | ---: |
| 20 | 911.65 | 7.597 |
| 4 | 902.11 | 6.606 |
| 1 | 945.93 | 6.610 |

Every table column is its own median. The short stress screens are **not**
60-second steady-state acceptance trials; cache state and storage writeback
varied. Their regression signal is sufficient to reject a global smaller-queue
default. Production retains **20**, with the existing override available for
host-specific measurements. One disk writer is already FDT's default; this
comparison deliberately retained the previous four-writer workload.

The queue-experiment JAR digest is
`09b32397de8f1c6ab35ddded42de16e02f738f7a28f8afb3cda8bf1b2e12996b`.
The final production JAR restores the original queue default. An initial
single Linux `128M` trial with multiplier 1 measured 2613.37 receiver core-s/TiB
versus 3297.73 with multiplier 20; this is exploratory evidence only, not a
validated default change. Shorter pacing and a single writer also did not
establish a repeatable receiver CPU improvement.

### Docker higher-rate queue screen

Linux 7.0.14-linuxkit AArch64, Temurin 21.0.13+9, Docker Desktop VM with ten
CPUs and about 8 GiB RAM. Containers were restricted to CPUs 0–3 without a
quota; both JVMs used `ActiveProcessorCount=4`. Files lived on a Linux Docker
volume. The 10 GiB dataset exceeded VM RAM. The same short `1G`, 1/5-second
screen used three valid trials per depth, with reordered trials:

| Linux queue multiplier | Receiver core-s/TiB | Whole-VM core-s/TiB | Receiver Gb/s |
| --- | ---: | ---: | ---: |
| 20 | 1047.43 | 1458.46 | 5.444 |
| 4 | 1287.34 | 1496.34 | 6.849 |
| 1 | 910.80 | 1398.34 | 7.886 |

These medians hide substantial variation: multiplier 20 ranged from 3.69 to
8.23 Gb/s and 857 to 2868 receiver core-s/TiB. Its final trial was more efficient
than the multiplier-1 median. This does **not** establish a stable queue-only CPU
improvement at matched throughput. Whole-VM measurements include background VM
work and are not a substitute for isolated physical-host kernel accounting.

One additional multiplier-20 copy passed length/hash verification but had long
progress-report gaps, leaving too little of the requested five-second CPU
window. It is retained as `linux-stress-q20-2` with `measurement_valid: false`;
trials 1, 3 and 4 supply that row. It is not counted as a performance success.
All nine valid screens completed full length/hash verification. Storage/cache
state was uncontrolled; no builds or other benchmarks overlapped the screens.

## Profiles

Separate diagnostic runs were excluded from acceptance medians. On macOS,
Instruments Time Profiler collected 2.529 CPU sample-seconds over 20 seconds:
68.9% were in disk-writer threads and 22.3% in socket-reader threads. The top
resolved syscall frames were `pwrite` (46.3%) and `read` (20.0%); 21.2% of samples
had no usable stack. These syscall samples do not expose the underlying macOS
kernel copy routines. The accompanying `sample` and JFR traces also include
waiting time and must not be interpreted as CPU percentages.

On Docker/Linux, a separate perf capture attached **only to the receiver JVM**,
after startup, collected 952 samples at 199 Hz with no lost samples. Socket
`__arch_copy_to_user` accounted for 40.76%; disk-writer `__arch_copy_from_user`
accounted for 38.87%. Source/destination hashing and the sender were not in this
capture. Roughly 80% of sampled receiver CPU was therefore the two kernel/user
copy directions. Removing Java counters or locks would not remove these copies.

## Rejected copy-avoidance experiment

A receiver prototype used mapped destination pages as the socket read target,
then acknowledged each completed range without a second `pwrite`. Two native
Mac trials measured **4940.16 and 5781.17 receiver core-s/TiB**, versus 1221.76
for normal sendfile reception; throughput also fell to about 1.00 Gb/s. A Linux
trial measured 3307.79 versus an exploratory normal-path 3297.73, while whole-VM
CPU rose from 3884.16 to 4591.96 core-s/TiB. All three files matched in length
and SHA-256. Functional tests also exercised nonblocking reads and disk-full
failure, but correctness did not make this a CPU improvement. The prototype
was removed from production sources and its option is unsupported.

The experimental JAR digest is
`e1bd60350c35cb4b0888bb29be2bad4dcb972f64d6bee83a1ab98066074edfc9`.
Its patch, source snapshot, JAR and diagnostic results are retained separately
as a rejected experiment. An initial linkage-error run and a cancelled third
Mac trial are not included as successful measurements.

## Transfer ports and startup

Ordinary TCP now reserves an OS-assigned listener when `-tp` is omitted. The
control/discovery port stays fixed. Explicit `-tp` lists restrict reservations
to those ports and report exhaustion; there is no three-port default or ten-port
list ceiling. The Coordinator omits `-tp` when its Data ports field is blank.
Legacy GSI discovery retains its previous path.

Control messages previously waited behind a blocking read with a one-second
socket timeout. A sleeping sender thread now wakes when a message is queued.
The unnecessary one-second cleanup delay and default pauses after batches of
connections were removed. Optional `fdt.bulkConnect` and
`fdt.bulkConnectWaitMillis` properties retain deliberate connection pacing.

Native Mac launch-to-first-file-data results (three trials per cell):

| Streams | Before | Final build |
| --- | ---: | ---: |
| 4 | 2.256 s | 0.215 s |
| 64 | 5.272 s | 0.222 s |

The server was already listening. Timing begins immediately before launching
the client JVM and ends when the new destination first has nonzero length,
polled every 5 ms. Each trial then completed a 1.25 MiB file copy and compared
all bytes. These measurements include client JVM startup and handshake, but
not server process startup. They show roughly 90% and 96% lower startup latency.

Regression coverage includes five concurrent sessions with automatic ports,
explicit-port exhaustion and reuse, prompt control messages, rejection of a
data cookie on the wrong listener, and Linux data connections from a different
`-dataBind` address. Configured source-address filtering still applies.

## iperf and zero-copy scope

Built official iperf3 3.22 and exercised ordinary TCP, `-Z`, `--skip-rx-copy`,
and both flags together in Docker (four streams, 1 MiB blocks, two-second omit,
five-second runs). These were functional smoke tests, not matched-rate CPU
acceptance trials; they overlapped diagnostic work. VM-loopback rates do not
represent a physical link. The optional `tools/iperf-skip-rx-copy.Dockerfile` pins 3.22 because the
base distribution's iperf predates `--skip-rx-copy`.

FDT's optional Linux receive-discard nettest uses the same `MSG_TRUNC` mechanism.
The default memory receiver and every accepted real-file trial retain payload.
NIC-assisted io_uring zero-copy receive is not implemented or hardware-tested.
See [iperf's options](https://software.es.net/iperf/invoking.html) and the
[kernel ZCRx requirements](https://www.kernel.org/doc/html/latest/networking/iou-zcrx.html).

## Reproduction and artifacts

`tools/file-transfer-benchmark.py` now works on Linux and native macOS. It accepts
`--writers`, `--receiver-jvm-arg`, `--jfr-settings`, `--external-profiler` and
`--limit-delay` for controlled diagnostics, records endpoint PIDs for attachment,
and reports time from sender launch to the first positive progress sample.
That startup field has the progress reporter's sampling granularity; the separate
startup experiment polls the newly written file every 5 ms.

The [machine-readable results](receiver-cpu-results.json) retain individual
trials, JAR digests, settings and verification outcomes. The original JAR digest
is `9a7fddd90c92436a95cfba59c2e9bbb9c26113744a746b501421476981be41cb`;
the revised sender baseline is
`0290ef7ea46c28f42cc176e17418095c49b587dfd830c0ade6afa761b95ab273`.

See [zero-copy scope](sender-zero-copy.md#current-zero-copy-scope) for the
implemented send paths, receive-discard option, and unimplemented NIC-assisted
zero-copy receive. No real-file trial uses a discard receiver.

Raw logs, CPU samples, CPU-only profile exports, benchmark scripts and measured
JARs are retained locally under `target/receiver-cpu/` (ignored build artifacts).
`candidate.jar` there is the **rejected queue-default experiment**, not the final
production artifact; `mapped.jar` and `rejected-mapped-source/` are also rejected.
JFR recordings and full Instruments traces remain outside the repository; the
archive excludes their environment-variable metadata. Generated multi-GiB
fixtures are not part of the report.

## Final verification

- Native ARM macOS/JDK 21: `mvn -o -q verify` — 20 passed, 8 skipped.
- Docker/Linux/JDK 21: offline `mvn verify -Dfdt.test.skipRxCopy=true
  -DargLine=--add-opens=java.base/sun.nio.ch=ALL-UNNAMED` — 30 passed, 2 skipped.
  The non-Linux rejection test and opt-in direct-I/O test were skipped.
- Coordinator: 29 tests passed; test setup no longer loads the user's saved
  configuration. Automatic-port validation and omission from launch commands
  are covered.
- Mixed-version ordinary file copies passed in both directions between the
  pre-change revised sender JAR and the final JAR, with complete byte comparison.
- The iperf extension Dockerfile built successfully and reports iperf 3.22.
- Python compilation and `git diff --check` passed in the relevant repositories.

The final JAR SHA-256 is
`77ba6cf60eba54e7dd9e8b5263e6a78b84877d606c19083f80dbfe84d323c7d5`;
a copy is retained at `target/receiver-cpu/final.jar`. Its socket-reader,
disk-writer, disk-writer-manager, file-writer-session and base attachment class
files are byte-identical to the revised sender baseline. There is no mapped
receiver class in the final JAR. This investigation did not validate an
additional default receiver CPU reduction; it rejected changes that risked
making high-load performance worse. Physical 400G, NIC ZCRx, NUMA and sustained
cold-storage acceptance remain unmeasured here.
