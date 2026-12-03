package com.zebrunner.mcloud.grid.util;

import org.openqa.grid.common.RegistrationRequest;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The hub tokens of the nodes: derived from the node token with the secret of the hub, answered to a registration of a
 * node that takes one.
 */
public class NodeHubTokenTest {
    private static final String TOKEN = "mcn1.node-1.AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_abcde";
    private static final String OTHER_TOKEN = "mcn1.node-2.ZbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_abcde";
    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    private static byte[] body(String custom) {
        return ("{\"capabilities\": [{\"platformName\": \"ANDROID\"}], \"configuration\": {\"url\": \"http://10.0.0.5:4723/wd/hub\""
                + (custom == null ? "" : ", \"custom\": " + custom) + "}}").getBytes(StandardCharsets.UTF_8);
    }

    private static String custom(String token, String nodeAuth) {
        return "{\"registrationToken\": \"" + token + "\"" + (nodeAuth == null ? "" : ", \"nodeAuth\": \"" + nodeAuth + "\"") + "}";
    }

    @Test
    public void theHubTokenIsAnHmacOfTheNodeToken() {
        String hubToken = NodeHubToken.derive(SECRET, TOKEN);

        Assert.assertTrue(hubToken.matches("mch1\\.[A-Za-z0-9_-]{43}"), hubToken);
        Assert.assertEquals(NodeHubToken.derive(SECRET, TOKEN), hubToken, "the same for every registration of the node");
        Assert.assertNotEquals(NodeHubToken.derive(SECRET, OTHER_TOKEN), hubToken, "another node token");
        Assert.assertNotEquals(NodeHubToken.derive("another secret of at least 32 characters".getBytes(StandardCharsets.UTF_8), TOKEN),
                hubToken, "another hub");
        Assert.assertFalse(hubToken.contains("AbCdEf"), hubToken);
        // HMAC-SHA256 of "mcloud-hub-token-v1\n" + the node token with the secret, base64url without padding
        Assert.assertEquals(NodeHubToken.derive(SECRET, TOKEN), "mch1.3QfYISXeg1ZFCvkMzxDZJJFQru2Ai7woY1i4bs2Jz8Q");
    }

    @Test
    public void theSecretIsRandomWithoutNodeHubTokenSecret() {
        byte[] first = NodeHubToken.secret(null);
        Assert.assertEquals(first.length, 32);
        Assert.assertNotEquals(NodeHubToken.secret(""), first, "a restart of the hub changes the hub tokens");
        Assert.assertEquals(NodeHubToken.secret("0123456789abcdef0123456789abcdef"), SECRET);
        IllegalArgumentException e = Assert.expectThrows(IllegalArgumentException.class, () -> NodeHubToken.secret("short-secret"));
        Assert.assertEquals(e.getMessage(), "NODE_HUB_TOKEN_SECRET has 12 characters, at least 32 are needed.");
    }

    @Test
    public void aNodeThatTakesAHubTokenGetsItInTheAnswer() {
        NodeHubToken.setSecret(SECRET);

        Assert.assertEquals(NodeHubToken.forRegistration(body(custom(TOKEN, "hub-token-v1"))), Optional.of(NodeHubToken.derive(SECRET, TOKEN)));
        Assert.assertEquals(NodeHubToken.forRegistration(body(custom(" " + TOKEN + "\n", "hub-token-v1"))),
                Optional.of(NodeHubToken.derive(SECRET, TOKEN)), "the token is trimmed as by the registration");
        Assert.assertEquals(NodeHubToken.of(NodeToken.parse(TOKEN).orElseThrow()), NodeHubToken.derive(SECRET, TOKEN));
    }

    @Test
    public void noHubTokenForAnythingElse() {
        // an earlier zebrunner/appium, another version, no token, a malformed token, no custom, not the JSON of a node
        for (byte[] body : List.of(body(custom(TOKEN, null)), body(custom(TOKEN, "hub-token-v2")), body("{\"nodeAuth\": \"hub-token-v1\"}"),
                body(custom("mcn1.node-1.short", "hub-token-v1")), body(custom("not-a-node-token", "hub-token-v1")), body(null),
                body("\"custom\""), "[1, 2]".getBytes(StandardCharsets.UTF_8), "not json".getBytes(StandardCharsets.UTF_8),
                new byte[0], "{\"configuration\": \"x\"}".getBytes(StandardCharsets.UTF_8))) {
            Assert.assertEquals(NodeHubToken.forRegistration(body), Optional.empty(), new String(body, StandardCharsets.UTF_8));
        }
        Assert.assertEquals(NodeHubToken.forRegistration(
                body("{\"registrationToken\": 1, \"nodeAuth\": \"hub-token-v1\"}")), Optional.empty());
    }

    @Test
    public void aNodeTellsThatItTakesAHubToken() {
        Assert.assertTrue(NodeHubToken.isTakenBy(request(Map.of("registrationToken", TOKEN, "nodeAuth", "hub-token-v1"))));
        Assert.assertFalse(NodeHubToken.isTakenBy(request(Map.of("registrationToken", TOKEN))));
        Assert.assertFalse(NodeHubToken.isTakenBy(request(Map.of("nodeAuth", "hub-token-v2"))));
        Assert.assertFalse(NodeHubToken.isTakenBy(request(null)));
    }

    private static RegistrationRequest request(Map<String, String> custom) {
        Map<String, Object> configuration = new HashMap<>();
        configuration.put("url", "http://10.0.0.5:4723/wd/hub");
        if (custom != null) {
            configuration.put("custom", custom);
        }
        return RegistrationRequest.fromJson(Map.of("configuration", configuration));
    }
}
