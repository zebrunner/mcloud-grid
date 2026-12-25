package com.zebrunner.mcloud.grid.servlets;

import com.zebrunner.mcloud.grid.GridMetrics;
import com.zebrunner.mcloud.grid.MobileRemoteProxy;
import org.apache.commons.lang3.StringUtils;
import org.openqa.grid.internal.GridRegistry;
import org.openqa.grid.internal.RemoteProxy;
import org.openqa.grid.internal.TestSlot;
import org.openqa.grid.web.servlet.RegistryBasedServlet;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The metrics of the grid in the Prometheus text format, GET /grid/admin/MetricsServlet (README.md#metrics): the devices
 * by status, the queue and the sessions read now, the counters of {@link GridMetrics} and the JVM. Only with
 * METRICS_ENABLED=true, else 404: generate_config maps it then only.
 */
public class MetricsServlet extends RegistryBasedServlet {
    private static final long serialVersionUID = 1L;
    private static final String[] STATUSES = {"free", "busy", "ignored", "down"};
    private static final String VERSION = StringUtils.defaultIfBlank(System.getenv("IMAGE_VERSION"), "dev");

    public MetricsServlet() {
        this(null);
    }

    public MetricsServlet(GridRegistry registry) {
        super(registry);
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!GridMetrics.isEnabled()) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND, "The metrics are not enabled on this grid: METRICS_ENABLED=true of the hub");
            return;
        }
        // platform -> status -> count
        Map<String, Map<String, Integer>> devices = new TreeMap<>();
        StringBuilder statuses = new StringBuilder();
        // udid -> {name, platform}: the counters of every device of the grid start at 0
        Map<String, String[]> registered = new TreeMap<>();
        for (RemoteProxy proxy : getRegistry().getAllProxies()) {
            for (TestSlot slot : proxy.getTestSlots()) {
                Map<String, Object> device = DevicesServlet.describe(proxy, slot);
                String platform = String.valueOf(device.get("platformName")).toUpperCase(Locale.ROOT);
                String status = String.valueOf(device.get("status"));
                devices.computeIfAbsent(platform, p -> new TreeMap<>()).merge(status, 1, Integer::sum);
                registered.put(String.valueOf(device.get("udid")), new String[] {String.valueOf(device.get("deviceName")), platform});
                String node = proxy instanceof MobileRemoteProxy
                        ? ((MobileRemoteProxy) proxy).getNodeLabel()
                        : proxy.getRemoteHost() == null ? "" : proxy.getRemoteHost().getHost();
                statuses.append("mcloud_grid_device_status{udid=\"").append(GridMetrics.escape(String.valueOf(device.get("udid"))))
                        .append("\",device=\"").append(GridMetrics.escape(String.valueOf(device.get("deviceName"))))
                        .append("\",platform=\"").append(GridMetrics.escape(platform))
                        .append("\",node=\"").append(GridMetrics.escape(node))
                        .append("\",status=\"").append(status).append("\"} 1\n");
            }
        }

        StringBuilder metrics = new StringBuilder();
        GridMetrics.header(metrics, "mcloud_grid_build_info", "gauge", "The version of the image of the hub.");
        metrics.append("mcloud_grid_build_info{version=\"").append(GridMetrics.escape(VERSION)).append("\"} 1\n");
        GridMetrics.header(metrics, "mcloud_grid_devices", "gauge", "Devices registered in the grid by platform and status.");
        devices.forEach((platform, byStatus) -> {
            for (String status : STATUSES) {
                metrics.append("mcloud_grid_devices{platform=\"").append(GridMetrics.escape(platform)).append("\",status=\"").append(status).append("\"} ")
                        .append(byStatus.getOrDefault(status, 0)).append('\n');
            }
        });
        GridMetrics.header(metrics, "mcloud_grid_device_status", "gauge", "The status of every device of the grid (free, busy, ignored, down), 1.");
        metrics.append(statuses);
        GridMetrics.header(metrics, "mcloud_grid_sessions", "gauge", "Sessions running in the grid.");
        metrics.append("mcloud_grid_sessions ").append(getRegistry().getActiveSessions().size()).append('\n');
        GridMetrics.header(metrics, "mcloud_grid_new_session_requests", "gauge", "New session requests waiting for a device.");
        metrics.append("mcloud_grid_new_session_requests ").append(getRegistry().getNewSessionRequestCount()).append('\n');
        GridMetrics.writeSessions(metrics, registered);
        GridMetrics.writeJvm(metrics);

        resp.setContentType("text/plain; version=0.0.4");
        resp.setCharacterEncoding("UTF-8");
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.getWriter().write(metrics.toString());
    }
}
