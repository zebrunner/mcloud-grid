package com.zebrunner.mcloud.grid;

import org.apache.commons.lang3.StringUtils;
import org.openqa.grid.internal.RemoteProxy;
import org.openqa.grid.internal.SessionTerminationReason;
import org.openqa.grid.internal.TestSession;
import org.openqa.selenium.remote.CapabilityType;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/**
 * The metrics of the sessions of the grid (README.md#metrics), an option of the farm: METRICS_ENABLED=true. Off, nothing
 * is recorded and {@link com.zebrunner.mcloud.grid.servlets.MetricsServlet} answers 404. The counters and the histograms
 * are kept in memory since the start of the hub, an event costs a few increments; the gauges of the devices and of the JVM
 * are read when the servlet is asked.
 */
public final class GridMetrics {
    /** the attribute of a session: System.nanoTime() of the moment its request got the device */
    static final String STARTED_AT = "mcloud.metrics.startedAt";
    /** the attribute of a session terminated through TerminateSessionServlet: it ends as stopped by the client */
    public static final String TERMINATED = "mcloud.metrics.terminated";

    /** the outcomes of a session: its client deleted it, it ended without the client, or its Appium session never started */
    public static final String COMPLETED = "completed";
    public static final String ABORTED = "aborted";
    public static final String NOT_STARTED = "not_started";

    // seconds: a request waits up to GRID_NEW_SESSION_WAIT_TIMEOUT (600 s), a session of a test lasts seconds to hours
    static final double[] QUEUE_WAIT_BUCKETS = {1, 5, 15, 30, 60, 120, 300, 600};
    static final double[] SESSION_DURATION_BUCKETS = {10, 30, 60, 120, 300, 600, 1200, 1800, 3600, 7200};

    private static volatile boolean enabled = "true".equalsIgnoreCase(StringUtils.trimToEmpty(System.getenv("METRICS_ENABLED")));

    private static final ConcurrentMap<String, Device> DEVICES = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String, Histogram> QUEUE_WAIT = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String, Histogram> SESSION_DURATION = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String, LongAdder> QUEUE_TIMEOUTS = new ConcurrentHashMap<>();
    // "<platform>\n<reason>" -> ended sessions
    private static final ConcurrentMap<String, LongAdder> REASONS = new ConcurrentHashMap<>();
    /** the reasons of the end of a session: the ones of Selenium in lower case and "terminated" (TerminateSessionServlet) */
    static final String[] REASON_LABELS = reasonLabels();

    private GridMetrics() {
        //hide
    }

    /**
     * @return METRICS_ENABLED of the hub
     */
    public static boolean isEnabled() {
        return enabled;
    }

    /**
     * Turns the metrics on or off instead of METRICS_ENABLED and forgets what was recorded (tests).
     */
    public static void reset(boolean value) {
        enabled = value;
        DEVICES.clear();
        QUEUE_WAIT.clear();
        SESSION_DURATION.clear();
        QUEUE_TIMEOUTS.clear();
        REASONS.clear();
    }

    /**
     * The request got the device of the session: the wait in the queue since the request came.
     */
    static void sessionStarted(TestSession session, long requestedAtMillis) {
        if (!enabled) {
            return;
        }
        session.put(STARTED_AT, System.nanoTime());
        double waited = Math.max(0, System.currentTimeMillis() - requestedAtMillis) / 1000.0;
        QUEUE_WAIT.computeIfAbsent(platformOf(session.getSlot().getCapabilities()), p -> new Histogram(QUEUE_WAIT_BUCKETS)).observe(waited);
    }

    /**
     * The session left the active sessions of the registry: its outcome and its time on the device.
     */
    static void sessionEnded(TestSession session, SessionTerminationReason reason) {
        if (!enabled) {
            return;
        }
        boolean terminated = session.get(TERMINATED) != null;
        String outcome = outcome(reason, terminated);
        Device device = device(session.getSlot().getProxy(), session.getSlot().getCapabilities());
        device.sessions.computeIfAbsent(outcome, key -> new LongAdder()).increment();
        REASONS.computeIfAbsent(device.platform + "\n" + reasonLabel(reason, terminated), key -> new LongAdder()).increment();
        Object startedAt = session.get(STARTED_AT);
        if (startedAt instanceof Long) {
            double seconds = Math.max(0, System.nanoTime() - (Long) startedAt) / 1e9;
            device.seconds.add(seconds);
            SESSION_DURATION.computeIfAbsent(device.platform, p -> new Histogram(SESSION_DURATION_BUCKETS)).observe(seconds);
        }
    }

    /**
     * The preparation of the device for a request failed (not ready, not reserved in STF): the request tries another one.
     */
    static void preparationFailed(RemoteProxy proxy) {
        if (!enabled) {
            return;
        }
        Map<String, Object> capabilities = proxy.getTestSlots().isEmpty() ? Map.of() : proxy.getTestSlots().get(0).getCapabilities();
        device(proxy, capabilities).preparationFailures.increment();
    }

    /**
     * The request left the queue without a device: it timed out (GRID_NEW_SESSION_WAIT_TIMEOUT) or its client is gone.
     */
    static void queueTimedOut(Map<String, Object> requested) {
        if (!enabled) {
            return;
        }
        QUEUE_TIMEOUTS.computeIfAbsent(Platform.fromCapabilities(requested).name(), p -> new LongAdder()).increment();
    }

    static String outcome(SessionTerminationReason reason, boolean terminated) {
        if (reason == SessionTerminationReason.CREATIONFAILED) {
            return NOT_STARTED;
        }
        return reason == SessionTerminationReason.CLIENT_STOPPED_SESSION && !terminated ? COMPLETED : ABORTED;
    }

    private static String reasonLabel(SessionTerminationReason reason, boolean terminated) {
        return terminated ? "terminated" : reason.name().toLowerCase(Locale.ROOT);
    }

    private static String[] reasonLabels() {
        SessionTerminationReason[] reasons = SessionTerminationReason.values();
        String[] labels = new String[reasons.length + 1];
        for (int i = 0; i < reasons.length; i++) {
            labels[i] = reasonLabel(reasons[i], false);
        }
        labels[reasons.length] = "terminated";
        return labels;
    }

    private static String outcomeOfLabel(String reason) {
        if ("terminated".equals(reason)) {
            return ABORTED;
        }
        return outcome(SessionTerminationReason.valueOf(reason.toUpperCase(Locale.ROOT)), false);
    }

    /**
     * The platform of the capabilities of a device as the gauges of MetricsServlet name it (ANDROID, IOS, TVOS, ...).
     */
    public static String platformOf(Map<String, Object> capabilities) {
        return String.valueOf(capabilities.get(CapabilityType.PLATFORM_NAME)).toUpperCase(Locale.ROOT);
    }

    private static Device device(RemoteProxy proxy, Map<String, Object> capabilities) {
        String udid = proxy instanceof MobileRemoteProxy ? ((MobileRemoteProxy) proxy).getUdid() : String.valueOf(proxy.getId());
        String name = proxy instanceof MobileRemoteProxy ? ((MobileRemoteProxy) proxy).getDeviceName() : udid;
        Device device = DEVICES.computeIfAbsent(String.valueOf(udid), key -> new Device());
        // the last name and platform of the udid: a device renamed in STF keeps its counters
        device.name = String.valueOf(name);
        device.platform = platformOf(capabilities);
        return device;
    }

    /**
     * Appends the counters and the histograms of the sessions in the Prometheus text format. Every device of the grid
     * (udid -> {name, platform}) and every device seen since the start has its counters, 0 before its first event, and
     * every platform of them its counters and histograms: a series that starts with its first event loses that event in
     * the increase() of Prometheus.
     */
    public static void writeSessions(StringBuilder out, Map<String, String[]> registered) {
        Map<String, String[]> devices = new TreeMap<>();
        registered.forEach((udid, labels) -> devices.put(udid, labels));
        DEVICES.forEach((udid, device) -> devices.put(udid, new String[] {device.name, device.platform}));
        Set<String> platforms = new TreeSet<>();
        devices.values().forEach(labels -> platforms.add(labels[1]));
        QUEUE_TIMEOUTS.keySet().forEach(platforms::add);
        QUEUE_WAIT.keySet().forEach(platforms::add);

        header(out, "mcloud_grid_device_sessions_total", "counter",
                "Sessions of a device that ended, by outcome: completed (the client deleted it), aborted (it ended without the client), "
                        + "not_started (Appium did not start it).");
        devices.forEach((udid, labels) -> {
            Device device = DEVICES.get(udid);
            for (String outcome : new String[] {COMPLETED, ABORTED, NOT_STARTED}) {
                LongAdder count = device == null ? null : device.sessions.get(outcome);
                out.append("mcloud_grid_device_sessions_total{").append(deviceLabels(udid, labels)).append(",outcome=\"").append(outcome)
                        .append("\"} ").append(count == null ? 0 : count.sum()).append('\n');
            }
        });
        header(out, "mcloud_grid_device_session_seconds_total", "counter",
                "Time the ended sessions of a device ran, from the device given to the request to the end, s.");
        devices.forEach((udid, labels) -> {
            Device device = DEVICES.get(udid);
            out.append("mcloud_grid_device_session_seconds_total{").append(deviceLabels(udid, labels)).append("} ")
                    .append(number(device == null ? 0 : device.seconds.sum())).append('\n');
        });
        header(out, "mcloud_grid_device_preparation_failures_total", "counter",
                "Preparations of a device for a request that failed (not ready, not reserved in STF), the request took another device.");
        devices.forEach((udid, labels) -> {
            Device device = DEVICES.get(udid);
            out.append("mcloud_grid_device_preparation_failures_total{").append(deviceLabels(udid, labels)).append("} ")
                    .append(device == null ? 0 : device.preparationFailures.sum()).append('\n');
        });
        header(out, "mcloud_grid_sessions_ended_total", "counter",
                "Sessions that ended, by platform, outcome and reason (the one of Selenium in lower case, terminated through the API).");
        for (String platform : platforms) {
            for (String reason : REASON_LABELS) {
                LongAdder count = REASONS.get(platform + "\n" + reason);
                out.append("mcloud_grid_sessions_ended_total{platform=\"").append(escape(platform)).append("\",outcome=\"")
                        .append(outcomeOfLabel(reason)).append("\",reason=\"").append(reason).append("\"} ")
                        .append(count == null ? 0 : count.sum()).append('\n');
            }
        }
        header(out, "mcloud_grid_queue_timeouts_total", "counter",
                "New session requests that left the queue without a device (timed out or the client is gone), by the requested platform.");
        for (String platform : platforms) {
            LongAdder count = QUEUE_TIMEOUTS.get(platform);
            out.append("mcloud_grid_queue_timeouts_total{platform=\"").append(escape(platform)).append("\"} ")
                    .append(count == null ? 0 : count.sum()).append('\n');
        }
        header(out, "mcloud_grid_queue_wait_seconds", "histogram", "Time a new session request waited in the queue for its device, s.");
        for (String platform : platforms) {
            QUEUE_WAIT.getOrDefault(platform, new Histogram(QUEUE_WAIT_BUCKETS)).write(out, "mcloud_grid_queue_wait_seconds", platform);
        }
        header(out, "mcloud_grid_session_duration_seconds", "histogram", "Time the ended sessions ran, s.");
        for (String platform : platforms) {
            SESSION_DURATION.getOrDefault(platform, new Histogram(SESSION_DURATION_BUCKETS))
                    .write(out, "mcloud_grid_session_duration_seconds", platform);
        }
    }

    /**
     * Appends the metrics of the JVM and of the process of the hub, read now, in the Prometheus text format.
     */
    public static void writeJvm(StringBuilder out) {
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        if (os instanceof com.sun.management.OperatingSystemMXBean) {
            header(out, "process_cpu_seconds_total", "counter", "CPU time of the hub, s.");
            out.append("process_cpu_seconds_total ")
                    .append(number(((com.sun.management.OperatingSystemMXBean) os).getProcessCpuTime() / 1e9)).append('\n');
        }
        if (os instanceof com.sun.management.UnixOperatingSystemMXBean) {
            header(out, "process_open_fds", "gauge", "Open file descriptors of the hub.");
            out.append("process_open_fds ").append(((com.sun.management.UnixOperatingSystemMXBean) os).getOpenFileDescriptorCount()).append('\n');
        }
        header(out, "process_start_time_seconds", "gauge", "Start of the hub, Unix time, s.");
        out.append("process_start_time_seconds ").append(number(ManagementFactory.getRuntimeMXBean().getStartTime() / 1000.0)).append('\n');

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        header(out, "jvm_memory_bytes_used", "gauge", "Used memory of the JVM by area, bytes.");
        out.append("jvm_memory_bytes_used{area=\"heap\"} ").append(heap.getUsed()).append('\n');
        out.append("jvm_memory_bytes_used{area=\"nonheap\"} ").append(nonHeap.getUsed()).append('\n');
        header(out, "jvm_memory_bytes_committed", "gauge", "Committed memory of the JVM by area, bytes.");
        out.append("jvm_memory_bytes_committed{area=\"heap\"} ").append(heap.getCommitted()).append('\n');
        out.append("jvm_memory_bytes_committed{area=\"nonheap\"} ").append(nonHeap.getCommitted()).append('\n');
        header(out, "jvm_memory_bytes_max", "gauge", "Maximum heap of the JVM (-Xmx), bytes.");
        out.append("jvm_memory_bytes_max{area=\"heap\"} ").append(heap.getMax()).append('\n');

        header(out, "jvm_threads_current", "gauge", "Threads of the JVM.");
        out.append("jvm_threads_current ").append(ManagementFactory.getThreadMXBean().getThreadCount()).append('\n');

        header(out, "jvm_gc_collection_seconds", "summary", "Collections of the garbage collectors of the JVM and their time, s.");
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            String name = escape(gc.getName());
            out.append("jvm_gc_collection_seconds_count{gc=\"").append(name).append("\"} ").append(Math.max(0, gc.getCollectionCount())).append('\n');
            out.append("jvm_gc_collection_seconds_sum{gc=\"").append(name).append("\"} ")
                    .append(number(Math.max(0, gc.getCollectionTime()) / 1000.0)).append('\n');
        }
    }

    public static void header(StringBuilder out, String name, String type, String help) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n')
                .append("# TYPE ").append(name).append(' ').append(type).append('\n');
    }

    public static String escape(String label) {
        return label.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static String deviceLabels(String udid, String[] labels) {
        return "udid=\"" + escape(udid) + "\",device=\"" + escape(labels[0]) + "\",platform=\"" + escape(labels[1]) + "\"";
    }

    /**
     * A number as Prometheus reads it: a whole one without the fraction, so the counters of the tests stay readable.
     */
    static String number(double value) {
        return value == Math.rint(value) && Math.abs(value) < 1e15 ? Long.toString((long) value) : Double.toString(value);
    }

    private static final class Device {
        private volatile String name;
        private volatile String platform;
        // outcome -> sessions
        private final ConcurrentMap<String, LongAdder> sessions = new ConcurrentHashMap<>();
        private final DoubleAdder seconds = new DoubleAdder();
        private final LongAdder preparationFailures = new LongAdder();
    }

    static final class Histogram {
        private final double[] bounds;
        // the count of every bucket on its own, the last one is +Inf; cumulated when written
        private final LongAdder[] counts;
        private final DoubleAdder sum = new DoubleAdder();

        Histogram(double[] bounds) {
            this.bounds = bounds;
            counts = new LongAdder[bounds.length + 1];
            for (int i = 0; i < counts.length; i++) {
                counts[i] = new LongAdder();
            }
        }

        void observe(double value) {
            int i = 0;
            while (i < bounds.length && value > bounds[i]) {
                i++;
            }
            counts[i].increment();
            sum.add(value);
        }

        void write(StringBuilder out, String name, String platform) {
            String labels = "platform=\"" + escape(platform) + "\"";
            long cumulative = 0;
            for (int i = 0; i < counts.length; i++) {
                cumulative += counts[i].sum();
                String le = i < bounds.length ? number(bounds[i]) : "+Inf";
                out.append(name).append("_bucket{").append(labels).append(",le=\"").append(le).append("\"} ").append(cumulative).append('\n');
            }
            out.append(name).append("_sum{").append(labels).append("} ").append(number(sum.sum())).append('\n');
            out.append(name).append("_count{").append(labels).append("} ").append(cumulative).append('\n');
        }
    }
}
