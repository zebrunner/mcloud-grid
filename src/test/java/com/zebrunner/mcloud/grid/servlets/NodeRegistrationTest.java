package com.zebrunner.mcloud.grid.servlets;

import com.zebrunner.mcloud.grid.NodeRegistrations;
import org.openqa.grid.internal.GridRegistry;
import org.openqa.grid.internal.utils.configuration.GridNodeConfiguration;
import org.openqa.selenium.MutableCapabilities;
import org.openqa.selenium.json.Json;
import org.testng.Assert;
import org.testng.annotations.Test;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.InvalidParameterException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The transport of a registration stf-proxy tells (X-MCloud-Node-Transport): a plain registration is refused without
 * NODE_LEGACY_REGISTRATION, warned about with it. Concurrent registrations on a fresh hub do not change the shared default
 * capabilities of Selenium (#298).
 */
public class NodeRegistrationTest {
    private static final Json JSON = new Json();
    private static final String NO_PROXY = "com.example.NoSuchProxy";


    private static HttpServletRequest request(Map<String, String> headers, String body) {
        ByteArrayInputStream input = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        ServletInputStream stream = new ServletInputStream() {
            @Override
            public int read() {
                return input.read();
            }

            @Override
            public boolean isFinished() {
                return input.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {
                throw new UnsupportedOperationException();
            }
        };
        return ServletStubs.stub(HttpServletRequest.class, (method, args) -> {
            if ("getHeader".equals(method)) {
                return headers.get((String) args[0]);
            }
            if ("getInputStream".equals(method)) {
                return stream;
            }
            return null;
        });
    }

    @Test
    public void aPlainRegistrationIsRefusedWithoutLegacyRegistration() throws Exception {
        NodeRegistration servlet = new NodeRegistration(null, new NodeRegistrations(), false);
        List<Object> errors = new ArrayList<>();
        HttpServletResponse response = ServletStubs.stub(HttpServletResponse.class, (method, args) -> {
            if ("sendError".equals(method)) {
                errors.add(args[0]);
                errors.add(args[1]);
            }
            if ("setHeader".equals(method)) {
                Assert.fail("no header for a refused registration: " + args[0]);
            }
            return null;
        });

        servlet.doPost(request(Map.of(NodeRegistration.TRANSPORT_HEADER, " Plain "), "{\"configuration\": {}}"), response);

        Assert.assertEquals(errors.get(0), HttpServletResponse.SC_FORBIDDEN);
        Assert.assertTrue(String.valueOf(errors.get(1)).startsWith("The hub takes the registrations of the nodes over TLS or the WireGuard "
                + "tunnel of MCloud only (NODE_LEGACY_REGISTRATION=false of the hub)"), String.valueOf(errors.get(1)));
    }

    @Test
    public void aPlainRegistrationIsWarnedAboutOnceInAWhile() {
        NodeRegistration servlet = new NodeRegistration(null, new NodeRegistrations(), true);
        Instant at = Instant.parse("2026-11-09T12:00:00Z");

        Assert.assertTrue(servlet.warnAboutPlainRegistration("192.0.2.10", at));
        Assert.assertFalse(servlet.warnAboutPlainRegistration("192.0.2.11", at.plusSeconds(599)));
        Assert.assertTrue(servlet.warnAboutPlainRegistration(null, at.plusSeconds(600)));
    }

    /**
     * A registration request of zebrunner/appium (Selenium 2: the capabilities next to the configuration); a proxy class
     * that does not exist makes the registration fail once its RegistrationRequest is built.
     */
    private static String v2Request(int node) {
        return String.format("{\"capabilities\": [{\"maxInstances\": 1, \"deviceName\": \"Phone_%1$s\", \"platformName\": \"ANDROID\", "
                + "\"udid\": \"R3CX0000000%1$s\", \"automationName\": \"uiautomator2\"}], \"configuration\": {\"proxy\": \"%2$s\", "
                + "\"url\": \"http://node-%1$s:4723/wd/hub\", \"host\": \"node-%1$s\", \"port\": 4723, \"hubHost\": \"hub\", \"hubPort\": 4444, "
                + "\"maxSession\": 1, \"register\": true, \"registerCycle\": 5000, \"custom\": {\"nodeAuth\": \"hub-token-v1\"}}}", node, NO_PROXY);
    }

    /**
     * A registration request of Selenium 3: the capabilities in the configuration.
     */
    private static String v3Request(int node) {
        return String.format("{\"configuration\": {\"proxy\": \"%2$s\", \"url\": \"http://node-%1$s:4723/wd/hub\", \"host\": \"node-%1$s\", "
                + "\"port\": 4723, \"hubHost\": \"hub\", \"hubPort\": 4444, \"maxSession\": 1, \"capabilities\": [{\"maxInstances\": 1, "
                + "\"deviceName\": \"Phone_%1$s\", \"platformName\": \"ANDROID\", \"udid\": \"R3CX0000000%1$s\"}]}}", node, NO_PROXY);
    }

    /**
     * @return the default capabilities of Selenium, the same objects in every {@code new GridNodeConfiguration()}
     */
    private static List<MutableCapabilities> defaultCapabilities() {
        return new GridNodeConfiguration().capabilities;
    }

    /**
     * Brings the default capabilities back to their state in a fresh JVM: the keys of DefaultNodeWebDriver.json only.
     */
    @SuppressWarnings("unchecked")
    private static void resetDefaultCapabilities() throws IOException {
        String json;
        try (InputStream input = GridNodeConfiguration.class.getResourceAsStream("/org/openqa/grid/common/defaults/DefaultNodeWebDriver.json")) {
            json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        Map<String, Object> defaults = JSON.toType(json, Json.MAP_TYPE);
        List<Map<String, Object>> fresh = (List<Map<String, Object>>) defaults.get("capabilities");
        List<MutableCapabilities> shared = defaultCapabilities();
        Assert.assertEquals(shared.size(), fresh.size());
        for (int i = 0; i < shared.size(); i++) {
            for (String key : new ArrayList<>(shared.get(i).asMap().keySet())) {
                if (!fresh.get(i).containsKey(key)) {
                    shared.get(i).setCapability(key, (Object) null);
                }
            }
            Assert.assertEquals(shared.get(i).asMap().keySet(), fresh.get(i).keySet());
        }
    }

    private static Map<String, Object> configuration(byte[] body) {
        Map<String, Object> request = JSON.toType(new String(body, StandardCharsets.UTF_8), Json.MAP_TYPE);
        return asMap(request.get("configuration"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    @Test
    public void aV2RequestIsRegisteredWithCapabilitiesOfItsOwn() {
        byte[] body = v2Request(1).getBytes(StandardCharsets.UTF_8);

        byte[] own = NodeRegistration.withOwnCapabilities(body);

        Map<String, Object> request = JSON.toType(new String(own, StandardCharsets.UTF_8), Json.MAP_TYPE);
        Assert.assertEquals(configuration(own).get("capabilities"), request.get("capabilities"));
        Map<String, Object> rest = new HashMap<>(configuration(own));
        rest.remove("capabilities");
        Assert.assertEquals(rest, configuration(body));
        Assert.assertEquals(request.keySet(), Set.of("capabilities", "configuration"));
        // the configuration Selenium builds has new capabilities in every request, not the shared defaults
        String json = JSON.toJson(configuration(own));
        MutableCapabilities first = GridNodeConfiguration.loadFromJSON(json).capabilities.get(0);
        MutableCapabilities second = GridNodeConfiguration.loadFromJSON(json).capabilities.get(0);
        Assert.assertNotSame(first, second);
        Assert.assertFalse(defaultCapabilities().stream().anyMatch(capabilities -> capabilities == first));
        Assert.assertEquals(first.getCapability("udid"), "R3CX00000001");
    }

    @Test
    public void otherRequestsAreRegisteredAsTheyAre() {
        for (String other : List.of(v3Request(1), "{\"configuration\": {}}", "{\"capabilities\": [], \"configuration\": {}}",
                "{\"capabilities\": [{}], \"configuration\": \"\"}", "[]", "null", "{not json")) {
            byte[] body = other.getBytes(StandardCharsets.UTF_8);
            Assert.assertSame(NodeRegistration.withOwnCapabilities(body), body, other);
        }
    }

    /**
     * Registers the requests at the same moment, each in a thread of its own, as the nodes after a start of the hub.
     *
     * @return the errors of the registrations
     */
    private static List<Throwable> registerAtOnce(NodeRegistration servlet, List<String> bodies) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(bodies.size());
        ExecutorService threads = Executors.newFixedThreadPool(bodies.size());
        try {
            List<Future<Throwable>> results = new ArrayList<>();
            for (String body : bodies) {
                results.add(threads.submit(() -> {
                    List<Object> errors = new ArrayList<>();
                    HttpServletResponse response = ServletStubs.stub(HttpServletResponse.class, (method, args) -> {
                        if ("sendError".equals(method)) {
                            errors.add(args[0] + " " + args[1]);
                        }
                        return null;
                    });
                    barrier.await();
                    try {
                        servlet.doPost(request(Map.of(), body), response);
                    } catch (RuntimeException e) {
                        return e;
                    }
                    return new AssertionError("answered: " + errors);
                }));
            }
            List<Throwable> errors = new ArrayList<>();
            for (Future<Throwable> result : results) {
                errors.add(result.get(60, TimeUnit.SECONDS));
            }
            return errors;
        } finally {
            threads.shutdownNow();
        }
    }

    /**
     * The registration got to its proxy: Selenium built its RegistrationRequest.
     */
    private static void assertProxyReached(List<Throwable> errors, int round) {
        for (Throwable error : errors) {
            Assert.assertTrue(error instanceof InvalidParameterException && String.valueOf(error.getMessage()).contains(NO_PROXY),
                    "round " + round + ": " + error);
        }
    }

    @Test(timeOut = 120_000)
    public void concurrentV2RegistrationsOnAFreshHubDoNotChangeTheDefaultCapabilities() throws Exception {
        NodeRegistration servlet = new NodeRegistration(ServletStubs.stub(GridRegistry.class, (method, args) -> null), new NodeRegistrations(),
                true);
        List<String> bodies = IntStream.rangeClosed(1, 8).mapToObj(NodeRegistrationTest::v2Request).collect(Collectors.toList());
        try {
            for (int round = 1; round <= 100; round++) {
                resetDefaultCapabilities();
                List<Map<String, Object>> fresh = defaultCapabilities().stream().map(capabilities -> new HashMap<>(capabilities.asMap())).collect(Collectors.toList());

                assertProxyReached(registerAtOnce(servlet, bodies), round);

                Assert.assertEquals(defaultCapabilities().stream().map(capabilities -> new HashMap<>(capabilities.asMap())).collect(Collectors.toList()), fresh,
                        "round " + round);
            }
        } finally {
            NodeRegistration.warmUpDefaultCapabilities();
        }
    }

    @Test(timeOut = 120_000)
    public void concurrentV3RegistrationsAfterTheWarmUpDoNotCorruptTheDefaultCapabilities() throws Exception {
        NodeRegistration servlet = new NodeRegistration(ServletStubs.stub(GridRegistry.class, (method, args) -> null), new NodeRegistrations(),
                true);
        List<String> bodies = IntStream.rangeClosed(1, 8).mapToObj(NodeRegistrationTest::v3Request).collect(Collectors.toList());
        try {
            for (int round = 1; round <= 100; round++) {
                resetDefaultCapabilities();
                NodeRegistration.warmUpDefaultCapabilities();
                List<Set<String>> keys = defaultCapabilities().stream().map(capabilities -> new HashSet<>(capabilities.asMap().keySet()))
                        .collect(Collectors.toList());

                assertProxyReached(registerAtOnce(servlet, bodies), round);

                // Selenium 3 requests still set the values of the defaults, but insert no key
                Assert.assertEquals(defaultCapabilities().stream().map(capabilities -> new HashSet<>(capabilities.asMap().keySet())).collect(Collectors.toList()),
                        keys, "round " + round);
            }
        } finally {
            NodeRegistration.warmUpDefaultCapabilities();
        }
    }
}
