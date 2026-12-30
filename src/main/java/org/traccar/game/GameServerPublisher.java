/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Geofence;
import org.traccar.model.Group;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;

import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The server's {@link GamePublisher}: what a committed game change publishes, through Traccar's caches, connection
 * manager and the push outbox. It runs after commit and never throws, because the change it announces is already
 * committed; a failure is logged and the clients' periodic reads catch up.
 *
 * <ul>
 * <li>Positions go to the cache and WebSocket subscribers like tracker uploads, and their devices show online with
 * a new last-update time. Deleted positions leave the cache, and connected accounts load the rest again.</li>
 * <li>Invalidations name the resource to reload ({@code {"invalidate": ["game-status"]}}). They reach the
 * accounts of the named members, or of every active member of the session, and always the operators
 * (administrators). Only an account that plays in an open session is told: a prepared or closed session is
 * silent. Proximity circles concern hunters and the spectator only: a session-wide {@code game-proximity}
 * reaches those roles, and players and supporters learn about their own access through {@link #proximityAccess}.</li>
 * <li>Geofences and their links are read again by the position processing cache, and every connected account is told
 * once to load its geofences again ({@code {"invalidate": ["geofences"]}}), as after an edit in Traccar.</li>
 * <li>Execution events ({@link GameEvent}) reach administrators only.</li>
 * </ul>
 */
@Singleton
public class GameServerPublisher implements GamePublisher {

    private static final Logger LOGGER = LoggerFactory.getLogger(GameServerPublisher.class);

    private final GameTransactions transactions;
    private final CacheManager cacheManager;
    private final ConnectionManager connectionManager;
    private final GamePushOutbox outbox;

    @Inject
    public GameServerPublisher(GameTransactions transactions, CacheManager cacheManager,
                               ConnectionManager connectionManager, GamePushOutbox outbox) {
        this.transactions = transactions;
        this.cacheManager = cacheManager;
        this.connectionManager = connectionManager;
        this.outbox = outbox;
    }

    @Override
    public void positions(Collection<Long> devices, List<Position> latest) {
        try {
            Date now = new Date();
            for (long deviceId : devices) {
                connectionManager.updateDevice(deviceId, Device.STATUS_ONLINE, now);
            }
            for (Position position : latest) {
                cacheManager.updatePosition(position);
                connectionManager.updatePosition(true, position);
            }
        } catch (RuntimeException error) {
            LOGGER.warn("Game positions could not be published", error);
        }
    }

    @Override
    public void positionsDeleted(Collection<Long> devices, long newest, Instant before, Set<Long> userIds) {
        for (long deviceId : devices) {
            publish(() -> {
                cacheManager.removePositions(deviceId, newest, Date.from(before));
                // The cache has only devices that sent lately, so most copies are not in it.
                if (cacheManager.getObject(Device.class, deviceId) != null) {
                    cacheManager.invalidateObject(true, Device.class, deviceId, ObjectOperation.UPDATE);
                }
            });
        }
        if (!userIds.isEmpty()) {
            publish(() -> connectionManager.updateGameAccess(true, userIds));
        }
    }

    /**
     * The accounts that play the members an invalidation names, or every member of its session who should see it; none
     * while the session is not open.
     */
    Set<Long> accounts(Invalidation invalidation) throws Exception {
        return transactions.read(transaction -> {
            Set<Long> result = new HashSet<>();
            if (invalidation.members() == null) {
                String roles = PROXIMITY.equals(invalidation.topic())
                        ? " AND role IN ('" + GameMember.HUNTER + "', '" + GameMember.SPECTATOR + "')" : "";
                result.addAll(transaction.list("SELECT openuserid FROM tc_game_session_members"
                        + " WHERE gamesessionid = ? AND openuserid IS NOT NULL" + roles, rows -> rows.getLong(1),
                        invalidation.gameSessionId()));
            } else {
                for (long memberId : invalidation.members()) {
                    transaction.first("SELECT openuserid FROM tc_game_session_members WHERE gamesessionid = ?"
                            + " AND id = ? AND openuserid IS NOT NULL", rows -> rows.getLong(1),
                            invalidation.gameSessionId(), memberId).ifPresent(result::add);
                }
            }
            return result;
        });
    }

    @Override
    public void invalidate(Invalidation invalidation) {
        try {
            connectionManager.updateGameUsers(true, accounts(invalidation), invalidation.topic());
        } catch (Exception error) {
            LOGGER.warn("Game invalidation {} could not be published", invalidation.topic(), error);
        }
    }

    @Override
    public void pushes(List<Long> outboxIds) {
        try {
            outbox.dispatch(outboxIds);
        } catch (RuntimeException error) {
            LOGGER.warn("Game pushes could not be dispatched", error);
        }
    }

    @Override
    public void proximityAccess(long gameSessionId, Set<Long> userIds) {
        try {
            connectionManager.updateGameAccess(true, userIds);
        } catch (RuntimeException error) {
            LOGGER.warn("Proximity access could not be refreshed", error);
        }
    }

    /** As {@link #geofences}: each link is told as it is stored now, one change after the other. */
    @Override
    public synchronized void access(List<AccessLink> changed) {
        Map<AccessLink, Boolean> stored = new HashMap<>();
        publish(() -> stored.putAll(transactions.read(transaction -> GameMemberAccess.stored(transaction, changed))));
        Set<Long> accounts = new HashSet<>();
        for (AccessLink link : changed) {
            accounts.add(link.userId());
            publish(() -> cacheManager.invalidatePermission(true, User.class, link.userId(), link.property(),
                    link.propertyId(), stored.getOrDefault(link, link.added())));
        }
        publish(() -> connectionManager.updateGameAccess(true, accounts));
    }

    private void invalidate(Class<? extends BaseModel> type, Set<Long> ids, ObjectOperation operation) {
        for (long id : ids) {
            publish(() -> cacheManager.invalidateObject(true, type, id, operation));
        }
    }

    @Override
    public void resources(Resources changed, Set<Long> userIds) {
        invalidate(Group.class, changed.groups(), ObjectOperation.UPDATE);
        invalidate(Device.class, changed.devices(), ObjectOperation.UPDATE);
        invalidate(Device.class, changed.deletedDevices(), ObjectOperation.DELETE);
        invalidate(Group.class, changed.deletedGroups(), ObjectOperation.DELETE);
        publish(() -> connectionManager.updateGameAccess(true, userIds));
    }

    @Override
    public void accounts(Set<Long> userIds, String topic) {
        try {
            connectionManager.updateGameUsers(true, userIds, topic);
        } catch (RuntimeException error) {
            LOGGER.warn("Game invalidation {} could not be published", topic, error);
        }
    }

    @Override
    public void gameEvents(List<GameEvent> events) {
        try {
            connectionManager.updateGameEvents(true, events);
        } catch (RuntimeException error) {
            LOGGER.warn("Game events could not be published", error);
        }
    }

    @Override
    public void operators(String topic) {
        try {
            connectionManager.updateGameAdmin(true, topic);
        } catch (RuntimeException error) {
            LOGGER.warn("Game invalidation {} could not be published", topic, error);
        }
    }

    private interface Change {
        void run() throws Exception;
    }

    /** Publishes one change; a failed one does not keep the others from being published. */
    private static void publish(Change change) {
        try {
            change.run();
        } catch (Exception error) {
            LOGGER.warn("A game change could not be published", error);
        }
    }

    /** Whether a link is stored now, or what the change made of it if that cannot be read. */
    private boolean stored(GeofenceLink link) {
        try {
            return transactions.read(transaction -> GamePlayingFieldLinks.stored(transaction, link));
        } catch (Exception error) {
            LOGGER.warn("A game geofence link could not be read", error);
            return link.added();
        }
    }

    /**
     * Changes come here after their commit, not in its order: of two that meet, the later one can be first. Each
     * link is therefore told as it is stored now, one change after the other, so the last one leaves it right.
     */
    @Override
    public synchronized void geofences(Geofences changed) {
        for (long id : changed.updated()) {
            publish(() -> cacheManager.invalidateObject(true, Geofence.class, id, ObjectOperation.UPDATE));
        }
        for (GeofenceLink link : changed.links()) {
            publish(() -> cacheManager.invalidatePermission(true, link.owner(), link.ownerId(), Geofence.class,
                    link.geofenceId(), stored(link)));
        }
        for (long id : changed.deleted()) {
            publish(() -> cacheManager.invalidateObject(true, Geofence.class, id, ObjectOperation.DELETE));
        }
        Set<Long> ids = new HashSet<>(changed.updated());
        ids.addAll(changed.deleted());
        changed.links().forEach(link -> ids.add(link.geofenceId()));
        if (!ids.isEmpty()) {
            // The notice names no geofence, so one is enough for all of them.
            publish(() -> connectionManager.invalidateObject(true, Geofence.class, ids.iterator().next(),
                    ObjectOperation.UPDATE));
        }
    }

}
