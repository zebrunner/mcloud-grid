// Licensed to the Software Freedom Conservancy (SFC) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The SFC licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.
//
// Based on org.openqa.grid.internal.DefaultGridRegistry of Selenium 3.141.59, changed by Zebrunner: the matcher
// prepares the devices outside of the lock of the registry, a queue of its own, only MobileRemoteProxy nodes, the
// timeouts of the hub, the devices of lost nodes are returned in STF, the queued requests are safe for the console.
package com.zebrunner.mcloud.grid;

import com.zebrunner.mcloud.grid.integration.client.STFClient;
import com.zebrunner.mcloud.grid.util.CapabilityUtils;
import com.zebrunner.mcloud.grid.util.LogLevels;
import com.zebrunner.mcloud.grid.util.SecretMasking;
import org.openqa.grid.common.exception.GridException;
import org.openqa.grid.internal.ActiveTestSessions;
import org.openqa.grid.internal.BaseGridRegistry;
import org.openqa.grid.internal.ExternalSessionKey;
import org.openqa.grid.internal.GridRegistry;
import org.openqa.grid.internal.ProxySet;
import org.openqa.grid.internal.RemoteProxy;
import org.openqa.grid.internal.SessionTerminationReason;
import org.openqa.grid.internal.TestSession;
import org.openqa.grid.internal.TestSlot;
import org.openqa.grid.internal.listeners.Prioritizer;
import org.openqa.grid.internal.listeners.RegistrationListener;
import org.openqa.grid.internal.listeners.SelfHealingProxy;
import org.openqa.grid.internal.utils.configuration.GridHubConfiguration;
import org.openqa.grid.web.Hub;
import org.openqa.grid.web.servlet.handler.RequestHandler;
import org.openqa.selenium.remote.DesiredCapabilities;

import javax.servlet.ServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The registry of the hub ("registry" of the hub config, see generate_config).
 * <ul>
 * <li>The matcher claims a free device for a queued request under the lock (no I/O), then the device is prepared
 * (the Appium status check, the reservation in STF) in a thread of its own without the lock: a slow STF or node no
 * longer stops the queueing, the end of the sessions and the registration of the nodes, and the devices are
 * prepared in parallel.</li>
 * <li>The queue removes a request by identity: RequestHandler equals any other request without a session, so the
 * queue of Selenium removes the first request without a session instead (e.g. the cleanup of a timed out request
 * removed another one).</li>
 * <li>A node names the class of its proxy itself: only MobileRemoteProxy nodes are added, the others would skip
 * its checks (the node token, NODE_ALLOWED_NETWORKS, the reachability, STF).</li>
 * <li>A node does not replace a registered node of another host with its id.</li>
 * <li>The timeouts of the hub (GRID_TIMEOUT, GRID_BROWSER_TIMEOUT, GRID_CLEAN_UP_CYCLE) replace the ones of the nodes.</li>
 * <li>The device of a session of a lost node is returned in STF.</li>
 * <li>A device is not claimed while it is being returned in STF (a session that ended, was abandoned or lost): the late
 * return would end the reservation of the new session.</li>
 * <li>The end of a session releases only the slot that still holds it (a late termination does not end the next session
 * of the device), and a failed afterSession does not leave the device busy.</li>
 * </ul>
 */
public class MobileGridRegistry extends BaseGridRegistry implements GridRegistry {
    private static final Logger LOGGER = Logger.getLogger(MobileGridRegistry.class.getName());
    // the devices prepared at once: every one is a device of its own
    private static final int PREPARATION_THREADS = 32;
    // a request does not claim the device that failed it for a while, the other requests may
    static final Duration FAILED_CLAIM_BACKOFF = Duration.ofSeconds(10);
    private static final long MATCHER_PERIOD_SECONDS = 5;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition stateChanged = lock.newCondition();
    private final ProxySet proxies;
    private final ActiveTestSessions activeTestSessions = new ActiveTestSessions();
    // under the lock: the new session requests in the order of their arrival
    private final List<RequestHandler> queue = new ArrayList<>();
    private final Set<RemoteProxy> registeringProxies = ConcurrentHashMap.newKeySet();
    // under the lock: the requests whose device is being prepared, with the claimed session
    private final Map<RequestHandler, TestSession> preparing = new IdentityHashMap<>();
    // under the lock: the devices that failed a request recently, until when they are skipped for it
    private final Map<RequestHandler, Map<RemoteProxy, Instant>> failedClaims = new IdentityHashMap<>();
    // under the lock: the UDIDs of the devices being returned in STF, with the number of their returns; a device is not
    // claimed before its return is done: the grid user reuses its own reservation, so the late return would end the new one
    private final Map<String, Integer> returningDevices = new HashMap<>();
    private final Thread matcher = new Thread(this::match, "Matcher thread");
    private final ExecutorService preparation = Executors.newFixedThreadPool(PREPARATION_THREADS, new DaemonThreads("Device preparation"));
    // under the lock: a change of the queue, the devices or the sessions the matcher has not seen yet
    private boolean changed;
    private volatile boolean stop;

    public MobileGridRegistry() {
        this(null);
    }

    public MobileGridRegistry(Hub hub) {
        super(hub);
        proxies = new ProxySet(hub == null || hub.getConfiguration().throwOnCapabilityNotPresent);
        matcher.setDaemon(true);
        matcher.setUncaughtExceptionHandler((thread, e) -> LOGGER.log(Level.SEVERE, "Matcher thread stopped", e));
    }

    /**
     * Hub starts its registry before its server: MCLOUD_LOG_LEVEL and the log of the configuration come first, so the
     * logs of the first registrations (also the rejected ones) have the level. Without STF, which verifies the node
     * tokens, the hub starts but refuses every node (NodeAuthentication): the first start of MCloud runs before an admin
     * of STF has an access token.
     */
    @Override
    public void start() {
        LogLevels.configure(logLevel());
        checkNodeRegistration(isStfConfigured());
        MobileRemoteProxy.logConfiguration();
        HubAuth.logConfiguration();
        matcher.start();
    }

    protected boolean isStfConfigured() {
        return STFClient.isSTFEnabled();
    }

    protected String logLevel() {
        return System.getenv("MCLOUD_LOG_LEVEL");
    }

    /**
     * @return false when no node can register: STF_URL and STF_TOKEN are not set (logged)
     */
    static boolean checkNodeRegistration(boolean stfEnabled) {
        if (!stfEnabled) {
            LOGGER.severe("[CONFIGURATION] STF_URL and STF_TOKEN are not set: the nodes register with their node tokens, which the "
                    + "hub verifies with STF, so the hub refuses every node. Set STF_URL and STF_TOKEN (the access token of an STF admin) "
                    + "and restart the hub.");
        }
        return stfEnabled;
    }

    @Override
    public void stop() {
        stop = true;
        matcher.interrupt();
        preparation.shutdownNow();
        lock.lock();
        try {
            queue.forEach(RequestHandler::stop);
        } finally {
            lock.unlock();
        }
        proxies.teardown();
    }

    /**
     * Only a MobileRemoteProxy is added: it is checked before (its constructor), the others are rejected before they
     * replace a registered node with the same id. The timeouts of the hub replace the ones of the node.
     */
    @Override
    public void add(RemoteProxy proxy) {
        if (proxy == null) {
            return;
        }
        if (!(proxy instanceof MobileRemoteProxy)) {
            MobileRemoteProxy.warnAboutRejectedNode(String.valueOf(proxy.getRemoteHost()), String.format(
                    "Node %s registers with the proxy %s, only %s is accepted, so it is not registered.",
                    proxy.getRemoteHost(), proxy.getClass().getName(), MobileRemoteProxy.class.getName()));
            teardownQuietly(proxy);
            return;
        }
        lock.lock();
        try {
            // a node of another host would end the sessions of the registered node and take its place
            RemoteProxy registered = proxies.getProxyById(proxy.getId());
            if (registered instanceof MobileRemoteProxy && !((MobileRemoteProxy) registered).isAtHostOf((MobileRemoteProxy) proxy)) {
                MobileRemoteProxy.warnAboutRejectedNode(String.valueOf(proxy.getRemoteHost()), MobileRemoteProxy.idOfAnotherNode(proxy, registered));
                teardownQuietly(proxy);
                return;
            }
            LOGGER.info("Registered a node " + proxy);
            removeIfPresent(proxy);
            if (registeringProxies.contains(proxy)) {
                LOGGER.warning(String.format("Proxy '%s' is already queued for registration.", proxy));
                return;
            }
            applyHubTimeouts(proxy);
            registeringProxies.add(proxy);
            fireStateChanged();
        } finally {
            lock.unlock();
        }

        boolean listenerOk = true;
        try {
            if (proxy instanceof RegistrationListener) {
                ((RegistrationListener) proxy).beforeRegistration();
            }
        } catch (Throwable t) {
            LOGGER.log(Level.SEVERE, "Error running the registration listener on " + proxy, t);
            listenerOk = false;
        }

        lock.lock();
        try {
            registeringProxies.remove(proxy);
            if (listenerOk) {
                if (proxy instanceof SelfHealingProxy) {
                    ((SelfHealingProxy) proxy).startPolling();
                }
                proxies.add(proxy);
                fireStateChanged();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * The cleanup thread of a rejected proxy is already started; DefaultRemoteProxy then fails to stop the polling it has not started.
     */
    private static void teardownQuietly(RemoteProxy proxy) {
        try {
            proxy.teardown();
        } catch (RuntimeException e) {
            LOGGER.finest(() -> "Teardown of the rejected proxy: " + e);
        }
    }

    /**
     * A node of zebrunner/appium sends 'timeout' 150, 'browserTimeout' 0 (a command without a time limit, a hung
     * one keeps its device forever) and 'cleanUpCycle' 5000: the values of the hub config (GRID_TIMEOUT, GRID_BROWSER_TIMEOUT,
     * GRID_CLEAN_UP_CYCLE) are the ones of the sessions. A 'timeout' 0 of the hub keeps the one of the node: the cleanup
     * thread of the node is started by its own value, it would end every session at once; the thread reads 'cleanUpCycle'
     * before every check.
     */
    private void applyHubTimeouts(RemoteProxy proxy) {
        GridHubConfiguration hubConfiguration = getHub() == null ? null : getHub().getConfiguration();
        if (hubConfiguration != null && hubConfiguration.timeout != null && hubConfiguration.timeout > 0) {
            proxy.getConfig().timeout = hubConfiguration.timeout;
        }
        if (hubConfiguration != null && hubConfiguration.browserTimeout != null) {
            proxy.getConfig().browserTimeout = hubConfiguration.browserTimeout;
        }
        if (hubConfiguration != null && hubConfiguration.cleanUpCycle != null && hubConfiguration.cleanUpCycle > 0) {
            proxy.getConfig().cleanUpCycle = hubConfiguration.cleanUpCycle;
        }
    }

    @Override
    public void removeIfPresent(RemoteProxy proxy) {
        lock.lock();
        try {
            // the registered proxy, the given one may be a new object with the same id
            if (proxies.contains(proxy)) {
                LOGGER.warning(String.format("Cleaning up stale test sessions on the unregistered node %s", proxy));
                RemoteProxy registered = proxies.remove(proxy);
                registered.getTestSlots().forEach(testSlot -> forceRelease(testSlot, SessionTerminationReason.PROXY_REREGISTRATION));
                registered.teardown();
                fireStateChanged();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes the proxy only if it is the registered one, not a proxy registered meanwhile with the same id.
     *
     * @return true if it was removed
     */
    public boolean removeIfSame(RemoteProxy proxy) {
        lock.lock();
        try {
            if (proxies.getProxyById(proxy.getId()) != proxy) {
                return false;
            }
            removeIfPresent(proxy);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Selenium releases the slot without the events of the proxy: the device of the session would stay reserved in STF.
     */
    @Override
    public void forceRelease(TestSlot testSlot, SessionTerminationReason reason) {
        lock.lock();
        try {
            TestSession session = testSlot.getSession();
            if (session == null) {
                return;
            }
            // a session being prepared is returned in STF by its preparation
            boolean prepared = !preparing.containsValue(session);
            release(testSlot.getInternalKey(), reason);
            testSlot.doFinishRelease();
            if (prepared && testSlot.getProxy() instanceof MobileRemoteProxy) {
                MobileRemoteProxy proxy = (MobileRemoteProxy) testSlot.getProxy();
                // the node of the device may register again at once: its new proxy waits for the return
                startReturn(proxy);
                returnInBackground(proxy, () -> proxy.releaseLostSession(session, reason));
            }
            fireStateChanged();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void terminate(TestSession session, SessionTerminationReason reason) {
        // the release (afterSession: STF) may take long, the caller does not wait
        new Thread(() -> release(session, reason)).start();
    }

    /**
     * Only the slot that still holds the session is released: a late termination (a command of the client after the
     * end of its session, the cleanup thread) released the next session of the device, and a failed afterSession left
     * the slot "being released", the device busy until the restart of the hub.
     */
    private void release(TestSession session, SessionTerminationReason reason) {
        TestSlot testSlot = session.getSlot();
        lock.lock();
        try {
            if (testSlot.getSession() != session) {
                LOGGER.fine(() -> String.format("Session %s (%s) has already ended, the slot is not released.", session, reason));
                return;
            }
            if (!testSlot.startReleaseProcess()) {
                return;
            }
            // afterSession returns the device; the slot stays busy meanwhile, a new proxy of the device (the node registered
            // again) waits too
            startReturn(testSlot.getProxy());
        } finally {
            lock.unlock();
        }
        if (!testSlot.performAfterSessionEvent()) {
            LOGGER.warning(() -> String.format("afterSession failed for session %s, the slot is released anyway.", session));
        }
        String internalKey = testSlot.getInternalKey();
        lock.lock();
        try {
            testSlot.finishReleaseProcess();
            release(internalKey, reason);
            finishReturn(testSlot.getProxy());
        } finally {
            lock.unlock();
        }
    }

    private void release(String internalKey, SessionTerminationReason reason) {
        if (internalKey == null) {
            return;
        }
        lock.lock();
        try {
            TestSession session = activeTestSessions.findSessionByInternalKey(internalKey);
            if (session == null) {
                LOGGER.fine(() -> "Tried to release session with internal key " + internalKey + " but couldn't find it.");
                return;
            }
            if (activeTestSessions.remove(session, reason)) {
                GridMetrics.sessionEnded(session, reason);
                fireStateChanged();
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void addNewSessionRequest(RequestHandler handler) {
        verifyUser(handler.getRequest(), handler.getRequest().getDesiredCapabilities(), HubAuth.get().isEnabled(), isStfConfigured());
        // a Playwright session while the option is off is refused before the queue, as a device the grid does not have
        PlaywrightSessions.verifyAllowed(handler.getRequest().getDesiredCapabilities());
        lock.lock();
        try {
            proxies.verifyAbilityToHandleDesiredCapabilities(handler.getRequest().getDesiredCapabilities());
            queue.add(handler);
            fireStateChanged();
        } finally {
            lock.unlock();
        }
    }

    /**
     * With the authentication of the users a session belongs to the user of its request (HubAuthFilter), and its device
     * is reserved in STF with the token of the user: a request without them is refused (e.g. one of the start of the hub,
     * before its filter is added), as a capability 'zebrunner:STF_TOKEN' of another token.
     */
    static void verifyUser(ServletRequest request, Map<String, Object> capabilities, boolean authEnabled, boolean stfEnabled) {
        if (!authEnabled) {
            return;
        }
        HubAuth.Identity identity = HubAuth.identity(request)
                .orElseThrow(() -> new GridException("The hub takes the sessions of the users of MCloud only: the STF access token in the URL "
                        + "of the hub, https://<user>:<token>@<host>/mcloud/wd/hub"));
        if (stfEnabled && identity.getToken() == null) {
            throw new GridException("A session needs the STF access token of its user: the token in the URL of the hub, "
                    + "https://<user>:<token>@<host>/mcloud/wd/hub");
        }
        Optional<String> requested = CapabilityUtils.getZebrunnerCapability(capabilities, "STF_TOKEN").map(String::valueOf);
        if (requested.isPresent() && !requested.get().equals(identity.getToken())) {
            throw new GridException("The capability 'zebrunner:STF_TOKEN' is not the access token of the URL of the hub: the device is "
                    + "reserved with the token of the URL, remove the capability.");
        }
    }

    @Override
    public boolean removeNewSessionRequest(RequestHandler handler) {
        lock.lock();
        try {
            failedClaims.remove(handler);
            boolean preparingDevice = preparing.containsKey(handler);
            boolean removed = queue.removeIf(queued -> queued == handler);
            if (removed && !preparingDevice) {
                logNoDevice(handler.getRequest().getDesiredCapabilities());
            }
            if (removed) {
                GridMetrics.queueTimedOut(handler.getRequest().getDesiredCapabilities());
            }
            return removed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Under the lock: why the request left the queue without a device (timed out or its client is gone).
     */
    private void logNoDevice(Map<String, Object> capabilities) {
        List<String> ignored = new ArrayList<>();
        int matching = 0;
        int busy = 0;
        int down = 0;
        for (RemoteProxy proxy : proxies.getSorted()) {
            if (!proxy.hasCapability(capabilities)) {
                continue;
            }
            matching++;
            if (proxy.isBusy()) {
                busy++;
            } else if (proxy instanceof MobileRemoteProxy && ((MobileRemoteProxy) proxy).isDown()) {
                down++;
            } else if (proxy instanceof MobileRemoteProxy) {
                MobileRemoteProxy mobile = (MobileRemoteProxy) proxy;
                IgnoredDevices.get(mobile.getUdid()).ifPresent(entry -> ignored.add(String.format("%s '%s' (%s, %ss more)",
                        mobile.getUdid(), mobile.getDeviceName(), entry.getReason(), entry.secondsLeft())));
            }
        }
        String reason = matching == 0
                ? "no device matches it"
                : String.format("matching devices: %s, busy: %s, down: %s, ignored: %s%s", matching, busy, down, ignored.size(),
                        ignored.isEmpty() ? "" : " - " + String.join("; ", ignored));
        LOGGER.warning(() -> String.format("No device was found for the session request (timed out or the client is gone), %s. Request: %s",
                reason, SecretMasking.mask(capabilities)));
    }

    @Override
    public void clearNewSessionRequests() {
        lock.lock();
        try {
            failedClaims.clear();
            queue.clear();
        } finally {
            lock.unlock();
        }
    }

    private void fireStateChanged() {
        changed = true;
        stateChanged.signalAll();
    }

    private void match() {
        while (!stop) {
            List<Claim> claims;
            lock.lock();
            try {
                // the period also ends the backoff of the failed claims
                if (!changed && !stateChanged.await(MATCHER_PERIOD_SECONDS, TimeUnit.SECONDS)) {
                    LOGGER.finest("The queue is matched after the period of the matcher.");
                }
                changed = false;
                claims = claimDevices();
            } catch (InterruptedException e) {
                continue;
            } catch (RuntimeException e) {
                LOGGER.log(Level.SEVERE, "Unhandled exception in Matcher thread.", e);
                continue;
            } finally {
                lock.unlock();
            }
            for (Claim claim : claims) {
                try {
                    preparation.execute(() -> prepare(claim));
                } catch (RuntimeException e) {
                    // the registry is stopped
                    finish(claim, false);
                }
            }
        }
    }

    /**
     * Under the lock: a free device for every queued request without one, in the order of the prioritizer of the hub.
     * The requests stay in the queue until their devices are prepared.
     */
    private List<Claim> claimDevices() {
        Instant now = Instant.now();
        failedClaims.values().forEach(failed -> failed.values().removeIf(until -> until.isBefore(now)));
        failedClaims.values().removeIf(Map::isEmpty);

        List<Claim> claims = new ArrayList<>();
        Prioritizer prioritizer = getHub() == null ? null : getHub().getConfiguration().prioritizer;
        // the capabilities of a request being prepared are changed without the lock (zebrunner:slotCapabilities)
        List<RequestHandler> ordered = new ArrayList<>();
        for (RequestHandler handler : queue) {
            if (!preparing.containsKey(handler)) {
                ordered.add(handler);
            }
        }
        if (prioritizer != null) {
            // stable: the requests of the same priority in the order of their arrival
            ordered.sort(Comparator.comparing(handler -> handler.getRequest().getDesiredCapabilities(), prioritizer::compareTo));
        }
        for (RequestHandler handler : ordered) {
            Map<String, Object> capabilities = handler.getRequest().getDesiredCapabilities();
            Map<RemoteProxy, Instant> failed = failedClaims.getOrDefault(handler, Map.of());
            for (RemoteProxy proxy : proxies.getSorted()) {
                if (failed.containsKey(proxy) || isReturning(proxy)) {
                    continue;
                }
                TestSession session;
                try {
                    session = proxy instanceof MobileRemoteProxy
                            ? ((MobileRemoteProxy) proxy).claim(capabilities)
                            : proxy.getNewSession(capabilities);
                } catch (RuntimeException e) {
                    // the claims of the other requests are kept
                    LOGGER.log(Level.WARNING, String.format("The device of %s could not be claimed for a session.", proxy), e);
                    failed = new HashMap<>(failed);
                    failed.put(proxy, now.plus(FAILED_CLAIM_BACKOFF));
                    failedClaims.put(handler, failed);
                    continue;
                }
                if (session != null) {
                    HubAuth.bind(handler.getRequest(), session);
                    preparing.put(handler, session);
                    claims.add(new Claim(handler, proxy, session));
                    break;
                }
            }
        }
        return claims;
    }

    /**
     * Without the lock: prepares the device (MobileRemoteProxy.prepare), then binds the session to its request.
     */
    private void prepare(Claim claim) {
        boolean prepared;
        try {
            prepared = !(claim.proxy instanceof MobileRemoteProxy) || ((MobileRemoteProxy) claim.proxy).prepare(claim.session);
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, String.format("The preparation of the device of %s for a session failed.", claim.proxy), t);
            prepared = false;
        }
        finish(claim, prepared);
    }

    private void finish(Claim claim, boolean prepared) {
        boolean bound = false;
        boolean abandoned = false;
        lock.lock();
        try {
            preparing.remove(claim.handler);
            // the node may be lost or registered again meanwhile, the slot is then released by forceRelease
            boolean slotKept = proxies.getProxyById(claim.proxy.getId()) == claim.proxy
                    && claim.session.getSlot().getSession() == claim.session;
            // the request may be gone meanwhile: timed out, its client disconnected
            if (prepared && slotKept && queue.removeIf(queued -> queued == claim.handler)) {
                failedClaims.remove(claim.handler);
                GridMetrics.sessionStarted(claim.session, claim.handler.getRequest().getCreationTime());
                activeTestSessions.add(claim.session);
                claim.handler.bindSession(claim.session);
                bound = true;
            } else {
                // the device is returned below, without the lock: it is not claimed again before that
                abandoned = prepared && claim.proxy instanceof MobileRemoteProxy;
                if (abandoned) {
                    startReturn(claim.proxy);
                }
                if (slotKept) {
                    claim.session.getSlot().doFinishRelease();
                }
                if (!prepared) {
                    GridMetrics.preparationFailed(claim.proxy);
                    failedClaims.computeIfAbsent(claim.handler, handler -> new HashMap<>())
                            .put(claim.proxy, Instant.now().plus(FAILED_CLAIM_BACKOFF));
                }
            }
            fireStateChanged();
        } finally {
            lock.unlock();
        }
        if (abandoned) {
            try {
                ((MobileRemoteProxy) claim.proxy).abandon(claim.session);
            } finally {
                finishReturn(claim.proxy);
            }
        }
    }

    /**
     * Runs the return of the device of the proxy (started by {@link #startReturn}) in a thread of the preparation.
     */
    private void returnInBackground(MobileRemoteProxy proxy, Runnable task) {
        try {
            preparation.execute(() -> {
                try {
                    task.run();
                } finally {
                    finishReturn(proxy);
                }
            });
        } catch (RuntimeException e) {
            LOGGER.fine(() -> "The registry is stopped, the task is not run: " + e);
            finishReturn(proxy);
        }
    }

    /**
     * Under the lock: the device of the proxy is being returned in STF, it is not claimed until {@link #finishReturn}.
     */
    private void startReturn(RemoteProxy proxy) {
        if (proxy instanceof MobileRemoteProxy) {
            returningDevices.merge(((MobileRemoteProxy) proxy).getUdid(), 1, Integer::sum);
        }
    }

    /**
     * A return of the device of the proxy is done, the device may be claimed again.
     */
    private void finishReturn(RemoteProxy proxy) {
        if (!(proxy instanceof MobileRemoteProxy)) {
            return;
        }
        lock.lock();
        try {
            returningDevices.computeIfPresent(((MobileRemoteProxy) proxy).getUdid(), (udid, returns) -> returns > 1 ? returns - 1 : null);
            fireStateChanged();
        } finally {
            lock.unlock();
        }
    }

    private boolean isReturning(RemoteProxy proxy) {
        return proxy instanceof MobileRemoteProxy && returningDevices.containsKey(((MobileRemoteProxy) proxy).getUdid());
    }

    @Override
    public void setThrowOnCapabilityNotPresent(boolean throwOnCapabilityNotPresent) {
        proxies.setThrowOnCapabilityNotPresent(throwOnCapabilityNotPresent);
    }

    /**
     * The registry holds its lock for short changes only (no request to a node or STF): a lock held longer stops the queue,
     * the end of the sessions and the registration of the nodes.
     *
     * @return true if the lock of the registry is free within the timeout, and the matcher runs
     */
    public boolean respondsWithin(Duration timeout) {
        if (!stop && !matcher.isAlive()) {
            return false;
        }
        try {
            if (!lock.tryLock(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        lock.unlock();
        return true;
    }

    @Override
    public ProxySet getAllProxies() {
        return proxies;
    }

    @Override
    public List<RemoteProxy> getUsedProxies() {
        return proxies.getBusyProxies();
    }

    @Override
    public TestSession getSession(ExternalSessionKey externalKey) {
        return activeTestSessions.findSessionByExternalKey(externalKey);
    }

    @Override
    public TestSession getExistingSession(ExternalSessionKey externalKey) {
        return activeTestSessions.getExistingSession(externalKey);
    }

    @Override
    public int getNewSessionRequestCount() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * The queued session requests: the console of the hub (the only user) prints them as HTML.
     */
    @Override
    public Iterable<DesiredCapabilities> getDesiredCapabilities() {
        List<DesiredCapabilities> requests = new ArrayList<>();
        lock.lock();
        try {
            // the requests being prepared have their devices, their capabilities are changed without the lock
            for (RequestHandler handler : queue) {
                if (!preparing.containsKey(handler)) {
                    requests.add(new ConsoleCapabilities(new DesiredCapabilities(handler.getRequest().getDesiredCapabilities())));
                }
            }
        } finally {
            lock.unlock();
        }
        return requests;
    }

    @Override
    public Set<TestSession> getActiveSessions() {
        return activeTestSessions.unmodifiableSet();
    }

    @Override
    public RemoteProxy getProxyById(String id) {
        return proxies.getProxyById(id);
    }

    /**
     * A device claimed for a request, being prepared.
     */
    private static final class Claim {
        private final RequestHandler handler;
        private final RemoteProxy proxy;
        private final TestSession session;

        Claim(RequestHandler handler, RemoteProxy proxy, TestSession session) {
            this.handler = handler;
            this.proxy = proxy;
            this.session = session;
        }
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

    /**
     * Capabilities of a session request without secrets, escaped as HTML by toString().
     */
    static final class ConsoleCapabilities extends DesiredCapabilities {
        private static final long serialVersionUID = 1L;

        ConsoleCapabilities(DesiredCapabilities request) {
            super(SecretMasking.mask(request.asMap()));
        }

        @Override
        public String toString() {
            return ProxyHtmlRenderer.escape(super.toString());
        }
    }
}
