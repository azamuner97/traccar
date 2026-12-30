/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The deletion of a session with its trackers, copies and groups in Traccar and their positions and events. These can
 * be hundreds of thousands of rows, so one call works for a few seconds in short transactions and says how many
 * devices are left; the caller repeats it until none is. The session itself goes last, so an interrupted deletion can
 * be continued. The first call closes the session, whatever its phase, so that no setup can change it meanwhile.
 *
 * <p>Devices and groups that another session uses too stay, and so do accounts and the geofences of the playing fields.
 */
final class GameSessionDeletion {

    /** Rows of one transaction, and how long a call goes on. */
    record Limits(int rows, Duration time) {
        static final Limits DEFAULT = new Limits(5000, Duration.ofSeconds(4));
    }

    private static final String OWNED = "SELECT id FROM tc_devices WHERE (id IN (SELECT trackerid"
            + " FROM tc_game_session_members WHERE gamesessionid = ?) OR id IN (SELECT deviceid FROM tc_game_mirrors"
            + " WHERE gamesessionid = ?)) AND NOT EXISTS (SELECT 1 FROM tc_game_session_members m"
            + " WHERE m.trackerid = tc_devices.id AND m.gamesessionid <> ?) AND NOT EXISTS (SELECT 1"
            + " FROM tc_game_mirrors c WHERE c.deviceid = tc_devices.id AND c.gamesessionid <> ?) ORDER BY id";

    private final GameTransactions transactions;
    private final GamePublisher publisher;
    private final long sessionId;
    private final Limits limits;
    private final Set<Long> deletedDevices = new HashSet<>();

    GameSessionDeletion(GameTransactions transactions, GamePublisher publisher, long sessionId, Limits limits) {
        this.transactions = transactions;
        this.publisher = publisher;
        this.sessionId = sessionId;
        this.limits = limits;
    }

    private void lock(GameTransaction transaction) throws SQLException {
        transaction.lockSession(sessionId);
        if (GameExecutionService.running(transaction, sessionId)) {
            throw GameErrors.conflict("The game of this session is running; stop it before deleting the session");
        }
    }

    /** For the steps after {@link #begin}: whoever opened the session meanwhile wants to keep it. */
    private void lockClosed(GameTransaction transaction) throws SQLException {
        lock(transaction);
        if (GamePhaseService.open(transaction, sessionId)) {
            throw GameErrors.conflict("The session was opened again while it was being deleted");
        }
    }

    private List<Long> devices(GameTransaction transaction) throws SQLException {
        return transaction.list(OWNED, rows -> rows.getLong(1), sessionId, sessionId, sessionId, sessionId);
    }

    /** Works for the time of the limits; returns the devices that are left, or 0 when the session is deleted. */
    int run() throws Exception {
        long end = System.nanoTime() + limits.time().toNanos();
        List<Long> devices = transactions.write(this::begin);
        try {
            int done = 0;
            while (done < devices.size()) {
                long device = devices.get(done);
                if (transactions.write(transaction -> slice(transaction, device))) {
                    done++;
                }
                if (done < devices.size() && System.nanoTime() >= end) {
                    return devices.size() - done;
                }
            }
        } finally {
            if (!deletedDevices.isEmpty()) {
                publisher.resources(new GamePublisher.Resources(Set.of(), Set.of(), Set.copyOf(deletedDevices),
                        Set.of()), administrators());
            }
        }
        return transactions.write(this::finish);
    }

    private Set<Long> administrators() throws Exception {
        return Set.copyOf(transactions.read(transaction -> transaction.list(
                "SELECT id FROM tc_users WHERE administrator = TRUE", rows -> rows.getLong(1))));
    }

    /** Takes the session away from its members before anything of it goes. */
    private List<Long> begin(GameTransaction transaction) throws Exception {
        lock(transaction);
        if (!GamePhaseService.CLOSED.equals(GamePhaseService.phase(transaction, sessionId))) {
            withdraw(transaction);
            // The database wants an opening for every closed session, so one that never was gets this time for both.
            transaction.update("UPDATE tc_game_sessions SET phase = ?, openedat = COALESCE(openedat, ?),"
                    + " closedat = ? WHERE id = ?", GamePhaseService.CLOSED, transaction.now(), transaction.now(),
                    sessionId);
            transaction.bumpSession();
            transaction.afterCommit(() -> publisher.operators(GameSessionService.SESSIONS_INVALIDATION));
        }
        // Their uploads are discarded from now on, so that no position is written to a track that is being deleted.
        transaction.update("DELETE FROM tc_game_tracker_keys WHERE gamesessionid = ?", sessionId);
        return devices(transaction);
    }

    private void withdraw(GameTransaction transaction) throws Exception {
        transaction.lockMemberStates(GameMemberRepository.memberIds(transaction, sessionId));
        new GameProximityService(transactions, publisher).clear(transaction, sessionId);
        // While the accounts still play, so that one notice names every link of the fields.
        new GamePlayingFields(transaction, publisher).release();
        GamePhaseService.withdraw(transaction, publisher);
    }

    /** Whether no row of the device is left in the table after this slice. */
    private boolean slice(GameTransaction transaction, String table, long device) throws SQLException {
        // The inner select has a table of its own, because MySQL allows no limit directly below IN.
        return transaction.update("DELETE FROM " + table + " WHERE id IN (SELECT id FROM (SELECT id FROM " + table
                + " WHERE deviceid = ? LIMIT " + limits.rows() + ") slice)", device) < limits.rows();
    }

    /** Deletes a slice of a device's positions or events, and the device with the last one. */
    private boolean slice(GameTransaction transaction, long device) throws SQLException {
        lockClosed(transaction);
        if (!devices(transaction).contains(device)) {
            // Deleted by another call, or taken over by another session meanwhile.
            return true;
        }
        if (!slice(transaction, "tc_positions", device) || !slice(transaction, "tc_events", device)) {
            return false;
        }
        transaction.update("DELETE FROM tc_device_device WHERE linkeddeviceid = ?", device);
        transaction.update("DELETE FROM tc_devices WHERE id = ?", device);
        transaction.afterCommit(() -> deletedDevices.add(device));
        return true;
    }

    /** Deletes the session, unless it has got devices again; returns how many. */
    private int finish(GameTransaction transaction) throws Exception {
        lockClosed(transaction);
        int left = devices(transaction).size();
        if (left > 0) {
            return left;
        }
        withdraw(transaction);
        Set<Long> administrators = new HashSet<>(transaction.list(
                "SELECT id FROM tc_users WHERE administrator = TRUE", rows -> rows.getLong(1)));
        Set<Long> groups = new HashSet<>(transaction.list("SELECT groupid FROM tc_game_session_groups r"
                + " WHERE gamesessionid = ? AND groupid IS NOT NULL AND NOT EXISTS (SELECT 1"
                + " FROM tc_game_session_groups o WHERE o.groupid = r.groupid AND o.gamesessionid <> ?)",
                rows -> rows.getLong(1), sessionId, sessionId));
        Set<Long> ungrouped = new HashSet<>();
        for (long group : groups) {
            ungrouped.addAll(transaction.list("SELECT id FROM tc_devices WHERE groupid = ?", rows -> rows.getLong(1),
                    group));
        }
        GameSessionRepository.delete(transaction, sessionId);
        for (long group : groups) {
            transaction.update("DELETE FROM tc_groups WHERE id = ?", group);
        }
        if (!groups.isEmpty()) {
            transaction.afterCommit(() -> publisher.resources(
                    new GamePublisher.Resources(ungrouped, Set.of(), Set.of(), groups), administrators));
        }
        transaction.afterCommit(() -> publisher.operators(GameSessionService.SESSIONS_INVALIDATION));
        return 0;
    }

}
