/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.ws.rs.ForbiddenException;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Who plays which member: the marker {@code openuserid} of the member rows, and the history of it
 * (tc_game_member_accounts). Both change together, so the marker is set exactly while a session is open and the member
 * is active and bound, and each such time is one history row.
 *
 * <p>The marker is unique, so an account takes part in one open session at a time. The names of who is elsewhere are
 * read first; a session that opens at the same moment is stopped by the unique key, without names.
 */
final class GameMemberAccounts {

    /** The session an account played in last. */
    record LastSession(long id, String name, String phase, Instant closedAt) {
    }

    private GameMemberAccounts() {
    }

    /** The accounts that play in a session now. */
    static Set<Long> playing(GameTransaction transaction, long sessionId) throws SQLException {
        return new HashSet<>(transaction.list("SELECT openuserid FROM tc_game_session_members"
                + " WHERE gamesessionid = ? AND openuserid IS NOT NULL", rows -> rows.getLong(1), sessionId));
    }

    /** The accounts that see the trackers of a session or their copies: who plays in it now, and administrators. */
    static Set<Long> viewers(GameTransaction transaction, long sessionId) throws SQLException {
        Set<Long> result = playing(transaction, sessionId);
        result.addAll(transaction.list("SELECT id FROM tc_users WHERE administrator = TRUE",
                rows -> rows.getLong(1)));
        return result;
    }

    /** The accounts that have ever played each member of the session, those who play now included. */
    static Map<Long, List<Long>> everPlayed(GameTransaction transaction, long sessionId) throws SQLException {
        Map<Long, List<Long>> result = new HashMap<>();
        transaction.list("SELECT DISTINCT memberid, userid FROM tc_game_member_accounts WHERE gamesessionid = ?"
                + " AND userid IS NOT NULL ORDER BY memberid, userid",
                rows -> result.computeIfAbsent(rows.getLong(1), member -> new ArrayList<>()).add(rows.getLong(2)),
                sessionId);
        return result;
    }

    /** Refuses accounts that play in another open session (409), naming them. */
    static void checkFree(GameTransaction transaction, long sessionId, Collection<Long> accounts)
            throws SQLException {
        List<GameErrors.PersonElsewhere> people = new ArrayList<>();
        for (long account : new TreeSet<>(accounts)) {
            Optional<String> session = transaction.first("SELECT s.name FROM tc_game_session_members m"
                    + " JOIN tc_game_sessions s ON s.id = m.gamesessionid WHERE m.openuserid = ? AND s.id <> ?",
                    rows -> rows.getString(1), account, sessionId);
            if (session.isPresent()) {
                people.add(new GameErrors.PersonElsewhere(
                        GameMemberRepository.userLabel(transaction, account).orElse(""), session.get()));
            }
        }
        if (!people.isEmpty()) {
            throw GameErrors.peopleInOtherSession(people);
        }
    }

    /**
     * An account starts to play a member of an open session. Several accounts start in ascending order, so two
     * sessions that open at the same moment wait for each other instead of blocking each other.
     */
    static void begin(GameTransaction transaction, long sessionId, long memberId, long account) throws SQLException {
        try {
            transaction.update("UPDATE tc_game_session_members SET openuserid = ? WHERE gamesessionid = ? AND id = ?",
                    account, sessionId, memberId);
        } catch (SQLException error) {
            if (GameErrors.constraintViolation(error)) {
                throw GameErrors.peopleInOtherSession(List.of());
            }
            throw error;
        }
        transaction.insert("INSERT INTO tc_game_member_accounts (gamesessionid, memberid, userid, accountname, boundat)"
                + " VALUES (?, ?, ?, ?, ?)", sessionId, memberId, account,
                GameMemberRepository.userLabel(transaction, account).orElse(""), transaction.now());
    }

    /** Nobody plays the member any more, also when its account was deleted in Traccar meanwhile. */
    static void end(GameTransaction transaction, long sessionId, long memberId) throws SQLException {
        transaction.update("UPDATE tc_game_session_members SET openuserid = NULL WHERE gamesessionid = ? AND id = ?",
                sessionId, memberId);
        transaction.update("UPDATE tc_game_member_accounts SET unboundat = ?"
                + " WHERE gamesessionid = ? AND memberid = ? AND unboundat IS NULL", transaction.now(), sessionId,
                memberId);
    }

    /** Nobody plays a member of the session any more. */
    static void endAll(GameTransaction transaction, long sessionId) throws SQLException {
        transaction.update("UPDATE tc_game_session_members SET openuserid = NULL WHERE gamesessionid = ?"
                + " AND openuserid IS NOT NULL", sessionId);
        transaction.update("UPDATE tc_game_member_accounts SET unboundat = ? WHERE gamesessionid = ?"
                + " AND unboundat IS NULL", transaction.now(), sessionId);
    }

    /** The session of the account's newest history row. */
    private static Optional<LastSession> lastSession(GameTransaction transaction, long account) throws SQLException {
        return transaction.first("SELECT s.id, s.name, s.phase, s.closedat FROM tc_game_member_accounts a"
                + " JOIN tc_game_sessions s ON s.id = a.gamesessionid WHERE a.userid = ?"
                + " ORDER BY a.boundat DESC, a.id DESC", rows -> new LastSession(rows.getLong("id"),
                        rows.getString("name"),
                        rows.getString("phase"), GameTime.get(rows, "closedat")), account);
    }
    /** The session the account played in last, if it is closed. */
    static Optional<LastSession> closedSession(GameTransaction transaction, long account) throws SQLException {
        return lastSession(transaction, account).filter(session -> GamePhaseService.CLOSED.equals(session.phase()));
    }

    /** Why an account that plays in no open session is refused; one of a prepared session is not told of it. */
    static ForbiddenException noGame(GameTransaction transaction, long account) throws SQLException {
        return closedSession(transaction, account)
                .map(session -> GameErrors.closed(session.name(), session.closedAt()))
                .orElseGet(() -> GameErrors.noGame(GameMemberRepository.NO_MEMBER));
    }

}
