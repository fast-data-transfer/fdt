/*
 * $Id$
 */
package lia.util.net.copy;

import lia.util.net.common.*;
import lia.util.net.copy.disk.DiskReaderManager;
import lia.util.net.copy.disk.DiskReaderTask;
import lia.util.net.copy.filters.Postprocessor;
import lia.util.net.copy.filters.Preprocessor;
import lia.util.net.copy.filters.ProcessorInfo;
import lia.util.net.copy.transport.*;

import java.io.File;
import java.io.FileNotFoundException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The "reader" session; it will send data over the wire
 *
 * @author ramiro
 */
public class FDTReaderSession extends FDTSession implements FileBlockProducer {

    public static final long END_RCV_WAIT_DELAY = TimeUnit.SECONDS.toNanos(120);
    /**
     * Logger used by this class
     */
    private static final Logger logger = Logger.getLogger(FDTReaderSession.class.getName());
    private static final DiskReaderManager diskManager = DiskReaderManager.getInstance();
    private static final Config config = Config.getInstance();
    private static final int MAX_TAKE_POLL_ITER = Config.getMaxTakePollIter();
    public final BlockingQueue<FileBlock> fileBlockQueue;
    private final TreeMap<Integer, ArrayList<DiskReaderTask>> readersMap;
    private final boolean isFileList;
    private final AtomicBoolean finalCleaupExecuted = new AtomicBoolean(false);
    private final AtomicBoolean finishNotifiedExecuted = new AtomicBoolean(false);
    private volatile ExecutorService execService;
    private String remoteDir;
    private boolean backupDestination;
    private boolean recursive;
    private int totalFileBlocks = 0;
    private ProcessorInfo processorInfo;
    private int readersCount = 1;

    /**
     * LOCAL SESSION - look in the Config
     *
     * @throws Exception
     */
    public FDTReaderSession(int transferPort) throws Exception {
        this(transferPort, clientSessionId(), null);
    }

    FDTReaderSession(int transferPort, UUID id, FDTSessionConfigMsg request) throws Exception {
        super(FDTSession.CLIENT, transferPort, request == null ? config.getHostName() : request.destinationIP, id);
        SessionReports.started(this);
        final int rMul = Integer.getInteger("fdt.rQueueM", 2);
        final int avProcProp = Integer.getInteger("fdt.avProc", 1);
        final int avProcMax = Math.max(avProcProp, Utils.availableProcessors());
        fileBlockQueue = new ArrayBlockingQueue<>(avProcMax * rMul);
        readersMap = new TreeMap<>();
        if (!isNetTest) diskManager.addSession(this);
        this.remoteDir = request == null ? config.getDestinationDir() : request.destinationDir;
        this.recursive = request == null ? config.isRecursive() : request.recursive;
        this.isFileList = request == null ? config.getConfigMap().containsKey("-fl")
                : request.sourceFileList != null || request.remappedFileLists != null;
        this.backupDestination = request == null
                ? config.getConfigMap().containsKey("-backupDestination") : request.backupDestination;
        this.monID = config.getMonID();
        readersCount = config.getReadersCount();

        if (readersCount <= 0) {
            readersCount = 1;
        }

        try {
            if (request == null) localInit();
            else internalInit(request.fileLists, request.remappedFileLists);
        } catch (Exception failure) {
            close("Source initialization failed", failure);
            throw failure;
        }
    }

    /**
     * REMOTE SESSION - wait for init()
     *
     * @param ctrlChannel
     * @throws Exception
     */
    public FDTReaderSession(ControlChannel ctrlChannel) throws Exception {
        super(ctrlChannel, FDTSession.SERVER);
        SessionReports.started(this);
        fileBlockQueue = new ArrayBlockingQueue<FileBlock>(Utils.availableProcessors() * 2);
        readersMap = new TreeMap<Integer, ArrayList<DiskReaderTask>>();

        this.remoteDir = (String) ctrlChannel.remoteConf.get("-d");
        this.recursive = (ctrlChannel.remoteConf.get("-r") != null);
        this.isFileList = (ctrlChannel.remoteConf.get("-fl") != null);

        this.monID = (String) this.controlChannel.remoteConf.get("-monID");

        readersCount = config.getReadersCount();

        if (readersCount <= 0) {
            readersCount = 1;
        }

        String srReadersCount = (String) ctrlChannel.remoteConf.get("-rCount");

        int rReadersCount = readersCount;

        if (srReadersCount != null) {
            try {
                rReadersCount = Integer.parseInt(srReadersCount);
            } catch (Throwable t) {
                rReadersCount = readersCount;
            }
        }

        readersCount = Math.max(1, rReadersCount);

        if (!isNetTest) diskManager.addSession(this);
    }

    static void prepareRequest(FDTSessionConfigMsg request) throws java.io.IOException {
        if (request.sourceFileList != null) {
            List<String> paths = new ArrayList<>();
            List<String> remapped = new ArrayList<>();
            for (String line : java.nio.file.Files.readAllLines(java.nio.file.Paths.get(request.sourceFileList))) {
                if (line.trim().isEmpty()) continue;
                String[] parts = line.split(Config.REGEX_REMAP_DELIMITER, -1);
                if (parts.length > 2 || parts[0].trim().isEmpty()
                        || (parts.length == 2 && parts[1].trim().isEmpty())) {
                    throw new java.io.IOException("Invalid source file-list entry");
                }
                paths.add(parts[0]);
                remapped.add(parts.length == 2 ? parts[1] : null);
            }
            request.fileLists = paths.toArray(new String[0]);
            request.remappedFileLists = remapped.toArray(new String[0]);
        }
        if (request.fileLists == null || request.fileLists.length == 0) {
            throw new java.io.IOException("No source paths supplied");
        }
        for (String path : request.fileLists) {
            File source = new File(path);
            if (!source.isFile() && !(request.recursive && source.isDirectory())) {
                throw new java.io.IOException("Missing or unsupported source: " + path);
            }
        }
    }

    private void localInit() throws Exception {

        final String[] fileList = config.getFileList();
        final String[] remappedFileList = config.getRemappedFileList();
        this.recursive = config.isRecursive();

        internalInit(fileList, remappedFileList);
    }

    private void internalInit(final String[] fileList, final String[] remappedFileList) throws Exception {
        if (isNetTest) {
            sendNetTestConfiguration();
            return;
        }
        final boolean isFiner = logger.isLoggable(Level.FINER);
        final boolean isFine = isFiner || logger.isLoggable(Level.FINE);

        if (isFiner) {
            logger.log(Level.FINER, "\n\n FDTReaderSession - internalInit ENTER \n\n FileList:\n"
                    + Arrays.toString(fileList) + "\n\nRemappedFileList:\n" + Arrays.toString(remappedFileList));
        }

        int filtersCount = 0;
        final ProcessorInfo info = new ProcessorInfo();
        final long sTime = System.nanoTime();

        try {
            final String preProcessFiltersProp = config.getPreFilters();

            if ((preProcessFiltersProp == null) || (preProcessFiltersProp.length() == 0)) {
                if (isFine) {
                    logger.log(Level.FINE, "No FDT Preprocess Filters defined");
                }
            } else {
                String[] preProcessFilters = preProcessFiltersProp.split(",");
                if ((preProcessFilters == null) || (preProcessFilters.length == 0)) {
                    logger.log(Level.WARNING, "Cannot understand -preFilters option!");
                } else {
                    filtersCount = preProcessFilters.length;

                    info.fileList = new String[fileList.length];
                    info.destinationDir = (this.remoteDir == null) ? config.getDestinationDir()
                            : this.remoteDir;
                    info.remoteAddress = this.controlChannel.remoteAddress;
                    info.remotePort = this.controlChannel.remotePort;
                    info.recursive = this.recursive;

                    System.arraycopy(fileList, 0, info.fileList, 0, fileList.length);

                    for (final String filterName : preProcessFilters) {
                        preProcess(info, filterName);
                    }
                }
            }
        } finally {
            StringBuilder sb = new StringBuilder();
            if (filtersCount > 0) {
                sb.append("[ FDTReaderSession ] Preprocessing: ").append(filtersCount).append(" filters in ")
                        .append(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sTime)).append(" ms");
            } else {
                sb.append("[ FDTReaderSession ] No pre processing filters defined/processed.");
            }
            logger.log(Level.INFO, sb.toString());
        }

        Map<String, String> initialMapping = new HashMap<String, String>();
        List<String> newFileList = new ArrayList<String>();
        Map<String, String> newRemappedFileList = new HashMap<String, String>();

        if (filtersCount > 0) {
            this.processorInfo = info;
            this.remoteDir = info.destinationDir;
            newFileList = new ArrayList<>(info.fileList.length);
            newFileList.addAll(Arrays.asList(info.fileList));
        } else {
            if (recursive) {

                final int len = fileList.length;
                for (int iter = 0; iter < len; iter++) {
                    final String fName = fileList[iter];
                    final String remappedFName = (remappedFileList == null) ? null : remappedFileList[iter];
                    // System.out.println(" ==== START fName ==== " + fName);
                    List<String> tmpFL = new ArrayList<String>();
                    List<String> tmpRFL = new ArrayList<String>();
                    Utils.getRecursiveFiles(fName, remappedFName, tmpFL, tmpRFL);
                    if (!isFileList) {
                        for (String ffName : tmpFL) {
                            String parent = initialMapping.get(ffName);
                            if (parent != null) {
                                if (fName.length() > parent.length()) {
                                    parent = fName;
                                }
                            } else {
                                parent = fName;
                            }
                            if (new File(parent).isDirectory()) {
                                initialMapping.put(new File(ffName).getAbsolutePath(),
                                        new File(parent).getAbsolutePath());
                            }
                        }
                    }
                    newFileList.addAll(tmpFL);
                    int c = 0;
                    for (String fname : tmpFL) {
                        newRemappedFileList.put(new File(fname).getAbsolutePath(), tmpRFL.get(c++));
                    }
                }
            } else {
                newFileList = Arrays.asList(fileList);
                int c = 0;
                if (remappedFileList != null) {
                    for (String f : newFileList) {
                        if (new File(f).isFile()) {
                            newRemappedFileList.put(new File(f).getAbsolutePath(), remappedFileList[c++]);
                        }
                    }
                } else {
                    newRemappedFileList = null;
                }
            }
        }

        final FileChannelProvider fcp = Config.getInstance().getFileChannelProviderFactory()
                .newReaderFileChannelProvider(this);

        for (final String fName : newFileList) {
            if (!new File(fName).exists()) {
                logger.warning("File listed in file list does not exist! " + fName);
                controlChannel.sendCtrlMessage(new CtrlMsg(CtrlMsg.FILE_NOT_FOUND, fName));
                controlChannel.emptyMsgQueue();
                throw new FileNotFoundException("File does not exist! " + fName);
            }
                FileReaderSession frs = new FileReaderSession(fName, this, isLoop, fcp);
                fileSessions.put(frs.sessionID, frs);
                setSessionSize(sessionSize() + frs.sessionSize());

        }

        buildPartitionMap();
        int size = partitionsMap.size();

        if (size == 0) {
            throw new FDTProcolException("\n\nERROR: Cannot identify partition map for the specified fileList: "
                    + Arrays.toString(fileList) + " No such file or directory ??");
        }

        if (isFiner) {
            logger.log(Level.FINER,
                    "\n\n FDTReaderSession - internalInit FINISHED - sendingRemoteSessions \n\n initialMapping:\n"
                            + initialMapping + "\n\n newRemappedFileList:\n" + newRemappedFileList);
        }

        sendRemoteSessions(initialMapping, newRemappedFileList);
    }

    private void preProcess(ProcessorInfo processorInfo, String filterName) throws Exception {
        boolean searchElsewhere = false;
        Preprocessor preprocessor = null;
        try {
            preprocessor = (Preprocessor) (Class.forName("lia.util.net.copy.filters.examples." + filterName).newInstance());
        } catch (ClassNotFoundException e) {
            searchElsewhere = true;
        }
        if (searchElsewhere) {
            try {
                String userDirectory = System.getProperty("user.dir");
                File filter = new File(userDirectory + File.separator + "plugins" + File.separator);
                logger.log(Level.FINER, "Trying to load plugin from 'plugins' directory. " + filter.toString());

                URL url = filter.toURL();
                URL[] urls = new URL[]{url};
                ClassLoader cl = new URLClassLoader(urls);
                Class cls = cl.loadClass(filterName);

                preprocessor = (Preprocessor) cls.newInstance();
            } catch (Exception e) {
                logger.log(Level.FINER, "Failed to load filter from external plugins directory. " + e);
                preprocessor = (Preprocessor) (Class.forName(filterName).newInstance());
            }
        }
        if (preprocessor != null) {
            preprocessor.preProcessFileList(processorInfo, this.controlChannel.subject);
        }
    }

    @Override
    public long getSize() {
        return sessionSize();
    }

    private void sendRemoteSessions(final Map<String, String> initialMapping, Map<String, String> newRemappedFileList)
            throws Exception {
        FDTSessionConfigMsg sccm = new FDTSessionConfigMsg();

        sccm.destinationDir = this.remoteDir;
        sccm.recursive = recursive;
        sccm.backupDestination = backupDestination;

        int count = fileSessions.size();

        sccm.fileIDs = new UUID[count];
        sccm.fileLists = new String[count];
        sccm.remappedFileLists = new String[count];
        sccm.fileSizes = new long[count];
        sccm.lastModifTimes = new long[count];

        count = 0;
        for (Map.Entry<UUID, FileSession> entry : fileSessions.entrySet()) {

            FileSession fs = entry.getValue();

            sccm.fileIDs[count] = fs.sessionID;

            if (isFileList) {
                sccm.fileLists[count] = fs.fileName;
                sccm.remappedFileLists[count] = (newRemappedFileList == null) ? null
                        : newRemappedFileList.get(fs.fileName);
            } else if (initialMapping.size() == 0) {
                sccm.fileLists[count] = fs.getFile().getName();
            } else {
                String parent = initialMapping.get(fs.fileName);
                String name = fs.fileName;

                if ((parent != null) && (parent.length() < name.length())) {
                    name = name.substring(parent.length() - new File(parent).getName().length());
                }

                if (parent == null) {
                    name = fs.getFile().getName();
                }

                sccm.fileLists[count] = name;
            }
            sccm.fileSizes[count] = fs.sessionSize;
            sccm.lastModifTimes[count] = fs.lastModified;

            count++;
        }

        controlChannel.sendCtrlMessage(new CtrlMsg(CtrlMsg.FINAL_FDTSESSION_CONF, sccm));

        setCurrentState(FINAL_CONF_SENT);
    }

    private void sendNetTestConfiguration() throws Exception {
        FDTSessionConfigMsg benchmark = new FDTSessionConfigMsg();
        // Older receivers wait for a synthetic file session before starting data I/O.
        benchmark.destinationDir = FileSession.DEV_NULL_FILENAME;
        benchmark.fileLists = new String[]{"zero"};
        benchmark.fileIDs = new UUID[]{UUID.randomUUID()};
        benchmark.fileSizes = new long[]{-1};
        benchmark.lastModifTimes = new long[]{0};
        controlChannel.sendCtrlMessage(new CtrlMsg(CtrlMsg.FINAL_FDTSESSION_CONF, benchmark));
        setCurrentState(FINAL_CONF_SENT);
    }

    public void setControlChannel(ControlChannel controlChannel) {
        this.controlChannel = controlChannel;
    }

    public boolean finishReader(int partitionID, DiskReaderTask drt) {

        boolean bRet = true;

        synchronized (readersMap) {
            final ArrayList<DiskReaderTask> readersList = readersMap.get(partitionID);
            if (readersList != null) {
                if (!readersList.remove(drt)) {
                    bRet = false;
                    logger.log(Level.WARNING, " The DiskReaderTask ");
                }
            }
        }

        return bRet;
    }

    /**
     * @param partitionID
     */
    public void notifyReaderDown(int partitionID) {
        // TODO - not yet used
    }

    @Override
    public void finishFileSession(UUID sessionID, Throwable dCause) {
        super.finishFileSession(sessionID, dCause);
        if (finishedSessions.size() == fileSessions.size()) {
            notifySessionFinished();
        }
    }

    public void startReading() {

        StringBuilder sb = new StringBuilder();

        sb.append(" Started DiskReaderTasks for the following partions [ ");
        int idx = 0;

        if (logger.isLoggable(Level.FINEST)) {
            logger.log(Level.FINEST, " partitionsMap is: " + partitionsMap);
        }

        int readDepth = config.getReadDepth();
        int workerCount = 0;
        for (List<FileSession> files : partitionsMap.values()) {
            workerCount += readerTaskCount(files, readDepth);
        }
        if (workerCount == 0) {
            return;
        }
        execService = Utils.getStandardExecService("DiskReaderTask for " + this, workerCount,
                workerCount, new ArrayBlockingQueue<>(workerCount), Thread.NORM_PRIORITY);

        for (Entry<Integer, LinkedList<FileSession>> entry : partitionsMap.entrySet()) {
            final int partitionID = entry.getKey().intValue();

            LinkedList<FileSession> files = entry.getValue();

            int realReadersCount = readerTaskCount(files, readDepth);
            ArrayList<DiskReaderTask> readersTasks = new ArrayList<DiskReaderTask>(realReadersCount);

            ArrayList<LinkedList<FileSession>> fileSessionsReaders = new ArrayList<LinkedList<FileSession>>(
                    realReadersCount);

            if (logger.isLoggable(Level.FINE)) {
                logger.log(Level.FINE, " realReadersCount = " + realReadersCount + " for partitionID: " + partitionID);
            }

            boolean parallelFile = files.size() == 1 && realReadersCount > 1;
            if (parallelFile) {
                for (int i = 0; i < realReadersCount; i++) fileSessionsReaders.add(files);
            } else if (realReadersCount > 1) {
                FileSession[] filesArray = files.toArray(new FileSession[files.size()]);
                Arrays.sort(filesArray, new FileSessionComparator());

                if (logger.isLoggable(Level.FINER)) {
                    logger.log(Level.FINER, "Sorted FileSession-s array: " + Arrays.toString(filesArray));
                }

                int ci = 0;
                for (FileSession fs : filesArray) {
                    LinkedList<FileSession> fsessions = (ci >= fileSessionsReaders.size()) ? null
                            : fileSessionsReaders.get(ci);

                    if (fsessions == null) {
                        fsessions = new LinkedList<FileSession>();
                        fileSessionsReaders.add(fsessions);
                    }

                    fsessions.add(fs);

                    if (logger.isLoggable(Level.FINEST)) {
                        logger.log(Level.FINEST, " Added FileSession: " + fs + " for DiskReaderTask idx =  " + ci);
                    }
                    ci = (ci + 1) % realReadersCount;
                }

            } else {
                fileSessionsReaders.add(files);
            }

            java.util.concurrent.atomic.AtomicLong nextOffset =
                    parallelFile ? new java.util.concurrent.atomic.AtomicLong() : null;
            for (int i = 0; i < realReadersCount; i++) {
                final DiskReaderTask drTask = new DiskReaderTask(partitionID, idx++, fileSessionsReaders.get(i), this, nextOffset);
                readersTasks.add(drTask);
            }

            if (logger.isLoggable(Level.FINER)) {
                logger.log(Level.FINER, " ReadersTasks for partitionID: " + partitionID + ": " + readersTasks);
            }

            List<DiskReaderTask> tasksToStart = new ArrayList<>(readersTasks);
            synchronized (readersMap) {
                readersMap.put(partitionID, readersTasks);
            }
            for (DiskReaderTask task : tasksToStart) {
                execService.submit(task);
            }
            sb.append(partitionID).append(" ");
        }

        sb.append("] for FDTSession: ").append(sessionID);

        logger.log(Level.INFO, sb.toString());

    }

    private int readerTaskCount(List<FileSession> files, int readDepth) {
        if (readDepth > 1 && files.size() == 1 && !useFileRanges() && !isLoop && !config.computeMD5()
                && files.get(0) instanceof FileReaderSession
                && ((FileReaderSession) files.get(0)).supportsPositionalReads()) {
            long blocks = 1 + (files.get(0).sessionSize() - 1) / payloadBufferSize();
            return (int) Math.min(readDepth, blocks);
        }
        return Math.min(readersCount, files.size());
    }

    public boolean useFileRanges() {
        return config.useSendfile() && !isNetTest && !isLoop && !useFixedBlockSize
                && !config.computeMD5() && !config.isThrottlingEnabled() && "buffered".equals(config.getDiskIO());
    }

    private boolean doPostProcessing() throws Exception {

        if (!postProcessingDone.compareAndSet(false, true)) {
            return false;
        }

        final long sTime = System.nanoTime();
        int filtersCount = 0;

        try {
            logger.log(Level.INFO, "[ FDTReaderSession ] Post Processing started");
            final String postProcessFiltersProp = config.getPostFilters();

            if ((postProcessFiltersProp == null) || (postProcessFiltersProp.length() == 0)) {
                if (logger.isLoggable(Level.FINE)) {
                    logger.log(Level.FINE, " [ FDTReaderSession ] No FDT PostProcessor Filters defined");
                }
            } else {
                final String[] postProcessFilters = postProcessFiltersProp.split(",");
                if ((postProcessFilters == null) || (postProcessFilters.length == 0)) {
                    logger.log(Level.WARNING, "Cannot understand -postFilters");
                } else {
                    filtersCount = postProcessFilters.length;

                    for (final String filterName : postProcessFilters) {
                        Postprocessor preprocessor = (Postprocessor) (Class.forName(filterName).newInstance());
                        preprocessor.postProcessFileList(this.processorInfo, this.controlChannel.subject, downCause(),
                                downMessage());
                    }

                }
            }
        } finally {
            StringBuffer sb = new StringBuffer();
            if (filtersCount > 0) {
                sb.append("[ FDTReaderSession ] Postprocessing: ").append(filtersCount).append(" filters in ")
                        .append(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sTime)).append(" ms");
            } else {
                sb.append("[ FDTReaderSession ] No post processing filters defined/processed.");
            }
            logger.log(Level.INFO, sb.toString());
        }

        return (filtersCount > 0);
    }

    private void notifySessionFinished() {

        if (finishNotifiedExecuted.compareAndSet(false, true)) {
            StringBuilder downNotif = null;

            try {
                if (downMessage() != null || downCause() != null) {

                    downNotif = new StringBuilder();

                    if (downMessage() != null) {
                        downNotif.append("Down message: ").append(downMessage()).append("\n");
                    }

                    if (downCause() != null) {
                        downNotif.append("Down cause:\n").append(Utils.getStackTrace(downCause())).append("\n");
                    }
                }
            } catch (Throwable t1) {
                if (logger.isLoggable(Level.FINE)) {
                    logger.log(Level.FINE,
                            "[ FDTReaderSession ] [ notifySessionFinished ]  Got exception building the remote notify message",
                            t1);
                }
            }

            try {
                controlChannel.sendCtrlMessage(
                        new CtrlMsg(CtrlMsg.END_SESSION, (downNotif == null) ? md5Sums : downNotif.toString()));
            } catch (Throwable t1) {
                logger.log(Level.WARNING,
                        " [ FDTReaderSession ] [ notifySessionFinished ] got exception sending END_SESSION message",
                        t1);
            }
        }
    }

    private void finalCleanup() {
        if (finalCleaupExecuted.compareAndSet(false, true)) {
            final boolean isFiner = logger.isLoggable(Level.FINER);
            final boolean isFine = isFiner || logger.isLoggable(Level.FINE);

            try {
                final long sTime = System.nanoTime();
                if (isNetTest && transportProvider != null) transportProvider.stopNetTestStreams();
                notifySessionFinished();
                while (!isNetTest && downMessage() == null && downCause() == null && (currentState() & END_RCV) != END_RCV) {
                    try {
                        Thread.sleep(1000);
                        notifySessionFinished();
                    } catch (InterruptedException ie) {
                        Thread.interrupted();
                    } catch (Throwable t) {
                        if (isFine) {
                            logger.log(Level.FINE, "[finalCleanup] exception notifying sessionFinished. Cause", t);
                        }
                    }

                    if (controlChannel.isSocketClosed()) {
                        break;
                    }

                    if ((System.nanoTime() - sTime) > END_RCV_WAIT_DELAY) {
                        logger.log(Level.WARNING,
                                " Remote FDT Writer session went down since we finished reading. The session will finish");
                        break;
                    }
                }
            } catch (Throwable t) {
                if (isFine) {
                    logger.log(Level.FINE, "[finalCleanup] exception notifying sessionFinished. Cause", t);
                }
            }

            if (isFiner) {
                logger.log(Level.FINER, "\n\n\n [ FDTReaderSession ]  [ finalCleanup ]   EXECUTING !!!!!!!!!!! \n\n");
            }

            // for logging the time the transfer completed
            final Date endDate = new Date();

            NetloggerRecord nlrec = new NetloggerRecord();
            nlrec.setBlock(payloadBufferSize());
            nlrec.setBuffer(Math.max(0, config.getSockBufSize()));
            if (downCause() == null && downMessage() == null) {
                nlrec.setCode("226");  // = "Closing data connection. Requested file action successful."
            } else {
                nlrec.setCode("426");  // = "Connection closed; transfer aborted."
            }
            nlrec.setCompleted(endDate);
            nlrec.setDestination(controlChannel.remoteAddress);
            nlrec.setHost(controlChannel.localAddress());
            nlrec.setNbytes(isNetTest && transportProvider != null ? transportProvider.getTotalBytes() : getTotalBytes());
            nlrec.setStart(new Date(startTimeMillis));
            if (getTransportProvider() != null) {
                nlrec.setStreams(getTransportProvider().getNumberOfStreams());
            }
            nlrec.setType("RETR");

            logger.info(nlrec.toULMString());

            // log final statistics
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("\n\nFDTReaderSession ( ").append(sessionID);
                if (monID != null) {
                    sb.append(" / ").append(monID);
                }
                sb.append(" ) final stats:");
                sb.append("\n Started: ").append(new Date(startTimeMillis));
                sb.append("\n Ended:   ").append(endDate);
                long period = System.nanoTime() - startTimeNanos;
                sb.append("\n Transfer period:   ")
                        .append(Utils.getETA(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startTimeNanos)));
                sb.append("\n TotalBytes: ").append(getTotalBytes());
                if (transportProvider != null) {
                    sb.append("\n TotalNetworkBytes: ").append(transportProvider.getUtilBytes());
                    try {
                        if (!Utils.updateTotalReadCounter(transportProvider.getUtilBytes())) {
                            if (logger.isLoggable(Level.FINEST)) {
                                logger.log(Level.FINEST,
                                        " [ FDTReaderSession ] Unable to update the contor in the update file.");
                            }
                        }
                    } catch (Throwable tu) {
                        if (logger.isLoggable(Level.FINEST)) {
                            logger.log(Level.FINEST,
                                    " [ FDTReaderSession ] Unable to update the contor in the update file. Cause: ",
                                    tu);
                        }
                    } finally {
                        transportProvider.close(downMessage(), downCause());
                    }
                } else {
                    sb.append("\n TotalNetworkBytes: 0");
                }
                sb.append("\n Exit Status: ")
                        .append(((downCause() == null) && (downMessage() == null)) ? "OK" : "Not OK");
                sb.append("\n");
                logger.info(sb.toString());
                System.out.println(sb.toString());
                if (config.getMonitor().equals(Config.OPENTSDB)) {
                    MonitoringUtils monUtils = new MonitoringUtils(config, this);
                    monUtils.monitorEndStats(((downCause() == null) && (downMessage() == null)),getTotalBytes(), transportProvider.getUtilBytes(),
                            startTimeMillis,  endDate.getTime(), period, "Readers");
                }
            } catch (Throwable t) {
                logger.log(Level.WARNING,
                        "[ FDTReaderSession ] [ finalCleanup ] [ HANDLED ] Exception getting final statistics. Smth went dreadfully wrong!",
                        t);
            }

            try {
                for (final FileSession fileSession : fileSessions.values()) {
                    try {
                        fileSession.close(downMessage(), downCause());
                    } catch (Throwable ign) {
                        if (isFiner) {
                            logger.log(Level.FINER, "finalCleanup - exception closing file. Cause: ", ign);
                        }
                    }
                }
            } catch (Throwable ignore) {
                if (isFiner) {
                    logger.log(Level.FINER, "finalCleanup - exception closing files. Cause: ", ignore);
                }
            }

            try {
                if (!isNetTest) doPostProcessing();
            } catch (Throwable t) {
                logger.log(Level.WARNING, "\n [ FDTReaderSession ] Got exception in postProcessing", t);
            }

            try {
                final ControlChannel controlChannel = this.controlChannel;
                if (controlChannel != null) {
                    controlChannel.close(downMessage(), downCause());
                }
            } catch (Throwable ignore) {
                if (isFiner) {
                    logger.log(Level.FINER, "finalCleanup - exception closing control channel. Cause: ", ignore);
                }
            }

            final ExecutorService execService = this.execService;
            if (execService != null) {
                try {
                    execService.shutdown();
                    execService.awaitTermination(10, TimeUnit.SECONDS);
                } catch (Throwable ignore) {
                    if (isFiner) {
                        logger.log(Level.FINER, "finalCleanup - exception closing executor service. Cause: ", ignore);
                    }
                } finally {
                    execService.shutdownNow();
                }
            }

            try {
                diskManager.removeSession(this, downMessage(), downCause());
            } catch (Throwable ignore) {
                if (isFiner) {
                    logger.log(Level.FINER, "finalCleanup - exception removing session from diskManager. Cause: ",
                            ignore);
                }
            }

            try {
                final int retBufs = Utils.drainFileBlockQueue(fileBlockQueue);
                if (isFiner) {
                    logger.log(Level.FINER, "finalCleanup - recovered " + retBufs + " buffers");
                }
            } catch (Throwable t) {
                logger.log(Level.WARNING,
                        "\n\n [ FDTReaderSession ] [ HANDLED ] exception returning buffers to pool \n\n ", t);
            }

            try {
                FDTSessionManager.getInstance().finishSession(sessionID, downMessage(), downCause());
            } catch (Throwable ignore) {
                if (isFiner) {
                    logger.log(Level.FINER, "finalCleanup - exception closing session in FDTSessionManager. Cause: ",
                            ignore);
                }
            }
        }
    }

    @Override
    protected void internalClose() throws Exception {

        if (logger.isLoggable(Level.FINER)) {
            logger.log(Level.FINER, " [ FDTReaderSession ] enters internalClose downMsg: " + downMessage()
                    + " ,  downCause: " + downCause());
        }
        try {
            super.internalClose();
        } catch (Throwable t) {
            logger.log(Level.WARNING, " [ FDTReaderSession ] [ HANDLED ] internalClose exception in base class.", t);
        }

        final String downMessage = downMessage();
        final Throwable downCause = downCause();

        if ((downMessage != null) || (downCause != null)) {
            final String downLogMsg = (downMessage == null) ? "N/A" : downMessage;
            logger.log(Level.INFO, "\nThe FDTReaderSession ( " + sessionID + " ) finished with error(s). downMsg: "
                    + downLogMsg + " downCause:", downCause());
            try {
                finalCleanup();
            } catch (Throwable t) {
                if (logger.isLoggable(Level.FINER)) {
                    logger.log(Level.FINER, "[internalClose] Exception in finalCleanup. Cause: ", t);
                }
            }
        } else {
            Runnable r = new Runnable() {

                @Override
                public void run() {
                    finalCleanup();
                }
            };

            Utils.getMonitoringExecService().schedule(r, 3, TimeUnit.SECONDS);
        }
    }

    @Override
    public void handleInitFDTSessionConf(CtrlMsg ctrlMsg) throws Exception {

        FDTSessionConfigMsg sccm = (FDTSessionConfigMsg) ctrlMsg.message;

        this.remoteDir = sccm.destinationDir;
        this.recursive = sccm.recursive;
        this.backupDestination = sccm.backupDestination;

        if (sccm.sessionLogId != null) {
            String path = new File(config.getSessionDirectory(), sccm.sessionLogId + ".log").getPath();
            internalInit(new String[]{path}, null);
        } else {
            internalInit(sccm.fileLists, sccm.remappedFileLists);
        }
    }

    @Override
    public void handleFinalFDTSessionConf(CtrlMsg ctrlMsg) throws Exception {
        if (!(ctrlMsg.message instanceof UUID[])) {
            FDTProcolException fpe = new FDTProcolException(
                    "Illegal message FINAL_FDT_CONF in ReaderSesssion without UUID[] as atttach. " + ctrlMsg.message);
            fpe.fillInStackTrace();
            throw fpe;
        }

        UUID[] finishedSessions = (UUID[]) (ctrlMsg.message);
        for (UUID fSession : finishedSessions) {
            final FileSession fs = fileSessions.get(fSession);
            if (fs != null) {
                addAndGetUtilBytes(fs.sessionSize);
                addAndGetTotalBytes(fs.sessionSize);
            } else {
                logger.log(Level.WARNING, " No such UUID: " + fSession
                        + " received from remote FDTWriterSession in local fileSessions list");
            }
            finishFileSession(fSession, null);
        }

    }

    @Override
    public void handleEndFDTSession(CtrlMsg ctrlMsg) throws Exception {

        if (logger.isLoggable(Level.FINER)) {
            logger.log(Level.FINER,
                    "\n\n\n\n\n\n ---------------- [ FDTReaderSession ] handleEndFDTSession. Msg: " + ctrlMsg.message);
        }

        String remoteDownMsg = null;
        try {
            // SO I can close now ... wherever the status was before
            if ((ctrlMsg.message != null) && (ctrlMsg.message instanceof String)) {
                remoteDownMsg = (String) ctrlMsg.message;
                close(remoteDownMsg, null);
                logger.log(Level.WARNING, "\n\n [ FDTReaderSession ] Remote FDTWriterSession for session [ " + sessionID
                        + " ] finished with errors:\n" + remoteDownMsg + "\n");
            } else {
                // everything went fine :)
                logger.log(Level.INFO,
                        "[ FDTReaderSession ] Remote FDTWriterSession for session [ " + sessionID + " ] finished OK!");
                close(null, null);
            }
        } finally {
            close((remoteDownMsg != null) ? remoteDownMsg : downMessage(), downCause());
        }
    }

    /**
     * @param ctrlMsg
     */
    @Override
    public void handleStartFDTSession(CtrlMsg ctrlMsg) throws Exception {
        // I will start the TransportProvider ... if every thing works as
        // expected I will start sending
        if (ctrlMsg.tag == CtrlMsg.REMOTE_TRANSFER_PORT) {
            transferPort = (int) ctrlMsg.message;
        }

        boolean sendCookie = true;
        if (role == CLIENT) {
            sendCookie = false;
            transportProvider = new TCPSessionWriter(this, controlChannel.remoteAddress,
                    transferPort, config.getSockNum());
        } else {
            transportProvider = new TCPSessionWriter(this);
        }
        if (transportProvider.usesRdma()) {
            transportProvider.connectRdma(controlChannel.remoteAddress, (Integer) ctrlMsg.message);
            controlChannel.sendCtrlMessage(new CtrlMsg(CtrlMsg.START_SESSION, transferPort));
            setCurrentState(TRANSFERING);
            return;
        }
        controlChannel.sendCtrlMessage(new CtrlMsg(CtrlMsg.START_SESSION, transferPort));
        // I'm still in sync ... if smth goes wrong the state will not be set
        setCurrentState(START_SENT);

        if (config.getMonitor().equals(Config.OPENTSDB)) {
            MonitoringUtils monUtils = new MonitoringUtils(config, this);
            monUtils.monitorStart(System.currentTimeMillis(), "Readers");
        }

        if (!isNetTest) startReading();

        setCurrentState(TRANSFERING);
        transportProvider.startTransport(sendCookie);
    }

    @Override
    public void transportWorkerDown() throws Exception {
        // fileBlockQueue.offer(FileBlock.EOF_FB);
        close("wroker down", null);
    }

    @Override
    public FileBlock take() throws InterruptedException {

        FileBlock fb = null;
        // try a spinning poll(), avoid signaling
        for (int i = 0; i < MAX_TAKE_POLL_ITER; i++) {
            fb = fileBlockQueue.poll();
            if (fb != null) {
                return fb;
            }
        }

        fb = fileBlockQueue.take();
        if (fb != null) {
            totalFileBlocks++;
        }
        return fb;
    }

    @Override
    public FileBlock poll() {
        final FileBlock fb = fileBlockQueue.poll();
        if (fb != null) {
            totalFileBlocks++;
        }
        return fb;
    }

    @Override
    public FileBlock poll(long delay, TimeUnit unit) throws InterruptedException {
        FileBlock fb = null;
        fb = fileBlockQueue.poll(delay, unit);

        if (fb != null) {
            totalFileBlocks++;
        }

        if (logger.isLoggable(Level.FINEST)) {
            logger.log(Level.FINEST,
                    " Polling for FileBlock qSize: " + fileBlockQueue.size() + " processedFBS: " + totalFileBlocks);
        }

        return fb;
    }

    private static class FileSessionComparator implements Comparator<FileSession> {

        @Override
        public int compare(FileSession fileSession1, FileSession fileSession2) {
            logger.log(Level.FINEST, "[ FileSessionComparator ] Comparing " + fileSession1.fileName + " and " + fileSession2.fileName);
            if (fileSession1.fileName.equals(fileSession2.fileName)) {
                if (fileSession1.sessionSize < fileSession2.sessionSize) {
                    logger.log(Level.FINEST, "[ FileSessionComparator ] Comparing session  size " + fileSession1.sessionSize + " and " + fileSession2.sessionSize);
                    return -1;
                }
                else if (fileSession1.file.length() < fileSession2.file.length())
                {
                    logger.log(Level.FINEST, "[ FileSessionComparator ] Comparing file size " + fileSession1.file.length() + " and " + fileSession2.file.length());
                    return -1;
                }
            }

            logger.log(Level.FINEST, "[ FileSessionComparator ] Return 1");
            return 1;
        }
    }
}
