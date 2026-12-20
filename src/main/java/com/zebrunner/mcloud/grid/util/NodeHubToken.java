package com.zebrunner.mcloud.grid.util;

import org.apache.commons.lang3.StringUtils;
import org.openqa.grid.common.RegistrationRequest;
import org.openqa.grid.internal.utils.configuration.GridNodeConfiguration;
import org.openqa.selenium.json.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/**
 * The hub token of a node: the token the hub sends to the node (zebrunner/appium) in {@link #HEADER} of its requests
 * instead of the node token, which is the credential of the host for STF and the MDM too. It is derived from the node
 * token: {@code mch1.<base64url of HMAC-SHA256(secret of the hub, "mcloud-hub-token-v1\n" + node token)>}, so a hub token
 * seen on the network between the hub and the node opens the Appium of the nodes of that host only, and never STF.
 * <p>
 * The node gets it in {@link #HEADER} of the answer of {@code /grid/register} (over TLS or the WireGuard tunnel of
 * MCloud) when it tells it takes one ({@link #CUSTOM_KEY} {@link #VERSION} in 'custom' of its configuration); a node that
 * tells it sends it back in the checks of its registration ({@link #CHECK_KEY} {@link #VERSION}) is told it is registered
 * only with it, see ProxyInfo. The secret is
 * NODE_HUB_TOKEN_SECRET (at least {@link #MIN_SECRET_LENGTH} characters) or else random at every start of the hub: a
 * restart changes the hub tokens, the nodes register again and get the new ones. The value is never logged.
 */
public final class NodeHubToken {
    public static final String HEADER = "X-MCloud-Hub-Token";
    public static final String CUSTOM_KEY = "nodeAuth";
    public static final String CHECK_KEY = "nodeCheck";
    public static final String VERSION = "hub-token-v1";
    public static final String PREFIX = "mch1.";
    static final String SECRET_ENV = "NODE_HUB_TOKEN_SECRET";
    static final int MIN_SECRET_LENGTH = 32;
    private static final String CONTEXT = "mcloud-hub-token-v1\n";
    private static final Json JSON = new Json();
    private static final SecureRandom RANDOM = new SecureRandom();

    private static volatile byte[] secret = secret(System.getenv(SECRET_ENV));

    private NodeHubToken() {
        //hide
    }

    /**
     * @return the secret of the hub tokens: the value of NODE_HUB_TOKEN_SECRET, random without it
     * @throws IllegalArgumentException when the value is shorter than {@link #MIN_SECRET_LENGTH}
     */
    static byte[] secret(String value) {
        if (StringUtils.isEmpty(value)) {
            byte[] random = new byte[32];
            RANDOM.nextBytes(random);
            return random;
        }
        if (value.length() < MIN_SECRET_LENGTH) {
            throw new IllegalArgumentException(String.format("%s has %s characters, at least %s are needed.",
                    SECRET_ENV, value.length(), MIN_SECRET_LENGTH));
        }
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Replaces the secret of the hub tokens, for the tests.
     */
    static void setSecret(byte[] value) {
        secret = value.clone();
    }

    /**
     * @return the hub token of the node token
     */
    public static String of(NodeToken token) {
        return derive(secret, token.getValue());
    }

    static String derive(byte[] key, String nodeToken) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal((CONTEXT + nodeToken).getBytes(StandardCharsets.UTF_8));
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    /**
     * @return true if the node takes a hub token: {@link #CUSTOM_KEY} is {@link #VERSION} in 'custom' of its configuration
     */
    public static boolean isTakenBy(RegistrationRequest request) {
        return VERSION.equals(custom(request, CUSTOM_KEY));
    }

    /**
     * @return true if the node sends its hub token in {@link #HEADER} of the checks of its registration
     *         ({@code GET /grid/api/proxy}): {@link #CHECK_KEY} is {@link #VERSION} in 'custom' of its configuration
     */
    public static boolean isSentInChecksBy(RegistrationRequest request) {
        return VERSION.equals(custom(request, CHECK_KEY));
    }

    private static String custom(RegistrationRequest request, String key) {
        GridNodeConfiguration configuration = request.getConfiguration();
        return configuration == null || configuration.custom == null ? null : configuration.custom.get(key);
    }

    /**
     * The hub token of the answer of a registration request: only for a node that takes it and sends a node token of the
     * right format. The node token is not verified here (the registration verifies it with STF later): the hub token of
     * a token is no secret for the one who sent it, and only the node of a verified token gets requests with it.
     *
     * @param body the registration request, the JSON of zebrunner/appium: {"configuration": {"custom": {...}}, ...}
     * @return the hub token for the answer, empty for anything else
     */
    public static Optional<String> forRegistration(byte[] body) {
        Map<String, Object> custom;
        try {
            Map<String, Object> request = JSON.toType(new String(body, StandardCharsets.UTF_8), Json.MAP_TYPE);
            Object configuration = request == null ? null : request.get("configuration");
            Object value = configuration instanceof Map ? ((Map<?, ?>) configuration).get("custom") : null;
            if (!(value instanceof Map)) {
                return Optional.empty();
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) value;
            custom = map;
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        if (!VERSION.equals(custom.get(CUSTOM_KEY)) || !(custom.get(NodeRegistrationToken.CUSTOM_KEY) instanceof String)) {
            return Optional.empty();
        }
        return NodeToken.parse(((String) custom.get(NodeRegistrationToken.CUSTOM_KEY)).trim()).map(NodeHubToken::of);
    }
}
