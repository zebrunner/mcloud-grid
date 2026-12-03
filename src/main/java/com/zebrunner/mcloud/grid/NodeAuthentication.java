package com.zebrunner.mcloud.grid;

import com.zebrunner.mcloud.grid.integration.client.NodeTokenVerifier;
import com.zebrunner.mcloud.grid.integration.client.StfNodes;
import com.zebrunner.mcloud.grid.util.NodeHubToken;
import com.zebrunner.mcloud.grid.util.NodeRegistrationToken;
import com.zebrunner.mcloud.grid.util.NodeToken;
import org.apache.commons.lang3.StringUtils;
import org.openqa.grid.common.RegistrationRequest;
import org.openqa.grid.common.exception.GridException;

import java.net.MalformedURLException;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Decides whether a node may register by the node token in 'custom' of its configuration ({@code mcn1.<label>.<secret>},
 * see {@link NodeToken}): it is accepted only when STF verifies it for the host of the node URL
 * (POST /api/v1/nodes/verify answers 200). The token is taken out of the request in any case. The messages of the
 * rejections go to the node (the answer of /grid/register) and to the log of the hub, they never contain a token.
 * <p>
 * A node that takes a hub token ({@link NodeHubToken}) gets the requests of the hub with it; a node of an earlier
 * zebrunner/appium gets them with its node token, as long as NODE_LEGACY_REGISTRATION of the hub is not false
 * (deprecated: the node token, the credential of the host for STF too, goes to the node with every request).
 */
public final class NodeAuthentication {
    private static final Logger LOGGER = Logger.getLogger(NodeAuthentication.class.getName());
    static final String LEGACY_REGISTRATION_ENV = "NODE_LEGACY_REGISTRATION";
    private static final Duration LEGACY_WARNING_PERIOD = Duration.ofMinutes(10);
    private static final int MAX_LEGACY_WARNINGS = 1000;

    private final NodeTokenVerifier verifier;
    private final VerificationLimit limit;
    private final boolean legacyRegistration;
    private final Map<String, Instant> legacyWarnings = new ConcurrentHashMap<>();

    /**
     * @param verifier the node registry of STF, null when STF_URL and STF_TOKEN are not set (then no node is accepted)
     */
    public NodeAuthentication(NodeTokenVerifier verifier) {
        this(verifier, legacyRegistrationFromEnv());
    }

    /**
     * @param legacyRegistration false refuses the nodes that take no hub token (the nodes of an earlier zebrunner/appium)
     */
    public NodeAuthentication(NodeTokenVerifier verifier, boolean legacyRegistration) {
        this(verifier, new VerificationLimit(Instant::now), legacyRegistration);
    }

    NodeAuthentication(NodeTokenVerifier verifier, VerificationLimit limit) {
        this(verifier, limit, true);
    }

    NodeAuthentication(NodeTokenVerifier verifier, VerificationLimit limit, boolean legacyRegistration) {
        this.verifier = verifier;
        this.limit = limit;
        this.legacyRegistration = legacyRegistration;
    }

    /**
     * @return the authentication of the hub configuration (STF_URL, STF_TOKEN, NODE_LEGACY_REGISTRATION)
     */
    public static NodeAuthentication fromEnv() {
        return new NodeAuthentication(StfNodes.fromEnv().orElse(null));
    }

    /**
     * @return NODE_LEGACY_REGISTRATION of the hub: true (the default) registers the nodes of an earlier zebrunner/appium
     *         (they get the node token back from the hub) and the nodes that register without TLS and without the
     *         WireGuard tunnel of MCloud; false refuses them
     */
    public static boolean legacyRegistrationFromEnv() {
        return legacyRegistration(System.getenv(LEGACY_REGISTRATION_ENV));
    }

    static boolean legacyRegistration(String value) {
        return !"false".equalsIgnoreCase(StringUtils.trimToEmpty(value));
    }

    public boolean isLegacyRegistration() {
        return legacyRegistration;
    }

    /**
     * The node that may register.
     */
    public static final class Accepted {
        private final RegistrationRequest request;
        private final NodeToken nodeToken;
        private final String host;
        private final boolean hubToken;

        Accepted(RegistrationRequest request, NodeToken nodeToken, String host, boolean hubToken) {
            this.request = request;
            this.nodeToken = nodeToken;
            this.host = host;
            this.hubToken = hubToken;
        }

        /**
         * @return the request without the token
         */
        public RegistrationRequest getRequest() {
            return request;
        }

        /**
         * @return the token the hub sends to the node in its requests: its hub token, the node token for a node of an
         *         earlier zebrunner/appium
         */
        public NodeRegistrationToken getCredential() {
            return hubToken ? NodeRegistrationToken.hubToken(NodeHubToken.of(nodeToken)) : NodeRegistrationToken.of(nodeToken.getValue());
        }

        /**
         * @return true if the node takes a hub token, false for a node of an earlier zebrunner/appium
         */
        public boolean hasHubToken() {
            return hubToken;
        }

        public NodeToken getNodeToken() {
            return nodeToken;
        }

        /**
         * @return the host of the node URL, the one STF verified the node token for
         */
        public String getHost() {
            return host;
        }
    }

    /**
     * Takes the token out of the request and checks it.
     *
     * @throws GridException with the reason when the node may not register
     */
    public Accepted accept(RegistrationRequest request) {
        return accept(request, host -> { });
    }

    /**
     * Takes the token out of the request and checks it.
     *
     * @param hostCheck the check of the host of the node URL (e.g. NODE_ALLOWED_NETWORKS), which throws a GridException
     *                  when the node may not register; it runs before the request to STF, after the checks without it
     *                  and the {@link VerificationLimit} of the tokens STF did not answer recently
     * @throws GridException with the reason when the node may not register
     */
    public Accepted accept(RegistrationRequest request, Consumer<String> hostCheck) {
        String sent = NodeRegistrationToken.take(request);
        String node = request.getConfiguration() == null ? "(no configuration)" : String.valueOf(request.getConfiguration().getRemoteHost());
        if (StringUtils.isEmpty(sent)) {
            throw new GridException(String.format("Node %s has no node token, so it is not registered. "
                    + "Join the node to get one (NODE_REGISTRATION_TOKEN of the node is its node token).", node));
        }
        if (!NodeToken.hasNodeTokenPrefix(sent)) {
            throw new GridException(String.format("Node %s has a token that is not a node token (mcn1.<label>.<secret>), "
                    + "so it is not registered. Join the node to get its node token.", node));
        }
        NodeToken token = NodeToken.parse(sent).orElseThrow(() -> new GridException(String.format(
                "Node %s has a malformed node token, so it is not registered. Join the node again to get a valid one.", node)));
        boolean hubToken = NodeHubToken.isTakenBy(request);
        if (!hubToken && !legacyRegistration) {
            throw new GridException(String.format("Node %s (%s) is of an earlier zebrunner/appium that takes the node token back from "
                    + "the hub, so it is not registered (NODE_LEGACY_REGISTRATION=false of the hub): update the appium image of the node "
                    + "(APPIUM_VERSION of mcloud-agent).", node, token.getLabel()));
        }
        String host = host(request).orElseThrow(() -> new GridException(String.format(
                "Node %s has no valid URL, so it is not registered.", node)));
        if (verifier == null) {
            throw new GridException(String.format("Node %s (%s) has a node token, but STF_URL and STF_TOKEN of the hub are not set, "
                    + "so it is not registered.", node, token.getLabel()));
        }
        Optional<StfNodes.Verification> cached = verifier.cached(token, host);
        if (!cached.isPresent() && !limit.tryAcquire(token, host)) {
            throw new GridException(String.format("Node %s (%s) is not registered now: the hub verifies with STF at most %s; "
                    + "the node registers again later.", node, token.getLabel(), limit));
        }
        hostCheck.accept(host);
        StfNodes.Verification verification = cached.orElseGet(() -> verifier.verifyNow(token, host));
        switch (verification.getStatus()) {
        case VALID:
            LOGGER.fine(() -> String.format("[NODE REGISTRATION] Node %s is the enrolled node '%s', STF verified its node token.",
                    node, token.getLabel()));
            if (!hubToken) {
                warnAboutLegacyNode(node, token, host, Instant.now());
            }
            return new Accepted(request, token, host, hubToken);
        case REJECTED:
            throw new GridException(String.format("Node %s has an unknown or revoked node token, so it is not registered. "
                    + "A node token is valid only for the address the node was enrolled with (%s is the host of the node URL); "
                    + "join the node again with a new invite.", node, host));
        default:
            throw new GridException(String.format("Node %s has a node token, but STF could not verify it (%s), so it is not registered; "
                    + "the node registers again later.", node, describe(verification.getHttpStatus())));
        }
    }

    /**
     * Logs once in {@link #LEGACY_WARNING_PERIOD} for a host that its node is of an earlier zebrunner/appium.
     *
     * @return true if the warning was logged
     */
    boolean warnAboutLegacyNode(String node, NodeToken token, String host, Instant now) {
        Instant last = legacyWarnings.get(host);
        if (last != null && Duration.between(last, now).compareTo(LEGACY_WARNING_PERIOD) < 0) {
            return false;
        }
        if (legacyWarnings.size() >= MAX_LEGACY_WARNINGS) {
            legacyWarnings.clear();
        }
        legacyWarnings.put(host, now);
        LOGGER.warning(() -> String.format("[NODE REGISTRATION] Node %s ('%s') is of an earlier zebrunner/appium: the hub sends it its "
                + "node token, the credential of the host for STF too, with every request (X-MCloud-Node-Token), unencrypted without "
                + "the WireGuard tunnel of MCloud. Update the appium image of the node; NODE_LEGACY_REGISTRATION=false of the hub "
                + "refuses such nodes (deprecated, README.md#node-registration).", node, token.getLabel()));
        return true;
    }

    /**
     * @return the answer of STF about the node token of a registered node, without the cache
     */
    public StfNodes.Verification verifyNow(NodeToken token, String host) {
        if (verifier == null) {
            return new StfNodes.Verification(StfNodes.Status.UNAVAILABLE, 0);
        }
        return verifier.verifyNow(token, host);
    }

    /**
     * @return the host of the node URL, without the brackets of an IPv6 address
     */
    static Optional<String> host(RegistrationRequest request) {
        if (request.getConfiguration() == null) {
            return Optional.empty();
        }
        try {
            String host = new URL(request.getConfiguration().getRemoteHost()).getHost();
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            return StringUtils.isBlank(host) ? Optional.empty() : Optional.of(host);
        } catch (MalformedURLException | RuntimeException e) {
            return Optional.empty();
        }
    }

    static String describe(int httpStatus) {
        return httpStatus == 0 ? "STF did not answer" : "HTTP " + httpStatus;
    }
}
