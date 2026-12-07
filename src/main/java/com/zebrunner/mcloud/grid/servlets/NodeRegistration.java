package com.zebrunner.mcloud.grid.servlets;

import com.zebrunner.mcloud.grid.NodeAuthentication;
import com.zebrunner.mcloud.grid.NodeRegistrations;
import com.zebrunner.mcloud.grid.util.NodeHubToken;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.openqa.grid.internal.GridRegistry;
import org.openqa.grid.internal.utils.configuration.GridNodeConfiguration;
import org.openqa.grid.web.servlet.RegistrationServlet;
import org.openqa.selenium.json.Json;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * The registration of the nodes, {@code /grid/register}: the registration of Selenium (RegistrationServlet: the request,
 * the proxy of the node with its checks, the node added in the background) in a thread of {@link NodeRegistrations}
 * instead of the thread of Jetty, which waits for it {@link NodeRegistrations#DEADLINE} at most. A registration that hangs
 * (e.g. a request to STF or to the node) is answered 503 and holds one thread of the registrations, not the threads of
 * the hub: the hub keeps answering the users, the status and the healthcheck. {@link #install} maps it in place of
 * RegistrationServlet of Selenium.
 * <p>
 * Every answer of a node that takes a hub token has it in {@link NodeHubToken#HEADER}, also a 503 of a registration the hub
 * goes on with. stf-proxy of MCloud tells how the node reached it in {@link #TRANSPORT_HEADER}: {@code tls},
 * {@code wireguard} (the tunnel of the nodes) or {@code plain}; a plain registration sent the node token unencrypted: it is
 * refused with NODE_LEGACY_REGISTRATION=false of the hub, logged as a warning otherwise (deprecated).
 * <p>
 * The registrations run at once, but do not change the shared default capabilities of Selenium concurrently: a request of
 * Selenium 2 gets capabilities of its own ({@link #withOwnCapabilities}), the keys Selenium sets in the defaults are set
 * once before ({@link #warmUpDefaultCapabilities}).
 */
public class NodeRegistration extends RegistrationServlet {
    private static final long serialVersionUID = 1L;
    private static final Logger LOGGER = Logger.getLogger(NodeRegistration.class.getName());
    static final String NAME = "NodeRegistration";
    static final String PATH = "/grid/register/*";
    // a registration request of zebrunner/appium has 1-2 KB
    static final int MAX_REQUEST_BYTES = 1024 * 1024;
    private static final int RETRY_AFTER_SECONDS = 5;
    /** How the node reached stf-proxy of MCloud, set by stf-proxy: {@link #PLAIN}, tls or wireguard. */
    public static final String TRANSPORT_HEADER = "X-MCloud-Node-Transport";
    static final String PLAIN = "plain";
    private static final Duration PLAIN_WARNING_PERIOD = Duration.ofMinutes(10);
    private static final Json JSON = new Json();

    static {
        // before any registration: the class is initialized once, in one thread
        warmUpDefaultCapabilities();
    }

    private final transient NodeRegistrations registrations;
    private final boolean legacyRegistration;
    private final AtomicReference<Instant> plainWarning = new AtomicReference<>();

    public NodeRegistration(GridRegistry registry, NodeRegistrations registrations) {
        this(registry, registrations, NodeAuthentication.legacyRegistrationFromEnv());
    }

    /**
     * @param legacyRegistration false refuses the registrations stf-proxy got without TLS and without the WireGuard tunnel
     */
    public NodeRegistration(GridRegistry registry, NodeRegistrations registrations, boolean legacyRegistration) {
        super(registry);
        this.registrations = registrations;
        this.legacyRegistration = legacyRegistration;
    }

    /**
     * Maps the servlet to {@link #PATH} of the context of the hub, in place of RegistrationServlet of Selenium; the context
     * may be started.
     */
    public static void install(ServletContextHandler context, GridRegistry registry, NodeRegistrations registrations) {
        HubServlets.map(context, NAME, new NodeRegistration(registry, registrations), PATH);
        LOGGER.info("[NODE REGISTRATION] /grid/register checks the nodes in threads of their own, a node waits for its registration "
                + "up to " + registrations.deadline().toSeconds() + "s.");
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        register(request, response);
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        register(request, response);
    }

    private void register(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) {
            response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "The registration request is too large.");
            return;
        }
        if (PLAIN.equals(StringUtils.trimToEmpty(request.getHeader(TRANSPORT_HEADER)).toLowerCase(Locale.ROOT))) {
            if (!legacyRegistration) {
                LOGGER.fine(() -> "[NODE REGISTRATION] A registration without TLS and without the WireGuard tunnel is refused.");
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "The hub takes the registrations of the nodes over TLS or the "
                        + "WireGuard tunnel of MCloud only (NODE_LEGACY_REGISTRATION=false of the hub): the node registers with the https "
                        + "address of MCloud (SELENIUM_PROTOCOL=https of zebrunner/appium, set by mcloud-agent) or through the tunnel.");
                return;
            }
            warnAboutPlainRegistration(request.getHeader("X-Real-IP"), Instant.now());
        }
        // the hub token goes with every answer of the registration, also with a 503 of a registration the hub goes on with:
        // the node does not register again once it is registered
        NodeHubToken.forRegistration(body).ifPresent(token -> response.setHeader(NodeHubToken.HEADER, token));
        HttpServletRequest detached = new Body(request, withOwnCapabilities(body));
        try {
            // the response is answered here: the registration may go on after the request is answered
            registrations.register(key(body), () -> process(detached, null));
        } catch (NodeRegistrations.Unavailable e) {
            LOGGER.fine(() -> "[NODE REGISTRATION] A node is answered 503: " + e.getMessage());
            response.setHeader("Retry-After", String.valueOf(RETRY_AFTER_SECONDS));
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage());
            return;
        }
        super.reply(response, "ok");
    }

    /**
     * Logs once in {@link #PLAIN_WARNING_PERIOD} that nodes register without TLS and without the WireGuard tunnel.
     *
     * @return true if the warning was logged
     */
    boolean warnAboutPlainRegistration(String address, Instant now) {
        Instant last = plainWarning.get();
        if (last != null && Duration.between(last, now).compareTo(PLAIN_WARNING_PERIOD) < 0 || !plainWarning.compareAndSet(last, now)) {
            return false;
        }
        String from = StringUtils.isBlank(address) ? "" : " (e.g. " + StringUtils.left(address.trim(), 64) + ")";
        LOGGER.warning(() -> String.format("[NODE REGISTRATION] Nodes register without TLS and without the WireGuard tunnel of MCloud%s: "
                + "their node tokens cross the network unencrypted. Update zebrunner/appium and mcloud-agent of the nodes, they register "
                + "over TLS; NODE_LEGACY_REGISTRATION=false of the hub refuses such registrations (deprecated, README.md#node-registration).",
                from));
        return true;
    }

    /**
     * The registration of Selenium answers "ok" with the response it gets: the registration in the thread of the
     * registrations gets none, the request is answered by {@link #register}.
     */
    @Override
    protected void reply(HttpServletResponse response, String content) throws IOException {
        if (response != null) {
            super.reply(response, content);
        }
    }

    /**
     * Inserts the keys {@link GridNodeConfiguration#fixUpCapabilities} sets into the default capabilities of Selenium (the
     * static capabilities of DefaultNodeWebDriver.json, shared by every {@code new GridNodeConfiguration()}), once and in one
     * thread: a registration request of Selenium still sets them (e.g. {@code new RegistrationRequest()} of a request with the
     * capabilities in its configuration), concurrent inserts into their TreeMaps corrupt them (an endless loop, a
     * NullPointerException), the replacement of a value of an existing key does not.
     */
    static void warmUpDefaultCapabilities() {
        new GridNodeConfiguration().fixUpCapabilities();
    }

    /**
     * Copies the capabilities of a registration request of Selenium 2 ({@code capabilities} next to {@code configuration}, the
     * request of zebrunner/appium) into its configuration: RegistrationServlet then builds the request with capabilities of its
     * own instead of the default ones of Selenium, which it would change in every registration thread at once (see
     * {@link #warmUpDefaultCapabilities}). It replaces them with the {@code capabilities} of the request afterwards, as before.
     *
     * @return the request to register, the body itself if it is not such a request
     */
    static byte[] withOwnCapabilities(byte[] body) {
        Map<String, Object> request;
        try {
            request = JSON.toType(new String(body, StandardCharsets.UTF_8), Json.MAP_TYPE);
        } catch (RuntimeException e) {
            return body;
        }
        if (request == null || !(request.get("configuration") instanceof Map) || !(request.get("capabilities") instanceof Collection)
                || ((Collection<?>) request.get("capabilities")).isEmpty()) {
            return body;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> configuration = new LinkedHashMap<>((Map<String, Object>) request.get("configuration"));
        configuration.put("capabilities", request.get("capabilities"));
        Map<String, Object> copy = new LinkedHashMap<>(request);
        copy.put("configuration", configuration);
        return JSON.toJson(copy).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * @return the key of the registration request: a node sends the same one again and again
     */
    static String key(byte[] body) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * The request with its body read already: the registration of Selenium reads the body only, also after the request
     * of Jetty is answered.
     */
    static final class Body extends HttpServletRequestWrapper {
        private final byte[] body;

        Body(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            InputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() throws IOException {
                    return input.read();
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    return input.read(buffer, offset, length);
                }

                @Override
                public boolean isFinished() {
                    try {
                        return input.available() == 0;
                    } catch (IOException e) {
                        return true;
                    }
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("The body is read already");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body), StandardCharsets.UTF_8));
        }
    }
}
