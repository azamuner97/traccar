/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.User;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Links playing fields to the accounts and trackers of their session's members: an account sees a field through its
 * link, and position processing evaluates a field only for the trackers linked to it.
 *
 * <p>While the session is open, an account is linked to each field that its member may see now
 * ({@link GamePlayingField#visibleTo}); a tracker is linked to each active field that applies to its member. Only
 * missing links are added and only surplus ones removed, and never one of an account or tracker outside the session,
 * such as the administrator who drew the geofence.
 *
 * <p>As a {@link GameBindingHook} it follows the changed accounts and trackers of a member, also when it retires, and
 * {@link GamePhaseService} calls it when the session opens or closes.
 */
@Singleton
public class GamePlayingFieldLinks implements GameBindingHook {

    private enum Owner {
        ACCOUNT("tc_user_geofence", "userid", User.class),
        TRACKER("tc_device_geofence", "deviceid", Device.class);

        private final String table;
        private final String column;
        private final Class<? extends BaseModel> type;

        private static Owner of(Class<? extends BaseModel> type) {
            return ACCOUNT.type.equals(type) ? ACCOUNT : TRACKER;
        }

        Owner(String table, String column, Class<? extends BaseModel> type) {
            this.table = table;
            this.column = column;
            this.type = type;
        }
    }

    private final GamePublisher publisher;

    @Inject
    public GamePlayingFieldLinks(GamePublisher publisher) {
        this.publisher = publisher;
    }

    /** Whether a link that a change added or removed exists now. */
    static boolean stored(GameTransaction transaction, GamePublisher.GeofenceLink link) throws SQLException {
        Owner owner = Owner.of(link.owner());
        return transaction.first("SELECT 1 FROM " + owner.table + " WHERE " + owner.column + " = ? AND geofenceid = ?",
                rows -> true, link.ownerId(), link.geofenceId()).isPresent();
    }

    /** Makes the links of a geofence with the {@code concerned} accounts or trackers those that are {@code wanted}. */
    private static void sync(GameTransaction transaction, Owner owner, long geofenceId, Set<Long> concerned,
                             Set<Long> wanted, List<GamePublisher.GeofenceLink> changed) throws SQLException {
        if (concerned.isEmpty()) {
            return;
        }
        Set<Long> stored = new HashSet<>(transaction.list("SELECT " + owner.column + " FROM " + owner.table
                + " WHERE geofenceid = ?", rows -> rows.getLong(1), geofenceId));
        for (long id : new TreeSet<>(concerned)) {
            boolean want = wanted.contains(id);
            if (want == stored.contains(id)) {
                continue;
            }
            transaction.update(want ? "INSERT INTO " + owner.table + " (" + owner.column + ", geofenceid) VALUES (?, ?)"
                    : "DELETE FROM " + owner.table + " WHERE " + owner.column + " = ? AND geofenceid = ?",
                    id, geofenceId);
            changed.add(new GamePublisher.GeofenceLink(owner.type, id, geofenceId, want));
        }
    }

    /** Links a field, as it is now, to the members of its session; returns what changed. */
    static List<GamePublisher.GeofenceLink> sync(GameTransaction transaction, List<GameMember> members,
                                                 GamePlayingField field) throws SQLException {
        Set<Long> accounts = new HashSet<>();
        Set<Long> viewers = new HashSet<>();
        Set<Long> trackers = new HashSet<>();
        Set<Long> inside = new HashSet<>();
        for (GameMember member : members) {
            if (member.openUserId() != null) {
                accounts.add(member.openUserId());
                if (field.visibleTo(member.role())) {
                    viewers.add(member.openUserId());
                }
            }
            if (member.trackerId() != null) {
                trackers.add(member.trackerId());
                if (member.active() && field.activeFor(member.role())) {
                    inside.add(member.trackerId());
                }
            }
        }
        List<GamePublisher.GeofenceLink> changed = new ArrayList<>();
        sync(transaction, Owner.ACCOUNT, field.geofenceId(), accounts, viewers, changed);
        sync(transaction, Owner.TRACKER, field.geofenceId(), trackers, inside, changed);
        return changed;
    }

    /** Links every field of the locked session to its members, when several of them changed at once. */
    static void sync(GameTransaction transaction, GamePublisher publisher) throws SQLException {
        List<GameMember> members = GameMemberRepository.list(transaction, transaction.session());
        List<GamePublisher.GeofenceLink> changed = new ArrayList<>();
        for (GamePlayingField field : lockedFields(transaction)) {
            changed.addAll(sync(transaction, members, field));
        }
        publish(transaction, publisher, changed);
    }

    private static Set<Long> either(Long before, Long after) {
        Set<Long> result = new HashSet<>();
        if (!Objects.equals(before, after)) {
            if (before != null) {
                result.add(before);
            }
            if (after != null) {
                result.add(after);
            }
        }
        return result;
    }

    @Override
    public void bindingChanged(GameTransaction transaction, GameMember before, GameMember after) throws Exception {
        Set<Long> accounts = either(before.openUserId(), after.openUserId());
        Set<Long> trackers = either(before.activeTrackerId(), after.activeTrackerId());
        if (accounts.isEmpty() && trackers.isEmpty()) {
            return;
        }
        List<GamePublisher.GeofenceLink> changed = new ArrayList<>();
        for (GamePlayingField field : lockedFields(transaction)) {
            sync(transaction, Owner.ACCOUNT, field.geofenceId(), accounts, after.openUserId() != null
                    && field.visibleTo(after.role()) ? Set.of(after.openUserId()) : Set.of(), changed);
            sync(transaction, Owner.TRACKER, field.geofenceId(), trackers, after.activeTrackerId() != null
                    && field.activeFor(after.role()) ? Set.of(after.activeTrackerId()) : Set.of(), changed);
        }
        publish(transaction, publisher, changed);
    }

    /** Accounts that no longer play in the locked session lose its fields. */
    static void withdraw(GameTransaction transaction, GamePublisher publisher, Set<Long> accounts)
            throws SQLException {
        List<GamePublisher.GeofenceLink> changed = new ArrayList<>();
        for (GamePlayingField field : lockedFields(transaction)) {
            sync(transaction, Owner.ACCOUNT, field.geofenceId(), accounts, Set.of(), changed);
        }
        publish(transaction, publisher, changed);
    }

    /** The fields of the locked session; their geofences are locked before the links, as a deletion in Traccar does. */
    private static List<GamePlayingField> lockedFields(GameTransaction transaction) throws SQLException {
        List<GamePlayingField> fields = GamePlayingFieldRepository.list(transaction, transaction.session());
        // A deletion that was faster leaves nothing to link.
        Set<Long> stored = GamePlayingFieldRepository.lockGeofences(transaction,
                fields.stream().map(GamePlayingField::geofenceId).toList()).stream()
                .map(GamePlayingFieldRepository.Geofence::id).collect(Collectors.toSet());
        return fields.stream().filter(field -> stored.contains(field.geofenceId())).toList();
    }

    static void publish(GameTransaction transaction, GamePublisher publisher,
                        List<GamePublisher.GeofenceLink> changed) {
        if (!changed.isEmpty()) {
            transaction.afterCommit(() -> publisher.geofences(
                    new GamePublisher.Geofences(Set.of(), Set.of(), List.copyOf(changed))));
        }
    }

}
