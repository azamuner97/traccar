/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

/**
 * Who sees whose real trackers instead of their copies in a session (tc_game_session_access): eight switches, all off
 * without a row. {@link GameMemberAccess} turns them into links.
 */
final class GameSessionAccess {

    /** Members of the role {@code viewer} see the real trackers of the role {@code target}. */
    record Switch(String viewer, String target) {
    }

    private GameSessionAccess() {
    }

    /** The switches that are on. */
    static Set<Switch> read(GameTransaction transaction, long sessionId) throws SQLException {
        return new HashSet<>(transaction.list("SELECT viewerrole, targetrole FROM tc_game_session_access"
                + " WHERE gamesessionid = ?", rows -> new Switch(rows.getString(1), rows.getString(2)), sessionId));
    }

    /** Makes these switches the ones that are on. The links follow with {@link GameMemberAccess#sync}. */
    static void replace(GameTransaction transaction, long sessionId, Set<Switch> switches) throws SQLException {
        transaction.update("DELETE FROM tc_game_session_access WHERE gamesessionid = ?", sessionId);
        for (Switch item : switches) {
            transaction.update("INSERT INTO tc_game_session_access (gamesessionid, viewerrole, targetrole)"
                    + " VALUES (?, ?, ?)", sessionId, item.viewer(), item.target());
        }
    }

}
