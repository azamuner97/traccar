/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/** Member rows (tc_game_session_members) with their member state rows (tc_game_member_state). */
public final class GameMemberRepository {

    static final GameText NO_MEMBER = new GameText("This account does not take part in a game",
            "Dieses Konto nimmt an keinem Spiel teil");

    private static final String SELECT = "SELECT m.id, m.gamesessionid, m.role, m.number, m.displayname, m.userid,"
            + " m.openuserid, m.trackerid, m.state, m.createdat, m.retiredat, st.revision AS staterevision"
            + " FROM tc_game_session_members m LEFT JOIN tc_game_member_state st ON st.memberid = m.id";

    private GameMemberRepository() {
    }

    private static GameMember row(ResultSet rows) throws SQLException {
        return new GameMember(rows.getLong("id"), rows.getLong("gamesessionid"), rows.getString("role"),
                rows.getInt("number"), rows.getString("displayname"), GameTransaction.longOrNull(rows, "userid"),
                GameTransaction.longOrNull(rows, "openuserid"), GameTransaction.longOrNull(rows, "trackerid"),
                rows.getString("state"), GameTime.get(rows, "createdat"), GameTime.get(rows, "retiredat"),
                GameTransaction.longOrNull(rows, "staterevision"));
    }

    public static Optional<GameMember> find(GameTransaction transaction, long sessionId, long memberId)
            throws SQLException {
        return transaction.first(SELECT + " WHERE m.gamesessionid = ? AND m.id = ?", GameMemberRepository::row,
                sessionId, memberId);
    }

    /**
     * The calling member, read again inside a write that holds the session lock: still played by the account it was
     * resolved from. A rebinding, a retirement or a closing that committed meanwhile leaves the account without
     * membership (403), so it never acts for a member it no longer has.
     */
    public static GameMember caller(GameTransaction transaction, GameMember resolved) throws SQLException {
        return find(transaction, resolved.gameSessionId(), resolved.id())
                .filter(member -> member.openUserId() != null && member.openUserId().equals(resolved.openUserId()))
                .orElseThrow(() -> GameErrors.forbidden(NO_MEMBER));
    }

    public static List<GameMember> list(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list(SELECT + " WHERE m.gamesessionid = ? ORDER BY m.id", GameMemberRepository::row,
                sessionId);
    }

    /** The active hunters of a session, who share the speedhunt pool. */
    public static List<Long> hunters(GameTransaction transaction, long sessionId) throws SQLException {
        return withRole(transaction, sessionId, GameMember.HUNTER);
    }

    /** The IDs of a session's active members of a role. */
    public static List<Long> withRole(GameTransaction transaction, long sessionId, String role) throws SQLException {
        return transaction.list("SELECT id FROM tc_game_session_members WHERE gamesessionid = ? AND role = ?"
                + " AND state = ? ORDER BY id", rows -> rows.getLong(1), sessionId, role, GameMember.ACTIVE);
    }

    public static List<Long> memberIds(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list("SELECT id FROM tc_game_session_members WHERE gamesessionid = ? ORDER BY id",
                rows -> rows.getLong(1), sessionId);
    }

    /**
     * The member an account plays now: in the open session it takes part in; at most one exists. Prepared and closed
     * sessions do not count, so such an account is answered like one without any membership.
     */
    public static Optional<GameMember> byUser(GameTransaction transaction, long userId) throws SQLException {
        return transaction.first(SELECT + " WHERE m.openuserid = ?", GameMemberRepository::row, userId);
    }

    /** The member of a session a tracker belongs to, also a retired one; at most one exists. */
    public static Optional<GameMember> byTracker(GameTransaction transaction, long sessionId, long trackerId)
            throws SQLException {
        return transaction.first(SELECT + " WHERE m.gamesessionid = ? AND m.trackerid = ?",
                GameMemberRepository::row, sessionId, trackerId);
    }

    /** Whether a role number was ever used in a session, by an active or a retired member. */
    public static boolean numberUsed(GameTransaction transaction, long sessionId, String role, int number)
            throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_game_session_members"
                + " WHERE gamesessionid = ? AND role = ? AND number = ?", sessionId, role, number);
    }

    /** The next number of a role that was never used in a session. */
    public static int nextNumber(GameTransaction transaction, long sessionId, String role) throws SQLException {
        return transaction.first("SELECT MAX(number) FROM tc_game_session_members WHERE gamesessionid = ? AND role = ?",
                rows -> rows.getInt(1), sessionId, role).orElse(0) + 1;
    }

    /** Inserts an active member without bindings, with a member state row for players and supporters. */
    public static long insert(GameTransaction transaction, long sessionId, String role, int number, String displayName)
            throws SQLException {
        long id = transaction.insert("INSERT INTO tc_game_session_members"
                + " (gamesessionid, role, number, displayname, state, createdat) VALUES (?, ?, ?, ?, ?, ?)",
                sessionId, role, number, displayName, GameMember.ACTIVE, transaction.now());
        Long revision = null;
        if (GameMember.hasState(role)) {
            transaction.update("INSERT INTO tc_game_member_state (memberid, gamesessionid, revision, updatedat)"
                    + " VALUES (?, ?, 1, ?)", id, sessionId, transaction.now());
            revision = 1L;
        }
        transaction.createdMember(id, revision);
        return id;
    }

    public static void setUser(GameTransaction transaction, long sessionId, long memberId, Long userId)
            throws SQLException {
        transaction.update("UPDATE tc_game_session_members SET userid = ? WHERE gamesessionid = ? AND id = ?",
                userId, sessionId, memberId);
    }

    public static void setTracker(GameTransaction transaction, long sessionId, long memberId, Long trackerId)
            throws SQLException {
        transaction.update("UPDATE tc_game_session_members SET trackerid = ? WHERE gamesessionid = ? AND id = ?",
                trackerId, sessionId, memberId);
    }

    public static void setDisplayName(GameTransaction transaction, long sessionId, long memberId, String displayName)
            throws SQLException {
        transaction.update("UPDATE tc_game_session_members SET displayname = ? WHERE gamesessionid = ? AND id = ?",
                displayName, sessionId, memberId);
    }

    /** The active member of a session an account is bound to, in every phase; at most one exists. */
    public static Optional<GameMember> bound(GameTransaction transaction, long sessionId, long userId)
            throws SQLException {
        return transaction.first(SELECT + " WHERE m.gamesessionid = ? AND m.userid = ?", GameMemberRepository::row,
                sessionId, userId);
    }

    /** Retires a member: its account is cleared; its tracker, state and history stay for the review. */
    public static void retire(GameTransaction transaction, long sessionId, long memberId) throws SQLException {
        transaction.update("UPDATE tc_game_session_members SET state = ?, retiredat = ?, userid = NULL"
                + " WHERE gamesessionid = ? AND id = ?",
                GameMember.RETIRED, transaction.now(), sessionId, memberId);
    }

    /** An account's label in histories and events: its name, or its email when the name is blank. */
    /**
     * The session's group name per role (player, supporter, hunter): the Traccar group the Tool registered for it.
     * A role without a group (or with a blank name) is absent; the spectator has none.
     */
    public static java.util.Map<String, String> groupNames(GameTransaction transaction, long sessionId)
            throws SQLException {
        java.util.Map<String, String> groups = new java.util.TreeMap<>();
        transaction.list("SELECT r.purpose, g.name FROM tc_game_session_groups r JOIN tc_groups g ON g.id = r.groupid"
                + " WHERE r.gamesessionid = ? AND r.memberid IS NULL AND r.purpose IN (?, ?, ?)",
                rows -> new String[] {rows.getString(1), rows.getString(2)},
                sessionId, GameMember.PLAYER, GameMember.SUPPORTER, GameMember.HUNTER).forEach(row -> {
                    if (row[1] != null && !row[1].isBlank()) {
                        groups.put(row[0], row[1].strip());
                    }
                });
        return groups;
    }

    /** "Anarchist:in 3": the member's group name and number; the capitalised role without a group. */
    public static String groupLabel(java.util.Map<String, String> groups, GameMember member) {
        String group = groups.get(member.role());
        String role = member.role().substring(0, 1).toUpperCase() + member.role().substring(1);
        return (group == null ? role : group) + " " + member.number();
    }

    /** The hunters' group name ("Tschugger") inside a sentence, else {@code fallback} ("hunters", "hunter"). */
    public static String hunters(GameTransaction transaction, long sessionId, String fallback) throws SQLException {
        return groupNames(transaction, sessionId).getOrDefault(GameMember.HUNTER, fallback);
    }

    /** {@link #groupLabel(java.util.Map, GameMember)} of one member, for messages. */
    public static String groupLabel(GameTransaction transaction, GameMember member) throws SQLException {
        return groupLabel(groupNames(transaction, member.gameSessionId()), member);
    }

    public static Optional<String> userLabel(GameTransaction transaction, long userId) throws SQLException {
        return transaction.first("SELECT name, email FROM tc_users WHERE id = ?", rows -> {
            String name = rows.getString("name");
            return GameJokerRepository.clip(name == null || name.isBlank() ? rows.getString("email") : name, 128);
        }, userId);
    }

    public static boolean userExists(GameTransaction transaction, long userId) throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_users WHERE id = ?", userId);
    }

    /** Locks an account until the transaction ends, and says whether it exists. Lock several in ascending order. */
    static boolean lockUser(GameTransaction transaction, long userId) throws SQLException {
        return transaction.exists("SELECT id FROM tc_users WHERE id = ? FOR UPDATE", userId);
    }

    public static boolean deviceExists(GameTransaction transaction, long deviceId) throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_devices WHERE id = ?", deviceId);
    }

}
