/*
 * Copyright 2015 - 2026 Anton Tananaev (anton@traccar.org)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.session;

import io.netty.channel.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.Protocol;
import org.traccar.broadcast.BroadcastInterface;
import org.traccar.broadcast.BroadcastService;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.database.DeviceLookupService;
import org.traccar.database.NotificationManager;
import org.traccar.game.GameMirrorDevices;
import org.traccar.game.GameTrackerKeys;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Drawing;
import org.traccar.model.Event;
import org.traccar.model.Geofence;
import org.traccar.model.Group;
import org.traccar.model.LogRecord;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Singleton
public class ConnectionManager implements BroadcastInterface {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConnectionManager.class);

    private final long deviceTimeout;
    private final boolean showUnknownDevices;
    private final boolean statusEventsEnabled;

    private record UnknownEntry(String uniqueId, long timestamp, boolean secret) {}

    private final Map<Long, DeviceSession> sessionsByDeviceId = new ConcurrentHashMap<>();
    private final Map<ConnectionKey, Map<String, DeviceSession>> sessionsByEndpoint = new ConcurrentHashMap<>();
    private final Map<ConnectionKey, UnknownEntry> unknownByEndpoint = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastSeenByDeviceId = new ConcurrentHashMap<>();

    private final Config config;
    private final CacheManager cacheManager;
    private final Storage storage;
    private final NotificationManager notificationManager;
    private final BroadcastService broadcastService;
    private final DeviceLookupService deviceLookupService;
    private final GameMirrorDevices mirrors;

    private final Map<Long, Set<UpdateListener>> listeners = new HashMap<>();
    private final List<Consumer<Position>> positionObservers = new CopyOnWriteArrayList<>();
    private final Map<Long, Set<Long>> userDevices = new HashMap<>();
    private final Map<Long, Set<Long>> deviceUsers = new HashMap<>();
    /**
     * The connected accounts that are administrators: read when an account's first socket registers and again when
     * the account changes, so game pushes read no storage while they hold this monitor.
     */
    private final Set<Long> administrators = new HashSet<>();

    @Inject
    public ConnectionManager(
            Config config, CacheManager cacheManager, Storage storage,
            NotificationManager notificationManager, BroadcastService broadcastService,
            DeviceLookupService deviceLookupService, GameMirrorDevices mirrors) {
        this.config = config;
        this.cacheManager = cacheManager;
        this.storage = storage;
        this.notificationManager = notificationManager;
        this.broadcastService = broadcastService;
        this.deviceLookupService = deviceLookupService;
        this.mirrors = mirrors;
        deviceTimeout = config.getLong(Keys.STATUS_TIMEOUT);
        showUnknownDevices = config.getBoolean(Keys.WEB_SHOW_UNKNOWN_DEVICES);
        statusEventsEnabled = config.getBoolean(Keys.EVENT_STATUS_ENABLE);
        broadcastService.registerListener(this);
    }

    public void sweepIdleSessions() {
        long cutoff = System.currentTimeMillis() - deviceTimeout * 1000;
        for (var entry : lastSeenByDeviceId.entrySet()) {
            if (entry.getValue() < cutoff) {
                deviceUnknown(entry.getKey());
            }
        }
        unknownByEndpoint.values().removeIf(entry -> entry.timestamp() < cutoff);
    }

    public DeviceSession getDeviceSession(long deviceId) {
        return sessionsByDeviceId.get(deviceId);
    }

    /**
     * The session of an uploading device. Every tracker protocol passes here for every message, so this refuses the
     * devices of the game: only the game writes the positions of mirrors, and members' trackers take only uploads with
     * a key ({@link #getTrackerSession}). The answer is the one for an unknown device.
     */
    public DeviceSession getDeviceSession(
            Protocol protocol, Channel channel, SocketAddress remoteAddress,
            String... uniqueIds) throws Exception {

        ConnectionKey connectionKey = new ConnectionKey(channel, remoteAddress);
        Map<String, DeviceSession> endpointSessions = sessionsByEndpoint.get(connectionKey);

        uniqueIds = Arrays.stream(uniqueIds).filter(Objects::nonNull).toArray(String[]::new);
        if (Arrays.stream(uniqueIds).anyMatch(GameTrackerKeys::isKey)) {
            // A protocol that resolves no game keys: a secret must not become a device, a log entry or a throttled ID.
            return null;
        }
        if (uniqueIds.length > 0) {
            if (endpointSessions != null) {
                for (String uniqueId : uniqueIds) {
                    DeviceSession deviceSession = endpointSessions.get(uniqueId);
                    if (deviceSession != null) {
                        if (mirrors.secret(deviceSession.getDeviceId())) {
                            refuse(deviceSession.getDeviceId(), connectionKey, uniqueId);
                            return null;
                        }
                        deviceSession.setLastUpdate(System.currentTimeMillis());
                        return deviceSession;
                    }
                }
            }
        } else {
            if (endpointSessions != null) {
                DeviceSession deviceSession = endpointSessions.values().stream().findAny().orElse(null);
                if (deviceSession != null) {
                    if (mirrors.contains(deviceSession.getDeviceId())) {
                        refuse(deviceSession.getDeviceId(), connectionKey, deviceSession.getUniqueId());
                        return null;
                    }
                    if (mirrors.secret(deviceSession.getDeviceId())) {
                        // Only an upload with a key marks a member's tracker online, not another one it carried.
                        return null;
                    }
                    deviceSession.setLastUpdate(System.currentTimeMillis());
                }
                return deviceSession;
            }
            return null;
        }

        Device device = deviceLookupService.lookup(uniqueIds);

        if (device != null && mirrors.secret(device.getId())) {
            refuse(device.getId(), connectionKey, device.getUniqueId());
            return null;
        }

        String firstUniqueId = uniqueIds[0];
        if (device == null && config.getBoolean(Keys.DATABASE_REGISTER_UNKNOWN)) {
            if (firstUniqueId.matches(config.getString(Keys.DATABASE_REGISTER_UNKNOWN_REGEX))) {
                device = addUnknownDevice(firstUniqueId);
            }
        }

        if (device != null) {
            return addDeviceSession(protocol, channel, remoteAddress, connectionKey, device);
        } else {
            unknownByEndpoint.put(connectionKey, new UnknownEntry(firstUniqueId, System.currentTimeMillis(), false));
            LOGGER.warn("Unknown device - " + String.join(" ", uniqueIds)
                    + " (" + ((InetSocketAddress) remoteAddress).getHostString() + ")");
            return null;
        }
    }

    private DeviceSession addDeviceSession(
            Protocol protocol, Channel channel, SocketAddress remoteAddress,
            ConnectionKey connectionKey, Device device) throws Exception {

        unknownByEndpoint.remove(connectionKey);
        device.checkDisabled();

        DeviceSession oldSession = sessionsByDeviceId.remove(device.getId());
        if (oldSession != null) {
            Map<String, DeviceSession> oldEndpointSessions = sessionsByEndpoint.get(oldSession.getConnectionKey());
            if (oldEndpointSessions != null && oldEndpointSessions.size() > 1) {
                oldEndpointSessions.remove(device.getUniqueId());
            } else {
                sessionsByEndpoint.remove(oldSession.getConnectionKey());
            }
        }

        DeviceSession deviceSession = new DeviceSession(
                device.getId(), device.getUniqueId(), device.getModel(), protocol, channel, remoteAddress);
        sessionsByEndpoint
                .computeIfAbsent(connectionKey, k -> new ConcurrentHashMap<>())
                .put(device.getUniqueId(), deviceSession);
        sessionsByDeviceId.put(device.getId(), deviceSession);

        cacheManager.addDevice(device.getId(), connectionKey);
        if (oldSession != null) {
            cacheManager.removeDevice(device.getId(), oldSession.getConnectionKey());
        }

        return deviceSession;
    }

    /** The session of a member's tracker for an upload whose key counts; null when the tracker cannot be read. */
    public DeviceSession getTrackerSession(
            Protocol protocol, Channel channel, SocketAddress remoteAddress,
            GameTrackerKeys.Tracker tracker) throws Exception {

        ConnectionKey connectionKey = new ConnectionKey(channel, remoteAddress);
        DeviceSession deviceSession = sessionsByEndpoint.getOrDefault(connectionKey, Map.of()).get(tracker.uniqueId());
        if (deviceSession != null) {
            deviceSession.setLastUpdate(System.currentTimeMillis());
            return deviceSession;
        }
        Device device = deviceLookupService.lookup(new String[] {tracker.uniqueId()});
        return device == null ? null : addDeviceSession(protocol, channel, remoteAddress, connectionKey, device);
    }

    /**
     * Refuses an upload with the ID of a mirror or of a member's tracker, without touching the device's status or last
     * update. A session from before the device became a mirror is forgotten; its last-seen time stays, so an online
     * status still expires. The session of a tracker belongs to an upload with a key and goes on.
     */
    private void refuse(long deviceId, ConnectionKey connectionKey, String uniqueId) throws StorageException {
        DeviceSession deviceSession = mirrors.contains(deviceId) ? sessionsByDeviceId.remove(deviceId) : null;
        if (deviceSession != null) {
            removeEndpointSession(deviceSession);
        }
        unknownByEndpoint.put(connectionKey, new UnknownEntry(uniqueId, System.currentTimeMillis(), true));
        LOGGER.warn("Refused upload with the ID of game device {}", deviceId);
    }

    private Device addUnknownDevice(String uniqueId) {
        Device device = new Device();
        device.setName(uniqueId);
        device.setUniqueId(uniqueId);
        device.setCategory(config.getString(Keys.DATABASE_REGISTER_UNKNOWN_DEFAULT_CATEGORY));

        long defaultGroupId = config.getLong(Keys.DATABASE_REGISTER_UNKNOWN_DEFAULT_GROUP_ID);
        if (defaultGroupId != 0) {
            device.setGroupId(defaultGroupId);
        }

        try {
            device.setId(storage.addObject(device, new Request(new Columns.Exclude("id"))));
            LOGGER.info("Automatically registered " + uniqueId);
            return device;
        } catch (StorageException e) {
            LOGGER.warn("Automatic registration failed", e);
            return null;
        }
    }

    public void deviceDisconnected(Channel channel, boolean supportsOffline) {
        SocketAddress remoteAddress = channel.remoteAddress();
        if (remoteAddress != null) {
            ConnectionKey connectionKey = new ConnectionKey(channel, remoteAddress);
            Map<String, DeviceSession> endpointSessions = sessionsByEndpoint.remove(connectionKey);
            if (endpointSessions != null) {
                for (DeviceSession deviceSession : endpointSessions.values()) {
                    boolean removed = sessionsByDeviceId.remove(deviceSession.getDeviceId(), deviceSession);
                    if (supportsOffline && removed) {
                        updateDevice(deviceSession.getDeviceId(), Device.STATUS_OFFLINE, null);
                    }
                    cacheManager.removeDevice(deviceSession.getDeviceId(), connectionKey);
                }
            }
            unknownByEndpoint.remove(connectionKey);
        }
    }

    public void deviceUnknown(long deviceId) {
        updateDevice(deviceId, Device.STATUS_UNKNOWN, null);
        removeDeviceSession(deviceId);
    }

    private void removeDeviceSession(long deviceId) {
        lastSeenByDeviceId.remove(deviceId);
        DeviceSession deviceSession = sessionsByDeviceId.remove(deviceId);
        if (deviceSession != null) {
            removeEndpointSession(deviceSession);
        }
    }

    private void removeEndpointSession(DeviceSession deviceSession) {
        ConnectionKey connectionKey = deviceSession.getConnectionKey();
        cacheManager.removeDevice(deviceSession.getDeviceId(), connectionKey);
        sessionsByEndpoint.computeIfPresent(connectionKey, (e, sessions) -> {
            sessions.remove(deviceSession.getUniqueId());
            return sessions.isEmpty() ? null : sessions;
        });
    }

    public void updateDevice(long deviceId, String status, Date time) {
        Device device = cacheManager.getObject(Device.class, deviceId);
        if (device == null) {
            try {
                device = storage.getObject(Device.class, new Request(
                        new Columns.All(), new Condition.Equals("id", deviceId)));
            } catch (StorageException e) {
                LOGGER.warn("Failed to get device", e);
            }
            if (device == null) {
                return;
            }
        }

        String oldStatus = device.getStatus();
        device.setStatus(status);

        if (Device.STATUS_ONLINE.equals(status)) {
            lastSeenByDeviceId.put(deviceId, System.currentTimeMillis());
        } else {
            lastSeenByDeviceId.remove(deviceId);
        }

        if (!status.equals(oldStatus) && statusEventsEnabled) {
            String eventType = switch (status) {
                case Device.STATUS_ONLINE -> Event.TYPE_DEVICE_ONLINE;
                case Device.STATUS_UNKNOWN -> Event.TYPE_DEVICE_UNKNOWN;
                default -> Event.TYPE_DEVICE_OFFLINE;
            };
            notificationManager.updateEvents(Collections.singletonMap(new Event(eventType, deviceId), null));
        }

        if (time != null) {
            device.setLastUpdate(time);
        }

        try {
            storage.updateObject(device, new Request(
                    new Columns.Include("status", "lastUpdate"),
                    new Condition.Equals("id", deviceId)));
        } catch (StorageException e) {
            LOGGER.warn("Update device status error", e);
        }

        updateDevice(true, device);
    }

    public synchronized void sendKeepalive() {
        for (Set<UpdateListener> userListeners : listeners.values()) {
            for (UpdateListener listener : userListeners) {
                listener.onKeepalive();
            }
        }
    }

    @Override
    public synchronized void updateDevice(boolean local, Device device) {
        if (local) {
            broadcastService.updateDevice(true, device);
        } else if (Device.STATUS_ONLINE.equals(device.getStatus())) {
            removeDeviceSession(device.getId());
        }
        Device memberView = null;
        for (long userId : deviceUsers.getOrDefault(device.getId(), Collections.emptySet())) {
            if (!canReadDevice(userId, device.getId())) {
                continue;
            }
            Set<UpdateListener> userListeners = listeners.get(userId);
            if (userListeners != null) {
                Device view = device;
                if (!administrators.contains(userId)) {
                    if (memberView == null) {
                        memberView = mirrors.memberView(device);
                    }
                    view = memberView;
                }
                for (UpdateListener listener : userListeners) {
                    listener.onUpdateDevice(view);
                }
            }
        }
    }

    /**
     * Observes every processed position, before it reaches the WebSocket listeners: the game ping engine completes
     * its fresh-fix waits with it. Observers must return quickly and never throw.
     */
    public void addPositionObserver(Consumer<Position> observer) {
        positionObservers.add(observer);
    }

    @Override
    public synchronized void updatePosition(boolean local, Position position) {
        if (local) {
            broadcastService.updatePosition(true, position);
        }
        for (Consumer<Position> observer : positionObservers) {
            try {
                observer.accept(position);
            } catch (RuntimeException error) {
                LOGGER.warn("Position observer failed", error);
            }
        }
        for (long userId : deviceUsers.getOrDefault(position.getDeviceId(), Collections.emptySet())) {
            if (!canReadDevice(userId, position.getDeviceId())) {
                continue;
            }
            Set<UpdateListener> userListeners = listeners.get(userId);
            if (userListeners != null) {
                for (UpdateListener listener : userListeners) {
                    listener.onUpdatePosition(position);
                }
            }
        }
    }

    @Override
    public synchronized void updateEvent(boolean local, long userId, Event event) {
        if (local) {
            broadcastService.updateEvent(true, userId, event);
        }
        if (event.getDeviceId() > 0 && !canReadDevice(userId, event.getDeviceId())) {
            return;
        }
        Set<UpdateListener> userListeners = listeners.get(userId);
        if (userListeners != null) {
            for (UpdateListener listener : userListeners) {
                listener.onUpdateEvent(event);
            }
        }
    }

    private void updateGeofences() {
        listeners.values().stream()
                .flatMap(Set::stream)
                .forEach(UpdateListener::onUpdateGeofences);
    }

    private void updateDrawings() {
        listeners.values().stream()
                .flatMap(Set::stream)
                .forEach(UpdateListener::onUpdateDrawings);
    }

    private void updateUser(long userId) {
        listeners.getOrDefault(userId, Set.of()).forEach(UpdateListener::onUpdateUser);
    }

    private void refreshAdministrator(long userId) {
        boolean administrator;
        try {
            User user = storage.getObject(User.class, new Request(
                    new Columns.Include("administrator"), new Condition.Equals("id", userId)));
            administrator = user != null && user.getAdministrator();
        } catch (StorageException error) {
            LOGGER.warn("Administrator flag refresh failed", error);
            administrator = false;
        }
        if (administrator) {
            administrators.add(userId);
        } else {
            administrators.remove(userId);
        }
    }

    private boolean canReadDevice(long userId, long deviceId) {
        try {
            return storage.getObject(Device.class, new Request(new Columns.Include("id"),
                    new Condition.And(new Condition.Equals("id", deviceId),
                            new Condition.Permission(User.class, userId, Device.class)))) != null;
        } catch (StorageException error) {
            LOGGER.warn("Device access refresh failed", error);
            return false;
        }
    }

    private void refreshDeviceAccess(long userId) throws StorageException {
        if (refreshDeviceSets(userId)) {
            listeners.getOrDefault(userId, Set.of()).forEach(UpdateListener::onUpdateDeviceAccess);
        }
    }

    /** Re-reads the devices a connected account may see; true when they changed. */
    private boolean refreshDeviceSets(long userId) throws StorageException {
        if (!listeners.containsKey(userId)) {
            return false;
        }
        Set<Long> current = storage.getObjects(Device.class, new Request(new Columns.Include("id"),
                new Condition.Permission(User.class, userId, Device.class))).stream()
                .map(BaseModel::getId).collect(Collectors.toSet());
        Set<Long> before = userDevices.getOrDefault(userId, Set.of());
        for (long deviceId : before) {
            if (!current.contains(deviceId)) {
                deviceUsers.computeIfPresent(deviceId, (ignored, users) -> {
                    users.remove(userId);
                    return users.isEmpty() ? null : users;
                });
            }
        }
        for (long deviceId : current) {
            deviceUsers.computeIfAbsent(deviceId, ignored -> new HashSet<>()).add(userId);
        }
        userDevices.put(userId, current);
        return !current.equals(before);
    }

    @Override
    public synchronized void updateGameAccess(boolean local, Set<Long> userIds) {
        if (local) {
            broadcastService.updateGameAccess(true, userIds);
        }
        for (long userId : userIds) {
            try {
                // Every listed account hears of it once, whether or not its device set changed.
                refreshDeviceSets(userId);
                listeners.getOrDefault(userId, Set.of()).forEach(UpdateListener::onUpdateDeviceAccess);
            } catch (StorageException error) {
                LOGGER.warn("Proximity device access refresh failed", error);
            }
        }
    }

    @Override
    public synchronized <T extends BaseModel> void invalidateObject(
            boolean local, Class<T> clazz, long id, ObjectOperation operation) {
        if (clazz.equals(User.class) || clazz.equals(Device.class)) {
            // Temporary proximity access depends on the account (disabled, administrator) and the device.
            for (long userId : listeners.keySet()) {
                try {
                    refreshDeviceAccess(userId);
                } catch (StorageException error) {
                    LOGGER.warn("Device identity access refresh failed", error);
                }
            }
        }
        if (clazz.equals(Geofence.class)) {
            updateGeofences();
        } else if (clazz.equals(Drawing.class)) {
            updateDrawings();
        } else if (clazz.equals(User.class)) {
            if (operation == ObjectOperation.DELETE) {
                administrators.remove(id);
            } else if (listeners.containsKey(id)) {
                refreshAdministrator(id);
            }
            updateUser(id);
            // Owner identity and sharing changes affect every viewer's drawing capabilities.
            updateDrawings();
        }
    }

    @Override
    public synchronized <T1 extends BaseModel, T2 extends BaseModel> void invalidatePermission(
            boolean local, Class<T1> clazz1, long id1, Class<T2> clazz2, long id2, boolean link) {
        if (clazz1.equals(User.class) && (clazz2.equals(Device.class) || clazz2.equals(Group.class))) {
            try {
                refreshDeviceAccess(id1);
            } catch (StorageException error) {
                LOGGER.warn("Device permission refresh failed", error);
            }
        }
        if (clazz1.equals(Geofence.class) || clazz2.equals(Geofence.class)) {
            updateGeofences();
        }
    }

    public synchronized void updateLog(LogRecord record) {
        var sessions = sessionsByEndpoint.getOrDefault(record.getConnectionKey(), Map.of());
        if (sessions.isEmpty()) {
            UnknownEntry unknown = unknownByEndpoint.get(record.getConnectionKey());
            if (unknown != null && showUnknownDevices) {
                record.setUniqueId(unknown.uniqueId());
                listeners.entrySet().stream()
                        .filter(entry -> !unknown.secret() || administrators.contains(entry.getKey()))
                        .flatMap(entry -> entry.getValue().stream())
                        .forEach((listener) -> listener.onUpdateLog(record));
            }
        } else {
            var firstEntry = sessions.entrySet().iterator().next();
            record.setUniqueId(firstEntry.getKey());
            record.setDeviceId(firstEntry.getValue().getDeviceId());
            Boolean hidden = null;
            for (long userId : deviceUsers.getOrDefault(record.getDeviceId(), Set.of())) {
                if (!canReadDevice(userId, record.getDeviceId())) {
                    continue;
                }
                if (!administrators.contains(userId)) {
                    // A log record carries uniqueIds and positions, maybe of every device of the connection.
                    if (hidden == null) {
                        hidden = sessions.values().stream()
                                .anyMatch(session -> mirrors.hidden(session.getDeviceId()));
                    }
                    if (hidden) {
                        continue;
                    }
                }
                for (UpdateListener listener : listeners.getOrDefault(userId, Set.of())) {
                    listener.onUpdateLog(record);
                }
            }
        }
    }

    @Override
    public synchronized void updateGameAdmin(boolean local, String resource) {
        if (local) {
            broadcastService.updateGameAdmin(true, resource);
        }
        for (long userId : administrators) {
            listeners.getOrDefault(userId, Set.of()).forEach(listener -> listener.onUpdateGameAdmin(resource));
        }
    }

    /** Pushes execution events to administrators only, like {@link #updateGameAdmin}. */
    @Override
    public synchronized void updateGameEvents(boolean local, java.util.List<org.traccar.game.GameEvent> events) {
        if (local) {
            broadcastService.updateGameEvents(true, events);
        }
        for (long userId : administrators) {
            listeners.getOrDefault(userId, Set.of()).forEach(listener -> listener.onGameEvents(events));
        }
    }

    @Override
    public synchronized void updateGameUsers(boolean local, Set<Long> userIds, String resource) {
        if (local) {
            broadcastService.updateGameUsers(true, userIds, resource);
        }
        for (var entry : listeners.entrySet()) {
            if (userIds.contains(entry.getKey()) || administrators.contains(entry.getKey())) {
                entry.getValue().forEach(listener -> listener.onUpdateGameAdmin(resource));
            }
        }
    }

    public interface UpdateListener {
        /** Sends {@code {"invalidate": [resource]}} for a game resource. */
        default void onUpdateGameAdmin(String resource) { }
        /** Sends {@code {"gameEvents": [...]}}; administrators only. */
        default void onGameEvents(java.util.List<org.traccar.game.GameEvent> events) { }
        default void onUpdateDeviceAccess() { }
        /** Sign-ins of the account ended; closes the connection if its own is among them. */
        default void onSignInsEnded() { }
        void onKeepalive();
        void onUpdateDevice(Device device);
        void onUpdatePosition(Position position);
        void onUpdateEvent(Event event);
        void onUpdateLog(LogRecord record);
        void onUpdateGeofences();
        void onUpdateDrawings();
        void onUpdateUser();
    }

    public synchronized void addListener(long userId, UpdateListener listener) throws StorageException {
        var set = listeners.get(userId);
        if (set == null) {
            set = new HashSet<>();
            listeners.put(userId, set);

            var devices = storage.getObjects(Device.class, new Request(
                    new Columns.Include("id"), new Condition.Permission(User.class, userId, Device.class)));
            userDevices.put(userId, devices.stream().map(BaseModel::getId).collect(Collectors.toSet()));
            devices.forEach(device -> deviceUsers.computeIfAbsent(device.getId(), id -> new HashSet<>()).add(userId));
            refreshAdministrator(userId);
        }
        set.add(listener);
    }

    /** Whether the user has an open app or browser page: a WebSocket connection. */
    public synchronized boolean connected(long userId) {
        return listeners.containsKey(userId);
    }

    /** Closes the account's connections whose sign-in no longer counts. */
    public synchronized void closeEndedSignIns(long userId) {
        List.copyOf(listeners.getOrDefault(userId, Set.of())).forEach(UpdateListener::onSignInsEnded);
    }

    public synchronized void removeListener(long userId, UpdateListener listener) {
        var set = listeners.get(userId);
        set.remove(listener);
        if (set.isEmpty()) {
            listeners.remove(userId);
            administrators.remove(userId);

            userDevices.remove(userId).forEach(deviceId -> deviceUsers.computeIfPresent(deviceId, (x, userIds) -> {
                userIds.remove(userId);
                return userIds.isEmpty() ? null : userIds;
            }));
        }
    }

}
