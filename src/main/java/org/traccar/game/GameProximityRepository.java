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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Proximity rows of data model 2: the publication state (tc_game_proximity_state), temporary access grants
 * (tc_game_proximity_grants), circles (tc_game_proximity_circles, tc_game_proximity_circle_members) and the
 * monitoring rows of members (tc_game_monitoring_members) that the Tool publishes with them.
 *
 * <p>A grant names its recipient and target members and keeps the resolved {@code userid} and {@code deviceid}: the
 * access columns that Traccar's permission union reads. Its {@code phase}, {@code deadline} and
 * {@code remainingseconds} are the episode's state as the Tool published it.
 */
public final class GameProximityRepository {

    /**
     * The content hash of a state whose grants the server revoked after a binding change. It never equals the hash
     * of published content, so a retry of the publication made before the revocation cannot pass as already
     * applied.
     */
    public static final String REVOKED = "revoked";

    public record State(long revision, String contentHash, Instant updatedAt) {
    }

    public record Grant(String episodeId, long recipientMemberId, long targetMemberId, long userId, long deviceId,
                        Instant expiresAt, String phase, Instant deadline, Integer remainingSeconds) {
    }

    public record Circle(String circleId, double latitude, double longitude, double diameterMeters,
                         Instant expiresAt) {
    }

    /**
     * A member outside the playing field ({@code outsideSince}), without a fresh fix ({@code location}), or with the
     * hunters inside their hunter proximity joker's alert radius ({@code huntersInside}, above 0 since
     * {@code huntersInsideSince}; {@code huntersOutdated} with that count when a hunter's location is old).
     */
    public record Member(long memberId, Instant outsideSince, Instant liveAt, String location, Instant lastFixAt,
                         Instant expiresAt, Integer huntersInside, Instant huntersInsideSince,
                         Boolean huntersOutdated) {

        /** Whether the row says something about the playing field or the GPS, not only the hunters inside. */
        public boolean monitored() {
            return outsideSince != null || location != null;
        }
    }

    private GameProximityRepository() {
    }

    public static Optional<State> state(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.first("SELECT revision, contenthash, updatedat FROM tc_game_proximity_state"
                + " WHERE gamesessionid = ?", rows -> new State(rows.getLong(1), rows.getString(2),
                        GameTime.get(rows, "updatedat")), sessionId);
    }

    public static void putState(GameTransaction transaction, long sessionId, long revision, String contentHash)
            throws SQLException {
        // An update without a row locks the gap in MySQL, and two sessions that insert their first row then deadlock.
        if (state(transaction, sessionId).isPresent()) {
            transaction.update("UPDATE tc_game_proximity_state SET revision = ?, contenthash = ?, updatedat = ?"
                    + " WHERE gamesessionid = ?", revision, contentHash, transaction.now(), sessionId);
        } else {
            transaction.update("INSERT INTO tc_game_proximity_state (gamesessionid, revision, contenthash, updatedat)"
                    + " VALUES (?, ?, ?, ?)", sessionId, revision, contentHash, transaction.now());
        }
    }

    private static Integer intOrNull(ResultSet rows, String column) throws SQLException {
        int value = rows.getInt(column);
        return rows.wasNull() ? null : value;
    }

    private static Boolean booleanOrNull(ResultSet rows, String column) throws SQLException {
        boolean value = rows.getBoolean(column);
        return rows.wasNull() ? null : value;
    }

    /** Grants of a session that have not expired at {@code now}, or all of them when {@code now} is null. */
    public static List<Grant> grants(GameTransaction transaction, long sessionId, Instant now) throws SQLException {
        return transaction.list("SELECT episodeid, recipientmemberid, targetmemberid, userid, deviceid, expiresat,"
                + " phase, deadline, remainingseconds FROM tc_game_proximity_grants WHERE gamesessionid = ?"
                + (now == null ? "" : " AND expiresat > ?") + " ORDER BY episodeid, recipientmemberid",
                rows -> new Grant(rows.getString(1), rows.getLong(2), rows.getLong(3), rows.getLong(4),
                        rows.getLong(5), GameTime.get(rows, "expiresat"), rows.getString("phase"),
                        GameTime.get(rows, "deadline"), intOrNull(rows, "remainingseconds")),
                now == null ? new Object[] {sessionId} : new Object[] {sessionId, now});
    }

    public static List<Circle> circles(GameTransaction transaction, long sessionId, Instant now) throws SQLException {
        return transaction.list("SELECT circleid, latitude, longitude, diametermeters, expiresat"
                + " FROM tc_game_proximity_circles WHERE gamesessionid = ? AND expiresat > ? ORDER BY circleid",
                rows -> new Circle(rows.getString(1), rows.getDouble(2), rows.getDouble(3), rows.getDouble(4),
                        GameTime.get(rows, "expiresat")), sessionId, now);
    }

    public static List<Long> circleMembers(GameTransaction transaction, long sessionId, String circleId)
            throws SQLException {
        return transaction.list("SELECT memberid FROM tc_game_proximity_circle_members WHERE gamesessionid = ?"
                + " AND circleid = ? ORDER BY memberid", rows -> rows.getLong(1), sessionId, circleId);
    }

    /** The members of a session's circles that have not expired at {@code now}: hunters see them approximately. */
    public static Set<Long> exposed(GameTransaction transaction, long sessionId, Instant now) throws SQLException {
        return new LinkedHashSet<>(transaction.list("SELECT DISTINCT m.memberid FROM tc_game_proximity_circle_members m"
                + " INNER JOIN tc_game_proximity_circles c ON c.gamesessionid = m.gamesessionid"
                + " AND c.circleid = m.circleid WHERE m.gamesessionid = ? AND c.expiresat > ? ORDER BY m.memberid",
                rows -> rows.getLong(1), sessionId, now));
    }

    /** Monitoring rows of a session that have not expired at {@code now}, by member. */
    public static List<Member> members(GameTransaction transaction, long sessionId, Instant now)
            throws SQLException {
        return transaction.list("SELECT memberid, outsidesince, liveat, location, lastfixat, expiresat, huntersinside,"
                + " huntersinsidesince, huntersoutdated FROM tc_game_monitoring_members"
                + " WHERE gamesessionid = ? AND expiresat > ?"
                + " ORDER BY memberid",
                rows -> new Member(rows.getLong("memberid"), GameTime.get(rows, "outsidesince"),
                        GameTime.get(rows, "liveat"), rows.getString("location"), GameTime.get(rows, "lastfixat"),
                        GameTime.get(rows, "expiresat"), intOrNull(rows, "huntersinside"),
                        GameTime.get(rows, "huntersinsidesince"), booleanOrNull(rows, "huntersoutdated")),
                sessionId, now);
    }

    /** Deletes the grants, circles and monitoring rows of a session. */
    public static void clear(GameTransaction transaction, long sessionId) throws SQLException {
        transaction.update("DELETE FROM tc_game_proximity_grants WHERE gamesessionid = ?", sessionId);
        transaction.update("DELETE FROM tc_game_proximity_circle_members WHERE gamesessionid = ?", sessionId);
        transaction.update("DELETE FROM tc_game_proximity_circles WHERE gamesessionid = ?", sessionId);
        transaction.update("DELETE FROM tc_game_monitoring_members WHERE gamesessionid = ?", sessionId);
    }

    public static void insertGrant(GameTransaction transaction, long sessionId, Grant grant) throws SQLException {
        transaction.update("INSERT INTO tc_game_proximity_grants (gamesessionid, recipientmemberid, targetmemberid,"
                + " episodeid, userid, deviceid, expiresat, phase, deadline, remainingseconds)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", sessionId, grant.recipientMemberId(),
                grant.targetMemberId(), grant.episodeId(), grant.userId(), grant.deviceId(), grant.expiresAt(),
                grant.phase(), grant.deadline(), grant.remainingSeconds());
    }

    public static void insertMember(GameTransaction transaction, long sessionId, Member member) throws SQLException {
        transaction.update("INSERT INTO tc_game_monitoring_members (gamesessionid, memberid, outsidesince, liveat,"
                + " location, lastfixat, expiresat, huntersinside, huntersinsidesince, huntersoutdated)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", sessionId, member.memberId(), member.outsideSince(),
                member.liveAt(), member.location(), member.lastFixAt(), member.expiresAt(), member.huntersInside(),
                member.huntersInsideSince(), member.huntersOutdated());
    }

    public static void insertCircle(GameTransaction transaction, long sessionId, Circle circle, List<Long> members)
            throws SQLException {
        transaction.update("INSERT INTO tc_game_proximity_circles (gamesessionid, circleid, latitude, longitude,"
                + " diametermeters, expiresat) VALUES (?, ?, ?, ?, ?, ?)", sessionId, circle.circleId(),
                circle.latitude(), circle.longitude(), circle.diameterMeters(), circle.expiresAt());
        for (long member : members) {
            transaction.update("INSERT INTO tc_game_proximity_circle_members (gamesessionid, circleid, memberid)"
                    + " VALUES (?, ?, ?)", sessionId, circle.circleId(), member);
        }
    }

    /** Recipient accounts of a session's grants. */
    public static List<Long> recipients(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list("SELECT DISTINCT userid FROM tc_game_proximity_grants WHERE gamesessionid = ?",
                rows -> rows.getLong(1), sessionId);
    }

    /**
     * Revokes every grant in which a member is the recipient or the target, because the account or tracker those
     * grants resolved to is no longer the member's, and deletes the member's monitoring row, which describes the old
     * tracker. When grants or the row were deleted, the proximity state revision advances and its content hash
     * becomes {@link #REVOKED}, so the publisher's next write based on the old state conflicts instead of
     * overwriting, and a retry of an earlier write is not taken as already applied.
     *
     * @return the number of revoked grants
     */
    public static int revokeMember(GameTransaction transaction, long sessionId, long memberId) throws SQLException {
        int revoked = transaction.update("DELETE FROM tc_game_proximity_grants"
                + " WHERE gamesessionid = ? AND (recipientmemberid = ? OR targetmemberid = ?)",
                sessionId, memberId, memberId);
        int monitored = transaction.update("DELETE FROM tc_game_monitoring_members"
                + " WHERE gamesessionid = ? AND memberid = ?", sessionId, memberId);
        if (revoked > 0 || monitored > 0) {
            transaction.update("UPDATE tc_game_proximity_state SET revision = revision + 1, contenthash = ?,"
                    + " updatedat = ? WHERE gamesessionid = ?", REVOKED, transaction.now(), sessionId);
        }
        return revoked;
    }

}
