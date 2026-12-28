/*******************************************************************************
 * Copyright 2018-2021 Zebrunner (https://zebrunner.com/).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package com.zebrunner.mcloud.grid;

import com.zebrunner.mcloud.grid.integration.client.Path;
import com.zebrunner.mcloud.grid.integration.client.STFClient;
import com.zebrunner.mcloud.grid.integration.client.StfNodes;
import com.zebrunner.mcloud.grid.models.stf.STFDevice;
import com.zebrunner.mcloud.grid.util.AllowedNetworks;
import com.zebrunner.mcloud.grid.util.CapabilityUtils;
import com.zebrunner.mcloud.grid.util.EnvUtils;
import com.zebrunner.mcloud.grid.util.HttpClient.Response;
import com.zebrunner.mcloud.grid.util.HttpClientApache;
import com.zebrunner.mcloud.grid.util.NodeHubToken;
import com.zebrunner.mcloud.grid.util.NodeReachability;
import com.zebrunner.mcloud.grid.util.NodeRegistrationToken;
import com.zebrunner.mcloud.grid.util.NodeToken;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.concurrent.ConcurrentException;
import org.apache.commons.lang3.concurrent.LazyInitializer;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.openqa.grid.common.RegistrationRequest;
import org.openqa.grid.common.exception.GridException;
import org.openqa.grid.internal.GridRegistry;
import org.openqa.grid.internal.RemoteProxy;
import org.openqa.grid.internal.SessionTerminationReason;
import org.openqa.grid.internal.TestSession;
import org.openqa.grid.internal.TestSlot;
import org.openqa.grid.internal.utils.HtmlRenderer;
import org.openqa.grid.selenium.proxy.DefaultRemoteProxy;
import org.openqa.grid.web.servlet.handler.RequestType;
import org.openqa.grid.web.servlet.handler.SeleniumBasedRequest;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.remote.CapabilityType;
import org.openqa.selenium.remote.http.HttpClient;
import org.openqa.selenium.remote.http.HttpMethod;
import org.openqa.selenium.remote.http.HttpRequest;
import org.openqa.selenium.remote.http.HttpResponse;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.logging.Level;
import java.util.logging.Logger;

import static com.zebrunner.mcloud.grid.validator.DeviceTypeValidator.ZEBRUNNER_DEVICE_TYPE_CAPABILITY;

/**
 * Mobile proxy that connects/disconnects STF devices.
 *
 * @author Alex Khursevich (alex@qaprosoft.com)
 */
public class MobileRemoteProxy extends DefaultRemoteProxy {
    private static final Logger LOGGER = Logger.getLogger(MobileRemoteProxy.class.getName());
    //to operate with RequestedCapabilities where prefix is present
    private static final boolean CHECK_APPIUM_STATUS = Boolean.parseBoolean(System.getenv("CHECK_APPIUM_STATUS"));
    private static final String IS_MANUALLY_RESERVED = "IS_MANUALLY_RESERVED";
    private static final String STF_DISCONNECTED = "STF_DISCONNECTED";
    /** {@link #terminateSession}: the session ended meanwhile, its device is returned in STF (or reserved by the next session). */
    public static final int SESSION_ENDED = -1;
    private static final String STF_TOKEN = "STF_TOKEN";
    private static final String STARTED_LOGGED = "STARTED_LOGGED";
    private static final String KEEPALIVE = "STF_KEEPALIVE";
    // the keepalives of the reservations of the sessions in STF
    private static final ScheduledExecutorService KEEPALIVES = Executors.newScheduledThreadPool(4, new DaemonThreads("STF keepalive"));
    private static final LazyInitializer<Object> DISCONNECT_ALL_DEVICES = new LazyInitializer<>() {
        @Override
        protected Object initialize() throws ConcurrentException {
            STFClient.disconnectAllDevices();
            return true;
        }
    };

    // zebrunner/appium gives WebDriverAgent 3 s and a second attempt, adb 5 s: the hub waits longer for the status
    // check, otherwise a slow WDA ignores the device here while Appium answers it is ready
    private static final Duration APPIUM_STATUS_TIMEOUT = EnvUtils.getDurationInSeconds("APPIUM_STATUS_TIMEOUT", Duration.ofSeconds(10));
    private static final RequestConfig APPIUM_STATUS_REQUEST = RequestConfig.custom()
            .setConnectionRequestTimeout(1000)
            .setConnectTimeout(2000)
            .setSocketTimeout((int) APPIUM_STATUS_TIMEOUT.toMillis())
            .build();

    // adb/wda timeout
    private static final Duration UNHEALTHY_MOBILE_TIMEOUT = EnvUtils.getDurationInSeconds("UNHEALTHY_MOBILE_TIMEOUT", Duration.ofMinutes(1));

    // optional upper limit of the 'appium:newCommandTimeout' capability, not set or 0 = no limit
    private static final Duration MAX_NEW_COMMAND_TIMEOUT = newCommandTimeoutLimit(EnvUtils.getDurationInSeconds("MAX_NEW_COMMAND_TIMEOUT", null));

    // a node registered with an address the hub cannot reach is rejected, see #144
    private static final boolean CHECK_NODE_REACHABILITY = !"false".equalsIgnoreCase(System.getenv("CHECK_NODE_REACHABILITY"));
    private static final Duration REJECTED_NODE_WARNING_PERIOD = Duration.ofMinutes(10);
    private static final Map<String, Instant> REJECTED_NODE_WARNINGS = new ConcurrentHashMap<>();
    private static final int MAX_REJECTED_NODE_WARNINGS = 1000;
    // nodes may register only from these networks, empty = from anywhere
    private static final AllowedNetworks NODE_ALLOWED_NETWORKS = AllowedNetworks.fromEnv("NODE_ALLOWED_NETWORKS", System.getenv("NODE_ALLOWED_NETWORKS"));
    private static final Duration NODE_REACHABILITY_TIMEOUT = EnvUtils.getDurationInSeconds("NODE_REACHABILITY_TIMEOUT", Duration.ofSeconds(2));
    // the status of a node (getProxyStatus): the connection, the answer without nodeStatusCheckTimeout of the node
    static final Duration STATUS_CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration DEFAULT_STATUS_READ_TIMEOUT = Duration.ofSeconds(5);
    // the node tokens verified by STF; without STF_URL and STF_TOKEN every node is refused
    private static volatile NodeAuthentication nodeAuthentication = NodeAuthentication.fromEnv();
    // STF verifies the node token of a registered node again and again: a revoked node is unregistered
    static final Duration NODE_TOKEN_CHECK_PERIOD = Duration.ofSeconds(60);
    // a node is kept while STF does not answer for so long since the last verification of its node token
    static final Duration NODE_TOKEN_CHECK_GRACE = Duration.ofMinutes(10);
    private static final ScheduledExecutorService NODE_TOKEN_CHECKS = Executors.newScheduledThreadPool(4, new DaemonThreads("Node token check"));

    private static final Duration INACTIVITY_RELEASE_TIMEOUT = EnvUtils.getDurationInSeconds("INACTIVITY_RELEASE_TIMEOUT", Duration.ofMinutes(1));

    // the devices whose Appium fails to start the sessions (#363)
    private static volatile FailedStarts failedStarts = FailedStarts.fromEnv();
    // the session whose new session request this thread forwards to the node, see recordStartAnswer
    private static final ThreadLocal<TestSession> STARTING = new ThreadLocal<>();
    // the error the node answered the new session request of the session with: "HTTP <status>: <message>"
    private static final String START_ERROR = "START_ERROR";
    private static final String TIMED_OUT = "TIMED_OUT";

    // the node token of the node, which the hub sends only to it
    private final NodeRegistrationToken nodeCredential;
    private final NodeToken nodeToken;
    private final String nodeHost;
    // the node sends its hub token in the checks of its registration (/grid/api/proxy)
    private final boolean checkedWithHubToken;
    private volatile Instant nodeTokenVerifiedAt;
    private volatile boolean nodeTokenCheckFailed;
    private ScheduledFuture<?> nodeTokenCheck;
    private final String udid;
    private final String deviceName;
    private final String deviceType;
    private final Platform platform;
    private final BiFunction<URL, String, Boolean> appiumCheck;
    private final HtmlRenderer htmlRenderer;

    public MobileRemoteProxy(RegistrationRequest request, GridRegistry registry) {
        this(acceptRegistration(request), registry);
    }

    private MobileRemoteProxy(NodeAuthentication.Accepted accepted, GridRegistry registry) {
        super(accepted.getRequest(), registry);
        nodeCredential = accepted.getCredential();
        nodeToken = accepted.getNodeToken();
        nodeHost = accepted.getHost();
        checkedWithHubToken = accepted.hasHubToken() && NodeHubToken.isSentInChecksBy(accepted.getRequest());
        nodeTokenVerifiedAt = Instant.now();
        try {
            DISCONNECT_ALL_DEVICES.get();
        } catch (Exception e) {
            LOGGER.warning(() -> String.format("Could not disconnect STF devices. Error message: %s", e.getMessage()));
        }
        // a node registers again when the hub does not answer it in time: the node the hub already has at the same address
        // was checked when it was added, a node with its id at another address is a new one
        // NODE_ALLOWED_NETWORKS is checked with the token, see acceptRegistration
        RemoteProxy known = registry.getProxyById(getId());
        // the registry replaces the node with the same id and ends its sessions: only the node of the same host may
        // (MobileGridRegistry checks it again when it adds the node)
        if (known instanceof MobileRemoteProxy && !((MobileRemoteProxy) known).isAtHostOf(this)) {
            String message = idOfAnotherNode(this, known);
            warnAboutRejectedNode(String.valueOf(getRemoteHost()), message);
            throw new GridException(message);
        }
        boolean registered = known != null && String.valueOf(known.getRemoteHost()).equals(String.valueOf(getRemoteHost()));
        if (CHECK_NODE_REACHABILITY && !registered) {
            URL nodeUrl = getRemoteHost();
            NodeReachability.check(nodeUrl, NODE_REACHABILITY_TIMEOUT).ifPresent(reason -> {
                String message = String.format("Node %s is not reachable from the hub (%s), so it is not registered. "
                        + "Check the address the node registers with: it must be accessible from the hub.", nodeUrl, reason);
                warnAboutRejectedNode(String.valueOf(nodeUrl), message);
                throw new GridException(message);
            });
        }
        TestSlot slot = getTestSlots().stream()
                .findAny()
                .orElseThrow(() -> new GridException("Node should have slot"));
        udid = CapabilityUtils.getAppiumCapability(slot.getCapabilities(), "udid")
                .orElseThrow(() -> new GridException(String.format("Appium node must have 'UDID' capability. Slot capabilities: %s",
                        slot.getCapabilities())))
                .toString();
        deviceName = CapabilityUtils.getAppiumCapability(slot.getCapabilities(), "deviceName")
                .orElseThrow(() -> new GridException(String.format("Appium node must have 'deviceName' capability. Slot capabilities: %s",
                        slot.getCapabilities())))
                .toString();
        deviceType = CapabilityUtils.getZebrunnerCapability(slot.getCapabilities(), ZEBRUNNER_DEVICE_TYPE_CAPABILITY)
                .map(String::valueOf)
                .orElse(null);
        platform = Platform.fromCapabilities(slot.getCapabilities());
        if (CHECK_APPIUM_STATUS) {
            switch (platform) {
            case ANDROID:
                appiumCheck = (remoteURL, sessionUUID) -> {
                    Response<String> response = nodeCredential.authenticate(HttpClientApache.create().withRequestConfig(APPIUM_STATUS_REQUEST))
                            .withUri(Path.APPIUM_STATUS_ADB, remoteURL.toString())
                            .get(new StringEntity("{\"exitCode\": 101}", ContentType.APPLICATION_JSON));
                    if (response.getStatus() != 200) {
                        LOGGER.warning(() ->
                                String.format("[%s][%s] Appium /status-adb check failed (HTTP %s): %s",
                                        udid, sessionUUID, response.getStatus(), response.getObject()));
                        return false;
                    }
                    return true;
                };
                break;
            case IOS:
                appiumCheck = (remoteURL, sessionUUID) -> {
                    Response<String> response = nodeCredential.authenticate(HttpClientApache.create().withRequestConfig(APPIUM_STATUS_REQUEST))
                            .withUri(Path.APPIUM_STATUS_WDA, remoteURL.toString())
                            .get(new StringEntity("{\"exitCode\": 101}", ContentType.APPLICATION_JSON));
                    if (response.getStatus() != 200) {
                        LOGGER.warning(() ->
                                String.format("[%s][%s] Appium /status-wda check failed (HTTP %s): %s",
                                        udid, sessionUUID, response.getStatus(), response.getObject()));
                        return false;
                    }
                    return true;
                };
                break;
            default:
                LOGGER.fine(() -> String.format("[%s] No Appium status check for platform %s, the device is not checked.", udid, platform));
                appiumCheck = (remoteURL, sessionUUID) -> true;
                break;
            }
        } else {
            appiumCheck = (remoteURL, sessionUUID) -> true;
        }

        htmlRenderer = new ProxyHtmlRenderer(() -> this, udid);

        boolean knownDevice = registered && known instanceof MobileRemoteProxy && udid.equals(((MobileRemoteProxy) known).getUdid());
        // a node registers only the devices STF bound to it: another node would get their sessions and remote ADB
        if (STFClient.isSTFEnabled() && !knownDevice) {
            STFClient.checkDeviceOfNode(udid, nodeToken.getLabel()).ifPresent(reason -> {
                String message = String.format("Node %s ('%s'): %s, so it is not registered.", getRemoteHost(), nodeToken.getLabel(), reason);
                warnAboutRejectedNode(String.valueOf(getRemoteHost()), message);
                throw new GridException(message);
            });
        }
    }

    /**
     * Logs the configuration of the devices and the nodes; MobileGridRegistry logs it when the hub starts.
     */
    static void logConfiguration() {
        LOGGER.info(() -> String.format("[CONFIGURATION] STF integration: %s; Appium status check (CHECK_APPIUM_STATUS): %s; "
                        + "node reachability check: %s; nodes allowed from: %s; newCommandTimeout limit: %s; "
                        + "low battery check: %s; "
                        + "device is ignored after a failed Appium check for %ss, after a session timed out before start for %ss, "
                        + "after failed session starts (FAILED_SESSION_*): %s.",
                STFClient.isSTFEnabled() ? "enabled (" + STFClient.getStfUrl() + ")" : "disabled (STF_URL and STF_TOKEN are not set)",
                CHECK_APPIUM_STATUS ? "on" : "off",
                CHECK_NODE_REACHABILITY ? "on (" + NODE_REACHABILITY_TIMEOUT.toSeconds() + "s)" : "off",
                NODE_ALLOWED_NETWORKS,
                MAX_NEW_COMMAND_TIMEOUT == null ? "none" : MAX_NEW_COMMAND_TIMEOUT.toSeconds() + "s",
                STFClient.lowBatteryCheck(),
                UNHEALTHY_MOBILE_TIMEOUT.toSeconds(), INACTIVITY_RELEASE_TIMEOUT.toSeconds(), failedStarts.describe()));
        STFClient.warnRemovedLowBatteryVariables();
    }

    public void beforeCommand(TestSession session, HttpServletRequest request, HttpServletResponse response) {
        super.beforeCommand(session, request, response);
        if (session.getExternalKey() == null && request instanceof SeleniumBasedRequest
                && ((SeleniumBasedRequest) request).getRequestType() == RequestType.START_SESSION) {
            STARTING.set(session);
        } else {
            STARTING.remove();
        }
        LOGGER.finest(() -> String.format("[%s][%s] before command: %s", udid, session.getInternalKey(), request.getRequestURI()));
    }

    public void afterCommand(TestSession session, HttpServletRequest request, HttpServletResponse response) {
        super.afterCommand(session, request, response);
        STARTING.remove();
        if (session.getExternalKey() != null && session.get(STARTED_LOGGED) == null) {
            session.put(STARTED_LOGGED, true);
            failedStarts.started(udid, requestedCapabilities(session));
            LOGGER.info(() -> String.format("[%s][%s] Appium session '%s' is started on '%s'.",
                    udid, session.getInternalKey(), session.getExternalKey().getKey(), deviceName));
        }
        LOGGER.finest(() -> String.format("[%s][%s] after command: %s", udid, session.getInternalKey(), request.getRequestURI()));
    }

    /**
     * A session of the device prepared at once (claim and prepare), the slot is released when the device is not ready.
     * MobileGridRegistry calls claim under its lock and prepare without it.
     */
    @Override
    public TestSession getNewSession(Map<String, Object> requestedCapability) {
        TestSession session = claim(requestedCapability);
        if (session == null) {
            return null;
        }
        if (prepare(session)) {
            return session;
        }
        session.getSlot().doFinishRelease();
        return null;
    }

    /**
     * The free slot of the device for the request, without any request to the node or STF: the registry calls it
     * under its lock. The device is checked and reserved in STF by {@link #prepare(TestSession)}.
     *
     * @return the session of the claimed slot, null if the device does not match, is busy, down or ignored
     */
    public TestSession claim(Map<String, Object> requestedCapability) {
        if (isDown()) {
            LOGGER.fine(() -> String.format("[%s] Node %s is down, the device is skipped.", udid, getRemoteHost()));
            return null;
        }

        if (!hasCapability(requestedCapability)) {
            return null;
        }

        if (getTotalUsed() >= 1) {
            return null;
        }

        Optional<IgnoredDevices.Entry> ignored = IgnoredDevices.get(udid);
        if (ignored.isPresent()) {
            LOGGER.fine(() -> String.format("[%s] Device is ignored for %ss more (%s), it is skipped.",
                    udid, ignored.get().secondsLeft(), ignored.get().getReason()));
            return null;
        }

        for (TestSlot testslot : getTestSlots()) {
            TestSession session = testslot.getNewSession(requestedCapability);
            if (session == null) {
                LOGGER.fine(() -> String.format("[%s] Test slot did not create a session (it is busy or does not match).", udid));
            }
            return session;
        }
        return null;
    }

    /**
     * Checks the device of the claimed session (the Appium status) and reserves it in STF; the registry calls it
     * without its lock. The caller releases the slot when the device is not prepared.
     *
     * @return true if the session may start on the device
     */
    public boolean prepare(TestSession session) {
        TestSlot testslot = session.getSlot();
        String internalKey = session.getInternalKey();
        Map<String, Object> requestedCapability = session.getRequestedCapabilities();
        boolean reserved = false;
        try {
            // additional check if device is ready for session with custom Appium's status verification
            if (!appiumCheck.apply(testslot.getRemoteURL(), internalKey)) {
                IgnoredDevices.ignore(udid, UNHEALTHY_MOBILE_TIMEOUT, "Appium status check failed");
                LOGGER.warning(() -> String.format("[%s][%s] Device '%s' is not ready for a session, it is ignored for %s seconds.",
                        udid, internalKey, deviceName, UNHEALTHY_MOBILE_TIMEOUT.toSeconds()));
                return false;
            }

            if (STFClient.isSTFEnabled()) {
                String stfToken = stfToken(session);
                STFDevice device = STFClient.reserveSTFDevice(udid, platform, requestedCapability, stfToken, clientAddress(session), internalKey);
                if (device == null) {
                    return false;
                }
                reserved = true;
                session.put(STF_TOKEN, stfToken);
                session.put(IS_MANUALLY_RESERVED, keepsReservation(session, stfToken, device));
                startKeepalive(session);

                Map<String, Object> slotCapabilities = getSlotCapabilities(testslot, deviceType, device);
                LOGGER.fine(() -> String.format("[%s][%s] 'zebrunner:slotCapabilities' of the session: %s", udid, internalKey, slotCapabilities));
                requestedCapability.put("zebrunner:slotCapabilities", slotCapabilities);
            }
            LOGGER.info(() -> String.format("[%s][%s] Device '%s' (%s %s) is selected for the session, starting the Appium session.",
                    udid, internalKey, deviceName, platform, CapabilityUtils.getAppiumCapability(testslot.getCapabilities(), "platformVersion").orElse("")));
            return true;
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, String.format("[%s][%s] The device could not be prepared for the session.", udid, internalKey), e);
            if (reserved) {
                disconnectSTFDevice(session);
            }
            return false;
        }
    }

    /**
     * @return the STF token the device of the session is reserved with: the one of its user (HubAuth), otherwise the
     *         capability 'zebrunner:STF_TOKEN' or STF_TOKEN of the grid
     */
    static String stfToken(TestSession session) {
        Object user = session.get(HubAuth.TOKEN);
        if (user != null) {
            return String.valueOf(user);
        }
        return CapabilityUtils.getZebrunnerCapability(session.getRequestedCapabilities(), "STF_TOKEN")
                .map(String::valueOf)
                .orElse(STFClient.DEFAULT_STF_TOKEN);
    }

    /**
     * @return the address of the client of the session (HubAuth), null without the authentication of the users
     */
    static String clientAddress(TestSession session) {
        Object address = session.get(HubAuth.ADDRESS);
        return address == null ? null : String.valueOf(address);
    }

    /**
     * Whether the device stays reserved in STF after the session. With the users of HubAuth: when the user had reserved it
     * in STF before the session (not through the API, e.g. a device of a hub that stopped), so a user runs the tests on the
     * device of the UI. Without them: when the session gave a personal 'zebrunner:STF_TOKEN'.
     */
    static boolean keepsReservation(TestSession session, String stfToken, STFDevice device) {
        if (session.get(HubAuth.TOKEN) == null) {
            return !StringUtils.equals(stfToken, STFClient.DEFAULT_STF_TOKEN);
        }
        return device.isReservedBefore() && !STFClient.AUTOMATION_USAGE.equals(device.getUsage());
    }

    /**
     * STF counts the timeout of a reservation (STF_TIMEOUT) from the last message for the device, and a session sends none:
     * the reservation is kept as long as the session runs, otherwise another user could reserve the device of a long session.
     */
    private void startKeepalive(TestSession session) {
        long period = STFClient.keepalivePeriod(session.getRequestedCapabilities()).toMillis();
        session.put(KEEPALIVE, KEEPALIVES.scheduleWithFixedDelay(() -> {
            try {
                keepReservation(session);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, String.format("[%s][%s] The keepalive of the reservation in STF failed.", udid, session.getInternalKey()), e);
            }
        }, period, period, TimeUnit.MILLISECONDS));
    }

    private static void stopKeepalive(TestSession session) {
        Object keepalive = session.get(KEEPALIVE);
        if (keepalive instanceof ScheduledFuture) {
            ((ScheduledFuture<?>) keepalive).cancel(false);
        }
    }

    /**
     * Keeps the reservation of the device of the session in STF; a session whose device is not reserved by its user any more
     * (STF answers 403: the reservation ended, e.g. released in STF) ends, the device is someone else's.
     *
     * @return true while the session keeps its device
     */
    boolean keepReservation(TestSession session) {
        String internalKey = session.getInternalKey();
        // under the lock of the device: a session that ends meanwhile is not kept, nor ended twice
        Integer status = STFClient.withDeviceLock(udid, () -> session.get(STF_DISCONNECTED) != null
                ? null
                : STFClient.keepDevice(udid, String.valueOf(session.get(STF_TOKEN)), internalKey));
        if (status == null || status == 200) {
            return true;
        }
        if (status == 404) {
            LOGGER.fine(() -> String.format("[%s][%s] STF did not keep the reservation (HTTP 404): an STF without the keepalive.", udid, internalKey));
            return true;
        }
        if (status != 403) {
            LOGGER.warning(() -> String.format("[%s][%s] STF did not keep the reservation of the device (HTTP %s), it is tried again.",
                    udid, internalKey, status));
            return true;
        }
        boolean ended = STFClient.withDeviceLock(udid, () -> {
            if (session.get(STF_DISCONNECTED) != null) {
                return false;
            }
            // the device is not the one of the session any more: it is not returned
            session.put(STF_DISCONNECTED, true);
            return true;
        });
        if (!ended) {
            return true;
        }
        stopKeepalive(session);
        LOGGER.warning(() -> String.format("[%s][%s] The device is not reserved in STF by the user of the session %s any more (released "
                + "or reserved by another user), the session is ended.", udid, internalKey, describeExternalSession(session)));
        if (session.getExternalKey() != null && !session.sendDeleteSessionRequest()) {
            LOGGER.warning(() -> String.format("[%s][%s] Node did not delete the Appium session %s.", udid, internalKey, describeExternalSession(session)));
        }
        getRegistry().terminate(session, SessionTerminationReason.ORPHAN);
        return false;
    }

    /**
     * The prepared session did not start: its request is gone (timed out) or the node is lost; the device is returned in STF.
     */
    public void abandon(TestSession session) {
        LOGGER.info(() -> String.format("[%s][%s] The prepared session is not started (the request is gone or the node is lost), "
                + "the device is returned.", udid, session.getInternalKey()));
        disconnectSTFDevice(session);
    }

    /**
     * The hub released the session of a lost (or registered again) node without the events of the session.
     */
    public void releaseLostSession(TestSession session, SessionTerminationReason reason) {
        LOGGER.warning(() -> String.format("[%s][%s] Session %s is released (%s): the node %s is lost or registered again, the device is returned.",
                udid, session.getInternalKey(), describeExternalSession(session), reason, getRemoteHost()));
        disconnectSTFDevice(session);
    }

    /**
     * The session is active (e.g. listed by AllSessionsServlet) when beforeSession changes its requested capabilities:
     * the changes and {@link #requestedCapabilities(TestSession)} take the lock of the session.
     */
    @Override
    public void beforeSession(TestSession session) {
        String internalKey = session.getInternalKey();
        synchronized (session) {
            if (StringUtils.equalsIgnoreCase(deviceType, "tvos")) {
                //override platformName for the appium capabilities into tvOS
                LOGGER.fine(() -> String.format("[%s][%s] tvOS device: 'platformName' of the session is tvOS.", udid, internalKey));
                session.getRequestedCapabilities()
                        .put(CapabilityType.PLATFORM_NAME, "tvOS");
            }
            limitNewCommandTimeout(session.getRequestedCapabilities(), internalKey);
            // the hub keeps the personal STF token of the session (STF_TOKEN of the session), Appium would log it
            for (String name : new String[] {"zebrunner:" + STF_TOKEN, "appium:" + STF_TOKEN, STF_TOKEN}) {
                session.getRequestedCapabilities().remove(name);
            }
        }
    }

    /**
     * @return a copy of the requested capabilities of the session, safe while beforeSession changes them
     */
    public static Map<String, Object> requestedCapabilities(TestSession session) {
        synchronized (session) {
            return new LinkedHashMap<>(session.getRequestedCapabilities());
        }
    }

    /**
     * The requests of the hub to the node (the commands of the sessions, the status polling) carry the node token of
     * this node.
     */
    @Override
    public HttpClient getHttpClient(URL url, int connectionTimeout, int readTimeout) {
        return authenticate(recordStartAnswer(super.getHttpClient(url, connectionTimeout, readTimeout)));
    }

    @Override
    @Deprecated
    public HttpClient getHttpClient(URL url) {
        return authenticate(super.getHttpClient(url));
    }

    /**
     * Keeps the error the node answers the new session request of the session this thread forwards with: Selenium ends
     * such a session before afterCommand (500, 400, 401) or without it (another status), so afterSession tells a failed
     * start by it.
     */
    private static HttpClient recordStartAnswer(HttpClient client) {
        return request -> {
            TestSession session = STARTING.get();
            if (session == null || request.getMethod() != HttpMethod.POST || !isNewSessionUri(request.getUri())) {
                return client.execute(request);
            }
            STARTING.remove();
            HttpResponse response = client.execute(request);
            if (response.getStatus() >= 400) {
                session.put(START_ERROR, FailedStarts.error(response.getStatus(), response.getContentString()));
            }
            return response;
        };
    }

    private static boolean isNewSessionUri(String uri) {
        String path = StringUtils.removeEnd(StringUtils.substringBefore(StringUtils.substringBefore(uri, "?"), "#"), "/");
        return path.endsWith("/session");
    }

    /**
     * Replaces the failed starts of the sessions, for tests.
     */
    static void useFailedStarts(FailedStarts starts) {
        failedStarts = starts;
    }

    private HttpClient authenticate(HttpClient client) {
        // null only while the constructor of Selenium runs
        return nodeCredential == null ? client : nodeCredential.authenticate(client);
    }

    /**
     * The status of the node for the polling of the node, the console and {@code /wd/hub/status}: Selenium 3.141.59
     * passes nodeStatusCheckTimeout of the node (ms) to {@link #getHttpClient(URL, int, int)}, which takes seconds, so
     * a node that does not answer held the request for up to 5000 s. The hub waits {@link #STATUS_CONNECT_TIMEOUT} for
     * the connection and nodeStatusCheckTimeout for the answer, see {@link #statusReadTimeout(Integer)}; the commands of
     * the sessions keep their timeouts. The rest is the logic of Selenium.
     */
    @Override
    public Map<String, Object> getProxyStatus() {
        String url = getRemoteHost().toExternalForm() + "/wd/hub/status";
        Duration read = statusReadTimeout(getConfig().nodeStatusCheckTimeout);
        Duration connect = read.compareTo(STATUS_CONNECT_TIMEOUT) < 0 ? read : STATUS_CONNECT_TIMEOUT;
        HttpClient client = getHttpClient(getRemoteHost(), (int) connect.getSeconds(), (int) read.getSeconds());
        String existingName = Thread.currentThread().getName();
        try {
            Thread.currentThread().setName("Probing status of " + url);
            HttpResponse response = client.execute(new HttpRequest(HttpMethod.GET, url));
            int code = response.getStatus();
            if (code == 200) {
                try {
                    return new Json().toType(response.getContentString(), Json.MAP_TYPE);
                } catch (Exception e) {
                    // the node does not have to answer anything but 200
                    return new TreeMap<>();
                }
            } else if (code == 404) {
                return new TreeMap<>();
            }
            throw new GridException("server response code : " + code);
        } catch (Exception e) {
            throw new GridException(e.getMessage(), e);
        } finally {
            Thread.currentThread().setName(existingName);
        }
    }

    /**
     * @param nodeStatusCheckTimeout nodeStatusCheckTimeout of the node, ms
     * @return the time the hub waits for the status of the node: nodeStatusCheckTimeout in whole seconds (rounded up, at
     *         least 1 s, 5 s without it), as the client of Selenium takes seconds
     */
    static Duration statusReadTimeout(Integer nodeStatusCheckTimeout) {
        if (nodeStatusCheckTimeout == null) {
            return DEFAULT_STATUS_READ_TIMEOUT;
        }
        return Duration.ofSeconds(Math.max(1, (nodeStatusCheckTimeout + 999L) / 1000));
    }

    /**
     * Sets the node token of this node on another request of the hub to it (the WebSocket of a Playwright session).
     *
     * @param setHeader sets a header of the request: name, value
     */
    public void authenticate(BiConsumer<String, String> setHeader) {
        if (nodeCredential != null) {
            nodeCredential.authenticate(setHeader);
        }
    }

    /**
     * The registry starts the polling of a node when it is added: the node token of the node is verified from then on.
     */
    @Override
    public void startPolling() {
        super.startPolling();
        startNodeTokenCheck();
    }

    private synchronized void startNodeTokenCheck() {
        if (nodeTokenCheck != null) {
            nodeTokenCheck.cancel(false);
        }
        long period = NODE_TOKEN_CHECK_PERIOD.toMillis();
        nodeTokenCheck = NODE_TOKEN_CHECKS.scheduleWithFixedDelay(() -> {
            try {
                checkNodeToken(Instant.now());
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, String.format("[NODE TOKEN] The check of the node token of node %s failed.", getRemoteHost()), e);
            }
        }, period, period, TimeUnit.MILLISECONDS);
    }

    @Override
    public void teardown() {
        stopNodeTokenCheck();
        super.teardown();
    }

    private synchronized void stopNodeTokenCheck() {
        if (nodeTokenCheck != null) {
            nodeTokenCheck.cancel(false);
            nodeTokenCheck = null;
        }
    }

    /**
     * Verifies the node token of the node with STF again (without the cache): a node whose token STF rejects (revoked,
     * re-enrolled, another address) is unregistered at once, a node STF cannot verify is kept for
     * {@link #NODE_TOKEN_CHECK_GRACE} since its last verification.
     *
     * @return true if the node is kept
     */
    boolean checkNodeToken(Instant now) {
        StfNodes.Verification verification = nodeAuthentication.verifyNow(nodeToken, nodeHost);
        switch (verification.getStatus()) {
        case VALID:
            if (nodeTokenCheckFailed) {
                LOGGER.info(() -> String.format("[NODE TOKEN] STF verified the node token of node %s ('%s') again.", getRemoteHost(), nodeToken.getLabel()));
            }
            nodeTokenCheckFailed = false;
            nodeTokenVerifiedAt = now;
            return true;
        case REJECTED:
            LOGGER.warning(() -> String.format("[NODE TOKEN] STF does not accept the node token of node %s ('%s') any more: the node is "
                    + "revoked, joined again or moved to another address. The node is unregistered.", getRemoteHost(), nodeToken.getLabel()));
            unregister();
            return false;
        default:
            Duration unverified = Duration.between(nodeTokenVerifiedAt, now);
            if (unverified.compareTo(NODE_TOKEN_CHECK_GRACE) > 0) {
                LOGGER.warning(() -> String.format("[NODE TOKEN] STF could not verify the node token of node %s ('%s') for %ss (%s), "
                                + "the node is unregistered.", getRemoteHost(), nodeToken.getLabel(), unverified.toSeconds(),
                        NodeAuthentication.describe(verification.getHttpStatus())));
                unregister();
                return false;
            }
            if (!nodeTokenCheckFailed) {
                LOGGER.warning(() -> String.format("[NODE TOKEN] STF could not verify the node token of node %s ('%s') (%s), the node is "
                                + "kept for up to %ss since its last verification.", getRemoteHost(), nodeToken.getLabel(),
                        NodeAuthentication.describe(verification.getHttpStatus()), NODE_TOKEN_CHECK_GRACE.toSeconds()));
            }
            nodeTokenCheckFailed = true;
            return true;
        }
    }

    /**
     * Removes this node from the registry (which tears it down), not a node registered meanwhile with the same id.
     */
    private void unregister() {
        GridRegistry registry = getRegistry();
        if (registry instanceof MobileGridRegistry) {
            ((MobileGridRegistry) registry).removeIfSame(this);
        } else if (registry.getProxyById(getId()) == this) {
            registry.removeIfPresent(this);
        }
        stopNodeTokenCheck();
    }

    /**
     * @return true if the other node is at the host of this one, the host STF verified the node token for
     */
    public boolean isAtHostOf(MobileRemoteProxy other) {
        return nodeHost != null && nodeHost.equalsIgnoreCase(other.nodeHost);
    }

    /**
     * @param hubToken the hub token of the check of the registration of a node ({@code GET /grid/api/proxy}), null without it
     * @return true if the check may be told that this node is registered: a node that sends its hub token in the checks
     *         is told so only with its hub token, a node of an earlier zebrunner/appium (no hub token in its checks) always
     */
    public boolean isRegistrationOf(String hubToken) {
        return !checkedWithHubToken || nodeCredential.isHubToken(hubToken);
    }

    /**
     * @return the reason why the node may not take the id of the registered one
     */
    static String idOfAnotherNode(RemoteProxy node, RemoteProxy registered) {
        return String.format("Node %s registers with the id '%s' of the node %s at another host, so it is not registered: "
                + "the id of a node must be its own (zebrunner/appium uses the URL of the node).", node.getRemoteHost(), node.getId(),
                registered.getRemoteHost());
    }

    /**
     * @return the label of the node in the STF node registry
     */
    public String getNodeLabel() {
        return nodeToken.getLabel();
    }

    /**
     * @return the limit of 'newCommandTimeout', null (no limit) for 0: a limit of 0 would disable the timeout in Appium
     */
    static Duration newCommandTimeoutLimit(Duration configured) {
        return configured == null || configured.isZero() ? null : configured;
    }

    /**
     * A big 'newCommandTimeout' keeps a device busy long after its client is gone, see #110.
     */
    private void limitNewCommandTimeout(Map<String, Object> capabilities, String internalKey) {
        if (MAX_NEW_COMMAND_TIMEOUT == null) {
            return;
        }
        for (String name : new String[] {"appium:newCommandTimeout", "newCommandTimeout"}) {
            Object value = capabilities.get(name);
            if (value == null) {
                continue;
            }
            long requested;
            try {
                requested = Long.parseLong(String.valueOf(value).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            // 0 disables the timeout in Appium
            if (requested <= 0 || requested > MAX_NEW_COMMAND_TIMEOUT.toSeconds()) {
                capabilities.put(name, MAX_NEW_COMMAND_TIMEOUT.toSeconds());
                LOGGER.info(() -> String.format("[%s][%s] '%s' %s is limited to MAX_NEW_COMMAND_TIMEOUT %s seconds.",
                        udid, internalKey, name, requested, MAX_NEW_COMMAND_TIMEOUT.toSeconds()));
            }
        }
    }

    @Override
    public void afterSession(TestSession session) {
        String internalKey = session.getInternalKey();
        Object startError = session.get(START_ERROR);
        // a session the client gave up (no answer of the node) or that timed out before its start (beforeRelease) is no failed start
        if (session.getExternalKey() == null && startError != null && session.get(TIMED_OUT) == null) {
            LOGGER.warning(() -> String.format("[%s][%s] Session %s is finished after %s: Appium did not start it (%s). Last command: %s",
                    udid, internalKey, describeExternalSession(session), sessionDuration(), startError, session.get("lastCommand")));
            Map<String, Object> requested = requestedCapabilities(session);
            // the hub added it, the log of a blamed request shows what the client requested
            requested.remove("zebrunner:slotCapabilities");
            // before the device is returned: the next request does not get it when it is ignored
            failedStarts.failed(new FailedStarts.Device(udid, deviceName, platformName()), registeredDevicesOfPlatform(), requested,
                    String.valueOf(startError), internalKey);
        } else {
            LOGGER.info(() -> String.format("[%s][%s] Session %s is finished after %s. Last command: %s",
                    udid, internalKey, describeExternalSession(session), sessionDuration(), session.get("lastCommand")));
        }
        disconnectSTFDevice(session);
    }

    private String platformName() {
        return String.valueOf(getTestSlots().get(0).getCapabilities().get(CapabilityType.PLATFORM_NAME));
    }

    /**
     * @return the registered devices of the platform of this one, this one too (its node may be registered again meanwhile)
     */
    private int registeredDevicesOfPlatform() {
        String platformName = platformName();
        Set<String> registered = new HashSet<>();
        registered.add(udid);
        for (RemoteProxy proxy : getRegistry().getAllProxies()) {
            if (proxy instanceof MobileRemoteProxy && platformName.equalsIgnoreCase(((MobileRemoteProxy) proxy).platformName())) {
                registered.add(((MobileRemoteProxy) proxy).getUdid());
            }
        }
        return registered.size();
    }

    // for 'as TIMED OUT due to client inactivity and will be released' exception
    @Override
    public void beforeRelease(TestSession session) {
        super.beforeRelease(session);
        session.put(TIMED_OUT, true);
        String internalKey = session.getInternalKey();
        LOGGER.warning(() -> String.format("[%s][%s] Session %s timed out: no commands from the client for %ss, the device is released. Last command: %s",
                udid, internalKey, describeExternalSession(session), session.getInactivityTime() / 1000, session.get("lastCommand")));
        if (session.getExternalKey() == null) {
            LOGGER.warning(() -> String.format("[%s][%s] The Appium session was not started, the device is ignored for %s seconds.",
                    udid, internalKey, INACTIVITY_RELEASE_TIMEOUT.toSeconds()));
            IgnoredDevices.ignore(udid, INACTIVITY_RELEASE_TIMEOUT, "session timed out before it was started on the device");
        }
        disconnectSTFDevice(session);
    }

    /**
     * Returns the device to STF once per session: on inactivity timeout the grid calls both beforeRelease and afterSession.
     */
    private void disconnectSTFDevice(TestSession session) {
        if (!STFClient.isSTFEnabled()) {
            return;
        }
        // under the lock of the device: terminateSession must not release it after it is returned (and reserved again)
        STFClient.withDeviceLock(udid, () -> {
            stopKeepalive(session);
            if (session.get(STF_DISCONNECTED) != null) {
                return null;
            }
            session.put(STF_DISCONNECTED, true);
            String stfToken = Optional.ofNullable(session.get(STF_TOKEN))
                    .map(String::valueOf)
                    .orElse(STFClient.DEFAULT_STF_TOKEN);
            STFClient.disconnectSTFDevice(udid, platform, Boolean.TRUE.equals(session.get(IS_MANUALLY_RESERVED)), stfToken,
                    session.getInternalKey());
            return null;
        });
    }

    /**
     * Terminates the session running on the device, e.g. when automation is stopped while the client is still alive (#65).
     * The device is released in STF with the key of the caller first: STF allows it only for the user the device is reserved by
     * or for an STF admin, so a key of any other user is refused (403) and the session keeps running. Whether the key belongs
     * to an admin is not checked here, STF decides.
     *
     * @return HTTP status of the STF release: 200 when the session is terminated; {@link #SESSION_ENDED} when the session
     *         ended meanwhile: its device is not released, it may be reserved by the next session already
     */
    public int terminateSession(TestSession session, String stfToken) {
        String internalKey = session.getInternalKey();
        int status = STFClient.withDeviceLock(udid, () -> {
            if (session.get(STF_DISCONNECTED) != null) {
                return SESSION_ENDED;
            }
            int released = STFClient.releaseDevice(udid, platform, stfToken, internalKey);
            if (released == 200) {
                // the device is already released in STF, afterSession must not return it again with the grid token
                session.put(STF_DISCONNECTED, true);
                stopKeepalive(session);
            }
            return released;
        });
        if (status != 200) {
            return status;
        }
        if (session.getExternalKey() != null && !session.sendDeleteSessionRequest()) {
            LOGGER.warning(() -> String.format("[%s][%s] Node did not delete the Appium session %s, the device is released anyway.",
                    udid, internalKey, describeExternalSession(session)));
        }
        LOGGER.info(() -> String.format("[%s][%s] Session %s is terminated through the API.", udid, internalKey, describeExternalSession(session)));
        session.put(GridMetrics.TERMINATED, true);
        getRegistry().terminate(session, SessionTerminationReason.CLIENT_STOPPED_SESSION);
        return status;
    }

    /**
     * Checks the token of the request (see {@link NodeAuthentication}) and NODE_ALLOWED_NETWORKS before the proxy copies
     * its configuration; the token is taken out of the request.
     */
    private static NodeAuthentication.Accepted acceptRegistration(RegistrationRequest request) {
        String node = request.getConfiguration() == null ? "(no configuration)" : String.valueOf(request.getConfiguration().getRemoteHost());
        try {
            return nodeAuthentication.accept(request, host -> {
                if (!NODE_ALLOWED_NETWORKS.allows(host)) {
                    throw new GridException(String.format("Node %s is not in NODE_ALLOWED_NETWORKS (%s), so it is not registered.",
                            node, NODE_ALLOWED_NETWORKS));
                }
            });
        } catch (GridException e) {
            warnAboutRejectedNode(node, e.getMessage());
            throw e;
        }
    }

    /**
     * Replaces the verification of the node tokens of the configuration, for tests.
     */
    static void useNodeAuthentication(NodeAuthentication authentication) {
        nodeAuthentication = authentication;
    }

    /**
     * A rejected node retries the registration every few seconds: it is warned about once in a while.
     */
    static void warnAboutRejectedNode(String node, String message) {
        Instant lastWarning = REJECTED_NODE_WARNINGS.get(node);
        if (lastWarning == null || lastWarning.plus(REJECTED_NODE_WARNING_PERIOD).isBefore(Instant.now())) {
            // the addresses come from the requests: the map is not let grow without a limit
            if (REJECTED_NODE_WARNINGS.size() >= MAX_REJECTED_NODE_WARNINGS) {
                REJECTED_NODE_WARNINGS.clear();
            }
            REJECTED_NODE_WARNINGS.put(node, Instant.now());
            LOGGER.warning(() -> "[NODE REGISTRATION] " + message);
        } else {
            LOGGER.fine(() -> "[NODE REGISTRATION] " + message);
        }
    }

    @Override
    public HtmlRenderer getHtmlRender() {
        return htmlRenderer;
    }

    public String getUdid() {
        return udid;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public String getDeviceType() {
        return deviceType;
    }

    private static Map<String, Object> getSlotCapabilities(TestSlot slot, String deviceType, STFDevice stfDevice) {
        Map<String, Object> slotCapabilities = new HashMap<>(slot.getCapabilities());
        if (deviceType != null && StringUtils.equalsIgnoreCase("tvos", deviceType)) {
            slotCapabilities.put(CapabilityType.PLATFORM_NAME, "tvOS");
        }

        if (stfDevice != null) {
            String remoteURL = (String) stfDevice.getRemoteConnectUrl();
            slotCapabilities.put("remoteURL", remoteURL);
        }
        return slotCapabilities;
    }

    /**
     * The external key is the Appium session id, the internal key is the id of the session inside the hub.
     */
    private static String describeExternalSession(TestSession session) {
        return session.getExternalKey() != null ? "'" + session.getExternalKey().getKey() + "'" : "(no Appium session)";
    }

    private static final class DaemonThreads implements java.util.concurrent.ThreadFactory {
        private final String name;
        private final AtomicInteger count = new AtomicInteger();

        DaemonThreads(String name) {
            this.name = name;
        }

        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, name + " " + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    private String sessionDuration() {
        long started = getTestSlots().get(0).getLastSessionStart();
        return started > 0 ? (System.currentTimeMillis() - started) / 1000 + "s" : "unknown time";
    }
}
