package com.zebrunner.mcloud.grid;

import org.openqa.grid.internal.SessionTerminationReason;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The outcomes of the sessions and the histograms of GridMetrics; the recording through the registry is in
 * MobileGridRegistryTest.
 */
public class GridMetricsTest {

    @Test
    public void outcomeOfTheReasonOfTheEnd() {
        Assert.assertEquals(GridMetrics.outcome(SessionTerminationReason.CLIENT_STOPPED_SESSION, false), GridMetrics.COMPLETED);
        Assert.assertEquals(GridMetrics.outcome(SessionTerminationReason.CLIENT_STOPPED_SESSION, true), GridMetrics.ABORTED,
                "terminated through the API");
        Assert.assertEquals(GridMetrics.outcome(SessionTerminationReason.CREATIONFAILED, false), GridMetrics.NOT_STARTED);
        for (SessionTerminationReason reason : new SessionTerminationReason[] {SessionTerminationReason.TIMEOUT,
                SessionTerminationReason.BROWSER_TIMEOUT, SessionTerminationReason.ORPHAN, SessionTerminationReason.CLIENT_GONE,
                SessionTerminationReason.FORWARDING_TO_NODE_FAILED, SessionTerminationReason.PROXY_REREGISTRATION,
                SessionTerminationReason.SO_TIMEOUT}) {
            Assert.assertEquals(GridMetrics.outcome(reason, false), GridMetrics.ABORTED, reason.name());
        }
    }

    @Test
    public void histogramBucketsAreCumulative() {
        GridMetrics.Histogram histogram = new GridMetrics.Histogram(new double[] {1, 5});
        histogram.observe(0.5);
        histogram.observe(1);
        histogram.observe(3);
        histogram.observe(9.5);
        StringBuilder out = new StringBuilder();

        histogram.write(out, "wait", "IOS");

        Assert.assertEquals(out.toString(), "wait_bucket{platform=\"IOS\",le=\"1\"} 2\n"
                + "wait_bucket{platform=\"IOS\",le=\"5\"} 3\n"
                + "wait_bucket{platform=\"IOS\",le=\"+Inf\"} 4\n"
                + "wait_sum{platform=\"IOS\"} 14\n"
                + "wait_count{platform=\"IOS\"} 4\n");
    }

    @Test
    public void labelValuesAreEscaped() {
        Assert.assertEquals(GridMetrics.escape("a\"b\\c\nd"), "a\\\"b\\\\c\\nd");
    }
}
