/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * When a session's game ran (tc_game_run_periods): {@link GameExecutionService} writes a period in the transaction
 * that starts or stops the game. A session has at most one open period, the one of its running game.
 */
public final class GameRunPeriods {

    private GameRunPeriods() {
    }

    /** The run periods of the current game (since the last reset), oldest first. */
    public static List<GameTransport.RunPeriod> list(GameTransaction transaction, long sessionId)
            throws SQLException {
        return transaction.list("SELECT startedat, stoppedat FROM tc_game_run_periods WHERE gamesessionid = ?"
                + " ORDER BY startedat, id", rows -> new GameTransport.RunPeriod(GameTime.get(rows, "startedat"),
                        GameTime.get(rows, "stoppedat")), sessionId);
    }

    /** The game starts now. */
    static void start(GameTransaction transaction, long sessionId) throws SQLException {
        transaction.update("INSERT INTO tc_game_run_periods (gamesessionid, startedat) VALUES (?, ?)", sessionId,
                transaction.now());
    }

    /** The game stops now; a start that committed while this transaction waited may be later than its time. */
    static void stop(GameTransaction transaction, long sessionId) throws SQLException {
        Optional<Instant> started = transaction.first("SELECT startedat FROM tc_game_run_periods"
                + " WHERE gamesessionid = ? AND stoppedat IS NULL", rows -> GameTime.get(rows, "startedat"),
                sessionId);
        if (started.isPresent()) {
            Instant now = transaction.now();
            transaction.update("UPDATE tc_game_run_periods SET stoppedat = ? WHERE gamesessionid = ?"
                    + " AND stoppedat IS NULL", now.isBefore(started.get()) ? started.get() : now, sessionId);
        }
    }

}
