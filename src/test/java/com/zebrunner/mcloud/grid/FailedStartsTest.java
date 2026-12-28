package com.zebrunner.mcloud.grid;

import com.zebrunner.mcloud.grid.FailedStarts.Outcome;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * The failed starts of the sessions (#363): a device is ignored after failed starts in a row for longer and longer, a
 * request that fails on several devices is blamed instead of them, and a part of the devices of a platform is never ignored.
 */
public class FailedStartsTest {
    private static final String ERROR = "HTTP 500: Failed to install the app";
    private static final String UDID_A = "00008110-000A1B2C3D4E0001";
    private static final String UDID_B = "00008110-000A1B2C3D4E0002";
    private static final String UDID_C = "00008110-000A1B2C3D4E0003";
    private static final FailedStarts.Device IPHONE_A = new FailedStarts.Device(UDID_A, "iPhone_A", "iOS");
    private static final FailedStarts.Device IPHONE_B = new FailedStarts.Device(UDID_B, "iPhone_B", "iOS");
    private static final FailedStarts.Device IPHONE_C = new FailedStarts.Device(UDID_C, "iPhone_C", "iOS");
    private static final FailedStarts.Device PIXEL = new FailedStarts.Device("R3CX00000AA", "Pixel_A", "ANDROID");
    private static final int IOS_DEVICES = 4;

    private Instant now;
    private FailedStarts starts;

    @BeforeMethod
    public void setUp() {
        IgnoredDevices.clear();
        now = Instant.parse("2026-01-01T00:00:00Z");
        starts = starts(2);
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        IgnoredDevices.clear();
    }

    private FailedStarts starts(int requestDevices) {
        return new FailedStarts(() -> now, 3, Duration.ofSeconds(60), Duration.ofSeconds(900), 50, requestDevices);
    }

    private static Map<String, Object> request(String app) {
        Map<String, Object> capabilities = new HashMap<>();
        capabilities.put("platformName", "iOS");
        capabilities.put("appium:automationName", "XCUITest");
        capabilities.put("appium:app", "https://apps.example.com/" + app + ".ipa");
        return capabilities;
    }

    private Outcome fail(FailedStarts.Device device, String app) {
        return starts.failed(device, IOS_DEVICES, request(app), ERROR, "session-1");
    }

    private void failInARow(FailedStarts.Device device, String app, int times) {
        for (int i = 0; i < times; i++) {
            fail(device, app);
        }
    }

    private static IgnoredDevices.Entry entry(String udid) {
        return IgnoredDevices.get(udid).orElseThrow(() -> new AssertionError(udid + " is not ignored"));
    }

    private static void assertIgnoredFor(String udid, long seconds) {
        long left = entry(udid).secondsLeft();
        Assert.assertTrue(left > seconds - 5 && left <= seconds, "ignored for " + left + "s, expected " + seconds + "s");
    }

    // IgnoredDevices runs by the time of the machine: the next period replaces the entry of the previous one
    private void after(long seconds) {
        now = now.plusSeconds(seconds);
    }

    @Test
    public void deviceIsIgnoredAfterThreeFailedStartsInARowForLongerAndLongerPeriods() {
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.COUNTED);
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.COUNTED);
        Assert.assertFalse(IgnoredDevices.isIgnored(UDID_A));

        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.IGNORED);
        Assert.assertEquals(entry(UDID_A).getReason(), "failed to start 3 sessions in a row: " + ERROR);
        assertIgnoredFor(UDID_A, 60);

        // after its period the next failed start ignores it again, 5 times longer up to FAILED_SESSION_IGNORE_MAX
        after(61);
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.IGNORED);
        Assert.assertEquals(entry(UDID_A).getReason(), "failed to start 4 sessions in a row: " + ERROR);
        assertIgnoredFor(UDID_A, 300);
        after(301);
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.IGNORED);
        assertIgnoredFor(UDID_A, 900);
        after(901);
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.IGNORED);
        assertIgnoredFor(UDID_A, 900);
    }

    @Test
    public void startedSessionResetsTheRowAndThePeriod() {
        failInARow(IPHONE_A, "app", 3);
        after(61);
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.IGNORED);
        assertIgnoredFor(UDID_A, 300);

        starts.started(UDID_A, request("app"));

        Assert.assertFalse(IgnoredDevices.isIgnored(UDID_A));
        Assert.assertEquals(starts.streak(UDID_A), 0);
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.COUNTED);
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.COUNTED);
        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.IGNORED);
        assertIgnoredFor(UDID_A, 60);
    }

    @Test
    public void requestThatFailedOnTwoDevicesIsBlamedAndTheDeviceIgnoredForItIsReleased() {
        failInARow(IPHONE_A, "broken", 3);
        Assert.assertTrue(IgnoredDevices.isIgnored(UDID_A));

        // the second device the request fails on: the request is blamed, not the devices
        Assert.assertEquals(fail(IPHONE_B, "broken"), Outcome.REQUEST);

        Assert.assertFalse(IgnoredDevices.isIgnored(UDID_A));
        Assert.assertEquals(starts.streak(UDID_A), 0);
        Assert.assertEquals(starts.streak(UDID_B), 0);
        Assert.assertEquals(fail(IPHONE_A, "broken"), Outcome.REQUEST);
        Assert.assertEquals(fail(IPHONE_C, "broken"), Outcome.REQUEST);
        Assert.assertEquals(starts.streak(UDID_A), 0);
        // the period the request ignored the device for does not make the next one longer
        failInARow(IPHONE_A, "other", 3);
        assertIgnoredFor(UDID_A, 60);
    }

    @Test
    public void deviceIgnoredByAFailedStartOfTheBlamedRequestIsReleased() {
        failInARow(IPHONE_A, "other", 2);
        fail(IPHONE_A, "broken");
        Assert.assertTrue(IgnoredDevices.isIgnored(UDID_A));

        Assert.assertEquals(fail(IPHONE_B, "broken"), Outcome.REQUEST);

        Assert.assertFalse(IgnoredDevices.isIgnored(UDID_A));
        Assert.assertEquals(starts.streak(UDID_A), 2);
        Assert.assertEquals(fail(IPHONE_A, "other"), Outcome.IGNORED);
    }

    @Test
    public void deviceIgnoredForTheFailedStartsOfOtherRequestsStaysIgnored() {
        fail(IPHONE_A, "broken");
        failInARow(IPHONE_A, "other", 3);
        Assert.assertTrue(IgnoredDevices.isIgnored(UDID_A));

        Assert.assertEquals(fail(IPHONE_B, "broken"), Outcome.REQUEST);

        Assert.assertTrue(IgnoredDevices.isIgnored(UDID_A));
        Assert.assertEquals(starts.streak(UDID_A), 3);
    }

    @Test
    public void requestThatStartedOnAnotherDeviceKeepsBlamingTheDevice() {
        fail(IPHONE_A, "app");
        starts.started(UDID_B, request("app"));
        fail(IPHONE_A, "app");
        starts.started(UDID_C, request("app"));

        Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.IGNORED);
    }

    @Test
    public void blamedRequestIsForgottenAfterItsExpiry() {
        fail(IPHONE_A, "broken");
        Assert.assertEquals(fail(IPHONE_B, "broken"), Outcome.REQUEST);
        after(FailedStarts.REQUEST_EXPIRY.toSeconds());

        Assert.assertEquals(fail(IPHONE_A, "broken"), Outcome.COUNTED);
    }

    @Test
    public void halfOfTheDevicesOfAPlatformAtMostAreIgnoredAndOneStays() {
        starts = starts(0);
        failInARow(IPHONE_A, "app", 3);
        failInARow(IPHONE_B, "app", 3);
        Assert.assertTrue(IgnoredDevices.isIgnored(UDID_B));

        // 2 of the 4 iOS devices are ignored: the third one is not
        Assert.assertEquals(fail(IPHONE_C, "app"), Outcome.COUNTED);
        Assert.assertEquals(fail(IPHONE_C, "app"), Outcome.COUNTED);
        Assert.assertEquals(fail(IPHONE_C, "app"), Outcome.KEPT);
        Assert.assertFalse(IgnoredDevices.isIgnored(UDID_C));
        // the devices of another platform are counted on their own
        Assert.assertEquals(starts.failed(PIXEL, 2, request("app"), ERROR, "session-2"), Outcome.COUNTED);
        Assert.assertEquals(starts.failed(PIXEL, 2, request("app"), ERROR, "session-2"), Outcome.COUNTED);
        Assert.assertEquals(starts.failed(PIXEL, 2, request("app"), ERROR, "session-2"), Outcome.IGNORED);

        // the periods ended: the third device may be ignored
        after(61);
        Assert.assertEquals(fail(IPHONE_C, "app"), Outcome.IGNORED);
    }

    @Test
    public void oneDeviceOfAPlatformIsNeverIgnored() {
        starts = new FailedStarts(() -> now, 3, Duration.ofSeconds(60), Duration.ofSeconds(900), 100, 0);
        starts.failed(IPHONE_A, 1, request("app"), ERROR, "session-1");
        starts.failed(IPHONE_A, 1, request("app"), ERROR, "session-1");
        Assert.assertEquals(starts.failed(IPHONE_A, 1, request("app"), ERROR, "session-1"), Outcome.KEPT);
        Assert.assertFalse(IgnoredDevices.isIgnored(UDID_A));

        // FAILED_SESSION_IGNORE_MAX_PERCENT 100 of 2 devices: one of them stays
        starts.failed(IPHONE_B, 2, request("app"), ERROR, "session-2");
        starts.failed(IPHONE_B, 2, request("app"), ERROR, "session-2");
        Assert.assertEquals(starts.failed(IPHONE_B, 2, request("app"), ERROR, "session-2"), Outcome.IGNORED);
        Assert.assertEquals(starts.failed(IPHONE_A, 2, request("app"), ERROR, "session-1"), Outcome.KEPT);
    }

    @Test
    public void periodsGrowFiveTimesUpToTheMaximum() {
        Assert.assertEquals(starts.period(0), Duration.ofSeconds(60));
        Assert.assertEquals(starts.period(1), Duration.ofSeconds(300));
        Assert.assertEquals(starts.period(2), Duration.ofSeconds(900));
        Assert.assertEquals(starts.period(10), Duration.ofSeconds(900));
    }

    @Test
    public void offCountsNothing() {
        starts = new FailedStarts(() -> now, 0, Duration.ofSeconds(60), Duration.ofSeconds(900), 50, 2);
        for (int i = 0; i < 5; i++) {
            Assert.assertEquals(fail(IPHONE_A, "app"), Outcome.OFF);
        }
        Assert.assertFalse(IgnoredDevices.isIgnored(UDID_A));
    }

    @Test
    public void signatureIsTheAppAndThePlatformOfTheRequest() {
        Map<String, Object> request = request("app");
        request.put("appium:app", "https://apps.example.com/app.ipa?X-Amz-Signature=1");
        request.put("appium:udid", UDID_A);
        request.put("zebrunner:Test", "first test");
        Map<String, Object> another = new HashMap<>();
        another.put("platformName", "IOS");
        another.put("automationName", "xcuitest");
        another.put("app", "https://apps.example.com/APP.ipa?X-Amz-Signature=2");

        Assert.assertEquals(FailedStarts.signature(request), FailedStarts.signature(another));
        Assert.assertNotEquals(FailedStarts.signature(request), FailedStarts.signature(request("other")));
    }

    @Test
    public void errorIsTheFirstLineOfTheMessageOfAppium() {
        Assert.assertEquals(FailedStarts.error(500, "{\"value\":{\"error\":\"session not created\",\"message\":\"An unknown server-side error "
                + "occurred while processing the command. Original error: Failed to install the app\\n    at stack\",\"stacktrace\":\"...\"}}"),
                "HTTP 500: An unknown server-side error occurred while processing the command. Original error: Failed to install the app");
        Assert.assertEquals(FailedStarts.error(500, "{\"status\":33,\"value\":{\"message\":\"A new session could not be created.\"}}"),
                "HTTP 500: A new session could not be created.");
        Assert.assertEquals(FailedStarts.error(502, "<html>\n<body>Bad Gateway</body>"), "HTTP 502: <html>");
        Assert.assertEquals(FailedStarts.error(502, ""), "HTTP 502");
        Assert.assertEquals(FailedStarts.error(500, "{\"value\":{\"message\":\"Could not download https://apps.example.com/app.ipa"
                + "?X-Amz-Signature=abc\"}}"), "HTTP 500: Could not download https://apps.example.com/app.ipa?X-Amz-Signature=*****");
    }
}
