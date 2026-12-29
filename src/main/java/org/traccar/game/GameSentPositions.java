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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Rows of the ping log, tc_game_sent_positions: every location that {@link GamePositions} wrote to a copy, one row per
 * ping and receiving group (per hunter and recipient for relays), written in the same transaction as the copy.
 *
 * <p>The log holds every path, but a member may read only the pings of {@link #KINDS}. Every read here serves a member
 * and goes through {@link #OWN}, so this is the only place that decides what they see. A speedhunt ping must stay
 * invisible in every respect, because nobody may learn that they are or were the target.
 */
final class GameSentPositions {

    /** Whose coordinate a fake was. */
    static final String JOKER = "joker";
    static final String OPERATOR = "operator";

    /** The paths a member sees of themselves, with the kind they are shown as. Any other path is hidden. */
    private static final Map<String, String> KINDS = Map.of(
            GamePingEngine.TIMETABLE, "silenthunt",
            GamePingEngine.MANUAL, "manual",
            GamePingEngine.LIVE, "live",
            GamePingEngine.GEOFENCE_LIVE, "outside",
            GamePingEngine.PENALTY, "penalty");

    private static final String OWN = " WHERE s.gamesessionid = ? AND s.sourcememberid = ?"
            + " AND s.destinationrole IN ('hunter', 'player', 'supporter') AND s.path IN ("
            + KINDS.keySet().stream().sorted().map(path -> "'" + path + "'").collect(Collectors.joining(", ")) + ")";

    private static final String SELECT = "SELECT s.id, s.destinationrole, s.path, s.liveuploadid, s.firstid, s.fake,"
            + " s.latitude, s.longitude, s.fixtime, s.sentat, u.startedat, u.endedat FROM tc_game_sent_positions s"
            + " LEFT JOIN tc_game_live_uploads u ON u.gamesessionid = s.gamesessionid AND u.id = s.liveuploadid";

    /**
     * A location that a group received. {@code located} is the time of the location; {@code liveStartedAt} and
     * {@code liveEndedAt} are those of the live upload that sent it, if one did.
     */
    record Sent(long id, String role, String path, Long liveUploadId, Long firstId, boolean fake, double latitude,
                double longitude, Instant located, Instant sentAt, Instant liveStartedAt, Instant liveEndedAt) {

        String kind() {
            return KINDS.get(path);
        }

        boolean live() {
            return liveUploadId != null;
        }

        /** The ping, the same for every group that received it. */
        long ping() {
            return firstId == null ? id : firstId;
        }
    }

    private GameSentPositions() {
    }

    /** Whether a member sees their own pings on this path. */
    static boolean visible(String path) {
        return KINDS.containsKey(path);
    }

    // Writing -----------------------------------------------------------------------------------------------

    /** One ping of a member while it is written; its rows name the first one of the same path. */
    static final class Ping {
        private final GameTransaction transaction;
        private final long sessionId;
        private final long sourceMemberId;
        private final Long liveUploadId;
        /** By path, so that no visible row depends on a hidden one. */
        private final Map<String, Long> first = new HashMap<>();

        Ping(GameTransaction transaction, long sessionId, long sourceMemberId, Long liveUploadId) {
            this.transaction = transaction;
            this.sessionId = sessionId;
            this.sourceMemberId = sourceMemberId;
            this.liveUploadId = liveUploadId;
        }

        /**
         * Logs what one group ({@code role}) or one member received. {@code located} is the fix time of the real
         * location; without one, as for a fake, the location counts as of now, and none lies in the future.
         */
        void write(String path, String role, Long memberId, double latitude, double longitude, Instant located,
                   String fake) throws SQLException {
            Instant now = transaction.now();
            long id = transaction.insert("INSERT INTO tc_game_sent_positions (gamesessionid, sourcememberid,"
                    + " destinationrole, destinationmemberid, path, liveuploadid, firstid, fake, latitude, longitude,"
                    + " fixtime, sentat) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", sessionId, sourceMemberId, role,
                    memberId, path, liveUploadId, first.get(path), fake, latitude, longitude,
                    located == null || located.isAfter(now) ? now : located, now);
            first.putIfAbsent(path, id);
        }
    }

    // Reading for the member ---------------------------------------------------------------------------------

    private static Sent row(ResultSet rows) throws SQLException {
        return new Sent(rows.getLong("id"), rows.getString("destinationrole"), rows.getString("path"),
                GameTransaction.longOrNull(rows, "liveuploadid"), GameTransaction.longOrNull(rows, "firstid"),
                rows.getString("fake") != null, rows.getDouble("latitude"), rows.getDouble("longitude"),
                GameTime.get(rows, "fixtime"), GameTime.get(rows, "sentat"), GameTime.get(rows, "startedat"),
                GameTime.get(rows, "endedat"));
    }

    /**
     * The last rows of each combination of {@code columns}: one statement finds the time of each, the other reads the
     * rows by it. An index holds the grouped columns in this order and then {@code sentat}. MySQL can only skip the
     * many rows of a live ping if the grouping starts with the first column of the index, so the two constant ones
     * are named as well.
     */
    private static List<Sent> last(GameTransaction transaction, GameMember member, String condition,
                                   String... columns) throws SQLException {
        String grouped = "s." + String.join(", s.", columns);
        List<Object> params = new ArrayList<>(List.of(member.gameSessionId(), member.id()));
        List<String> keys = transaction.list("SELECT " + grouped + ", MAX(s.sentat) AS newest"
                + " FROM tc_game_sent_positions s" + OWN + condition
                + " GROUP BY s.gamesessionid, s.sourcememberid, " + grouped, rows -> {
                    for (String column : columns) {
                        params.add(rows.getObject(column));
                    }
                    params.add(GameTime.get(rows, "newest"));
                    return "(" + "?, ".repeat(columns.length) + "?)";
                }, member.gameSessionId(), member.id());
        return keys.isEmpty() ? List.of() : transaction.list(SELECT + OWN + condition + " AND (" + grouped
                + ", s.sentat) IN (" + String.join(", ", keys) + ") ORDER BY s.liveuploadid DESC, s.id DESC",
                GameSentPositions::row, params.toArray());
    }

    /** The newest rows per group and path. */
    static List<Sent> newest(GameTransaction transaction, GameMember member) throws SQLException {
        return last(transaction, member, "", "destinationrole", "path");
    }

    /** The last rows of each live upload per group. */
    static List<Sent> live(GameTransaction transaction, GameMember member) throws SQLException {
        return last(transaction, member, " AND s.liveuploadid IS NOT NULL", "liveuploadid", "path",
                "destinationrole");
    }

    private static final String SINGLE = " AND s.liveuploadid IS NULL";

    private static Object[] params(GameMember member, Instant... times) {
        List<Object> result = new ArrayList<>(List.of(member.gameSessionId(), member.id()));
        for (Instant time : times) {
            if (time != null) {
                result.add(time);
            }
        }
        return result.toArray();
    }

    /** When single pings were sent, newest first: at most {@code count}, before {@code before} if given. */
    static List<Instant> singleTimes(GameTransaction transaction, GameMember member, Instant before, int count)
            throws SQLException {
        return transaction.list("SELECT s.sentat FROM tc_game_sent_positions s" + OWN + SINGLE
                + " AND s.firstid IS NULL" + (before == null ? "" : " AND s.sentat < ?") + " ORDER BY s.sentat DESC",
                count, rows -> GameTime.get(rows, "sentat"), params(member, before));
    }

    /** The single pings since {@code from} and before {@code before}, each if given. */
    static List<Sent> singles(GameTransaction transaction, GameMember member, Instant from, Instant before)
            throws SQLException {
        return transaction.list(SELECT + OWN + SINGLE + (from == null ? "" : " AND s.sentat >= ?")
                + (before == null ? "" : " AND s.sentat < ?") + " ORDER BY s.sentat DESC, s.id DESC",
                GameSentPositions::row, params(member, from, before));
    }

    /** Every location sent in a span of time (both ends included), in the order of sending. */
    static List<Sent> between(GameTransaction transaction, GameMember member, Instant from, Instant to)
            throws SQLException {
        return transaction.list(SELECT + OWN + " AND s.sentat >= ? AND s.sentat <= ? ORDER BY s.sentat, s.id",
                GameSentPositions::row, params(member, from, to));
    }

}
