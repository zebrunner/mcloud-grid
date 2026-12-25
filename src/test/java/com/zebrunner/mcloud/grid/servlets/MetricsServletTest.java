package com.zebrunner.mcloud.grid.servlets;

import com.zebrunner.mcloud.grid.GridFixtures;
import com.zebrunner.mcloud.grid.GridMetrics;
import com.zebrunner.mcloud.grid.IgnoredDevices;
import com.zebrunner.mcloud.grid.MobileRemoteProxy;
import org.openqa.grid.internal.GridRegistry;
import org.openqa.grid.internal.ProxySet;
import org.openqa.grid.internal.TestSession;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public class MetricsServletTest {

    @BeforeMethod
    public void enable() {
        GridMetrics.reset(true);
    }

    @AfterMethod(alwaysRun = true)
    public void clear() {
        IgnoredDevices.clear();
        GridMetrics.reset(false);
    }

    @Test
    public void notFoundWithoutTheOption() throws Exception {
        GridMetrics.reset(false);
        GridRegistry registry = GridFixtures.registry();

        ServletStubs.Response response = new ServletStubs.Response();
        new MetricsServlet(registry).doGet(ServletStubs.request(), response.servletResponse);

        Assert.assertEquals(response.calls.get("sendError"), 404);
        Assert.assertEquals(response.body(), "");
        registry.stop();
    }

    @Test
    public void devicesByPlatformAndStatusAndQueue() throws Exception {
        GridRegistry registry = GridFixtures.registry();
        MobileRemoteProxy busy = GridFixtures.proxy(registry, "http://node-1:4723", GridFixtures.androidNodeCaps("a-1"));
        registry.add(busy);
        registry.add(GridFixtures.proxy(registry, "http://node-2:4723", GridFixtures.androidNodeCaps("a-2")));
        registry.add(GridFixtures.proxy(registry, "http://node-3:4723", GridFixtures.androidNodeCaps("a-3")));
        registry.add(GridFixtures.proxy(registry, "http://node-4:4723", GridFixtures.iosNodeCaps("i-1")));
        Map<String, Object> requested = new HashMap<>();
        requested.put("platformName", "Android");
        Assert.assertNotNull(busy.getNewSession(requested));
        IgnoredDevices.ignore("a-3", Duration.ofMinutes(1), "Appium status check failed");

        ServletStubs.Response response = new ServletStubs.Response();
        new MetricsServlet(registry).doGet(ServletStubs.request(), response.servletResponse);
        String metrics = response.body();

        Assert.assertEquals(response.calls.get("setStatus"), 200);
        Assert.assertEquals(response.calls.get("setContentType"), "text/plain; version=0.0.4");
        Assert.assertTrue(metrics.contains("mcloud_grid_devices{platform=\"ANDROID\",status=\"free\"} 1\n"), metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_devices{platform=\"ANDROID\",status=\"busy\"} 1\n"), metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_devices{platform=\"ANDROID\",status=\"ignored\"} 1\n"), metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_devices{platform=\"ANDROID\",status=\"down\"} 0\n"), metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_devices{platform=\"IOS\",status=\"free\"} 1\n"
                + "mcloud_grid_devices{platform=\"IOS\",status=\"busy\"} 0\n"
                + "mcloud_grid_devices{platform=\"IOS\",status=\"ignored\"} 0\n"
                + "mcloud_grid_devices{platform=\"IOS\",status=\"down\"} 0\n"), metrics);
        // every device with its node: the label of its node token
        Assert.assertTrue(metrics.contains("mcloud_grid_device_status{udid=\"a-1\",device=\"Pixel-a-1\",platform=\"ANDROID\","
                + "node=\"" + GridFixtures.NODE_LABEL + "\",status=\"busy\"} 1\n"), metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_device_status{udid=\"a-3\",device=\"Pixel-a-3\",platform=\"ANDROID\","
                + "node=\"" + GridFixtures.NODE_LABEL + "\",status=\"ignored\"} 1\n"), metrics);
        Assert.assertTrue(metrics.contains("# TYPE mcloud_grid_build_info gauge\nmcloud_grid_build_info{version=\""), metrics);
        // the counters of a device of the grid start at 0, before its first session
        Assert.assertTrue(metrics.contains("mcloud_grid_device_sessions_total{udid=\"i-1\",device=\"iPhone-i-1\",platform=\"IOS\","
                + "outcome=\"completed\"} 0\n"), metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_sessions_ended_total{platform=\"IOS\",outcome=\"aborted\",reason=\"timeout\"} 0\n"),
                metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_queue_timeouts_total{platform=\"ANDROID\"} 0\n"), metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_queue_wait_seconds_count{platform=\"IOS\"} 0\n"), metrics);
        // the session of the device is not started through the queue of the registry
        Assert.assertTrue(metrics.contains("# TYPE mcloud_grid_sessions gauge\nmcloud_grid_sessions 0\n"), metrics);
        Assert.assertTrue(metrics.contains("mcloud_grid_new_session_requests 0\n"), metrics);
        registry.stop();
    }

    @Test
    public void sessionsAndQueueAreCounted() throws Exception {
        GridRegistry grid = GridFixtures.registry();
        Map<String, Object> requested = new HashMap<>();
        requested.put("platformName", "Android");
        TestSession first = GridFixtures.proxy(grid, "http://node-1:4723", GridFixtures.androidNodeCaps("a-1")).getNewSession(requested);
        TestSession second = GridFixtures.proxy(grid, "http://node-2:4723", GridFixtures.androidNodeCaps("a-2")).getNewSession(requested);
        GridRegistry registry = ServletStubs.stub(GridRegistry.class, (method, args) -> {
            switch (method) {
            case "getAllProxies":
                return new ProxySet(false);
            case "getActiveSessions":
                return Set.of(first, second);
            case "getNewSessionRequestCount":
                return 3;
            default:
                return null;
            }
        });

        ServletStubs.Response response = new ServletStubs.Response();
        new MetricsServlet(registry).doGet(ServletStubs.request(), response.servletResponse);

        String metrics = response.body();
        Assert.assertTrue(metrics.contains("# TYPE mcloud_grid_sessions gauge\nmcloud_grid_sessions 2\n"), metrics);
        Assert.assertTrue(metrics.contains("# TYPE mcloud_grid_new_session_requests gauge\nmcloud_grid_new_session_requests 3\n"), metrics);
        Assert.assertTrue(metrics.contains("# TYPE mcloud_grid_device_sessions_total counter\n"), metrics);
        Assert.assertTrue(metrics.contains("# TYPE jvm_threads_current gauge\njvm_threads_current "), metrics);
        Assert.assertFalse(metrics.contains("mcloud_grid_devices{"), "no device, no series: " + metrics);
        grid.stop();
    }
}
