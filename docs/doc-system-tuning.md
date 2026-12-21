[[Home](index.md)]  [Documentation]  [[Performance Tests](perf-disk-to-disk.md)]

[[FDT & DDCopy](doc-fdt-ddcopy.md)]   [[Examples](doc-examples.md)]  [[Security](doc-security.md)]    [[User's Extensions](doc-user-extensions.md)]   [System Tuning]    [[FDT Monitoring](doc-opentsdb.md)]


### System Settings
##### Linux

We suggest to use newer linux distributions, or if this is not possible, update at least the kernel(2.6.20+). The newer kernels provide adequate TCP settings. We suggest to use the following settings to improve the TCP throughput, especially over long RTT links:
1. Increase the TCP buffers (newer kernels have this buffers in creased by default). Add the following lines in /etc/sysctl.conf to make the changes permanent accross reboots:

```net.core.rmem_max = 8388608```

```net.core.wmem_max = 8388608```

```net.ipv4.tcp_rmem = 4096 87380 8388608```

```net.ipv4.tcp_wmem = 4096 65536 8388608```

```net.core.netdev_max_backlog = 250000```

```net.ipv4.tcp_no_metrics_save = 1```

```net.ipv4.tcp_moderate_rcvbuf = 1```

After adding them just run the following commabd as root:
    
```#sysctl -p /etc/sysctl.conf```

The settings above will set a maximum of 8 MBytes buffers.
we suggest to use at least 4Mbytes maximum TCP buffers and a maximum of 16Mbytes should be enough. You should use reasonable values. Don't set very high values for this parameters, and especially don't set the same value for all the fields in net.ipv4.tcp_*. It's also a good practice to have the same value for net.core.r(w)mem_max with the last value in the net.ipv4.tcp_r(w)mem. Do not modify the net.ipv4.tcp_mem parameter. It is computed by the kernel at the system boot.

2. The TCP congestion protocol (if available). To check if it is available for your kernel version:

```$/sbin/sysctl net.ipv4.tcp_congestion_control```

Set it to cubic if kernel version 2.6.20+, and to scalable if older kernels.

```#sysctl -w net.ipv4.tcp_congestion_control=cubic```

To make this persistent accross reboots add the following line in /etc/sysctl.conf

```net.ipv4.tcp_congestion_control=cubic```

You may try to experiment various TCP stacks. You can list all of them using:

```$/sbin/sysctl net.ipv4.tcp_available_congestion_control```

3. Increase txqueuelen size your ethernet card

```#ifconfig eth2 txqueuelen 50000```

4. If your network infrastructure supports jumbo frames you may set the MTU size to 9000. Please notice that this setting might broke your AFS installation (newer versions of OpenAFS supports jumbo frames)

```#ifconfig eth2 mtu 9000```

You may also try to disable the TCP timestamps. On some kernel versions this setting disables the automatic window scalling:

```#sysctl -w net.ipv4.tcp_timestamps=0```

To make this setting permanent add the following line in /etc/sysctl.conf:

```net.ipv4.tcp_timestamps=0```

##### OpenSolaris

We obtained good results on OpenSolaris using these setting for the TCP buffers:

```ndd -set /dev/tcp tcp_max_buf 8388608```

```ndd -set /dev/tcp tcp_cwnd_max 4194304```

```ndd -set /dev/tcp tcp_xmit_hiwat 524288```

```ndd -set /dev/tcp tcp_recv_hiwat 524288```

This page will include other settings or operating systems in the near future.

For further comments and suggestions please send an email to: support-fdt@monalisa.cern.ch

### FDT on 400 Gb/s Linux hosts

Measure memory-to-memory first. Run the listener normally and start a client with
`-nettest -P 4 -bs 1M`. Add `-genb` to initialize the payload once with random
bytes on each sending stream. Set `-reportDelay 1` for one-second console samples.
The Coordinator can stop a benchmark after a configured duration. Use received
payload bytes for throughput and discard the warmup interval.

See the [CPU benchmark procedure](nettest-cpu-benchmark.md) for repeatable local
and Docker tests, and the [CPU investigation results](nettest-cpu-results.md) for
measured bottlenecks. Linux link-status tests can opt into a kernel-discard
receiver with `-Dfdt.nettestSkipRxCopy=true` and the documented JVM module option.
This avoids the receive copy but does not measure application payload handling.
For normal receive behavior and real file copies, use the separate
[sender copy-avoidance guide](sender-zero-copy.md) and
[sender CPU measurements](sender-cpu-results.md). Receiver profiles, rejected
copy-avoidance experiments and startup measurements are recorded in the
[receiver CPU report](receiver-cpu-results.md). The combined RAM-sendfile/discard
[CPU profile and repeated comparison](zero-copy-hotspots.md) includes exact
Docker commands, original/revised JARs and iperf results.

Compare the same two hosts, file durability settings, JVM, route, and affinity.
For each TCP configuration, run at least three trials with 10 seconds of warmup
and 60 seconds of measurement. Compare against `iperf3` and report each endpoint's
process CPU and kernel/softirq CPU per TiB. For disk tests, use `fio` to establish
storage limits, then check FDT checksums and exact lengths with a dataset larger
than page cache. At 400 Gb/s, 50 ms of RTT corresponds to 2.5 GB in flight before
protocol overhead.

`-dataBind ADDRESS` selects the local IP of outgoing data sockets. Keep
`-FDT_LISTEN ADDRESS` for the listener. `-tcpSendBuffer` and `-tcpReceiveBuffer`
set explicit local socket buffers. Omit the flags for kernel autotuning and use
`ss -tinm` to confirm the effective window and queue sizes. The sender's
`-readDepth N` allows multiple outstanding reads when one regular file is
scheduled on a partition. Compare depths before increasing them.

Pin the JVM before startup with `./fdt --numa-node N ...`. Set `FDT_JAR` to an
absolute path if the JAR is outside `target/`. For a remote SSH launch, set
`-remote '/absolute/path/to/fdt --numa-node N'`. Use the same launcher in the
agent service's start command. Compare CPU placement and memory locality
against the NIC and NVMe PCIe nodes, then inspect IRQ and RSS placement separately.

Buffered I/O is the default. To test direct I/O on a Linux JDK 21+ host, specify
`-diskIO direct` on each endpoint that should use it and choose an I/O block
size that is a multiple of the filesystem alignment. The filesystem must report
`STATX_DIOALIGN`, and this build accepts alignments up to 4 KiB. Run
`mvn test -Dfdt.test.direct=true` from the checkout on the target filesystem.
Keep sync and final-flush settings equal across runs. Try `-sendfile` separately
with immutable buffered files and compare it to the ordinary TCP sender.

Payload pools reuse memory by block size. Set `-Dfdt.payloadMemoryBytes=BYTES`
before `-jar` to reject allocations above a process-wide pool budget. Reserve
enough space for every block size used by a long-lived agent. Enable
`-Dfdt.trackBuffers=true` when diagnosing buffer ownership.

#### Experimental Linux transports

Build the two shared libraries with `make -C native` on Linux using the
liburing and rdma-core development packages. Start both peers with the
same FDT build and add `-Djna.library.path=/absolute/path/to/fdt/native`
before `-jar`.

- For routed TCP, add
  `--add-opens=java.base/sun.nio.ch=ALL-UNNAMED` to each JVM, use `-nbio`
  on both peers, and specify `-nettest -transport uring` on the client.
  The transmitter waits for the reuse notification before releasing its
  direct buffer and logs how many requests the kernel reported copying.
  This prototype has one outstanding submission per socket.
- For RDMA, use `-nettest -transport rdma -P 1` with no rate limit. The
  receiver opens an RDMA listener on the control connection's local
  address, or the address supplied by `-dataBind`. Its port and session ID
  are associated through the TCP control session. The benchmark uses one
  reliable-connected queue pair with 16 receive buffers and event-driven
  completion waits.

Use these modes to compare the network paths in isolation. The normal
file-transfer path uses TCP, including the optional `-sendfile` path.
