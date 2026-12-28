package com.zebrunner.mcloud.grid;

import com.zebrunner.mcloud.grid.util.EnvUtils;
import com.zebrunner.mcloud.grid.util.SecretMasking;
import org.apache.commons.lang3.StringUtils;
import org.openqa.selenium.json.Json;
import org.openqa.selenium.json.JsonException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The failed starts of the sessions on the devices (#363): a device whose Appium answers the new session requests with
 * an error at once (e.g. it cannot install the app) would take every request while the other matching devices are busy.
 * <ul>
 * <li>A device is ignored ({@link IgnoredDevices}) after FAILED_SESSION_START_LIMIT failed starts in a row, for
 * FAILED_SESSION_IGNORE_TIMEOUT, 5 times longer every next time up to FAILED_SESSION_IGNORE_MAX; a session started on
 * the device resets both. After the period one more failed start ignores it again.</li>
 * <li>A request that failed on FAILED_SESSION_REQUEST_DEVICES devices and started on none since (an app that cannot be
 * downloaded, wrong capabilities) is blamed: its failures are not counted against the devices, and a device ignored
 * for them is released. The requests are told by their {@link #signature}.</li>
 * <li>The devices ignored for failed starts are at most FAILED_SESSION_IGNORE_MAX_PERCENT of the registered devices of
 * their platform, and one of them is never ignored for it: a cause outside of the devices does not take a platform away.</li>
 * </ul>
 * Thread-safe: the sessions end in threads of their own.
 */
final class FailedStarts {
    private static final Logger LOGGER = Logger.getLogger(FailedStarts.class.getName());
    /** the capabilities of the signature of a request, without the vendor prefix */
    static final String[] SIGNATURE_CAPABILITIES = {"platformName", "automationName", "app", "bundleId", "appPackage", "browserName"};
    static final int GROWTH = 5;
    /** a blamed request is forgotten after so long without failures, and so are the devices it failed on */
    static final Duration REQUEST_EXPIRY = Duration.ofMinutes(15);
    /** the failed starts of a device are forgotten after so long without failures (and not ignored), the period too */
    static final Duration DEVICE_EXPIRY = Duration.ofHours(1);
    static final int MAX_REQUESTS = 1000;
    // a device kept by FAILED_SESSION_IGNORE_MAX_PERCENT fails every request it takes: the reason is not logged every time
    private static final Duration KEPT_LOG_PERIOD = Duration.ofMinutes(1);
    private static final int MAX_ERROR_LENGTH = 300;
    private static final Json JSON = new Json();

    /**
     * What a failed start did.
     */
    enum Outcome {
        /** FAILED_SESSION_START_LIMIT is 0 */
        OFF,
        /** the request is blamed, the failure is not counted against the device */
        REQUEST,
        /** counted against the device */
        COUNTED,
        /** the device is ignored */
        IGNORED,
        /** the device would be ignored, FAILED_SESSION_IGNORE_MAX_PERCENT keeps it */
        KEPT
    }

    /**
     * The device of a failed start.
     */
    static final class Device {
        private final String udid;
        private final String name;
        private final String platform;

        Device(String udid, String name, String platform) {
            this.udid = udid;
            this.name = name;
            this.platform = platform;
        }
    }

    private static final class DeviceState {
        private final String platform;
        // signature -> its failed starts in the row of the device
        private final Map<String, Integer> streak = new HashMap<>();
        // the periods the device was ignored for since its last started session
        private int ignores;
        private Instant lastFailure;
        private Instant ignoredUntil;
        private IgnoredDevices.Entry entry;
        // the signature of the failed start that ignored the device
        private String trigger;
        private Instant keptLogged;

        DeviceState(String platform) {
            this.platform = platform;
        }

        int streak() {
            return streak.values().stream().mapToInt(Integer::intValue).sum();
        }

        boolean isIgnored(Instant now) {
            return ignoredUntil != null && now.isBefore(ignoredUntil);
        }
    }

    private static final class RequestState {
        // the devices the request failed on since its last started session
        private final Set<String> devices = new HashSet<>();
        private boolean blamed;
        private Instant lastFailure;
    }

    private final Supplier<Instant> clock;
    private final int startLimit;
    private final Duration ignoreTimeout;
    private final Duration ignoreMax;
    private final int maxPercent;
    private final int requestDevices;
    private final Map<String, DeviceState> devices = new HashMap<>();
    private final Map<String, RequestState> requests = new HashMap<>();

    /**
     * @param startLimit     the failed starts in a row that ignore a device, 0 = never
     * @param ignoreTimeout  the first period a device is ignored for
     * @param ignoreMax      the longest period
     * @param maxPercent     the devices of a platform that may be ignored for failed starts, %
     * @param requestDevices the devices a request fails on to be blamed, 0 = never
     */
    FailedStarts(Supplier<Instant> clock, int startLimit, Duration ignoreTimeout, Duration ignoreMax, int maxPercent, int requestDevices) {
        this.clock = clock;
        this.startLimit = startLimit;
        this.ignoreTimeout = ignoreTimeout;
        this.ignoreMax = ignoreMax.compareTo(ignoreTimeout) < 0 ? ignoreTimeout : ignoreMax;
        this.maxPercent = maxPercent;
        this.requestDevices = requestDevices;
    }

    static FailedStarts fromEnv() {
        return new FailedStarts(Instant::now,
                EnvUtils.getInt("FAILED_SESSION_START_LIMIT", 3, 0, 1000),
                EnvUtils.getDurationInSeconds("FAILED_SESSION_IGNORE_TIMEOUT", Duration.ofSeconds(60)),
                EnvUtils.getDurationInSeconds("FAILED_SESSION_IGNORE_MAX", Duration.ofSeconds(900)),
                EnvUtils.getInt("FAILED_SESSION_IGNORE_MAX_PERCENT", 50, 0, 100),
                EnvUtils.getInt("FAILED_SESSION_REQUEST_DEVICES", 2, 0, 1000));
    }

    /**
     * @return the configuration for the log of the start of the hub
     */
    String describe() {
        if (startLimit == 0) {
            return "off (FAILED_SESSION_START_LIMIT 0)";
        }
        return String.format("after %s in a row for %ss, up to %ss, at most %s%% of the devices of a platform; %s",
                startLimit, ignoreTimeout.toSeconds(), ignoreMax.toSeconds(), maxPercent,
                requestDevices == 0 ? "a request is never blamed" : "a request that failed on " + requestDevices + " devices is blamed");
    }

    /**
     * @return the normalized platformName, automationName, app, bundleId, appPackage and browserName of the request (the
     *         ones it has, the vendor prefix 'appium:' stripped, in lower case): the requests of a test run have one
     */
    static String signature(Map<String, ?> capabilities) {
        StringBuilder signature = new StringBuilder();
        for (String name : SIGNATURE_CAPABILITIES) {
            Object value = capabilities.get("appium:" + name);
            if (value == null) {
                value = capabilities.get(name);
            }
            if (value == null) {
                continue;
            }
            String normalized = String.valueOf(value).trim().toLowerCase(Locale.ROOT);
            if ("app".equals(name) && normalized.contains("://")) {
                // a presigned URL of the app has a signature of its own in every request
                normalized = StringUtils.substringBefore(StringUtils.substringBefore(normalized, "#"), "?");
            }
            signature.append(name).append('=').append(normalized).append('\n');
        }
        return signature.toString();
    }

    /**
     * @param body the answer of the node to the new session request
     * @return "HTTP status: the first line of the message of the error" (W3C value.message, or the legacy one), masked
     */
    static String error(int status, String body) {
        String message = body;
        if (StringUtils.isNotBlank(body)) {
            try {
                message = messageOf(JSON.toType(body, Object.class));
            } catch (JsonException | ClassCastException e) {
                // not JSON: an HTML page of a proxy, a text
            }
        }
        String line = "";
        for (String candidate : StringUtils.defaultString(message).split("\\R")) {
            if (StringUtils.isNotBlank(candidate)) {
                line = StringUtils.abbreviate(candidate.trim(), MAX_ERROR_LENGTH);
                break;
            }
        }
        String error = line.isEmpty() ? "HTTP " + status : "HTTP " + status + ": " + line;
        return SecretMasking.maskLogMessage(SecretMasking.maskUrl(error));
    }

    private static String messageOf(Object json) {
        if (!(json instanceof Map)) {
            return json == null ? null : String.valueOf(json);
        }
        Map<?, ?> answer = (Map<?, ?>) json;
        Object value = answer.get("value");
        if (value instanceof Map) {
            Map<?, ?> error = (Map<?, ?>) value;
            Object message = error.get("message") != null ? error.get("message") : error.get("error");
            return message == null ? null : String.valueOf(message);
        }
        if (value instanceof String) {
            return (String) value;
        }
        Object message = answer.get("message");
        return message == null ? null : String.valueOf(message);
    }

    boolean isEnabled() {
        return startLimit > 0;
    }

    /**
     * A session started on the device: its failed starts and its period are forgotten, and the request is not blamed; its
     * failed starts on the other devices keep counting against them.
     */
    synchronized void started(String udid, Map<String, ?> requested) {
        if (!isEnabled()) {
            return;
        }
        Instant now = clock.get();
        expire(now);
        requests.remove(signature(requested));
        DeviceState state = devices.remove(udid);
        if (state != null && state.entry != null) {
            IgnoredDevices.release(udid, state.entry);
        }
    }

    /**
     * A new session request ended without an Appium session, the node answered it with an error.
     *
     * @param registered the registered devices of the platform of the device
     * @param error      {@link #error}
     * @param sessionKey the internal key of the session, for the logs
     */
    synchronized Outcome failed(Device device, int registered, Map<String, ?> requested, String error, String sessionKey) {
        if (!isEnabled()) {
            return Outcome.OFF;
        }
        Instant now = clock.get();
        expire(now);
        String signature = signature(requested);
        RequestState request = requests.computeIfAbsent(signature, key -> new RequestState());
        request.lastFailure = now;
        request.devices.add(device.udid);
        if (!request.blamed && requestDevices > 0 && request.devices.size() >= requestDevices) {
            request.blamed = true;
            int failedOn = request.devices.size();
            LOGGER.warning(() -> String.format("The session request failed to start on %s devices and started on none (%s): the failures "
                    + "are not counted against the devices. Request: %s", failedOn, error, SecretMasking.mask(requested)));
            forgive(signature, now);
        }
        if (request.blamed) {
            return Outcome.REQUEST;
        }

        DeviceState state = devices.computeIfAbsent(device.udid, udid -> new DeviceState(device.platform));
        state.lastFailure = now;
        state.streak.merge(signature, 1, Integer::sum);
        int streak = state.streak();
        if (streak < startLimit || state.isIgnored(now)) {
            return Outcome.COUNTED;
        }

        int total = Math.max(1, registered);
        int allowed = Math.min(total * maxPercent / 100, total - 1);
        int ignored = ignoredDevices(device.platform, device.udid, now);
        if (ignored >= allowed) {
            boolean log = state.keptLogged == null || !now.isBefore(state.keptLogged.plus(KEPT_LOG_PERIOD));
            if (log) {
                state.keptLogged = now;
            }
            LOGGER.log(log ? Level.SEVERE : Level.FINE, () -> String.format(
                    "[%s][%s] Device '%s' failed to start %s sessions in a row (%s), it is not ignored: %s of %s %s devices are ignored for "
                            + "failed starts already, %s at most (FAILED_SESSION_IGNORE_MAX_PERCENT %s, one device of a platform is never "
                            + "ignored for them).", device.udid, sessionKey, device.name, streak, error, ignored, total, device.platform,
                    allowed, maxPercent));
            return Outcome.KEPT;
        }

        Duration period = period(state.ignores);
        state.ignores++;
        state.ignoredUntil = now.plus(period);
        state.trigger = signature;
        state.entry = IgnoredDevices.ignore(device.udid, period, String.format("failed to start %s sessions in a row: %s", streak, error));
        LOGGER.warning(() -> String.format("[%s][%s] Device '%s' failed to start %s sessions in a row (%s), it is ignored for %s seconds.",
                device.udid, sessionKey, device.name, streak, error, period.toSeconds()));
        return Outcome.IGNORED;
    }

    /**
     * @return the failed starts in a row of the device counted against it
     */
    synchronized int streak(String udid) {
        DeviceState state = devices.get(udid);
        return state == null ? 0 : state.streak();
    }

    /**
     * @param ignores the periods the device was ignored for before
     * @return the period of the next one: FAILED_SESSION_IGNORE_TIMEOUT, 5 times longer every time, FAILED_SESSION_IGNORE_MAX at most
     */
    Duration period(int ignores) {
        Duration period = ignoreTimeout;
        for (int i = 0; i < ignores && period.compareTo(ignoreMax) < 0; i++) {
            period = period.multipliedBy(GROWTH);
        }
        return period.compareTo(ignoreMax) > 0 ? ignoreMax : period;
    }

    /**
     * The request is blamed: its failures leave the rows of the devices, a device ignored for them is released and its
     * period is not made longer by them.
     */
    private void forgive(String signature, Instant now) {
        devices.forEach((udid, state) -> {
            if (state.streak.remove(signature) == null) {
                return;
            }
            if (state.isIgnored(now) && (signature.equals(state.trigger) || state.streak() < startLimit)) {
                IgnoredDevices.release(udid, state.entry);
                state.ignoredUntil = null;
                state.entry = null;
                state.trigger = null;
                state.ignores = Math.max(0, state.ignores - 1);
                LOGGER.info(() -> String.format("[%s] The device is not ignored any more: its failed starts are the ones of a session "
                        + "request that failed on other devices too.", udid));
            }
        });
    }

    private int ignoredDevices(String platform, String except, Instant now) {
        int ignored = 0;
        for (Map.Entry<String, DeviceState> entry : devices.entrySet()) {
            if (!entry.getKey().equals(except) && entry.getValue().platform.equalsIgnoreCase(platform) && entry.getValue().isIgnored(now)) {
                ignored++;
            }
        }
        return ignored;
    }

    private void expire(Instant now) {
        requests.values().removeIf(request -> !now.isBefore(request.lastFailure.plus(REQUEST_EXPIRY)));
        if (requests.size() > MAX_REQUESTS) {
            List<Map.Entry<String, RequestState>> oldest = new ArrayList<>(requests.entrySet());
            oldest.sort(Comparator.comparing(entry -> entry.getValue().lastFailure));
            oldest.subList(0, requests.size() - MAX_REQUESTS).forEach(entry -> requests.remove(entry.getKey()));
        }
        devices.values().removeIf(state -> !state.isIgnored(now)
                && !now.isBefore(latest(state.lastFailure, state.ignoredUntil).plus(DEVICE_EXPIRY)));
    }

    private static Instant latest(Instant first, Instant second) {
        return second == null || first.isAfter(second) ? first : second;
    }
}
