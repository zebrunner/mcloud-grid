package com.zebrunner.mcloud.grid;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.eclipse.jetty.server.ServerConnector;
import org.openqa.grid.internal.GridRegistry;
import org.openqa.grid.internal.utils.configuration.GridHubConfiguration;
import org.openqa.grid.web.Hub;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/**
 * The hub with a device whose Appium answers every new session request with an error at once (#363): the hub tells the
 * failed starts from the answers it forwards, and ignores the device after 3 of them in a row.
 */
@Test(singleThreaded = true)
public class FailedStartsHubTest {
    private static final String UDID = "00008110-000A1B2C3D4E0001";
    private static final String OTHER_UDID = "00008110-000A1B2C3D4E0002";
    private static final String ERROR = "An unknown server-side error occurred while processing the command. Original error: Failed to install the app";

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private WireMockServer node;
    private Hub hub;
    private String url;

    @BeforeClass
    public void startHub() throws Exception {
        IgnoredDevices.clear();
        MobileRemoteProxy.useFailedStarts(new FailedStarts(Instant::now, 3, Duration.ofSeconds(60), Duration.ofSeconds(900), 50, 2));
        node = new WireMockServer(options().dynamicPort());
        node.start();
        node.stubFor(get(urlPathMatching(".*/status")).willReturn(okJson("{\"value\":{\"ready\":true}}")));
        node.stubFor(post(urlPathMatching(".*/session")).willReturn(aResponse().withStatus(500).withHeader("Content-Type", "application/json")
                .withBody("{\"value\":{\"error\":\"session not created\",\"message\":\"" + ERROR + "\\n    at stack\",\"stacktrace\":\"\"}}")));

        GridHubConfiguration config = new GridHubConfiguration();
        config.registry = MobileGridRegistry.class.getName();
        config.capabilityMatcher = new MobileCapabilityMatcher();
        config.port = 0;
        config.host = "127.0.0.1";
        config.newSessionWaitTimeout = 10_000;
        hub = new Hub(config);
        hub.start();
        url = "http://127.0.0.1:" + ((ServerConnector) HubLauncher.server(hub).getConnectors()[0]).getLocalPort();
        GridRegistry registry = hub.getRegistry();
        // two iOS devices: FAILED_SESSION_IGNORE_MAX_PERCENT lets one of them be ignored
        registry.add(GridFixtures.proxy(registry, "http://localhost:" + node.port(), GridFixtures.iosNodeCaps(UDID)));
        registry.add(GridFixtures.proxy(registry, "http://127.0.0.1:" + node.port(), GridFixtures.iosNodeCaps(OTHER_UDID)));
    }

    @AfterClass(alwaysRun = true)
    public void stopHub() throws Exception {
        if (hub != null) {
            hub.getRegistry().stop();
            hub.stop();
        }
        if (node != null) {
            node.stop();
        }
        MobileRemoteProxy.useFailedStarts(FailedStarts.fromEnv());
        IgnoredDevices.clear();
    }

    public void deviceThatFailsToStartThreeSessionsInARowIsIgnored() throws Exception {
        String request = "{\"capabilities\":{\"alwaysMatch\":{\"platformName\":\"iOS\",\"appium:udid\":\"" + UDID + "\","
                + "\"appium:app\":\"https://apps.example.com/app.ipa\"}}}";
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> answer = client.send(HttpRequest.newBuilder(URI.create(url + "/wd/hub/session")).timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(request)).build(),
                    HttpResponse.BodyHandlers.ofString());
            Assert.assertEquals(answer.statusCode(), 500, answer.body());
            Assert.assertTrue(answer.body().contains("Failed to install the app"), answer.body());
        }

        // the session ends in a thread of its own
        Instant until = Instant.now().plusSeconds(10);
        while (!IgnoredDevices.isIgnored(UDID) && Instant.now().isBefore(until)) {
            Thread.sleep(50);
        }
        IgnoredDevices.Entry entry = IgnoredDevices.get(UDID).orElseThrow(() -> new AssertionError("the device is not ignored"));
        Assert.assertEquals(entry.getReason(), "failed to start 3 sessions in a row: HTTP 500: " + ERROR);
        Assert.assertTrue(entry.secondsLeft() > 50 && entry.secondsLeft() <= 60, String.valueOf(entry.secondsLeft()));
        Assert.assertFalse(IgnoredDevices.isIgnored(OTHER_UDID));
    }
}
