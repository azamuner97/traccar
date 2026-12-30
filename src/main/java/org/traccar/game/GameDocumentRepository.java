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

/** Component checkpoints of a session (tc_game_session_checkpoints). Revision 0 means that one does not exist yet. */
public final class GameDocumentRepository {

    /** A stored checkpoint row. */
    public record CheckpointRow(String component, int schemaVersion, long revision, String document,
                                Instant updatedAt) {
    }

    private GameDocumentRepository() {
    }

    // Checkpoints -------------------------------------------------------------------------------------------

    private static final String CHECKPOINTS = "SELECT component, schemaversion, revision, document, updatedat"
            + " FROM tc_game_session_checkpoints";

    private static CheckpointRow checkpoint(java.sql.ResultSet rows) throws SQLException {
        return new CheckpointRow(rows.getString("component"), rows.getInt("schemaversion"), rows.getLong("revision"),
                rows.getString("document"), GameTime.get(rows, "updatedat"));
    }

    public static Optional<CheckpointRow> checkpoint(GameTransaction transaction, long sessionId, String component)
            throws SQLException {
        return transaction.first(CHECKPOINTS + " WHERE gamesessionid = ? AND component = ?",
                GameDocumentRepository::checkpoint, sessionId, component);
    }

    public static List<CheckpointRow> checkpoints(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list(CHECKPOINTS + " WHERE gamesessionid = ? ORDER BY component",
                GameDocumentRepository::checkpoint, sessionId);
    }

    public static void putCheckpoint(GameTransaction transaction, long sessionId, String component, long revision,
                                     int schemaVersion, String document) throws SQLException {
        if (transaction.update("UPDATE tc_game_session_checkpoints SET revision = ?, schemaversion = ?, document = ?,"
                + " updatedat = ? WHERE gamesessionid = ? AND component = ?",
                revision, schemaVersion, document, transaction.now(), sessionId, component) == 0) {
            transaction.update("INSERT INTO tc_game_session_checkpoints"
                    + " (gamesessionid, component, schemaversion, revision, document, updatedat)"
                    + " VALUES (?, ?, ?, ?, ?, ?)", sessionId, component, schemaVersion, revision, document,
                    transaction.now());
        }
    }

    public static int deleteCheckpoint(GameTransaction transaction, long sessionId, String component)
            throws SQLException {
        return transaction.update("DELETE FROM tc_game_session_checkpoints WHERE gamesessionid = ? AND component = ?",
                sessionId, component);
    }

}
