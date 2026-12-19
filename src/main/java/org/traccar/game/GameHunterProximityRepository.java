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
import java.util.List;
import java.util.Optional;

/**
 * Hunter proximity jokers (tc_game_hunter_proximity). "At most one active joker per member" is enforced by the
 * marker column ({@code activememberid}). Readers decide "on" with {@link GameState.HunterProximity#on}: a row whose
 * deadline passed counts as ended before {@link GameHunterProximityRunner} or a new start marks it.
 */
public final class GameHunterProximityRepository {

    /** The end reasons. */
    public static final String DEADLINE = "deadline";
    public static final String STOPPED = "stopped";
    public static final String CAUGHT = "caught";
    public static final String RETIRED = "retired";

    private static final String SELECT = "SELECT id, memberid, state, startedat, deadline, durationseconds, endedat,"
            + " endreason, requestid, reservationid FROM tc_game_hunter_proximity";

    private GameHunterProximityRepository() {
    }

    private static GameState.HunterProximity row(ResultSet rows) throws SQLException {
        return new GameState.HunterProximity(rows.getLong("id"), rows.getLong("memberid"), rows.getString("state"),
                GameTime.get(rows, "startedat"), GameTime.get(rows, "deadline"), rows.getInt("durationseconds"),
                GameTime.get(rows, "endedat"), rows.getString("endreason"),
                GameTransaction.longOrNull(rows, "requestid"), GameTransaction.longOrNull(rows, "reservationid"));
    }

    public static Optional<GameState.HunterProximity> find(GameTransaction transaction, long sessionId, long id)
            throws SQLException {
        return transaction.first(SELECT + " WHERE gamesessionid = ? AND id = ?",
                GameHunterProximityRepository::row, sessionId, id);
    }

    /** The member's active row, also one past its deadline that has not been marked ended yet. */
    public static Optional<GameState.HunterProximity> active(GameTransaction transaction, long sessionId,
                                                             long memberId) throws SQLException {
        return transaction.first(SELECT + " WHERE gamesessionid = ? AND activememberid = ?",
                GameHunterProximityRepository::row, sessionId, memberId);
    }

    /** The session's active rows, ordered by ID; some may be past their deadline. */
    public static List<GameState.HunterProximity> active(GameTransaction transaction, long sessionId)
            throws SQLException {
        return transaction.list(SELECT + " WHERE gamesessionid = ? AND state = ? ORDER BY id",
                GameHunterProximityRepository::row, sessionId, GameState.ACTIVE);
    }

    /** The joker a {@code jokerHunterProximity} request started. */
    public static Optional<GameState.HunterProximity> ofRequest(GameTransaction transaction, long sessionId,
                                                                long requestId) throws SQLException {
        return transaction.first(SELECT + " WHERE gamesessionid = ? AND requestid = ?",
                GameHunterProximityRepository::row, sessionId, requestId);
    }

    /**
     * Active rows and rows that ended at or after {@code since} (or whose deadline passed then), newest first by
     * start.
     */
    public static List<GameState.HunterProximity> since(GameTransaction transaction, long sessionId, Instant since)
            throws SQLException {
        return transaction.list(SELECT + " WHERE gamesessionid = ? AND (state = ? OR endedat >= ?)"
                + " ORDER BY startedat DESC, id DESC", GameHunterProximityRepository::row, sessionId,
                GameState.ACTIVE, since);
    }

    /** Inserts an active joker from now until {@code now + durationSeconds}. */
    public static long insert(GameTransaction transaction, long sessionId, long memberId, int durationSeconds,
                              Long requestId, long reservationId) throws SQLException {
        Instant now = transaction.now();
        return transaction.insert("INSERT INTO tc_game_hunter_proximity (gamesessionid, memberid, state, startedat,"
                + " deadline, durationseconds, requestid, reservationid, activememberid)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", sessionId, memberId, GameState.ACTIVE, now,
                now.plusSeconds(durationSeconds), durationSeconds, requestId, reservationId, memberId);
    }

    /**
     * An operator's change of an active row's length (API 16): it lasts {@code durationSeconds} from its start, so
     * its deadline moves to {@code startedAt + durationSeconds}. Its joker's reservation keeps its own duration.
     */
    public static void changeDuration(GameTransaction transaction, long sessionId, GameState.HunterProximity row,
                                      int durationSeconds) throws SQLException {
        transaction.update("UPDATE tc_game_hunter_proximity SET durationseconds = ?, deadline = ?"
                + " WHERE gamesessionid = ? AND id = ? AND state = ?", durationSeconds,
                row.startedAt().plusSeconds(durationSeconds), sessionId, row.id(), GameState.ACTIVE);
    }

    /**
     * Ends an active row with {@code reason}. A row ended at its deadline ends at the deadline, even when the server
     * marks it later; other reasons end it now.
     */
    public static void end(GameTransaction transaction, long sessionId, GameState.HunterProximity row, String reason)
            throws SQLException {
        Instant now = transaction.now();
        Instant ended = DEADLINE.equals(reason) && row.deadline().isBefore(now) ? row.deadline() : now;
        transaction.update("UPDATE tc_game_hunter_proximity SET state = ?, endedat = ?, endreason = ?,"
                + " activememberid = NULL WHERE gamesessionid = ? AND id = ? AND state = ?", GameState.ENDED, ended,
                reason, sessionId, row.id(), GameState.ACTIVE);
    }

}
