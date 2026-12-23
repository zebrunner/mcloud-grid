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
package com.zebrunner.mcloud.grid.integration.client;

import com.zebrunner.mcloud.grid.IgnoredDevices;
import com.zebrunner.mcloud.grid.Platform;
import com.zebrunner.mcloud.grid.models.stf.Battery;
import com.zebrunner.mcloud.grid.models.stf.DeviceResponse;
import com.zebrunner.mcloud.grid.models.stf.Devices;
import com.zebrunner.mcloud.grid.models.stf.RemoteConnectUserDevice;
import com.zebrunner.mcloud.grid.models.stf.STFDevice;
import com.zebrunner.mcloud.grid.models.stf.User;
import com.zebrunner.mcloud.grid.util.CapabilityUtils;
import com.zebrunner.mcloud.grid.util.EnvUtils;
import com.zebrunner.mcloud.grid.util.HttpClient;
import org.apache.commons.lang3.StringUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.stream.Collectors;


@SuppressWarnings("rawtypes")
public final class STFClient {
    private static final Logger LOGGER = Logger.getLogger(STFClient.class.getName());
    private static final String STF_URL = System.getenv("STF_URL");
    public static final String DEFAULT_STF_TOKEN = System.getenv("STF_TOKEN");
    // Max time is seconds for reserving devices in STF
    private static final String DEFAULT_STF_TIMEOUT = validStfTimeout(System.getenv("STF_TIMEOUT"));
    private static final int FALLBACK_STF_TIMEOUT = 3600;
    private static final boolean IS_STF_ENABLED = (!StringUtils.isEmpty(STF_URL) && !StringUtils.isEmpty(DEFAULT_STF_TOKEN));

    private static final Duration INVALID_STF_RESPONSE_TIMEOUT = EnvUtils.getDurationInSeconds("STF_DEVICE_INVALID_RESPONSE_IGNORE_TIMEOUT", Duration.ofMinutes(10));
    private static final Duration UNAUTHORIZED_TIMEOUT = EnvUtils.getDurationInSeconds("STF_DEVICE_UNAUTHORIZED_IGNORE_TIMEOUT", Duration.ofMinutes(10));

    private static final Duration UNHEALTHY_TIMEOUT = EnvUtils.getDurationInSeconds("STF_DEVICE_UNHEALTHY_IGNORE_TIMEOUT", Duration.ofMinutes(1));

    private static final Duration STF_DEVICE_MANUALLY_RESERVED_TIMEOUT = EnvUtils.getDurationInSeconds("STF_DEVICE_MANUALLY_RESERVED_TIMEOUT", Duration.ofMinutes(3));

    // the variables of the removed low battery threshold of the hub: STF decides the low battery of a device now
    static final List<String> REMOVED_LOW_BATTERY_VARIABLES = List.of("STF_DEVICE_LOW_BATTERY_THRESHOLD", "STF_DEVICE_LOW_BATTERY_IGNORE_TIMEOUT");

    // STF answers the reservation, the return and remoteConnect after the device did, or 504 after 5 seconds
    // (lib/units/api/controllers/user.ts of STF): the grid waits longer than that
    static final Duration DEVICE_OPERATION_TIMEOUT = Duration.ofSeconds(10);
    private static final int DEVICE_NOT_RESPONDING = 504;

    private static final Duration USER_CACHE_TIME = Duration.ofMinutes(5);
    private static final Map<String, CachedUser> USERS = new ConcurrentHashMap<>();
    private static final Map<String, Object> DEVICE_LOCKS = new ConcurrentHashMap<>();
    /** The usage of the devices STF reserved through its API. */
    public static final String AUTOMATION_USAGE = "automation";

    private STFClient() {
        //do nothing
    }

    /**
     * Reserves the device in STF for a session. It runs while the hub matches new session requests to devices, which the hub does
     * one at a time, so it makes as few STF requests as possible: the device itself (not the list of all devices), the reservation
     * and, for Android, remoteConnect. The STF user of the token is requested only when the device already has an owner.
     *
     * @param platform the platform of the device (of the node): a request may name the device by its udid or deviceName only
     * @return the reserved device, null if it is not reserved
     */
    public static STFDevice reserveSTFDevice(String deviceUDID, Platform platform, Map<String, Object> requestedCapabilities, String sessionUUID) {
        String stfToken = CapabilityUtils.getZebrunnerCapability(requestedCapabilities, "STF_TOKEN")
                .map(String::valueOf)
                .orElse(DEFAULT_STF_TOKEN);
        return reserveSTFDevice(deviceUDID, platform, requestedCapabilities, stfToken, sessionUUID);
    }

    /**
     * Reserves the device in STF with the token of the user of the session, see {@link #reserveSTFDevice(String, Platform, Map, String)}.
     *
     * @return the reserved device ({@link STFDevice#isReservedBefore()} when the user had reserved it already), null if it is not
     *         reserved
     */
    public static STFDevice reserveSTFDevice(String deviceUDID, Platform platform, Map<String, Object> requestedCapabilities, String stfToken,
            String sessionUUID) {
        return reserveSTFDevice(deviceUDID, platform, requestedCapabilities, stfToken, null, sessionUUID);
    }

    /**
     * Reserves the device in STF with the token of the user of the session, see {@link #reserveSTFDevice(String, Platform, Map, String)};
     * remoteConnect of an Android device gives STF the address of the client of the session (the host of the test), so its
     * {@code adb connect} is taken (STF takes the remote ADB connections of the device from the addresses of its user only).
     *
     * @param clientAddress the IP address of the client of the session, null without it
     */
    public static STFDevice reserveSTFDevice(String deviceUDID, Platform platform, Map<String, Object> requestedCapabilities, String stfToken,
            String clientAddress, String sessionUUID) {
        synchronized (deviceLock(deviceUDID)) {
            return reserve(deviceUDID, platform, requestedCapabilities, stfToken, clientAddress, sessionUUID);
        }
    }

    private static STFDevice reserve(String deviceUDID, Platform platform, Map<String, Object> requestedCapabilities, String stfToken,
            String clientAddress, String sessionUUID) {
        LOGGER.fine(() -> String.format("[%s][%s] Reserving the device in STF.", deviceUDID, sessionUUID));

        int stfTimeout = stfTimeoutSeconds(requestedCapabilities, DEFAULT_STF_TIMEOUT);

        HttpClient.Response<DeviceResponse> deviceResponse = getDevice(deviceUDID, stfToken);
        if (deviceResponse.getStatus() == 401) {
            LOGGER.warning(() -> String.format("[%s][%s] STF did not accept the token (HTTP 401), the device is not reserved. URL: '%s', token: '%s'.",
                    deviceUDID, sessionUUID, STF_URL, maskToken(stfToken)));
            return null;
        }
        STFDevice stfDevice = deviceResponse.getObject() == null ? null : deviceResponse.getObject().getDevice();
        if (deviceResponse.getStatus() != 200 || stfDevice == null) {
            // STF answers 500 instead of 404 for an unknown serial
            LOGGER.warning(() -> String.format("[%s][%s] Could not get the device from STF (HTTP %s), it is not reserved.",
                    deviceUDID, sessionUUID, deviceResponse.getStatus()));
            return null;
        }
        LOGGER.fine(() -> String.format("[%s][%s] STF device: %s", deviceUDID, sessionUUID, stfDevice));

        if (stfDevice.getStatus() == null) {
            IgnoredDevices.ignore(deviceUDID, INVALID_STF_RESPONSE_TIMEOUT, "STF device status is unknown");
            LOGGER.warning(() -> String.format("[%s][%s] STF returned no status of the device, it is ignored for %s seconds.", deviceUDID, sessionUUID,
                    INVALID_STF_RESPONSE_TIMEOUT.toSeconds()));
            return null;
        }

        if (stfDevice.getStatus().intValue() == 2) {
            IgnoredDevices.ignore(deviceUDID, UNAUTHORIZED_TIMEOUT, "device is unauthorized in STF");
            LOGGER.warning(() -> String.format("[%s][%s] Device is unauthorized in STF, it is ignored for %s seconds.", deviceUDID,
                    sessionUUID, UNAUTHORIZED_TIMEOUT.toSeconds()));
            return null;
        }

        if (stfDevice.getStatus() == 7) {
            IgnoredDevices.ignore(deviceUDID, UNHEALTHY_TIMEOUT, "device is unhealthy in STF");
            LOGGER.warning(() -> String.format("[%s][%s] Device is unhealthy in STF, it is ignored for %s seconds.", deviceUDID,
                    sessionUUID, UNHEALTHY_TIMEOUT.toSeconds()));
            return null;
        }

        boolean available = Boolean.TRUE.equals(stfDevice.getPresent()) && Boolean.TRUE.equals(stfDevice.getReady());
        // only for an available device: STF keeps the last battery of a disconnected one
        if (available && Boolean.TRUE.equals(stfDevice.getLowBattery())) {
            String battery = batteryDescription(stfDevice.getBattery());
            IgnoredDevices.ignore(deviceUDID, UNHEALTHY_TIMEOUT, "low battery: " + battery);
            LOGGER.warning(() -> String.format("[%s][%s] STF reports a low battery of the device: %s, it is ignored for %s seconds.",
                    deviceUDID, sessionUUID, battery, UNHEALTHY_TIMEOUT.toSeconds()));
            return null;
        }
        // true when the device was reserved by this call, so it must be returned if a later step fails
        boolean reservedNow = false;
        if (stfDevice.getOwner() != null) {
            String owner = stfDevice.getOwner().getName();
            Optional<String> user = userName(stfToken);
            if (user.isEmpty()) {
                LOGGER.warning(() -> String.format("[%s][%s] Could not get the STF user of the token '%s', the device is not reserved.",
                        deviceUDID, sessionUUID, maskToken(stfToken)));
                return null;
            }
            if (!StringUtils.equals(owner, user.get())) {
                IgnoredDevices.ignore(deviceUDID, STF_DEVICE_MANUALLY_RESERVED_TIMEOUT, "device is reserved in STF by " + owner);
                LOGGER.warning(() -> String.format("[%s][%s] Device is reserved in STF by %s, it is ignored for %s seconds.",
                        deviceUDID, sessionUUID, owner, STF_DEVICE_MANUALLY_RESERVED_TIMEOUT.toSeconds()));
                return null;
            }
            if (!available) {
                return notReady(deviceUDID, sessionUUID);
            }
            stfDevice.setReservedBefore(true);
            LOGGER.info(() -> String.format("[%s][%s] Device is already reserved in STF by the user %s of the session, the reservation is reused.",
                    deviceUDID, sessionUUID, owner));
        } else if (available) {
            Map<String, Object> entity = new HashMap<>();
            entity.put("serial", deviceUDID);
            entity.put("timeout", TimeUnit.SECONDS.toMillis(stfTimeout));
            HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_PATH, STF_URL)
                    .withAuthorization(buildAuthToken(stfToken))
                    .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                    .post(Void.class, entity);
            if (response.getStatus() != 200) {
                LOGGER.warning(() -> String.format("[%s][%s] STF did not reserve the device (HTTP %s), it is ignored for %s seconds.",
                        deviceUDID, sessionUUID, response.getStatus(), INVALID_STF_RESPONSE_TIMEOUT.toSeconds()));
                IgnoredDevices.ignore(deviceUDID, INVALID_STF_RESPONSE_TIMEOUT, "STF did not reserve the device");
                if (response.getStatus() == 0 || response.getStatus() == DEVICE_NOT_RESPONDING) {
                    markUnhealthy(deviceUDID, sessionUUID);
                    // the device may still join the group after the answer: it must not stay reserved by the grid
                    returnLateReservation(deviceUDID, stfToken, sessionUUID);
                }
                return null;
            }
            reservedNow = true;
        } else {
            return notReady(deviceUDID, sessionUUID);
        }

        if (Platform.ANDROID.equals(platform)) {
            LOGGER.fine(() -> String.format("[%s][%s] Starting remoteConnect of the device.", deviceUDID, sessionUUID));

            HttpClient.Response<RemoteConnectUserDevice> remoteConnect = HttpClient.uri(Path.STF_USER_DEVICES_REMOTE_CONNECT_PATH,
                            STF_URL, deviceUDID)
                    .withAuthorization(buildAuthToken(stfToken))
                    .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                    .post(RemoteConnectUserDevice.class, clientAddress == null ? null : Map.of("addresses", List.of(clientAddress)));

            if (remoteConnect.getStatus() != 200) {
                LOGGER.warning(
                        () -> String.format("[%s][%s] STF could not start remoteConnect (HTTP %s), the device is not reserved. Response: %s",
                                deviceUDID, sessionUUID, remoteConnect.getStatus(), remoteConnect.getObject()));
                if (reservedNow) {
                    returnDevice(deviceUDID, stfToken, false, sessionUUID);
                }
                return null;
            }
            // the remote ADB URL appears only after the reservation, remoteConnect returns it
            if (remoteConnect.getObject() != null && StringUtils.isNotBlank(remoteConnect.getObject().getRemoteConnectUrl())) {
                stfDevice.setRemoteConnectUrl(remoteConnect.getObject().getRemoteConnectUrl());
            }

            boolean enableAdb = CapabilityUtils.getZebrunnerCapability(requestedCapabilities, "enableAdb")
                    .map(String::valueOf)
                    .map(Boolean::parseBoolean)
                    .orElse(false);
            if (enableAdb && StringUtils.isBlank(String.valueOf(Optional.ofNullable(stfDevice.getRemoteConnectUrl()).orElse("")))) {
                LOGGER.warning(() -> String.format("[%s][%s] 'enableAdb' is requested, but STF has no remote ADB URL of the device, it is not reserved.",
                        deviceUDID, sessionUUID));
                if (reservedNow) {
                    returnDevice(deviceUDID, stfToken, true, sessionUUID);
                }
                return null;
            }
        }
        LOGGER.info(
                () -> String.format("[%s][%s] Device is reserved in STF%s.", deviceUDID, sessionUUID,
                        stfDevice.getRemoteConnectUrl() == null ? "" : ", remote ADB: " + stfDevice.getRemoteConnectUrl()));
        return stfDevice;
    }

    /**
     * @return the charge of the battery in percent, null when STF does not know it (e.g. Apple TV); STF sends Android
     * level of the given scale, iOS level in percent with scale 100
     */
    static Integer batteryPercent(Battery battery) {
        if (battery == null || battery.getLevel() == null) {
            return null;
        }
        double scale = battery.getScale() == null || battery.getScale() <= 0 ? 100 : battery.getScale();
        return (int) Math.round(battery.getLevel() * 100 / scale);
    }

    /**
     * @return the charge and the status of the battery for the log, e.g. "12% (discharging)", "unknown (unknown)"
     */
    static String batteryDescription(Battery battery) {
        Integer percent = batteryPercent(battery);
        String status = battery == null ? null : battery.getStatus();
        return String.format("%s (%s)", percent == null ? "unknown" : percent + "%", StringUtils.defaultIfBlank(status, "unknown"));
    }

    /**
     * @return the low battery check of the configuration, for the log
     */
    public static String lowBatteryCheck() {
        if (!IS_STF_ENABLED) {
            return "off";
        }
        return String.format("by the lowBattery flag of STF, the device is ignored for %ss", UNHEALTHY_TIMEOUT.toSeconds());
    }

    /**
     * @return the warning about the variables of the removed low battery threshold of the hub that are still set, empty when
     *         none is set
     */
    static Optional<String> removedLowBatteryVariablesWarning(Function<String, String> environment) {
        List<String> set = REMOVED_LOW_BATTERY_VARIABLES.stream()
                .filter(name -> StringUtils.isNotBlank(environment.apply(name)))
                .collect(Collectors.toList());
        if (set.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(String.format("[CONFIGURATION] %s %s ignored: the low battery of a device is decided by STF now, its threshold "
                        + "is configured in STF (STF_PROCESSOR_LOW_BATTERY_THRESHOLD and STF_PROCESSOR_LOW_BATTERY_RELEASE of the STF processor).",
                String.join(" and ", set), set.size() == 1 ? "is" : "are"));
    }

    /**
     * Logs a warning when a variable of the removed low battery threshold of the hub is still set.
     */
    public static void warnRemovedLowBatteryVariables() {
        removedLowBatteryVariablesWarning(System::getenv).ifPresent(LOGGER::warning);
    }

    private static STFDevice notReady(String deviceUDID, String sessionUUID) {
        IgnoredDevices.ignore(deviceUDID, UNHEALTHY_TIMEOUT, "device is not present or not ready in STF");
        LOGGER.warning(() -> String.format("[%s][%s] Device is not present or not ready in STF, it is ignored for %s seconds.",
                deviceUDID, sessionUUID, UNHEALTHY_TIMEOUT.toSeconds()));
        return null;
    }

    private static HttpClient.Response<DeviceResponse> getDevice(String udid, String stfToken) {
        return HttpClient.uri(Path.STF_DEVICES_ITEM_PATH, STF_URL, udid)
                .withAuthorization(buildAuthToken(stfToken))
                .get(DeviceResponse.class);
    }

    /**
     * Name of the STF user of the token; cached because it is needed for every device that already has an owner.
     */
    private static Optional<String> userName(String stfToken) {
        CachedUser cached = USERS.get(stfToken);
        if (cached != null && Instant.now().isBefore(cached.until)) {
            return Optional.of(cached.name);
        }
        HttpClient.Response<User> user = HttpClient.uri(Path.STF_USER_PATH, STF_URL)
                .withAuthorization(buildAuthToken(stfToken))
                .get(User.class);
        if (user.getStatus() != 200 || user.getObject() == null || user.getObject().getUser() == null) {
            return Optional.empty();
        }
        String name = user.getObject().getUser().getName();
        USERS.put(stfToken, new CachedUser(name, Instant.now().plus(USER_CACHE_TIME)));
        return Optional.of(name);
    }

    private static final class CachedUser {
        private final String name;
        private final Instant until;

        CachedUser(String name, Instant until) {
            this.name = name;
            this.until = until;
        }
    }

    /**
     * Reservation and return of the same device must not interleave; different devices are handled in parallel.
     */
    private static Object deviceLock(String udid) {
        return DEVICE_LOCKS.computeIfAbsent(udid, key -> new Object());
    }

    /**
     * Runs the action under the lock of the device that its reservation and its return in STF take.
     */
    public static <T> T withDeviceLock(String udid, Supplier<T> action) {
        synchronized (deviceLock(udid)) {
            return action.get();
        }
    }

    /**
     * Forgets the cached STF users, for tests.
     */
    public static void clearCache() {
        USERS.clear();
    }

    public static void disconnectSTFDevice(String udid, Platform platform, boolean isReservedManually, String sessionUUID) {
        disconnectSTFDevice(udid, platform, isReservedManually, DEFAULT_STF_TOKEN, sessionUUID);
    }

    /**
     * @param stfToken token the device was reserved with
     */
    public static void disconnectSTFDevice(String udid, Platform platform, boolean isReservedManually, String stfToken,
            String sessionUUID) {
        synchronized (deviceLock(udid)) {
            disconnect(udid, platform, isReservedManually, stfToken, sessionUUID);
        }
    }

    private static void disconnect(String udid, Platform platform, boolean isReservedManually, String stfToken, String sessionUUID) {
        // it seems like return and remote disconnect guarantee that device becomes free asap
        if (Platform.ANDROID.equals(platform)) {
            LOGGER.fine(() -> String.format("[%s][%s] Stopping remoteConnect of the device.", udid, sessionUUID));
            HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_REMOTE_CONNECT_PATH, STF_URL, udid)
                    .withAuthorization(buildAuthToken(stfToken))
                    .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                    .delete(Void.class);
            if (response.getStatus() != 200) {
                LOGGER.warning(() -> String.format("[%s][%s] Could not stop remoteConnect of the device (HTTP %s).", udid, sessionUUID, response.getStatus()));
            }
        }

        if (isReservedManually) {
            LOGGER.info(() -> String.format("[%s][%s] Device stays reserved in STF for the user of the session (a personal STF token, "
                    + "or the user reserved it before the session).", udid, sessionUUID));
            return;
        }
        LOGGER.fine(() -> String.format("[%s][%s] Returning the device to STF.", udid, sessionUUID));

        HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_BY_ID_PATH, STF_URL, udid)
                .withAuthorization(buildAuthToken(stfToken))
                .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                .delete(Void.class);
        if (response.getStatus() != 200) {
            LOGGER.warning(() -> String.format("[%s][%s] Could not return the device to STF (HTTP %s).", udid, sessionUUID, response.getStatus()));
        } else {
            LOGGER.info(() -> String.format("[%s][%s] Device is returned to STF.", udid, sessionUUID));
        }

    }

    /**
     * Marks the device as unhealthy in STF when it does not answer the reservation request.
     * It is an admin operation of the STF API, so it works only when STF_TOKEN belongs to an STF admin.
     */
    private static void markUnhealthy(String udid, String sessionUUID) {
        LOGGER.warning(() -> String.format("[%s][%s] STF did not respond to the reservation, device will be marked as unhealthy.", udid, sessionUUID));
        HttpClient.Response response = HttpClient.uri(Path.STF_DEVICES_ITEM_PATH, STF_URL, udid)
                .withAuthorization(buildAuthToken(DEFAULT_STF_TOKEN))
                .put(Void.class, Map.of("device", Map.of("status", "unhealthy")));
        if (response.getStatus() == 403) {
            LOGGER.warning(() -> String.format("[%s][%s] Could not mark device as unhealthy: the STF_TOKEN user is not an STF admin.", udid, sessionUUID));
        } else if (response.getStatus() != 200) {
            LOGGER.warning(() -> String.format("[%s][%s] Could not mark device as unhealthy. Status: %s", udid, sessionUUID, response.getStatus()));
        }
    }

    /**
     * Releases a device in STF with the given token, for the termination of a session through the API.
     * STF releases a device only for its owner or an STF admin, so with a token of another user it answers 403:
     * the device is reserved by the grid user (STF_TOKEN) unless the session used a personal 'STF_TOKEN' capability.
     *
     * @return HTTP status of the release in STF, 0 if STF did not answer
     */
    public static int releaseDevice(String udid, Platform platform, String stfToken, String sessionUUID) {
        HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_BY_ID_PATH, STF_URL, udid)
                .withAuthorization(buildAuthToken(stfToken))
                .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                .delete(Void.class);
        if (response.getStatus() != 200) {
            LOGGER.warning(() -> String.format("[%s][%s] STF did not release the device with the given key (HTTP %s, key: %s).",
                    udid, sessionUUID, response.getStatus(), maskToken(stfToken)));
            return response.getStatus();
        }
        if (Platform.ANDROID.equals(platform)) {
            HttpClient.Response remoteConnect = HttpClient.uri(Path.STF_USER_DEVICES_REMOTE_CONNECT_PATH, STF_URL, udid)
                    .withAuthorization(buildAuthToken(stfToken))
                    .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                    .delete(Void.class);
            if (remoteConnect.getStatus() != 200) {
                // STF usually stops remoteConnect itself when the device is released
                LOGGER.fine(() -> String.format("[%s][%s] remoteConnect was not stopped after the release (HTTP %s).",
                        udid, sessionUUID, remoteConnect.getStatus()));
            }
        }
        LOGGER.info(() -> String.format("[%s][%s] Device is released in STF with the key %s.", udid, sessionUUID, maskToken(stfToken)));
        return response.getStatus();
    }

    /**
     * Returns a device reserved by {@link #reserveSTFDevice} when the reservation could not be completed.
     */
    private static void returnDevice(String udid, String stfToken, boolean remoteConnected, String sessionUUID) {
        LOGGER.warning(() -> String.format("[%s][%s] Reservation is not completed, the device is returned to STF.", udid, sessionUUID));
        if (remoteConnected) {
            HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_REMOTE_CONNECT_PATH, STF_URL, udid)
                    .withAuthorization(buildAuthToken(stfToken))
                    .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                    .delete(Void.class);
            if (response.getStatus() != 200) {
                LOGGER.warning(() -> String.format("[%s][%s] Could not stop remoteConnect of the device (HTTP %s).", udid, sessionUUID, response.getStatus()));
            }
        }
        HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_BY_ID_PATH, STF_URL, udid)
                .withAuthorization(buildAuthToken(stfToken))
                .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                .delete(Void.class);
        if (response.getStatus() != 200) {
            LOGGER.warning(() -> String.format("[%s][%s] Could not return the device to STF (HTTP %s).", udid, sessionUUID, response.getStatus()));
        }
    }

    /**
     * Returns a device whose reservation STF did not confirm in time, in case the device completes it later; STF answers
     * 403 or 404 when it did not.
     */
    private static void returnLateReservation(String udid, String stfToken, String sessionUUID) {
        HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_BY_ID_PATH, STF_URL, udid)
                .withAuthorization(buildAuthToken(stfToken))
                .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                .delete(Void.class);
        if (response.getStatus() == 200) {
            LOGGER.info(() -> String.format("[%s][%s] The late reservation of the device is returned to STF.", udid, sessionUUID));
        }
    }

    /**
     * Keeps the reservation of the device: it lasts its timeout from now. STF counts the timeout of a reservation from the
     * last message for the device, and a session sends none (POST /api/v1/user/devices/{serial}/keepalive of STF).
     *
     * @return HTTP status of STF: 200 kept, 403 the device is not reserved by the user of the token any more, 404 an unknown
     *         device or an STF without the route, 0 no answer
     */
    public static int keepDevice(String udid, String stfToken, String sessionUUID) {
        HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_KEEPALIVE_PATH, STF_URL, udid)
                .withAuthorization(buildAuthToken(stfToken))
                .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                .post(Void.class, null);
        LOGGER.fine(() -> String.format("[%s][%s] Keepalive of the reservation in STF: HTTP %s.", udid, sessionUUID, response.getStatus()));
        return response.getStatus();
    }

    /**
     * @return how often the reservation of a session is kept: a third of its timeout in STF, from 30 s to 5 minutes
     */
    public static Duration keepalivePeriod(Map<String, Object> requestedCapabilities) {
        long third = stfTimeoutSeconds(requestedCapabilities, DEFAULT_STF_TIMEOUT) / 3L;
        return Duration.ofSeconds(Math.max(30, Math.min(300, third)));
    }

    public static void disconnectAllDevices() {
        if (!STFClient.isSTFEnabled()) {
            return;
        }
        LOGGER.info("[STF] Returning the devices left reserved by the grid user (e.g. by a previous run of the hub).");
        HttpClient.Response<User> user = HttpClient.uri(Path.STF_USER_PATH, STF_URL)
                .withAuthorization(buildAuthToken(DEFAULT_STF_TOKEN))
                .get(User.class);

        if (user.getStatus() != 200) {
            LOGGER.warning(() ->
                    String.format("[STF] STF did not accept the token (HTTP %s), the devices left reserved are not returned. URL: '%s', token: '%s'.",
                            user.getStatus(), STF_URL, maskToken(DEFAULT_STF_TOKEN)));
            return;
        }

        HttpClient.Response<Devices> devices = HttpClient.uri(Path.STF_DEVICES_PATH, STF_URL)
                .withAuthorization(buildAuthToken(DEFAULT_STF_TOKEN))
                .get(Devices.class);

        if (devices.getStatus() != 200) {
            LOGGER.warning(() -> String.format("[STF] Could not get the devices from STF (HTTP %s), the devices left reserved are not returned.", devices.getStatus()));
            return;
        }

        // with the authentication of the users the reservations of the sessions are the ones of their users: they are not told from
        // the reservations of other clients of the API, so they expire in STF (and a session of their user returns them)
        devices.getObject()
                .getDevices()
                .stream()
                .filter(d -> d.getOwner() != null)
                .filter(d -> StringUtils.equals(d.getOwner().getName(), user.getObject().getUser().getName()))
                .map(STFDevice::getSerial)
                .filter(StringUtils::isNotBlank)
                .collect(Collectors.toList())
                .forEach(udid -> {
                    HttpClient.Response response = HttpClient.uri(Path.STF_USER_DEVICES_BY_ID_PATH, STF_URL, udid)
                            .withAuthorization(buildAuthToken(DEFAULT_STF_TOKEN))
                            .withSocketTimeout(DEVICE_OPERATION_TIMEOUT)
                            .delete(Void.class);
                    if (response.getStatus() != 200) {
                        LOGGER.warning(() -> String.format("[STF] Could not return the device '%s' to STF (HTTP %s).", udid, response.getStatus()));
                    } else {
                        LOGGER.info(() -> String.format("[STF] Device '%s' left reserved by the grid user is returned to STF.", udid));
                    }
                });
    }

    /**
     * @return STF_TIMEOUT of the env if it is a positive number of seconds, otherwise null (1 hour) with an error in the log
     */
    private static String validStfTimeout(String value) {
        if (StringUtils.isBlank(value) || parseSeconds(value).isPresent()) {
            return value;
        }
        LOGGER.severe(() -> String.format("[CONFIGURATION] STF_TIMEOUT '%s' is not a positive number of seconds, %s seconds are used.",
                value, FALLBACK_STF_TIMEOUT));
        return null;
    }

    /**
     * STF reservation timeout in seconds: 'STF_TIMEOUT' capability, then STF_TIMEOUT env var, then 1 hour. A value that is
     * not a positive whole number of seconds (e.g. "1h", 3600.5) is skipped with a warning: it must not fail the session.
     */
    static int stfTimeoutSeconds(Map<String, Object> requestedCapabilities, String defaultTimeout) {
        Object requested = CapabilityUtils.getZebrunnerCapability(requestedCapabilities, "STF_TIMEOUT").orElse(null);
        Optional<Integer> seconds = parseSeconds(requested);
        if (requested != null && seconds.isEmpty()) {
            LOGGER.warning(() -> String.format("The capability 'zebrunner:STF_TIMEOUT' %s is not a positive number of seconds, "
                    + "the default reservation timeout is used.", requested));
        }
        return seconds.or(() -> parseSeconds(StringUtils.trimToNull(defaultTimeout))).orElse(FALLBACK_STF_TIMEOUT);
    }

    /**
     * @return the positive whole number of seconds of a number (3600, 3600.0) or a text ("3600"), empty otherwise
     */
    static Optional<Integer> parseSeconds(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        try {
            BigDecimal number = new BigDecimal(String.valueOf(value).trim());
            if (number.signum() <= 0 || number.stripTrailingZeros().scale() > 0 || number.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
                return Optional.empty();
            }
            return Optional.of(number.intValueExact());
        } catch (NumberFormatException | ArithmeticException e) {
            return Optional.empty();
        }
    }

    /**
     * Keeps only the last 4 characters of a token, so it can be told apart in logs without being leaked.
     */
    static String maskToken(String token) {
        if (token == null) {
            return null;
        }
        return token.length() <= 8 ? "****" : "****" + token.substring(token.length() - 4);
    }

    private static String buildAuthToken(String authToken) {
        return "Bearer " + authToken;
    }

    public static String getStfUrl() {
        return STF_URL;
    }

    public static boolean isSTFEnabled() {
        return IS_STF_ENABLED;
    }

    /**
     * STF binds a device to the enrolled node whose device container proved the registration of the device with the node
     * token (the 'node' of the device), so a node may register only the devices STF has bound to it.
     *
     * @return why the node may not register the device, empty when the device is bound to the node in STF
     */
    public static Optional<String> checkDeviceOfNode(String udid, String nodeLabel) {
        if (!isSTFEnabled()) {
            return Optional.empty();
        }
        HttpClient.Response<DeviceResponse> response = getDevice(udid, DEFAULT_STF_TOKEN);
        STFDevice device = response.getObject() == null ? null : response.getObject().getDevice();
        // STF answers 500 instead of 404 for an unknown serial
        if (response.getStatus() != 200 || device == null || !StringUtils.equals(device.getSerial(), udid)) {
            return Optional.of(String.format("Could not find device with udid '%s' in STF (HTTP %s)", udid, response.getStatus()));
        }
        if (StringUtils.isBlank(device.getNode())) {
            return Optional.of(String.format("Device with udid '%s' is not bound to a node in STF yet", udid));
        }
        if (!StringUtils.equals(device.getNode(), nodeLabel)) {
            LOGGER.fine(() -> String.format("[NODE REGISTRATION] Device '%s' is bound to node '%s' in STF, node '%s' registers it.",
                    udid, device.getNode(), nodeLabel));
            return Optional.of(String.format("Device with udid '%s' is bound to another node in STF, not to '%s'", udid, nodeLabel));
        }
        return Optional.empty();
    }
}
