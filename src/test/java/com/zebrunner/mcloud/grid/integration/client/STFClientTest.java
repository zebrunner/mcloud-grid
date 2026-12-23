package com.zebrunner.mcloud.grid.integration.client;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.zebrunner.mcloud.grid.GridFixtures;
import com.zebrunner.mcloud.grid.IgnoredDevices;
import com.zebrunner.mcloud.grid.Platform;
import com.zebrunner.mcloud.grid.models.stf.Battery;
import com.zebrunner.mcloud.grid.models.stf.STFDevice;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.zebrunner.mcloud.grid.integration.client.StfStub.BOT_USER;
import static com.zebrunner.mcloud.grid.integration.client.StfStub.DEFAULT_TOKEN;
import static com.zebrunner.mcloud.grid.integration.client.StfStub.device;

@Test(groups = "stf", singleThreaded = true)
public class STFClientTest {
    private static final String UDID = "emulator-5554";
    private static final String SESSION = "session-1";

    private final StfStub stf = new StfStub();

    @BeforeClass(alwaysRun = true)
    public void startStf() {
        stf.start();
    }

    @AfterClass(alwaysRun = true)
    public void stopStf() {
        stf.stop();
    }

    @BeforeMethod(alwaysRun = true)
    public void reset() {
        stf.reset();
        STFClient.clearCache();
        IgnoredDevices.clear();
        stf.user(DEFAULT_TOKEN, BOT_USER);
        stf.server().stubFor(post("/api/v1/user/devices").willReturn(okJson("{\"success\":true}")));
        stf.server().stubFor(post(urlMatching("/api/v1/user/devices/.*/remoteConnect"))
                .willReturn(okJson("{\"success\":true,\"remoteConnectUrl\":\"10.0.0.1:7401\",\"serial\":\"" + UDID + "\"}")));
        stf.server().stubFor(delete(urlMatching("/api/v1/user/devices/.*")).willReturn(okJson("{\"success\":true}")));
    }

    private static Map<String, Object> caps(String platform, Object... keyValues) {
        Map<String, Object> caps = new HashMap<>();
        caps.put("platformName", platform);
        for (int i = 0; i < keyValues.length; i += 2) {
            caps.put((String) keyValues[i], keyValues[i + 1]);
        }
        return caps;
    }

    private void assertIgnoredFor(Duration expected) {
        IgnoredDevices.Entry entry = IgnoredDevices.get(UDID).orElse(null);
        Assert.assertNotNull(entry, "device should be ignored");
        Assert.assertNotNull(entry.getReason());
        long left = entry.getUntil().toEpochMilli() - System.currentTimeMillis();
        Assert.assertTrue(left > expected.toMillis() - 5000 && left <= expected.toMillis(), "ignored for " + left + "ms, expected ~" + expected);
    }

    private void assertNoReservationRequest() {
        stf.server().verify(0, postRequestedFor(urlEqualTo("/api/v1/user/devices")));
    }

    public void stfIsEnabledFromEnvironment() {
        Assert.assertTrue(STFClient.isSTFEnabled());
    }

    public void reservesFreeIosDevice() {
        stf.devices(device(UDID));

        STFDevice device = STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION);

        Assert.assertNotNull(device);
        Assert.assertEquals(device.getSerial(), UDID);
        stf.server().verify(postRequestedFor(urlEqualTo("/api/v1/user/devices"))
                .withHeader("Authorization", equalTo("Bearer " + DEFAULT_TOKEN))
                .withRequestBody(equalToJson("{\"serial\":\"" + UDID + "\",\"timeout\":3600000}")));
        stf.server().verify(0, postRequestedFor(urlMatching(".*/remoteConnect")));
    }

    public void reservesFreeAndroidDeviceAndCallsRemoteConnect() {
        stf.devices(device(UDID));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android"), SESSION));
        stf.server().verify(postRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID + "/remoteConnect")));
    }

    public void remoteConnectGivesStfTheAddressOfTheClientOfTheSession() {
        stf.devices(device(UDID));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android"), DEFAULT_TOKEN, "203.0.113.7", SESSION));
        stf.server().verify(postRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID + "/remoteConnect"))
                .withRequestBody(equalToJson("{\"addresses\":[\"203.0.113.7\"]}")));
    }

    public void remoteConnectWithoutTheAddressOfTheClientHasNoBody() {
        stf.devices(device(UDID));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android"), DEFAULT_TOKEN, null, SESSION));
        List<LoggedRequest> requests = stf.server().findAll(postRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID + "/remoteConnect")));
        Assert.assertEquals(requests.size(), 1);
        Assert.assertEquals(requests.get(0).getBodyAsString(), "");
    }

    public void androidDeviceRequestedWithoutPlatformNameGetsRemoteConnect() {
        stf.devices(device(UDID));
        // a request may name the device only: the platform is the one of the node
        Map<String, Object> request = new HashMap<>(Map.of("appium:udid", UDID, "zebrunner:enableAdb", true));

        STFDevice device = STFClient.reserveSTFDevice(UDID, Platform.ANDROID, request, SESSION);

        Assert.assertNotNull(device);
        Assert.assertEquals(device.getRemoteConnectUrl(), "10.0.0.1:7401");
        stf.server().verify(postRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID + "/remoteConnect")));
    }

    public void iosDeviceRequestedAsAndroidGetsNoRemoteConnect() {
        stf.devices(device(UDID));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("Android"), SESSION));
        stf.server().verify(0, postRequestedFor(urlMatching(".*/remoteConnect")));
    }

    public void usesTokenAndTimeoutFromCapabilities() {
        stf.user("personal-token", "john");
        stf.devices(device(UDID));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS,
                caps("iOS", "zebrunner:STF_TOKEN", "personal-token", "zebrunner:STF_TIMEOUT", "60"), SESSION));
        stf.server().verify(postRequestedFor(urlEqualTo("/api/v1/user/devices"))
                .withHeader("Authorization", equalTo("Bearer personal-token"))
                .withRequestBody(equalToJson("{\"serial\":\"" + UDID + "\",\"timeout\":60000}")));
    }

    public void unauthenticatedUserCannotReserve() {
        stf.devices(device(UDID));
        stf.rejectToken("wrong");

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS", "zebrunner:STF_TOKEN", "wrong"), SESSION));
        assertNoReservationRequest();
    }

    public void tokensAreNotLogged() {
        List<String> messages = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(STFClient.class.getName());
        Level level = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            stf.devices(device(UDID));
            STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS", "zebrunner:STF_TOKEN", "secret-personal-token"), SESSION);
            stf.server().stubFor(com.github.tomakehurst.wiremock.client.WireMock.get("/api/v1/user").willReturn(aResponse().withStatus(401)));
            STFClient.disconnectAllDevices();
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(level);
        }
        Assert.assertFalse(messages.isEmpty());
        messages.forEach(message -> {
            Assert.assertFalse(message.contains("secret-personal-token"), message);
            Assert.assertFalse(message.contains(DEFAULT_TOKEN), message);
        });
    }

    public void maskTokenKeepsOnlyTail() {
        Assert.assertNull(STFClient.maskToken(null));
        Assert.assertEquals(STFClient.maskToken("short"), "****");
        Assert.assertEquals(STFClient.maskToken("0123456789abcdef"), "****cdef");
    }

    public void stfTimeoutResolution() {
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS", "zebrunner:STF_TIMEOUT", "60"), null), 60);
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS", "zebrunner:STF_TIMEOUT", 120), "3600"), 120);
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS"), "1800"), 1800);
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS"), null), 3600);
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS"), ""), 3600);
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS", "zebrunner:STF_TIMEOUT", 600.0), "1800"), 600);
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS", "zebrunner:STF_TIMEOUT", " 90 "), "1800"), 90);
    }

    public void invalidStfTimeoutIsNotAFailure() {
        // a value that is not a positive whole number of seconds failed the session after the slot was taken
        for (Object invalid : new Object[] {"1h", 3600.5, "3600.5", -5, 0, "", "99999999999", true}) {
            Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS", "zebrunner:STF_TIMEOUT", invalid), "1800"), 1800, String.valueOf(invalid));
        }
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS", "zebrunner:STF_TIMEOUT", "1h"), "2h"), 3600);
        Assert.assertEquals(STFClient.stfTimeoutSeconds(caps("iOS"), "-1"), 3600);
    }

    public void unknownDeviceIsNotReserved() {
        stf.devices(device("another"));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertNoReservationRequest();
    }

    public void devicesEndpointFailureIsNotReserved() {
        stf.server().stubFor(com.github.tomakehurst.wiremock.client.WireMock.get("/api/v1/devices").willReturn(aResponse().withStatus(500)));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertNoReservationRequest();
    }

    public void deviceWithoutStatusIsIgnored() {
        stf.devices(device(UDID).status(null));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(10));
        assertNoReservationRequest();
    }

    public void unauthorizedDeviceIsIgnored() {
        stf.devices(device(UDID).status(2));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(10));
    }

    public void unhealthyDeviceIsIgnored() {
        stf.devices(device(UDID).status(7));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(1));
    }

    public void deviceWithLowBatteryInStfIsIgnoredForTheUnhealthyTimeout() {
        stf.devices(device(UDID).lowBattery(true).battery(14, 100, "charging"));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(1));
        Assert.assertEquals(IgnoredDevices.get(UDID).get().getReason(), "low battery: 14% (charging)");
        assertNoReservationRequest();
    }

    public void lowBatteryUsesScaleOfAndroid() {
        stf.devices(device(UDID).lowBattery(true).battery(7, 50, "discharging"));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android"), SESSION));
        Assert.assertEquals(IgnoredDevices.get(UDID).get().getReason(), "low battery: 14% (discharging)");
        assertNoReservationRequest();
    }

    public void lowBatteryWithoutTheLevelIsUnknown() {
        stf.devices(device(UDID).lowBattery(true));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        Assert.assertEquals(IgnoredDevices.get(UDID).get().getReason(), "low battery: unknown (unknown)");
    }

    public void lowBatteryOfDeviceReservedByAnotherUserIgnoresIt() {
        stf.devices(device(UDID).owner("someone-else").lowBattery(true).battery(5, 100, "discharging"));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(1));
        Assert.assertEquals(IgnoredDevices.get(UDID).get().getReason(), "low battery: 5% (discharging)");
    }

    public void deviceWithoutTheLowBatteryFlagOfStfIsReservedAtAnyLevel() {
        // the hub has no threshold of its own: STF decides the low battery
        stf.devices(device(UDID).battery(3, 100, "discharging"));
        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        Assert.assertFalse(IgnoredDevices.isIgnored(UDID));

        stf.devices(device("other").lowBattery(false).battery(3, 100, "discharging"));
        Assert.assertNotNull(STFClient.reserveSTFDevice("other", Platform.IOS, caps("iOS"), SESSION));
        Assert.assertFalse(IgnoredDevices.isIgnored("other"));
    }

    public void deviceWithoutBatteryIsReserved() {
        stf.devices(device(UDID));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
    }

    public void lastBatteryOfAbsentDeviceIsNotChecked() {
        stf.devices(device(UDID).present(false).lowBattery(true).battery(3, 100, "discharging"));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(1));
        Assert.assertEquals(IgnoredDevices.get(UDID).get().getReason(), "device is not present or not ready in STF");
    }

    public void batteryPercent() {
        Assert.assertNull(STFClient.batteryPercent(null));
        Assert.assertNull(STFClient.batteryPercent(battery(null, 100.0)));
        Assert.assertEquals(STFClient.batteryPercent(battery(41.0, 100.0)), Integer.valueOf(41));
        Assert.assertEquals(STFClient.batteryPercent(battery(7.0, 50.0)), Integer.valueOf(14));
        Assert.assertEquals(STFClient.batteryPercent(battery(41.0, null)), Integer.valueOf(41));
        Assert.assertEquals(STFClient.batteryPercent(battery(41.0, 0.0)), Integer.valueOf(41));
    }

    public void removedLowBatteryVariablesAreWarnedAbout() {
        Assert.assertEquals(STFClient.removedLowBatteryVariablesWarning(name -> null), Optional.empty());
        Assert.assertEquals(STFClient.removedLowBatteryVariablesWarning(name -> " "), Optional.empty());

        String one = STFClient.removedLowBatteryVariablesWarning(name -> "STF_DEVICE_LOW_BATTERY_THRESHOLD".equals(name) ? "15" : null)
                .orElseThrow();
        Assert.assertTrue(one.startsWith("[CONFIGURATION] STF_DEVICE_LOW_BATTERY_THRESHOLD is ignored: "), one);
        Assert.assertTrue(one.contains("STF_PROCESSOR_LOW_BATTERY_THRESHOLD and STF_PROCESSOR_LOW_BATTERY_RELEASE of the STF processor"), one);

        String both = STFClient.removedLowBatteryVariablesWarning(name -> "1").orElseThrow();
        Assert.assertTrue(both.startsWith("[CONFIGURATION] STF_DEVICE_LOW_BATTERY_THRESHOLD and STF_DEVICE_LOW_BATTERY_IGNORE_TIMEOUT are ignored: "),
                both);
    }

    private static Battery battery(Double level, Double scale) {
        Battery battery = new Battery();
        battery.setLevel(level);
        battery.setScale(scale);
        return battery;
    }

    public void deviceReservedByAnotherUserIsIgnored() {
        stf.devices(device(UDID).owner("someone-else"));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(3));
        Assert.assertEquals(IgnoredDevices.get(UDID).get().getReason(), "device is reserved in STF by someone-else");
        assertNoReservationRequest();
    }

    public void deviceAlreadyReservedBySameUserIsReused() {
        stf.devices(device(UDID).owner(BOT_USER).usage("automation"));

        STFDevice device = STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION);
        Assert.assertNotNull(device);
        Assert.assertTrue(device.isReservedBefore());
        Assert.assertEquals(device.getUsage(), "automation");
        assertNoReservationRequest();
    }

    public void deviceReservedByTheCallIsNotReservedBefore() {
        stf.devices(device(UDID));

        STFDevice device = STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION);
        Assert.assertNotNull(device);
        Assert.assertFalse(device.isReservedBefore());
    }

    public void reservesWithTheGivenTokenOfTheUser() {
        stf.user("user-token", "john");
        stf.devices(device(UDID));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), "user-token", SESSION));
        stf.server().verify(postRequestedFor(urlEqualTo("/api/v1/user/devices")).withHeader("Authorization", equalTo("Bearer user-token")));
    }

    public void startOfTheHubReturnsTheReservationsOfTheGridUserOnly() {
        stf.devices(device("grid").owner(BOT_USER), device("john-api").owner("john").usage("automation"), device("mary-ui").owner("mary"));

        // also with the users: a reservation of the API of a user may be of another client of STF
        GridFixtures.useHubAuth(GridFixtures.HUB_SECRET);
        try {
            STFClient.disconnectAllDevices();
        } finally {
            GridFixtures.useHubAuth(null);
        }
        stf.server().verify(1, deleteRequestedFor(urlMatching("/api/v1/user/devices/.*")));
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/grid")));
    }

    public void keepalivePeriodIsAThirdOfTheTimeoutWithinLimits() {
        // STF_TIMEOUT of the stf execution: 3600 s
        Assert.assertEquals(STFClient.keepalivePeriod(caps("iOS")), Duration.ofMinutes(5));
        Assert.assertEquals(STFClient.keepalivePeriod(caps("iOS", "zebrunner:STF_TIMEOUT", "300")), Duration.ofSeconds(100));
        Assert.assertEquals(STFClient.keepalivePeriod(caps("iOS", "zebrunner:STF_TIMEOUT", "60")), Duration.ofSeconds(30));
    }

    public void notReadyDeviceIsIgnored() {
        stf.devices(device(UDID).ready(false));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(1));
    }

    public void absentDeviceIsIgnored() {
        stf.devices(device(UDID).present(false));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(1));
    }

    public void failedReservationIgnoresDevice() {
        stf.devices(device(UDID));
        stf.server().stubFor(post("/api/v1/user/devices").willReturn(aResponse().withStatus(403)));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        assertIgnoredFor(Duration.ofMinutes(10));
    }

    public void reservationWithoutResponseMarksDeviceUnhealthyWithGridToken() {
        stf.devices(device(UDID));
        stf.user("personal-token", "john");
        stf.server().stubFor(post("/api/v1/user/devices").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        stf.server().stubFor(put("/api/v1/devices/" + UDID).willReturn(okJson("{\"success\":true}")));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS", "zebrunner:STF_TOKEN", "personal-token"), SESSION));

        // STF reads the update from the 'device' field; the operation needs an admin token, so the grid one is used
        stf.server().verify(putRequestedFor(urlEqualTo("/api/v1/devices/" + UDID))
                .withHeader("Authorization", equalTo("Bearer " + DEFAULT_TOKEN))
                .withRequestBody(equalToJson("{\"device\":{\"status\":\"unhealthy\"}}")));
        assertIgnoredFor(Duration.ofMinutes(10));
    }

    public void reservationAnsweredAfterTheDefaultTimeoutSucceeds() {
        stf.devices(device(UDID));
        // STF answers when the device joined the group, up to 5 seconds later
        stf.server().stubFor(post("/api/v1/user/devices").willReturn(okJson("{\"success\":true}").withFixedDelay(4000)));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        Assert.assertFalse(IgnoredDevices.get(UDID).isPresent());
        stf.server().verify(0, putRequestedFor(urlMatching("/api/v1/devices/.*")));
    }

    public void deviceNotRespondingToReservationIsMarkedUnhealthyAndReturned() {
        stf.devices(device(UDID));
        stf.server().stubFor(post("/api/v1/user/devices").willReturn(aResponse().withStatus(504)
                .withBody("{\"success\":false,\"description\":\"Device is not responding\"}")));
        stf.server().stubFor(put("/api/v1/devices/" + UDID).willReturn(okJson("{\"success\":true}")));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));

        stf.server().verify(putRequestedFor(urlEqualTo("/api/v1/devices/" + UDID))
                .withRequestBody(equalToJson("{\"device\":{\"status\":\"unhealthy\"}}")));
        // the device may join the group after the answer of STF
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID)));
        assertIgnoredFor(Duration.ofMinutes(10));
    }

    public void rejectedReservationDoesNotMarkDeviceUnhealthy() {
        stf.devices(device(UDID));
        stf.server().stubFor(post("/api/v1/user/devices").willReturn(aResponse().withStatus(403)));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        stf.server().verify(0, putRequestedFor(urlMatching("/api/v1/devices/.*")));
    }

    public void failedRemoteConnectFailsReservationAndReturnsDevice() {
        stf.devices(device(UDID));
        stf.server().stubFor(post(urlMatching("/api/v1/user/devices/.*/remoteConnect")).willReturn(aResponse().withStatus(500)));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android"), SESSION));
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID)));
    }

    public void enableAdbRequiresRemoteConnectUrlAndReturnsDevice() {
        stf.devices(device(UDID));
        stf.server().stubFor(post(urlMatching("/api/v1/user/devices/.*/remoteConnect")).willReturn(okJson("{\"success\":true}")));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android", "zebrunner:enableAdb", true), SESSION));
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID + "/remoteConnect")));
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID)));
    }

    public void failedPostReservationStepDoesNotReturnDeviceReservedBefore() {
        stf.devices(device(UDID).owner(BOT_USER));
        stf.server().stubFor(post(urlMatching("/api/v1/user/devices/.*/remoteConnect")).willReturn(aResponse().withStatus(500)));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android"), SESSION));
        stf.server().verify(0, deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID)));
    }

    public void returnAfterFailureUsesTokenOfReservation() {
        stf.user("personal-token", "john");
        stf.devices(device(UDID));
        stf.server().stubFor(post(urlMatching("/api/v1/user/devices/.*/remoteConnect")).willReturn(aResponse().withStatus(500)));

        Assert.assertNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android", "zebrunner:STF_TOKEN", "personal-token"), SESSION));
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID))
                .withHeader("Authorization", equalTo("Bearer personal-token")));
    }

    public void enableAdbUsesRemoteConnectUrlOfRemoteConnect() {
        stf.devices(device(UDID));

        STFDevice device = STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android", "zebrunner:enableAdb", "true"), SESSION);

        Assert.assertNotNull(device);
        Assert.assertEquals(device.getRemoteConnectUrl(), "10.0.0.1:7401");
    }

    public void reservationMakesMinimalStfRequests() {
        stf.devices(device(UDID));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.ANDROID, caps("Android", "zebrunner:enableAdb", "true"), SESSION));

        // reservation runs while the hub matches all queued requests, one at a time
        stf.server().verify(1, getRequestedFor(urlEqualTo("/api/v1/devices/" + UDID)));
        stf.server().verify(1, postRequestedFor(urlEqualTo("/api/v1/user/devices")));
        stf.server().verify(1, postRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID + "/remoteConnect")));
        stf.server().verify(0, getRequestedFor(urlEqualTo("/api/v1/devices")));
        stf.server().verify(0, getRequestedFor(urlEqualTo("/api/v1/user")));
    }

    public void userOfTokenIsRequestedOnceForOwnedDevices() {
        stf.devices(device(UDID).owner(BOT_USER));

        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));

        stf.server().verify(1, getRequestedFor(urlEqualTo("/api/v1/user")));
    }

    public void reservationAndReturnOfDifferentDevicesRunInParallel() throws Exception {
        stf.devices(device(UDID), device("other"));
        stf.server().stubFor(delete(urlEqualTo("/api/v1/user/devices/other")).willReturn(okJson("{\"success\":true}").withFixedDelay(1500)));

        Thread release = new Thread(() -> STFClient.disconnectSTFDevice("other", Platform.IOS, false, SESSION));
        release.start();
        Thread.sleep(200);
        long start = System.nanoTime();
        Assert.assertNotNull(STFClient.reserveSTFDevice(UDID, Platform.IOS, caps("iOS"), SESSION));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        release.join();

        Assert.assertTrue(elapsedMs < 1000, "reservation waited for the return of another device: " + elapsedMs + "ms");
    }

    public void disconnectAndroidDeviceStopsRemoteConnectAndReturnsDevice() {
        STFClient.disconnectSTFDevice(UDID, Platform.ANDROID, false, SESSION);

        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID + "/remoteConnect")));
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID)));
    }

    public void disconnectIosDeviceOnlyReturnsDevice() {
        STFClient.disconnectSTFDevice(UDID, Platform.IOS, false, SESSION);

        stf.server().verify(0, deleteRequestedFor(urlMatching(".*/remoteConnect")));
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID)));
    }

    public void manuallyReservedDeviceIsNotReturned() {
        STFClient.disconnectSTFDevice(UDID, Platform.ANDROID, true, SESSION);

        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID + "/remoteConnect")));
        stf.server().verify(0, deleteRequestedFor(urlEqualTo("/api/v1/user/devices/" + UDID)));
    }

    public void disconnectAllReturnsOnlyDevicesOfAutomationUser() {
        stf.devices(device("mine-1").owner(BOT_USER), device("mine-2").owner(BOT_USER),
                device("foreign").owner("someone-else"), device("free"));

        STFClient.disconnectAllDevices();

        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/mine-1")));
        stf.server().verify(deleteRequestedFor(urlEqualTo("/api/v1/user/devices/mine-2")));
        stf.server().verify(0, deleteRequestedFor(urlEqualTo("/api/v1/user/devices/foreign")));
        stf.server().verify(0, deleteRequestedFor(urlEqualTo("/api/v1/user/devices/free")));
    }

    public void deviceOfNodeCheck() {
        stf.devices(device(UDID), device("other-node-device").node("node-2"), device("unbound-device").node(null));

        Assert.assertEquals(STFClient.checkDeviceOfNode(UDID, GridFixtures.NODE_LABEL), Optional.empty());
        Assert.assertEquals(STFClient.checkDeviceOfNode("unknown", GridFixtures.NODE_LABEL),
                Optional.of("Could not find device with udid 'unknown' in STF (HTTP 500)"));
        Assert.assertEquals(STFClient.checkDeviceOfNode("other-node-device", GridFixtures.NODE_LABEL),
                Optional.of("Device with udid 'other-node-device' is bound to another node in STF, not to 'test-node'"));
        Assert.assertEquals(STFClient.checkDeviceOfNode("unbound-device", GridFixtures.NODE_LABEL),
                Optional.of("Device with udid 'unbound-device' is not bound to a node in STF yet"));
    }
}
