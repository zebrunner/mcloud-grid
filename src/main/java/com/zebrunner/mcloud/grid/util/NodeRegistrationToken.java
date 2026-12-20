package com.zebrunner.mcloud.grid.util;

import org.apache.commons.lang3.StringUtils;
import org.openqa.grid.common.RegistrationRequest;
import org.openqa.grid.internal.utils.configuration.GridNodeConfiguration;
import org.openqa.selenium.remote.http.HttpClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * The node token a node registers with in 'custom' of its configuration ({@link #CUSTOM_KEY}, NODE_REGISTRATION_TOKEN of
 * zebrunner/appium), see {@link NodeToken}, and the credential the hub sends to that node with every request
 * (zebrunner/appium answers nothing else but the container itself): its hub token in {@link NodeHubToken#HEADER}
 * ({@link #hubToken}), or the node token itself in {@link #HEADER} for a node of an earlier zebrunner/appium
 * ({@link #of}, deprecated: NODE_LEGACY_REGISTRATION of the hub).
 */
public final class NodeRegistrationToken {
    public static final String CUSTOM_KEY = "registrationToken";
    public static final String HEADER = "X-MCloud-Node-Token";

    private final String header;
    private final String token;

    private NodeRegistrationToken(String header, String token) {
        this.header = header;
        this.token = token;
    }

    /**
     * @return the credential of a node of an earlier zebrunner/appium: its node token in {@link #HEADER}
     * @throws IllegalArgumentException when the token is empty
     */
    public static NodeRegistrationToken of(String token) {
        return new NodeRegistrationToken(HEADER, nonEmpty(token));
    }

    /**
     * @return the credential of a node that takes a hub token: the hub token in {@link NodeHubToken#HEADER}
     * @throws IllegalArgumentException when the token is empty
     */
    public static NodeRegistrationToken hubToken(String token) {
        return new NodeRegistrationToken(NodeHubToken.HEADER, nonEmpty(token));
    }

    private static String nonEmpty(String token) {
        String value = StringUtils.trimToEmpty(token);
        if (value.isEmpty()) {
            throw new IllegalArgumentException("The token is empty");
        }
        return value;
    }

    /**
     * @return the header the token goes to the node in
     */
    public String getHeader() {
        return header;
    }

    /**
     * Takes the token out of the request, so that it is in no copy of the node configuration the hub keeps and shows
     * (the console, /grid/api/proxy).
     *
     * @return the token the node sent, trimmed; null if it sent none
     */
    public static String take(RegistrationRequest request) {
        GridNodeConfiguration configuration = request.getConfiguration();
        String sent = null;
        if (configuration != null && configuration.custom != null && configuration.custom.containsKey(CUSTOM_KEY)) {
            // the map of a parsed request may be immutable
            Map<String, String> custom = new HashMap<>(configuration.custom);
            sent = custom.remove(CUSTOM_KEY);
            configuration.custom = custom;
        }
        return sent == null ? null : sent.trim();
    }

    /**
     * @return the client that sends the token to the node with every request
     */
    public HttpClient authenticate(HttpClient client) {
        return request -> {
            request.setHeader(header, token);
            return client.execute(request);
        };
    }

    /**
     * @return the client of the requests of the hub itself to the node (the Appium status checks) with the token
     */
    public HttpClientApache authenticate(HttpClientApache client) {
        return client.withHeader(header, token);
    }

    /**
     * Sets the header of the token on another request of the hub to the node, e.g. the WebSocket of a Playwright session.
     *
     * @param setHeader sets a header of the request: name, value
     */
    public void authenticate(BiConsumer<String, String> setHeader) {
        setHeader.accept(header, token);
    }

    /**
     * @param sent the token of a request, e.g. the hub token of the check of a node (/grid/api/proxy)
     * @return true if it is this token in {@link NodeHubToken#HEADER}, compared in constant time
     */
    public boolean isHubToken(String sent) {
        return NodeHubToken.HEADER.equals(header) && sent != null
                && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), sent.trim().getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String toString() {
        return SecretMasking.MASK;
    }
}
