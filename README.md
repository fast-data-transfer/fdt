FDT is an Application for Efficient Data Transfers which is capable of reading and writing at disk speed over wide area networks (with standard TCP). It is written in Java, runs an all major platforms and it is easy to use.

FDT is based on an asynchronous, flexible multithreaded system and is using the capabilities of the Java NIO libraries. Its main features are:

Streams a dataset (list of files) continuously, using a managed pool of buffers through one or more TCP sockets.
Uses independent threads to read and write on each physical device
Transfers data in parallel on multiple TCP streams, when necessary
Uses appropriate-sized buffers for disk I/O and for the network
Restores the files from buffers asynchronously
Resumes a file transfer session without loss, when needed
FDT can be used to stream a large set of files across the network, so that a large dataset composed of thousands of files can be sent or received at full speed, without the network transfer restarting between files.

[MORE...](https://fast-data-transfer.github.io/fdt/)

![alt tag](http://monalisa.cern.ch/FDT/img/FDT_diagram.png)

### Performance testing on Mac and Linux

Start with the [server A / server B one-line examples](docs/README-launch-examples.md)
for direct launches by case, including useful combinations and what the optional
Python loopback harness does.

See the [step-by-step performance testing README](docs/README-performance-testing.md)
for prerequisites, builds, two-host network/firewall setup, default nettest,
RAM sendfile and huge pages, iperf comparisons, NUMA placement, CPU measurements,
and verified regular-file/direct-I/O tests. It includes copyable commands for
native macOS, external Linux hosts and the optional Docker reproduction.

The [Mac default-nettest CPU investigation](docs/mac-nettest-single-stream.md)
includes the P1/P4 comparison against the Downloads JAR, kernel profiles,
and the fix for costly concurrent blocking sends on Mac loopback.

### FDT Coordinator runtime

The sibling FDT Coordinator uses the assembled `target/fdt.jar` from
`mvn package`. Its [setup guide](../FDT-Coordinator/README.md) covers the
agent launch flags, verified HTTPS management, and destination backups.

### Control and data ports

`-p` selects the known control/discovery port (default 54321). For TCP peers,
FDT now reserves an OS-assigned ephemeral data listener for each transfer when
`-tp` is omitted. A listener remains bound from reservation through transfer
completion; all parallel streams for that session share it. Five or more
concurrent transfers no longer require editing a three-port default.

To restrict data listeners, start the receiving server/agent with, for example,
`-tp 43210,43211,43212`. Only those ports are used; exhaustion fails setup rather
than falling back outside the list. Ports are released on completion or failure;
unclaimed reservations expire after 60 seconds. Explicit lists have no arbitrary
ten-port limit. Firewalls must allow the selected data ports, or the host's
ephemeral range for automatic selection. Legacy GSI discovery retains its
existing port handling.

The Coordinator's Data ports field can be left blank for automatic selection.
Existing saved lists remain explicit restrictions. Remote launch commands omit
`-tp` for a blank field.

Control messages wake a sender immediately instead of waiting for a one-second
read timeout. Connecting many data streams no longer inserts fixed sleeps;
optional `-Dfdt.bulkConnect=N -Dfdt.bulkConnectWaitMillis=1500` restores batch
throttling when a particular endpoint needs it.
