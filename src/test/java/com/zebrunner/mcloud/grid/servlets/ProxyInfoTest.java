package com.zebrunner.mcloud.grid.servlets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zebrunner.mcloud.grid.GridFixtures;
import com.zebrunner.mcloud.grid.MobileRemoteProxy;
import com.zebrunner.mcloud.grid.util.NodeHubToken;
import com.zebrunner.mcloud.grid.util.NodeToken;
import org.openqa.grid.common.RegistrationRequest;
import org.openqa.grid.internal.GridRegistry;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.Map;

public class ProxyInfoTest {
    private static final String NODE_1 = "http://node-1:4723";
    private static final String NODE_2 = "http://node-2:4723";
    private static final String NODE_3 = "http://node-3:4723";

    private GridRegistry registry;

    @BeforeMethod
    public void registerNodes() {
        registry = GridFixtures.registry();
        registry.add(GridFixtures.proxy(registry, NODE_1, GridFixtures.androidNodeCaps("udid-1")));
        registry.add(GridFixtures.proxy(registry, NODE_2, GridFixtures.iosNodeCaps("udid-2")));
    }

    @AfterMethod(alwaysRun = true)
    public void stopRegistry() {
        registry.stop();
    }

    private ServletStubs.Response get(Map<String, String> parameters) throws Exception {
        return get(Map.of(), parameters);
    }

    private ServletStubs.Response get(Map<String, String> headers, Map<String, String> parameters) throws Exception {
        ServletStubs.Response response = new ServletStubs.Response();
        new ProxyInfo(registry).doGet(ServletStubs.request(headers, parameters), response.servletResponse);
        Assert.assertEquals(response.calls.get("setContentType"), "application/json");
        Assert.assertEquals(response.calls.get("setStatus"), 200);
        return response;
    }

    @Test
    public void answersWhetherTheNodeOfTheIdIsRegistered() throws Exception {
        String body = get(Map.of("id", NODE_1)).body();

        JsonNode json = new ObjectMapper().readTree(body);
        Assert.assertTrue(json.get("success").asBoolean(), body);
        Assert.assertEquals(json.get("id").asText(), NODE_1);
        Assert.assertEquals(json.get("msg").asText(), "The node is registered.");
        Assert.assertEquals(json.size(), 3, body);
        for (String detail : new String[] {"udid-1", "Pixel", "ANDROID", "capabilities", "configuration", "request", NODE_2}) {
            Assert.assertFalse(body.contains(detail), "'" + detail + "' in " + body);
        }
    }

    @Test
    public void anUnknownIdIsNotRegistered() throws Exception {
        for (String id : new String[] {"none", NODE_1 + "/wd/hub", "http://node-1:4724", "node-1"}) {
            String body = get(Map.of("id", id)).body();
            JsonNode json = new ObjectMapper().readTree(body);
            Assert.assertFalse(json.get("success").asBoolean(), id + ": " + body);
            Assert.assertEquals(json.get("msg").asText(), "The node is not registered.");
            Assert.assertFalse(body.contains("node-2") || body.contains("udid"), body);
        }
    }

    @Test
    public void withoutAnIdNoNodeIsTold() throws Exception {
        for (Map<String, String> parameters : java.util.List.of(Map.<String, String>of(), Map.of("id", ""))) {
            String body = get(parameters).body();
            JsonNode json = new ObjectMapper().readTree(body);
            Assert.assertFalse(json.get("success").asBoolean(), body);
            Assert.assertTrue(json.get("msg").asText().contains("?id=<node id>"), body);
            Assert.assertFalse(body.contains("node-1") || body.contains("node-2"), body);
        }
    }

    /**
     * Registers NODE_3, a node that takes a hub token and, with checks true, sends it in the checks of its registration.
     */
    private void registerNodeWithHubToken(boolean checks) {
        RegistrationRequest request = GridFixtures.registrationRequest(NODE_3, GridFixtures.androidNodeCaps("udid-3"));
        request.getConfiguration().custom.put(NodeHubToken.CUSTOM_KEY, NodeHubToken.VERSION);
        if (checks) {
            request.getConfiguration().custom.put(NodeHubToken.CHECK_KEY, NodeHubToken.VERSION);
        }
        registry.add(new MobileRemoteProxy(request, registry));
    }

    private static boolean registered(ServletStubs.Response response) throws Exception {
        return new ObjectMapper().readTree(response.body()).get("success").asBoolean();
    }

    @Test
    public void aNodeThatSendsItsHubTokenIsRegisteredForItsHubTokenOnly() throws Exception {
        registerNodeWithHubToken(true);
        String hubToken = NodeHubToken.of(NodeToken.parse(GridFixtures.NODE_TOKEN).orElseThrow());

        ServletStubs.Response answer = get(Map.of(NodeHubToken.HEADER, hubToken), Map.of("id", NODE_3));
        Assert.assertTrue(registered(answer), answer.body());
        Assert.assertEquals(new ObjectMapper().readTree(answer.body()).get("id").asText(), NODE_3);
        Assert.assertTrue(registered(get(Map.of(NodeHubToken.HEADER, " " + hubToken + " "), Map.of("id", NODE_3))));

        for (Map<String, String> headers : java.util.List.of(Map.<String, String>of(), Map.of(NodeHubToken.HEADER, ""),
                Map.of(NodeHubToken.HEADER, hubToken + "x"), Map.of(NodeHubToken.HEADER, hubToken.substring(1)),
                Map.of(NodeHubToken.HEADER, GridFixtures.NODE_TOKEN), Map.of("X-MCloud-Node-Token", GridFixtures.NODE_TOKEN))) {
            String body = get(headers, Map.of("id", NODE_3)).body();
            JsonNode json = new ObjectMapper().readTree(body);
            Assert.assertFalse(json.get("success").asBoolean(), headers + ": " + body);
            Assert.assertEquals(json.get("msg").asText(), "The node is not registered.", body);
            Assert.assertFalse(body.contains("node-3"), body);
        }
        // the hub token of a node is no answer about another node
        Assert.assertTrue(registered(get(Map.of(NodeHubToken.HEADER, hubToken), Map.of("id", NODE_1))));
        Assert.assertFalse(registered(get(Map.of(NodeHubToken.HEADER, hubToken), Map.of("id", "http://node-4:4723"))));
    }

    @Test
    public void aNodeThatDoesNotSendItsHubTokenInTheChecksIsRegisteredWithoutIt() throws Exception {
        registerNodeWithHubToken(false);

        Assert.assertTrue(registered(get(Map.of("id", NODE_3))));
        Assert.assertTrue(registered(get(Map.of(NodeHubToken.HEADER, "mch1.other"), Map.of("id", NODE_3))));
    }
}
