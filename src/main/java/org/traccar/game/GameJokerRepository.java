/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Joker accounting of data model 2: member inventories (tc_game_jokers), the hunters' pool (tc_game_joker_pools),
 * reservations (tc_game_joker_reservations, accounting only), the append-only ledger (tc_game_joker_ledger) and fake
 * ping plans (tc_game_fake_ping_plans). Every balance change writes its ledger entry in the same transaction.
 *
 * <p>A reservation holds one use: {@code reserved} while a request is open or a plan is armed, then
 * {@code consumed} (used) or {@code released}. It is <em>armed</em> while it is reserved and either has no request
 * (an operator's planned break) or its request succeeded. A direct use (an operator relay, a run started by the
 * operator) is a reservation that is consumed when it is created, so every use has a reservation row that game
 * records can link to. Uses beyond the allocation are marked {@code overallocated} and recorded as
 * {@code overuse}.
 *
 * <p>Ledger kinds: {@code grant} and {@code revoke} change the granted quantity, {@code use} and {@code overuse}
 * the used quantity, and {@code reserve}, {@code arm} and {@code release} follow reservations. The balance of every
 * inventory equals the sum of its ledger entries.
 *
 * <p>Timed jokers ({@link #TIMED_TYPES}) have a duration, fixed when they are granted: their inventories, reservations
 * and ledger entries are kept per type and duration (whole seconds, 1 to {@value #MAX_DURATION_SECONDS}). Other
 * types and the pool store duration 0 ({@link #UNTIMED}).
 *
 * <p>The limit jokers of transport and buildings ({@link GameTransport#TYPES}) are rows of the member inventories and
 * the ledger too, in the unit of their limit, but not of {@link #MEMBER_TYPES}: they are only granted and revoked, and
 * {@link GameTransportCounter} calculates what is left of them.
 */
public final class GameJokerRepository {

    public static final String HUNTER_POSITIONS = "hunterPositions";
    public static final String FAKE_PING = "fakePing";
    public static final String BREAK = "break";
    public static final String HUNTER_PROXIMITY = "hunterProximity";
    /** The hunters' positions, once, for the holder's whole group ({@link GameSettings#groupHunterPingRoles}). */
    public static final String GROUP_HUNTER_PING = "groupHunterPing";
    /** A speedhunt joker of the hunters' shared pool. */
    public static final String SPEEDHUNT = "speedhunt";
    /** Types members hold, and types the hunters' pool holds. */
    public static final List<String> MEMBER_TYPES = List.of(HUNTER_POSITIONS, GROUP_HUNTER_PING, FAKE_PING, BREAK,
            HUNTER_PROXIMITY);
    public static final List<String> POOL_TYPES = List.of(SPEEDHUNT);
    /** Types whose jokers have a duration. */
    public static final List<String> TIMED_TYPES = List.of(BREAK, HUNTER_PROXIMITY);
    /** The stored duration of untimed jokers. */
    public static final int UNTIMED = 0;
    /** The longest joker duration in seconds (24 h). */
    public static final int MAX_DURATION_SECONDS = 86400;

    public static final String RESERVED = "reserved";
    public static final String CONSUMED = "consumed";
    public static final String RELEASED = "released";

    public static final String GRANT = "grant";
    public static final String REVOKE = "revoke";
    public static final String RESERVE = "reserve";
    public static final String ARM = "arm";
    public static final String USE = "use";
    public static final String OVERUSE = "overuse";
    public static final String RELEASE = "release";

    /** One reservation; {@code memberId} is null for pool jokers, {@code durationSeconds} 0 for untimed types. */
    public record Reservation(long id, long gameSessionId, Long memberId, String type, int durationSeconds,
                              Long requestId, String requestStatus, String status, boolean overAllocated,
                              Instant createdAt, Instant updatedAt) {

        public boolean reserved() {
            return RESERVED.equals(status);
        }

        /** Reserved and no longer waiting for its request: an armed fake, planned break or pool joker. */
        public boolean armed() {
            return reserved() && (requestId == null || GameRequest.SUCCEEDED.equals(requestStatus));
        }

        /** Reserved for a request that is still open. */
        public boolean held() {
            return reserved() && requestId != null && GameRequest.OPEN.contains(requestStatus);
        }
    }

    /**
     * A fake ping plan: a coordinate and exactly one of a timetable entry or a speedhunt ping number. A speedhunt
     * fake is bound to a run ({@code boundRunId}) when it binds, or when it is planned on a running speedhunt.
     */
    public record Plan(long reservationId, long gameSessionId, long memberId, double latitude, double longitude,
                       Long timetableEntryId, Integer pingNumber, Long boundRunId, Long openEntryId,
                       Long unboundMemberId) {

        public boolean timetable() {
            return timetableEntryId != null;
        }
    }

    private static final String RESERVATIONS = "SELECT r.id, r.gamesessionid, r.memberid, r.type,"
            + " r.durationseconds, r.requestid,"
            + " q.status AS requeststatus, r.status, r.overallocated, r.createdat, r.updatedat"
            + " FROM tc_game_joker_reservations r"
            + " LEFT JOIN tc_game_requests q ON q.gamesessionid = r.gamesessionid AND q.id = r.requestid";

    private static final String PLANS = "SELECT reservationid, gamesessionid, memberid, latitude, longitude,"
            + " timetableentryid, pingnumber, boundrunid, openentryid, unboundmemberid FROM tc_game_fake_ping_plans";

    private GameJokerRepository() {
    }

    public static boolean poolType(String type) {
        return POOL_TYPES.contains(type);
    }

    public static boolean timed(String type) {
        return TIMED_TYPES.contains(type);
    }

    private static Reservation reservation(ResultSet rows) throws SQLException {
        return new Reservation(rows.getLong("id"), rows.getLong("gamesessionid"),
                GameTransaction.longOrNull(rows, "memberid"), rows.getString("type"), rows.getInt("durationseconds"),
                GameTransaction.longOrNull(rows, "requestid"), rows.getString("requeststatus"),
                rows.getString("status"), rows.getBoolean("overallocated"), GameTime.get(rows, "createdat"),
                GameTime.get(rows, "updatedat"));
    }

    private static Plan plan(ResultSet rows) throws SQLException {
        int number = rows.getInt("pingnumber");
        Integer pingNumber = rows.wasNull() ? null : number;
        return new Plan(rows.getLong("reservationid"), rows.getLong("gamesessionid"), rows.getLong("memberid"),
                rows.getDouble("latitude"), rows.getDouble("longitude"),
                GameTransaction.longOrNull(rows, "timetableentryid"), pingNumber,
                GameTransaction.longOrNull(rows, "boundrunid"), GameTransaction.longOrNull(rows, "openentryid"),
                GameTransaction.longOrNull(rows, "unboundmemberid"));
    }

    // Balances ---------------------------------------------------------------------------------------------

    /**
     * Granted and used quantities of one holder, type and duration ({@code memberId} null for the pool, whose
     * duration is always {@link #UNTIMED}).
     */
    public static int[] balance(GameTransaction transaction, long sessionId, Long memberId, String type,
                                int durationSeconds) throws SQLException {
        Optional<int[]> row = memberId == null
                ? transaction.first("SELECT granted, used FROM tc_game_joker_pools WHERE gamesessionid = ?"
                        + " AND type = ?", rows -> new int[] {rows.getInt(1), rows.getInt(2)}, sessionId, type)
                : transaction.first("SELECT granted, used FROM tc_game_jokers WHERE gamesessionid = ?"
                        + " AND memberid = ? AND type = ? AND durationseconds = ?",
                        rows -> new int[] {rows.getInt(1), rows.getInt(2)}, sessionId, memberId, type,
                        durationSeconds);
        return row.orElse(new int[] {0, 0});
    }

    public static int reservedCount(GameTransaction transaction, long sessionId, Long memberId, String type,
                                    int durationSeconds) throws SQLException {
        return memberId == null
                ? transaction.first("SELECT COUNT(*) FROM tc_game_joker_reservations WHERE gamesessionid = ?"
                        + " AND memberid IS NULL AND type = ? AND status = ?", rows -> rows.getInt(1),
                        sessionId, type, RESERVED).orElse(0)
                : transaction.first("SELECT COUNT(*) FROM tc_game_joker_reservations WHERE gamesessionid = ?"
                        + " AND memberid = ? AND type = ? AND durationseconds = ? AND status = ?",
                        rows -> rows.getInt(1), sessionId, memberId, type, durationSeconds, RESERVED).orElse(0);
    }

    /** Granted minus used and reserved, never below zero. */
    public static int available(GameTransaction transaction, long sessionId, Long memberId, String type,
                                int durationSeconds) throws SQLException {
        int[] balance = balance(transaction, sessionId, memberId, type, durationSeconds);
        return Math.max(0, balance[0] - balance[1]
                - reservedCount(transaction, sessionId, memberId, type, durationSeconds));
    }

    /**
     * The durations a member's inventory of a timed type has, ascending: those with a grant or a use, and those of
     * reserved jokers (a reservation beyond the allocation may have no inventory row yet).
     */
    public static List<Integer> durations(GameTransaction transaction, long sessionId, long memberId, String type)
            throws SQLException {
        TreeSet<Integer> result = new TreeSet<>(transaction.list("SELECT durationseconds"
                + " FROM tc_game_jokers WHERE gamesessionid = ? AND memberid = ? AND type = ?"
                + " AND (granted > 0 OR used > 0)", rows -> rows.getInt(1), sessionId, memberId, type));
        result.addAll(transaction.list("SELECT durationseconds FROM tc_game_joker_reservations"
                + " WHERE gamesessionid = ? AND memberid = ? AND type = ? AND status = ?", rows -> rows.getInt(1),
                sessionId, memberId, type, RESERVED));
        return List.copyOf(result);
    }

    /** The durations of a member's timed type with at least one available joker, ascending. */
    public static List<Integer> availableDurations(GameTransaction transaction, long sessionId, long memberId,
                                                   String type) throws SQLException {
        List<Integer> result = new ArrayList<>();
        for (int duration : durations(transaction, sessionId, memberId, type)) {
            if (available(transaction, sessionId, memberId, type, duration) > 0) {
                result.add(duration);
            }
        }
        return result;
    }

    public static void store(GameTransaction transaction, long sessionId, Long memberId, String type,
                             int durationSeconds, int granted, int used) throws SQLException {
        Instant now = transaction.now();
        if (memberId == null) {
            if (transaction.update("UPDATE tc_game_joker_pools SET granted = ?, used = ?, updatedat = ?"
                    + " WHERE gamesessionid = ? AND type = ?", granted, used, now, sessionId, type) == 0) {
                transaction.update("INSERT INTO tc_game_joker_pools (gamesessionid, type, granted, used, updatedat)"
                        + " VALUES (?, ?, ?, ?, ?)", sessionId, type, granted, used, now);
            }
        } else if (transaction.update("UPDATE tc_game_jokers SET granted = ?, used = ?, updatedat = ?"
                + " WHERE gamesessionid = ? AND memberid = ? AND type = ? AND durationseconds = ?",
                granted, used, now, sessionId, memberId, type, durationSeconds) == 0) {
            transaction.update("INSERT INTO tc_game_jokers (gamesessionid, memberid, type, durationseconds, granted,"
                    + " used, updatedat) VALUES (?, ?, ?, ?, ?, ?, ?)", sessionId, memberId, type, durationSeconds,
                    granted, used, now);
        }
    }

    public static void ledger(GameTransaction transaction, long sessionId, Long memberId, String type,
                              int durationSeconds, String kind, int quantity, Long requestId, Long reservationId,
                              String actor, String detail) throws SQLException {
        transaction.update("INSERT INTO tc_game_joker_ledger (gamesessionid, memberid, type, durationseconds, kind,"
                + " quantity, requestid, reservationid, actor, detail, occurredat)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", sessionId, memberId, type, durationSeconds, kind,
                quantity, requestId, reservationId, clip(actor, 128), clip(detail, 512), transaction.now());
    }

    static String clip(String value, int length) {
        if (value == null) {
            return null;
        }
        String cleaned = value.replaceAll("\\p{Cntrl}", " ").trim();
        return cleaned.length() > length ? cleaned.substring(0, length) : cleaned;
    }

    // Reservations ------------------------------------------------------------------------------------------

    public static Optional<Reservation> reservation(GameTransaction transaction, long sessionId, long id)
            throws SQLException {
        return transaction.first(RESERVATIONS + " WHERE r.gamesessionid = ? AND r.id = ?",
                GameJokerRepository::reservation, sessionId, id);
    }

    /** The reservations of a request (at most one in practice). */
    public static List<Reservation> ofRequest(GameTransaction transaction, long sessionId, long requestId)
            throws SQLException {
        return transaction.list(RESERVATIONS + " WHERE r.gamesessionid = ? AND r.requestid = ? ORDER BY r.id",
                GameJokerRepository::reservation, sessionId, requestId);
    }

    /** Reserved reservations of a session, optionally of one holder (pool: {@code pool} true). */
    public static List<Reservation> reserved(GameTransaction transaction, long sessionId, Long memberId,
                                             boolean pool) throws SQLException {
        if (pool) {
            return transaction.list(RESERVATIONS + " WHERE r.gamesessionid = ? AND r.memberid IS NULL"
                    + " AND r.status = ? ORDER BY r.id", GameJokerRepository::reservation, sessionId, RESERVED);
        }
        return memberId == null
                ? transaction.list(RESERVATIONS + " WHERE r.gamesessionid = ? AND r.status = ? ORDER BY r.id",
                        GameJokerRepository::reservation, sessionId, RESERVED)
                : transaction.list(RESERVATIONS + " WHERE r.gamesessionid = ? AND r.memberid = ? AND r.status = ?"
                        + " ORDER BY r.id", GameJokerRepository::reservation, sessionId, memberId, RESERVED);
    }

    private static long insertReservation(GameTransaction transaction, long sessionId, Long memberId, String type,
                                          int durationSeconds, Long requestId, String status, boolean overAllocated)
            throws SQLException {
        return transaction.insert("INSERT INTO tc_game_joker_reservations (gamesessionid, memberid, type,"
                + " durationseconds, requestid, status, overallocated, createdat, updatedat)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", sessionId, memberId, type, durationSeconds, requestId, status,
                overAllocated, transaction.now(), transaction.now());
    }

    /**
     * Reserves one use of a type and duration, for a request or an armed plan without request. Without an available
     * joker it needs {@code overAllocate}; the use then counts beyond the allocation once it is consumed.
     */
    public static long reserve(GameTransaction transaction, long sessionId, Long memberId, String type,
                               int durationSeconds, Long requestId, boolean overAllocate, String actor, String detail)
            throws SQLException {
        boolean over = available(transaction, sessionId, memberId, type, durationSeconds) <= 0;
        if (over && !overAllocate) {
            throw GameErrors.conflict(SPEEDHUNT.equals(type) ? GameRequestService.NO_SPEEDHUNT_JOKER
                    : new GameText("No joker of this type is available", "Du hast keinen solchen Joker mehr"));
        }
        long id = insertReservation(transaction, sessionId, memberId, type, durationSeconds, requestId, RESERVED,
                over);
        ledger(transaction, sessionId, memberId, type, durationSeconds, RESERVE, 1, requestId, id, actor, detail);
        return id;
    }

    /**
     * Records that a reservation stays reserved after its request succeeded: an armed fake or plan. A member's joker
     * is planned from now on ({@code planned} event); its fake ping plan or planned break is stored before.
     */
    public static void arm(GameTransaction transaction, GamePublisher publisher, Reservation reservation, String actor)
            throws SQLException {
        ledger(transaction, reservation.gameSessionId(), reservation.memberId(), reservation.type(),
                reservation.durationSeconds(), ARM, 1, reservation.requestId(), reservation.id(), actor, null);
        if (reservation.memberId() != null) {
            GameJokerEvents.planned(transaction, publisher, reservation, actor);
        }
    }

    private static void finish(GameTransaction transaction, Reservation reservation, String status)
            throws SQLException {
        if (transaction.update("UPDATE tc_game_joker_reservations SET status = ?, updatedat = ?"
                + " WHERE gamesessionid = ? AND id = ? AND status = ?", status, transaction.now(),
                reservation.gameSessionId(), reservation.id(), RESERVED) != 1) {
            throw GameErrors.conflict("Joker reservation " + reservation.id() + " is no longer reserved");
        }
        clearPlanMarkers(transaction, reservation.gameSessionId(), reservation.id());
    }

    /**
     * Uses a reserved joker: the balance's used quantity and the ledger change together. The caller reports the use
     * with its effect's event, or with {@link GameJokerEvents#used} when the effect has none.
     */
    public static void consume(GameTransaction transaction, Reservation reservation, String actor, String detail)
            throws SQLException {
        finish(transaction, reservation, CONSUMED);
        int[] balance = balance(transaction, reservation.gameSessionId(), reservation.memberId(), reservation.type(),
                reservation.durationSeconds());
        store(transaction, reservation.gameSessionId(), reservation.memberId(), reservation.type(),
                reservation.durationSeconds(), balance[0], balance[1] + 1);
        ledger(transaction, reservation.gameSessionId(), reservation.memberId(), reservation.type(),
                reservation.durationSeconds(), reservation.overAllocated() ? OVERUSE : USE, 1,
                reservation.requestId(), reservation.id(), actor, detail);
    }

    /**
     * Returns a reserved joker. An armed one was planned, so it has a {@code returned} event; the end of a request
     * that never succeeded has its {@code request} event.
     */
    public static void release(GameTransaction transaction, GamePublisher publisher, Reservation reservation,
                               String actor, String detail) throws SQLException {
        finish(transaction, reservation, RELEASED);
        ledger(transaction, reservation.gameSessionId(), reservation.memberId(), reservation.type(),
                reservation.durationSeconds(), RELEASE, 1, reservation.requestId(), reservation.id(), actor, detail);
        if (reservation.armed()) {
            GameJokerEvents.returned(transaction, publisher, reservation, actor, detail);
        }
    }

    /**
     * Uses one joker of a type and duration directly, for an operator action. Reserved uses are never taken; without
     * an available joker the use needs {@code overAllocate} and is recorded beyond the allocation. The caller reports
     * the use, as for {@link #consume}.
     *
     * @return the consumed reservation that records the use
     */
    public static Reservation useDirect(GameTransaction transaction, long sessionId, Long memberId, String type,
                                        int durationSeconds, boolean overAllocate, String actor, String detail)
            throws SQLException {
        boolean over = available(transaction, sessionId, memberId, type, durationSeconds) <= 0;
        if (over && !overAllocate) {
            throw GameErrors.conflict(SPEEDHUNT.equals(type)
                    ? "No speedhunt joker is left in the pool of the "
                            + GameMemberRepository.hunters(transaction, sessionId, "hunters")
                            + "; confirm a use beyond the allocation"
                    : "No joker of this type is available; confirm a use beyond the allocation");
        }
        long id = insertReservation(transaction, sessionId, memberId, type, durationSeconds, null, CONSUMED, over);
        int[] balance = balance(transaction, sessionId, memberId, type, durationSeconds);
        store(transaction, sessionId, memberId, type, durationSeconds, balance[0], balance[1] + 1);
        ledger(transaction, sessionId, memberId, type, durationSeconds, over ? OVERUSE : USE, 1, null, id, actor,
                detail);
        return reservation(transaction, sessionId, id).orElseThrow();
    }

    // Fake ping plans ---------------------------------------------------------------------------------------

    public static Optional<Plan> plan(GameTransaction transaction, long sessionId, long reservationId)
            throws SQLException {
        return transaction.first(PLANS + " WHERE gamesessionid = ? AND reservationid = ?",
                GameJokerRepository::plan, sessionId, reservationId);
    }

    public static void insertPlan(GameTransaction transaction, long sessionId, long reservationId, long memberId,
                                  double latitude, double longitude, Long entryId, Integer pingNumber,
                                  Long runId) throws SQLException {
        Long unbound = pingNumber != null && runId == null ? memberId : null;
        transaction.update("INSERT INTO tc_game_fake_ping_plans (reservationid, gamesessionid, memberid, latitude,"
                + " longitude, timetableentryid, pingnumber, boundrunid, openentryid, unboundmemberid)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", reservationId, sessionId, memberId, latitude, longitude,
                entryId, pingNumber, runId, entryId, unbound);
    }

    /** Clears the "at most one open" markers of a plan whose reservation ended. */
    private static void clearPlanMarkers(GameTransaction transaction, long sessionId, long reservationId)
            throws SQLException {
        transaction.update("UPDATE tc_game_fake_ping_plans SET openentryid = NULL, unboundmemberid = NULL"
                + " WHERE gamesessionid = ? AND reservationid = ?", sessionId, reservationId);
    }

    /** Binds an unbound speedhunt fake to a run; the caller consumes its reservation. */
    public static void bind(GameTransaction transaction, long sessionId, long reservationId, long runId)
            throws SQLException {
        transaction.update("UPDATE tc_game_fake_ping_plans SET boundrunid = ?, unboundmemberid = NULL"
                + " WHERE gamesessionid = ? AND reservationid = ?", runId, sessionId, reservationId);
    }

    /** Timetable entries a member's open fakes (requested or armed) are planned on. */
    public static List<Long> openFakeEntries(GameTransaction transaction, long sessionId, long memberId)
            throws SQLException {
        return transaction.list("SELECT openentryid FROM tc_game_fake_ping_plans WHERE gamesessionid = ?"
                + " AND memberid = ? AND openentryid IS NOT NULL", rows -> rows.getLong(1), sessionId, memberId);
    }

    /** Whether a timetable entry already has an open fake: requested or armed. */
    public static boolean entryTaken(GameTransaction transaction, long sessionId, long entryId) throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_game_fake_ping_plans WHERE gamesessionid = ? AND openentryid = ?",
                sessionId, entryId);
    }

    /** Whether a member holds an unbound speedhunt fake for the next speedhunt: requested or armed. */
    public static boolean unboundHeld(GameTransaction transaction, long sessionId, long memberId)
            throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_game_fake_ping_plans WHERE gamesessionid = ?"
                + " AND unboundmemberid = ?", sessionId, memberId);
    }

    /** Whether a member holds an open fake (requested or armed) planned on a running speedhunt. */
    public static boolean runningHeld(GameTransaction transaction, long sessionId, long memberId, long runId)
            throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_game_fake_ping_plans p JOIN tc_game_joker_reservations r"
                + " ON r.gamesessionid = p.gamesessionid AND r.id = p.reservationid"
                + " WHERE p.gamesessionid = ? AND p.memberid = ? AND p.boundrunid = ? AND r.status = ?",
                sessionId, memberId, runId, RESERVED);
    }

    /** Plans with their reservation, of a session, filtered by an SQL condition on {@code p} and {@code r}. */
    public static List<Plan> plans(GameTransaction transaction, long sessionId, String condition, Object... params)
            throws SQLException {
        Object[] all = new Object[params.length + 1];
        all[0] = sessionId;
        System.arraycopy(params, 0, all, 1, params.length);
        return transaction.list("SELECT p.reservationid, p.gamesessionid, p.memberid, p.latitude, p.longitude,"
                + " p.timetableentryid, p.pingnumber, p.boundrunid, p.openentryid, p.unboundmemberid"
                + " FROM tc_game_fake_ping_plans p JOIN tc_game_joker_reservations r"
                + " ON r.gamesessionid = p.gamesessionid AND r.id = p.reservationid"
                + " LEFT JOIN tc_game_requests q ON q.gamesessionid = r.gamesessionid AND q.id = r.requestid"
                + " WHERE p.gamesessionid = ? AND " + condition + " ORDER BY p.reservationid",
                GameJokerRepository::plan, all);
    }

    /** SQL condition for plans whose reservation is armed. */
    public static final String ARMED = "r.status = 'reserved' AND (r.requestid IS NULL OR q.status = 'succeeded')";

    /** Every reservation of a session, newest first, for the operators' views; at most {@code limit}. */
    public static List<Reservation> latest(GameTransaction transaction, long sessionId, String type, String status,
                                           int limit) throws SQLException {
        return transaction.list(RESERVATIONS + " WHERE r.gamesessionid = ? AND r.type = ? AND r.status = ?"
                + " ORDER BY r.id DESC", limit, GameJokerRepository::reservation, sessionId, type, status);
    }

}
