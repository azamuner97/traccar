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
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** SQL of tc_game_playing_fields and of the geofences behind it. */
public final class GamePlayingFieldRepository {

    private static final String APPLIES = "applies";
    private static final String SEES = "sees";

    /** The column with the use of each role. */
    private static final Map<String, String> USES = Map.of(GameMember.PLAYER, "playeruse",
            GameMember.SUPPORTER, "supporteruse", GameMember.HUNTER, "hunteruse");

    private static final String COLUMNS = "SELECT f.id, f.gamesessionid, f.geofenceid, f.geofencename, f.playeruse,"
            + " f.supporteruse, f.hunteruse, f.state, f.showat, f.activeat, f.shownat, f.activatedat, f.appliessince,"
            + " f.remindedat, f.revision, g.name, g.area FROM tc_game_playing_fields f ";
    private static final String OWNER = "SELECT gamesessionid FROM tc_game_playing_fields WHERE geofenceid = ?";
    private static final String GEOFENCES = "SELECT id, name, area, attributes FROM tc_geofences";

    /** A Traccar geofence; {@code attributes} is its JSON text or null. */
    record Geofence(long id, String name, String area, String attributes) {
    }

    private GamePlayingFieldRepository() {
    }

    private static List<String> roles(ResultSet rows, String use) throws SQLException {
        List<String> result = new ArrayList<>();
        for (String role : GamePlayingField.ROLES) {
            if (use.equals(rows.getString(USES.get(role)))) {
                result.add(role);
            }
        }
        return List.copyOf(result);
    }

    /** A field; one whose geofence is gone has the last known name and no area. */
    private static GamePlayingField row(ResultSet rows) throws SQLException {
        String name = rows.getString("name");
        return new GamePlayingField(rows.getLong("id"), rows.getLong("gamesessionid"),
                GameTransaction.longOrNull(rows, "geofenceid"), rows.getLong("revision"),
                name == null ? rows.getString("geofencename") : name, rows.getString("area"), roles(rows, APPLIES),
                roles(rows, SEES), rows.getString("state"), GameTime.get(rows, "showat"),
                GameTime.get(rows, "activeat"), GameTime.get(rows, "shownat"), GameTime.get(rows, "activatedat"),
                GameTime.get(rows, "appliessince"), GameTime.get(rows, "remindedat"));
    }

    // Fields ------------------------------------------------------------------------------------------------

    /** The session's fields whose geofence exists, by name. */
    static List<GamePlayingField> list(GameTransaction transaction, long sessionId) throws SQLException {
        List<GamePlayingField> result = new ArrayList<>(transaction.list(COLUMNS
                + "JOIN tc_geofences g ON g.id = f.geofenceid WHERE f.gamesessionid = ?",
                GamePlayingFieldRepository::row, sessionId));
        result.sort(Comparator.comparing(GamePlayingField::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(GamePlayingField::geofenceId));
        return result;
    }

    /** Every field of the session, also one whose geofence was deleted, by ID. */
    static List<GamePlayingField> all(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list(COLUMNS + "LEFT JOIN tc_geofences g ON g.id = f.geofenceid"
                + " WHERE f.gamesessionid = ? ORDER BY f.id", GamePlayingFieldRepository::row, sessionId);
    }

    /** The session that uses a geofence. */
    static Optional<Long> owner(GameTransaction transaction, long geofenceId) throws SQLException {
        return transaction.first(OWNER, rows -> rows.getLong(1), geofenceId);
    }

    /**
     * The session that uses a locked geofence now. A plain read can be as old as the transaction's first one, and
     * miss a session that took the geofence while this transaction waited for it. For an unused geofence MySQL locks
     * the gap in the index, so a transaction that takes one must not ask this: two of them would block each other.
     */
    static Optional<Long> currentOwner(GameTransaction transaction, long geofenceId) throws SQLException {
        return transaction.first(OWNER + " FOR UPDATE", rows -> rows.getLong(1), geofenceId);
    }

    /** The shown field that applies to a role next, if it has a time. */
    static Optional<GamePlayingField> next(GameTransaction transaction, long sessionId, String role)
            throws SQLException {
        return transaction.first(COLUMNS + "JOIN tc_geofences g ON g.id = f.geofenceid WHERE f.gamesessionid = ?"
                + " AND f.state = ? AND f." + USES.get(role) + " = ? AND f.activeat IS NOT NULL"
                + " ORDER BY f.activeat, f.id", GamePlayingFieldRepository::row, sessionId, GamePlayingField.SHOWN,
                APPLIES);
    }

    /** The open sessions with a field whose planned time has come, or whose geofence was deleted. */
    static List<Long> due(GameTransaction transaction, Instant now) throws SQLException {
        return transaction.list("SELECT DISTINCT f.gamesessionid FROM tc_game_playing_fields f"
                + " JOIN tc_game_sessions s ON s.id = f.gamesessionid WHERE s.phase = ? AND (f.geofenceid IS NULL"
                + " OR (f.state = ? AND f.showat <= ?) OR (f.state IN (?, ?) AND f.activeat <= ?))"
                + " ORDER BY f.gamesessionid",
                rows -> rows.getLong(1), GamePhaseService.OPEN, GamePlayingField.HIDDEN, now, GamePlayingField.HIDDEN,
                GamePlayingField.SHOWN, now);
    }

    private static String use(GamePlayingField field, String role) {
        return field.applies().contains(role) ? APPLIES : field.sees().contains(role) ? SEES : null;
    }

    static long insert(GameTransaction transaction, GamePlayingField field) throws SQLException {
        return transaction.insert("INSERT INTO tc_game_playing_fields (gamesessionid, geofenceid, geofencename,"
                + " playeruse, supporteruse, hunteruse, state, showat, activeat, revision)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", field.gameSessionId(), field.geofenceId(), field.name(),
                use(field, GameMember.PLAYER), use(field, GameMember.SUPPORTER), use(field, GameMember.HUNTER),
                field.state(), field.showAt(), field.activeAt(), field.revision());
    }

    static void update(GameTransaction transaction, GamePlayingField field) throws SQLException {
        transaction.update("UPDATE tc_game_playing_fields SET geofencename = ?, playeruse = ?, supporteruse = ?,"
                + " hunteruse = ?, state = ?, showat = ?, activeat = ?, shownat = ?, activatedat = ?,"
                + " appliessince = ?, remindedat = ?, revision = ? WHERE gamesessionid = ? AND id = ?", field.name(),
                use(field, GameMember.PLAYER), use(field, GameMember.SUPPORTER), use(field, GameMember.HUNTER),
                field.state(), field.showAt(), field.activeAt(), field.shownAt(), field.activatedAt(),
                field.appliesSince(), field.remindedAt(), field.revision(), field.gameSessionId(), field.id());
    }

    static void delete(GameTransaction transaction, GamePlayingField field) throws SQLException {
        transaction.update("DELETE FROM tc_game_playing_fields WHERE gamesessionid = ? AND id = ?",
                field.gameSessionId(), field.id());
    }

    // Geofences ---------------------------------------------------------------------------------------------

    private static Geofence geofence(ResultSet rows) throws SQLException {
        return new Geofence(rows.getLong("id"), rows.getString("name"), rows.getString("area"),
                rows.getString("attributes"));
    }

    /** The geofences no session uses. */
    static List<Geofence> unused(GameTransaction transaction) throws SQLException {
        return transaction.list(GEOFENCES + " WHERE id NOT IN (SELECT geofenceid FROM tc_game_playing_fields"
                + " WHERE geofenceid IS NOT NULL)", GamePlayingFieldRepository::geofence);
    }

    /**
     * Locks geofences and reads them as they are now: an edit or deletion in Traccar, which takes no session lock,
     * waits for the transaction or is already visible to it.
     */
    static List<Geofence> lockGeofences(GameTransaction transaction, List<Long> ids) throws SQLException {
        return ids.isEmpty() ? List.of() : transaction.list(GEOFENCES + " WHERE id IN ("
                + String.join(", ", Collections.nCopies(ids.size(), "?")) + ") ORDER BY id FOR UPDATE",
                GamePlayingFieldRepository::geofence, ids.toArray());
    }

    static void updateGeofence(GameTransaction transaction, Geofence geofence) throws SQLException {
        transaction.update("UPDATE tc_geofences SET name = ?, area = ?, attributes = ? WHERE id = ?",
                geofence.name(), geofence.area(), geofence.attributes(), geofence.id());
    }

    /** Deletes a geofence; its links go with it. */
    static void deleteGeofence(GameTransaction transaction, long id) throws SQLException {
        transaction.update("DELETE FROM tc_geofences WHERE id = ?", id);
    }

}
