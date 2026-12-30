/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import org.traccar.model.BaseModel;
import org.traccar.model.GroupedModel;
import org.traccar.model.Position;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * What a committed game change publishes: the "then publish" step of the effects transaction (plan §3.1). The
 * services call it only from after-commit actions ({@link GameTransaction#afterCommit}), so nothing uncommitted is
 * ever published. {@link GameServerPublisher} implements it with Traccar's caches, connection manager and push
 * outbox.
 *
 * <p>Invalidations name the members who may learn about a change. A private change (a joker grant, a fake binding,
 * another member's plan) reaches only its owners and the operators, so it never changes anything another member
 * can observe (plan §2.4).
 */
public interface GamePublisher {

    String STATUS = "game-status";
    String SPEEDHUNT_HISTORY = "game-speedhunt-history";
    String REQUESTS = "game-requests";
    String JOKERS = "game-jokers";
    String TIMETABLE = "game-timetable";
    String NOTIFICATIONS = "game-notifications";
    String PROXIMITY = "game-proximity";
    /** Rides and building visits: private to their member, the spectators and the operators, never the hunters. */
    String TRANSPORT = "game-transport";
    /**
     * The pings of a member that other groups received ({@link GameSentPositionService}): only to that member, and
     * never for a speedhunt ping or to hunters.
     */
    String SENT = "game-sent";
    /** The map drawings, which follow the session an account plays in. */
    String DRAWINGS = "drawings";
    /** The playing fields of a session or the geofences it could take ({@link #operators}). */
    String PLAYING_FIELDS = "game-playing-fields";
    /** Entries of the Tool were added to the session log ({@link #operators}). */
    String LOG = "game-log";
    /** The phones that are ready changed, or who is simulated ({@link #operators}). */
    String READY = "game-ready";
    /** A person or an invitation changed ({@link #operators}). */
    String PEOPLE = "game-people";

    /**
     * A resource of a session changed. {@code members} are the member IDs to tell, or null for every member of the
     * session; operators are always told. Members learn of it only while the session is open.
     */
    record Invalidation(long gameSessionId, String topic, Set<Long> members) {
    }

    /** A link of a geofence to an account or a tracker was added or removed. */
    record GeofenceLink(Class<? extends BaseModel> owner, long ownerId, long geofenceId, boolean added) {
    }

    /** A link of an account to a device or a group was added or removed ({@link GameMemberAccess}). */
    record AccessLink(long userId, Class<? extends GroupedModel> property, long propertyId, boolean added) {
    }

    /** Traccar devices and groups that a game change stored or deleted. */
    record Resources(Set<Long> devices, Set<Long> groups, Set<Long> deletedDevices, Set<Long> deletedGroups) {

        static Resources devices(Set<Long> devices) {
            return new Resources(devices, Set.of(), Set.of(), Set.of());
        }

        boolean isEmpty() {
            return devices.isEmpty() && groups.isEmpty() && deletedDevices.isEmpty() && deletedGroups.isEmpty();
        }
    }

    /** Traccar geofences that a game change stored or deleted, and links of geofences that it changed. */
    record Geofences(Set<Long> updated, Set<Long> deleted, List<GeofenceLink> links) {
    }

    /** Publishes nothing; for tests and tools that do not run inside the server. */
    GamePublisher NONE = new GamePublisher() {
        @Override
        public void positions(Collection<Long> devices, List<Position> latest) {
        }

        @Override
        public void positionsDeleted(Collection<Long> devices, long newest, Instant before, Set<Long> userIds) {
        }

        @Override
        public void invalidate(Invalidation invalidation) {
        }

        @Override
        public void pushes(List<Long> outboxIds) {
        }

        @Override
        public void proximityAccess(long gameSessionId, Set<Long> userIds) {
        }

        @Override
        public void access(List<AccessLink> changed) {
        }

        @Override
        public void resources(Resources changed, Set<Long> userIds) {
        }

        @Override
        public void accounts(Set<Long> userIds, String topic) {
        }

        @Override
        public void operators(String topic) {
        }

        @Override
        public void gameEvents(List<GameEvent> events) {
        }

        @Override
        public void geofences(Geofences changed) {
        }
    };

    /**
     * Mirror positions were stored: {@code devices} received a position and are online now; {@code latest} became
     * their latest position and goes to caches and WebSocket subscribers, the way {@code PostProcessHandler} does.
     */
    void positions(Collection<Long> devices, List<Position> latest);

    /**
     * The positions of these devices up to the ID {@code newest} go, and those recorded before {@code before}: caches
     * forget them, and these accounts load the devices and positions they see again. The notice names no device.
     */
    void positionsDeleted(Collection<Long> devices, long newest, Instant before, Set<Long> userIds);

    void invalidate(Invalidation invalidation);

    /** Push outbox rows queued by a delivery or a notice of the server, to send after commit. */
    void pushes(List<Long> outboxIds);

    /** Temporary proximity access of these accounts changed: their device permissions are recomputed. */
    void proximityAccess(long gameSessionId, Set<Long> userIds);

    /** Links of accounts to devices and groups changed: caches follow, and each account is told once. */
    void access(List<AccessLink> changed);

    /** Devices or groups changed: caches follow, and these accounts load the devices they see again. */
    void resources(Resources changed, Set<Long> userIds);

    /**
     * A resource changed for these accounts, whether or not they are members now; operators are told too. A binding
     * change names the account it removed, and a closing everybody who played, because no member resolves to them
     * after the commit (plan §5.10).
     */
    void accounts(Set<Long> userIds, String topic);

    /** A resource only operators read changed, such as the controller lease. */
    void operators(String topic);

    /** Execution events were committed: pushed to administrators only ({@code {"gameEvents": [...]}}). */
    void gameEvents(List<GameEvent> events);

    /** Geofences or their links changed: caches read them again and clients load their geofences again. */
    void geofences(Geofences changed);

}
