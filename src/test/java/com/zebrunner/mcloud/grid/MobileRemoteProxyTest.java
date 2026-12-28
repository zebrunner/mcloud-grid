package com.zebrunner.mcloud.grid;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.openqa.grid.common.exception.GridException;
import org.openqa.grid.internal.ExternalSessionKey;
import org.openqa.grid.internal.GridRegistry;
import org.openqa.grid.internal.TestSession;
import org.openqa.grid.web.servlet.handler.RequestType;
import org.openqa.grid.web.servlet.handler.SeleniumBasedRequest;
import org.openqa.selenium.remote.http.HttpMethod;
import org.openqa.selenium.remote.http.HttpRequest;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/**
 * Core proxy behavior tests for node registration and session matching.
 * Exercises capability matching, device reservation, ignore logic, and session lifecycle decisions.
 */
public class MobileRemoteProxyTest {
    private static final String UDID = "emulator-5554";
    private static final String NODE_URL = "http://localhost:4723";

    private GridRegistry registry;

    @BeforeMethod
    public void setUp() {
        registry = GridFixtures.registry();
        IgnoredDevices.clear();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        IgnoredDevices.clear();
    }

    private static Map<String, Object> request(String platform) {
        Map<String, Object> caps = new HashMap<>();
        caps.put("platformName", platform);
        return caps;
    }

    @Test
    public void nodeWithoutUdidIsRejected() {
        Map<String, Object> caps = GridFixtures.androidNodeCaps(UDID);
        caps.remove("appium:udid");
        Assert.expectThrows(GridException.class, () -> GridFixtures.proxy(registry, NODE_URL, caps));
    }

    @Test
    public void nodeWithoutDeviceNameIsRejected() {
        Map<String, Object> caps = GridFixtures.androidNodeCaps(UDID);
        caps.remove("appium:deviceName");
        Assert.expectThrows(GridException.class, () -> GridFixtures.proxy(registry, NODE_URL, caps));
    }

    @Test
    public void unprefixedNodeCapabilitiesAreAccepted() {
        Map<String, Object> caps = new HashMap<>();
        caps.put("platformName", "ANDROID");
        caps.put("udid", UDID);
        caps.put("deviceName", "Pixel");
        Assert.assertNotNull(GridFixtures.proxy(registry, NODE_URL, caps));
    }

    @Test
    public void nodeOfUnknownPlatformIsAccepted() {
        Map<String, Object> caps = GridFixtures.androidNodeCaps(UDID);
        caps.put("platformName", "Tizen");
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, caps);

        Assert.assertNotNull(proxy.getNewSession(request("Tizen")));
    }

    @Test
    public void createsSessionForMatchingRequest() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.androidNodeCaps(UDID));

        TestSession session = proxy.getNewSession(request("Android"));

        Assert.assertNotNull(session);
        Assert.assertEquals(proxy.getTotalUsed(), 1);
    }

    @Test
    public void doesNotCreateSessionForOtherPlatform() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.androidNodeCaps(UDID));

        Assert.assertNull(proxy.getNewSession(request("iOS")));
        Assert.assertEquals(proxy.getTotalUsed(), 0);
    }

    @Test
    public void allowsOnlyOneSessionPerDevice() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.androidNodeCaps(UDID));

        Assert.assertNotNull(proxy.getNewSession(request("Android")));
        Assert.assertNull(proxy.getNewSession(request("Android")));
    }

    @Test
    public void deviceIsSkippedWhileIgnoreTimerIsActive() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.androidNodeCaps(UDID));
        IgnoredDevices.ignore(UDID, Duration.ofMinutes(5), "test");

        Assert.assertNull(proxy.getNewSession(request("Android")));
        Assert.assertTrue(IgnoredDevices.isIgnored(UDID));
    }

    @Test
    public void expiredIgnoreTimerIsRemoved() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.androidNodeCaps(UDID));
        IgnoredDevices.ignore(UDID, Duration.ofSeconds(-1), "test");

        Assert.assertNotNull(proxy.getNewSession(request("Android")));
        Assert.assertTrue(IgnoredDevices.snapshot().isEmpty());
    }

    @Test
    public void ignoreTimerOfAnotherDeviceDoesNotAffectThisOne() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.androidNodeCaps(UDID));
        IgnoredDevices.ignore("other", Duration.ofMinutes(5), "test");

        Assert.assertNotNull(proxy.getNewSession(request("Android")));
    }

    @Test
    public void tvosDeviceOverridesPlatformName() {
        Map<String, Object> caps = GridFixtures.iosNodeCaps(UDID);
        caps.put("zebrunner:deviceType", "tvOS");
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, caps);

        TestSession session = proxy.getNewSession(request("iOS"));
        Assert.assertNotNull(session);
        proxy.beforeSession(session);

        Assert.assertEquals(session.getRequestedCapabilities().get("platformName"), "tvOS");
    }

    @Test
    public void nonTvosDeviceKeepsPlatformName() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.iosNodeCaps(UDID));

        TestSession session = proxy.getNewSession(request("iOS"));
        proxy.beforeSession(session);

        Assert.assertEquals(session.getRequestedCapabilities().get("platformName"), "iOS");
    }

    @Test
    public void newCommandTimeoutIsNotLimitedByDefault() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.iosNodeCaps(UDID));
        Map<String, Object> requested = request("iOS");
        requested.put("appium:newCommandTimeout", 86400);
        TestSession session = proxy.getNewSession(requested);

        proxy.beforeSession(session);

        Assert.assertEquals(session.getRequestedCapabilities().get("appium:newCommandTimeout"), 86400);
    }

    @Test
    public void afterSessionWithoutStfDoesNothing() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.androidNodeCaps(UDID));
        TestSession session = proxy.getNewSession(request("Android"));

        proxy.afterSession(session);
        proxy.beforeRelease(session);
    }

    @Test
    public void releaseWithoutExternalKeyIgnoresDevice() {
        MobileRemoteProxy proxy = GridFixtures.proxy(registry, NODE_URL, GridFixtures.androidNodeCaps(UDID));
        TestSession session = proxy.getNewSession(request("Android"));

        proxy.beforeRelease(session);

        Assert.assertTrue(IgnoredDevices.isIgnored(UDID));
    }

    @Test
    public void zeroNewCommandTimeoutLimitIsNoLimit() {
        // MAX_NEW_COMMAND_TIMEOUT=0 used to set every newCommandTimeout to 0, which disables the timeout in Appium
        Assert.assertNull(MobileRemoteProxy.newCommandTimeoutLimit(Duration.ZERO));
        Assert.assertNull(MobileRemoteProxy.newCommandTimeoutLimit(null));
        Assert.assertEquals(MobileRemoteProxy.newCommandTimeoutLimit(Duration.ofSeconds(300)), Duration.ofSeconds(300));
    }

    /**
     * Forwards the new session request of a session of the device as TestSession.forward does: beforeCommand, then the
     * request through the client of the proxy, unless the request does not reach the node.
     */
    private static TestSession startSession(MobileRemoteProxy proxy, String nodeUrl, boolean reachesTheNode) throws IOException {
        TestSession session = proxy.getNewSession(request("iOS"));
        HttpServletRequest servletRequest = (HttpServletRequest) Proxy.newProxyInstance(MobileRemoteProxyTest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (stub, method, args) -> null);
        SeleniumBasedRequest request = new SeleniumBasedRequest(servletRequest, null, RequestType.START_SESSION, request("iOS")) {
            @Override
            public RequestType extractRequestType() {
                return RequestType.START_SESSION;
            }

            @Override
            public ExternalSessionKey extractSession() {
                return null;
            }

            @Override
            public Map<String, Object> extractDesiredCapability() {
                return request("iOS");
            }
        };
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(MobileRemoteProxyTest.class.getClassLoader(),
                new Class<?>[] {HttpServletResponse.class}, (stub, method, args) -> null);
        proxy.beforeCommand(session, request, response);
        if (reachesTheNode) {
            proxy.getHttpClient(proxy.getRemoteHost(), 5, 5).execute(new HttpRequest(HttpMethod.POST, nodeUrl + "/wd/hub/session"));
        }
        return session;
    }

    @Test
    public void errorOfTheNodeToTheNewSessionRequestIsAFailedStartButNoAnswerOrATimeoutIsNot() throws Exception {
        FailedStarts starts = new FailedStarts(Instant::now, 3, Duration.ofSeconds(60), Duration.ofSeconds(900), 50, 2);
        MobileRemoteProxy.useFailedStarts(starts);
        WireMockServer node = new WireMockServer(options().dynamicPort());
        node.start();
        node.stubFor(post(urlPathMatching(".*/session")).willReturn(aResponse().withStatus(500).withHeader("Content-Type", "application/json")
                .withBody("{\"value\":{\"error\":\"session not created\",\"message\":\"Failed to install the app\"}}")));
        try {
            MobileRemoteProxy proxy = GridFixtures.proxy(registry, node.baseUrl(), GridFixtures.iosNodeCaps(UDID));

            TestSession failed = startSession(proxy, node.baseUrl(), true);
            proxy.afterSession(failed);
            failed.getSlot().doFinishRelease();
            Assert.assertEquals(starts.streak(UDID), 1);

            // the client is gone before the node answered
            TestSession gone = startSession(proxy, node.baseUrl(), false);
            proxy.afterSession(gone);
            gone.getSlot().doFinishRelease();
            // the session timed out before its start: it ignores the device for INACTIVITY_RELEASE_TIMEOUT
            TestSession timedOut = startSession(proxy, node.baseUrl(), true);
            proxy.beforeRelease(timedOut);
            proxy.afterSession(timedOut);

            Assert.assertEquals(starts.streak(UDID), 1);
        } finally {
            node.stop();
            MobileRemoteProxy.useFailedStarts(FailedStarts.fromEnv());
        }
    }
}
