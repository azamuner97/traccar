/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

/**
 * What Traccar stored about the trackers and copies of a session: their positions and events. These can be hundreds of
 * thousands of rows in tables that every phone writes to meanwhile, so they are deleted in slices: a call works for a
 * few seconds in short transactions and says how many devices are left, and the caller repeats it until none is.
 *
 * <p>The trackers of retired members belong to the session. Devices that another session uses too do not.
 */
final class GameDeviceHistory {

    /** Rows of one transaction, and how long a call goes on. */
    record Limits(int rows, Duration time) {
        static final Limits DEFAULT = new Limits(5000, Duration.ofSeconds(4));
    }

    /** The newest position and event that go; what was stored after them stays. */
    record Until(long positionId, long eventId) {
        static final Until ALL = new Until(Long.MAX_VALUE, Long.MAX_VALUE);

        /** Everything that is stored now. */
        static Until now(GameTransaction transaction) throws SQLException {
            return new Until(newest(transaction, "tc_positions"), newest(transaction, "tc_events"));
        }

        private static long newest(GameTransaction transaction, String table) throws SQLException {
            return transaction.first("SELECT MAX(id) FROM " + table, rows -> rows.getLong(1)).orElse(0L);
        }
    }

    /** One transaction of the work on a device; true when nothing is left to do for it. */
    @FunctionalInterface
    interface Slice {
        boolean run(GameTransaction transaction, long device) throws Exception;
    }

    private static final String OWNED = "SELECT id FROM tc_devices WHERE (id IN (SELECT trackerid"
            + " FROM tc_game_session_members WHERE gamesessionid = ?) OR id IN (SELECT deviceid FROM tc_game_mirrors"
            + " WHERE gamesessionid = ?)) AND NOT EXISTS (SELECT 1 FROM tc_game_session_members m"
            + " WHERE m.trackerid = tc_devices.id AND m.gamesessionid <> ?) AND NOT EXISTS (SELECT 1"
            + " FROM tc_game_mirrors c WHERE c.deviceid = tc_devices.id AND c.gamesessionid <> ?)";

    private GameDeviceHistory() {
    }

    /** The trackers and copies that only this session uses, in ascending order. */
    static List<Long> devices(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list(OWNED + " ORDER BY id", rows -> rows.getLong(1), sessionId, sessionId, sessionId,
                sessionId);
    }

    /** Those of {@link #devices} that still have something of their history up to {@code until}. */
    static List<Long> devices(GameTransaction transaction, long sessionId, Until until) throws SQLException {
        return transaction.list(OWNED + " AND (positionid <= ? OR EXISTS (SELECT 1 FROM tc_positions p"
                + " WHERE p.deviceid = tc_devices.id AND p.id <= ?) OR EXISTS (SELECT 1 FROM tc_events e"
                + " WHERE e.deviceid = tc_devices.id AND e.id <= ?)) ORDER BY id", rows -> rows.getLong(1), sessionId,
                sessionId, sessionId, sessionId, until.positionId(), until.positionId(), until.eventId());
    }

    /** Whether the device still belongs to the session alone: it can be deleted or taken over between two slices. */
    static boolean contains(GameTransaction transaction, long sessionId, long device) throws SQLException {
        return transaction.exists(OWNED + " AND id = ?", sessionId, sessionId, sessionId, sessionId, device);
    }

    /**
     * Goes through the devices, slice by slice, until {@code end} ({@link System#nanoTime}), but does at least one;
     * returns how many devices are left.
     */
    static int work(GameTransactions transactions, List<Long> devices, long end, Slice slice) throws Exception {
        int done = 0;
        while (done < devices.size()) {
            long device = devices.get(done);
            if (transactions.write(transaction -> slice.run(transaction, device))) {
                done++;
            }
            if (done < devices.size() && System.nanoTime() >= end) {
                break;
            }
        }
        return devices.size() - done;
    }

    /** Deletes a slice of the device's positions or events; true when none is left. */
    static boolean delete(GameTransaction transaction, long device, Until until, int rows) throws SQLException {
        return delete(transaction, "tc_positions", device, until.positionId(), rows)
                && delete(transaction, "tc_events", device, until.eventId(), rows);
    }

    private static boolean delete(GameTransaction transaction, String table, long device, long newest, int rows)
            throws SQLException {
        // Read first, then deleted by ID: searching while deleting makes MySQL lock the gaps where phones store what
        // they send now. An upload that ends as the victim of a deadlock is lost.
        List<Long> ids = transaction.list("SELECT id FROM " + table + " WHERE deviceid = ? AND id <= ? LIMIT " + rows,
                result -> result.getLong(1), device, newest);
        if (!ids.isEmpty()) {
            transaction.update("DELETE FROM " + table + " WHERE id IN ("
                    + ids.stream().map(String::valueOf).collect(Collectors.joining(", ")) + ")");
        }
        return ids.size() < rows;
    }

    /**
     * Takes the last location from a device if it goes too, and with it how the device moved, which counts from
     * there. The device is then like one that never sent anything.
     */
    static void forgetLocation(GameTransaction transaction, long device, Until until) throws SQLException {
        transaction.update("UPDATE tc_devices SET positionid = NULL, motionstreak = FALSE, motionstate = FALSE,"
                + " motionpositionid = NULL, motiontime = NULL, motiondistance = 0, motionlatitude = 0,"
                + " motionlongitude = 0 WHERE id = ? AND positionid <= ?", device, until.positionId());
    }

}
