/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Participant proximity of data model 2 (Traccar Tool's docs/participant-proximity.md): temporary reciprocal access
 * grants between players and supporters with each episode's phase and deadline, hunter circles, and the monitoring
 * rows of members outside the playing field or without a fresh fix (game-status-panel-plan.md §4.2).
 *
 * <p>The controlling Tool publishes the whole proximity content based on the revision it read. There is no
 * generation (decision 4): a reset publishes empty content with the next revision. The expected revision is checked
 * before the content hash: a write based on the current revision applies (or changes nothing when the content is
 * identical), a retry of the write that already succeeded (expected revision + 1, identical content hash) answers
 * the current state, and anything else answers 409. A binding change revokes grants and the member's monitoring row
 * server-side and marks the hash {@link GameProximityRepository#REVOKED}, so such a retry conflicts.
 *
 * <p>Members read episodes, circles that contain them and monitoring rows in their status
 * ({@link GameStatusService}). A change is announced as {@code game-status} only to the participants whose
 * projection changed and the spectators, never to hunters, and a lease renewal announces nothing; a session-wide
 * {@code game-proximity} (hunters and spectators) follows only changed circles.
 */
@Singleton
public class GameProximityService {

    public static final int MAX_GRANTS = 10000;
    public static final int MAX_CIRCLES = 1000;
    /** The longest countdown a paused episode keeps: one day. */
    public static final int MAX_REMAINING_SECONDS = 86400;

    /** A close pair counting down to its circle at {@code deadline}. */
    public static final String CLOSE = "close";
    /**
     * A close pair whose countdown waits with {@code remainingSeconds} left: paused by the operator, or a member
     * without a location.
     */
    public static final String PAUSED = "paused";
    /** A close pair past its countdown: a circle shows it unless a break protects it. */
    public static final String OVERDUE = "overdue";
    /** A pair far enough apart whose shared tracker access ends at {@code deadline}. */
    public static final String SEPARATING = "separating";
    public static final Set<String> PHASES = Set.of(CLOSE, PAUSED, OVERDUE, SEPARATING);

    /** Monitoring locations: a last known location older than the Tool's limit, or none that counts. */
    public static final String STALE = "stale";
    public static final String MISSING = "missing";
    public static final Set<String> LOCATIONS = Set.of(STALE, MISSING);

    /** The largest hunters-inside count a monitoring row may publish. */
    public static final int MAX_HUNTERS_INSIDE = 1000;

    /**
     * A grant as published: the recipient member sees the target member's tracker until it expires (the lease).
     * {@code phase} is the episode's state; {@code deadline} is the circle time of {@code close} and the access end
     * of {@code separating} (null otherwise), {@code remainingSeconds} the frozen countdown of {@code paused} (null
     * otherwise). Both grants of an episode carry the same expiry, phase, deadline and remaining seconds.
     */
    public record GrantInput(String episodeId, long recipientMemberId, long targetMemberId, String expiresAt,
                             String phase, String deadline, Integer remainingSeconds) {
    }

    /**
     * A member's monitoring row as published, until {@code expiresAt} (the lease): outside the playing field since
     * {@code outsideSince}, with the automatic live ping due at {@code liveAt} (null when none will start), and
     * the GPS state {@code location} ({@code stale} or {@code missing}, null while fresh) with the last fix time,
     * and for a holder whose hunter proximity joker the Tool watches the hunters inside its alert radius
     * ({@code huntersInside}, 0-{@value #MAX_HUNTERS_INSIDE}) and since when that count is above 0
     * ({@code huntersInsideSince}, required exactly then), and whether a hunter's location behind that count is old
     * ({@code huntersOutdated}, required exactly with a count).
     */
    public record MemberInput(long memberId, String outsideSince, String liveAt, String location, String lastFixAt,
                              String expiresAt, Integer huntersInside, String huntersInsideSince,
                              Boolean huntersOutdated) {
    }

    public record CircleInput(String id, double latitude, double longitude, double diameterMeters, String expiresAt,
                              List<Long> memberIds) {
    }

    public record Grant(String episodeId, long recipientMemberId, long targetMemberId, long userId, long deviceId,
                        Instant expiresAt, String phase, Instant deadline, Integer remainingSeconds) {
    }

    /** A circle with its members; the counts are derived from the members' roles. */
    public record Circle(String id, double latitude, double longitude, double diameterMeters, int playerCount,
                         int supporterCount, Instant expiresAt, List<Long> memberIds) {
    }

    /** What members see of a circle: no member identities. */
    public record PublicCircle(String id, double latitude, double longitude, double diameterMeters, int playerCount,
                               int supporterCount, Instant expiresAt) {
    }

    /** A monitoring row as operators see it. */
    public record Member(long memberId, Instant outsideSince, Instant liveAt, String location, Instant lastFixAt,
                         Instant expiresAt, Integer huntersInside, Instant huntersInsideSince,
                         Boolean huntersOutdated) {
    }

    public record Snapshot(long revision, List<Grant> grants, List<Circle> circles, List<Member> members) {
    }

    private final GameTransactions transactions;
    private final GamePublisher publisher;

    @Inject
    public GameProximityService(GameTransactions transactions, GamePublisher publisher) {
        this.transactions = transactions;
        this.publisher = publisher;
    }

    private static boolean token(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,64}");
    }

    /** An ISO-8601 instant in UTC ({@code ...Z}) of the new publication fields, or null. */
    private static Instant utc(String value, String label) {
        if (value != null && !value.endsWith("Z")) {
            throw GameErrors.invalid("Invalid " + label + ": a UTC time ending in Z is required");
        }
        return GameTime.parseOptional(value, label);
    }

    /** The state of an episode that both of its grants carry. */
    private record EpisodeState(Instant expiresAt, String phase, Instant deadline, Integer remainingSeconds) {
    }

    /** Checks a grant's phase with its deadline and remaining seconds. */
    private static EpisodeState episodeState(GrantInput grant) {
        Instant deadline = utc(grant.deadline(), "proximity deadline");
        Integer remaining = grant.remainingSeconds();
        String phase = grant.phase();
        boolean valid = phase != null && switch (phase) {
            case CLOSE, SEPARATING -> deadline != null && remaining == null;
            case PAUSED -> deadline == null && remaining != null && remaining >= 0
                    && remaining <= MAX_REMAINING_SECONDS;
            case OVERDUE -> deadline == null && remaining == null;
            default -> false;
        };
        if (!valid) {
            throw GameErrors.invalid("Invalid proximity phase: close and separating have a deadline, paused has"
                    + " remainingSeconds, overdue neither");
        }
        return new EpisodeState(GameTime.parse(grant.expiresAt(), "proximity expiry"), phase, deadline, remaining);
    }

    /**
     * Checks the shape of published content: reciprocal grant episodes with one state, well-formed circles, and
     * monitoring rows of distinct members.
     */
    static void validate(List<GrantInput> grants, List<CircleInput> circles, List<MemberInput> members) {
        if (grants == null || circles == null || members == null || grants.size() > MAX_GRANTS
                || circles.size() > MAX_CIRCLES || members.size() > MAX_GRANTS) {
            throw GameErrors.invalid("Invalid proximity content");
        }
        Set<String> pairs = new HashSet<>();
        Map<String, List<GrantInput>> episodes = new HashMap<>();
        for (GrantInput grant : grants) {
            if (grant == null || !token(grant.episodeId()) || grant.recipientMemberId() <= 0
                    || grant.targetMemberId() <= 0 || grant.recipientMemberId() == grant.targetMemberId()
                    || !pairs.add(grant.recipientMemberId() + ":" + grant.targetMemberId())) {
                throw GameErrors.invalid("Invalid proximity grant");
            }
            episodeState(grant);
            episodes.computeIfAbsent(grant.episodeId(), key -> new ArrayList<>()).add(grant);
        }
        for (List<GrantInput> episode : episodes.values()) {
            if (episode.size() != 2 || episode.get(0).recipientMemberId() != episode.get(1).targetMemberId()
                    || episode.get(1).recipientMemberId() != episode.get(0).targetMemberId()) {
                throw GameErrors.invalid("Proximity grants must be reciprocal");
            }
            if (!episodeState(episode.get(0)).equals(episodeState(episode.get(1)))) {
                throw GameErrors.invalid("Both grants of a proximity episode carry the same expiry, phase, deadline"
                        + " and remaining seconds");
            }
        }
        Set<String> ids = new HashSet<>();
        for (CircleInput circle : circles) {
            if (circle == null || !token(circle.id()) || !ids.add(circle.id())
                    || !Double.isFinite(circle.latitude()) || Math.abs(circle.latitude()) > 90
                    || !Double.isFinite(circle.longitude()) || Math.abs(circle.longitude()) > 180
                    || !Double.isFinite(circle.diameterMeters()) || circle.diameterMeters() <= 0
                    || circle.memberIds() == null || circle.memberIds().size() < 2
                    || circle.memberIds().stream().anyMatch(id -> id == null || id <= 0)
                    || new HashSet<>(circle.memberIds()).size() != circle.memberIds().size()) {
                throw GameErrors.invalid("Invalid proximity circle");
            }
            GameTime.parse(circle.expiresAt(), "proximity expiry");
        }
        Set<Long> monitored = new HashSet<>();
        for (MemberInput member : members) {
            if (member == null || member.memberId() <= 0 || !monitored.add(member.memberId())) {
                throw GameErrors.invalid("Invalid monitoring member");
            }
            Instant outside = utc(member.outsideSince(), "outsideSince");
            Instant live = utc(member.liveAt(), "liveAt");
            utc(member.lastFixAt(), "lastFixAt");
            if (utc(member.expiresAt(), "monitoring expiry") == null) {
                throw GameErrors.invalid("Invalid monitoring expiry");
            }
            Integer inside = member.huntersInside();
            Instant insideSince = utc(member.huntersInsideSince(), "huntersInsideSince");
            if (outside == null && member.location() == null && inside == null) {
                throw GameErrors.invalid("A monitoring member is outside the playing field, has a location state or"
                        + " counts the hunters inside");
            }
            if (inside != null && (inside < 0 || inside > MAX_HUNTERS_INSIDE)) {
                throw GameErrors.invalid("huntersInside is a count from 0 to " + MAX_HUNTERS_INSIDE);
            }
            if ((inside != null && inside > 0) != (insideSince != null)) {
                throw GameErrors.invalid("huntersInsideSince is required while hunters are inside, and only then");
            }
            if ((inside != null) != (member.huntersOutdated() != null)) {
                throw GameErrors.invalid("huntersOutdated is required with huntersInside, and only then");
            }
            if (member.location() != null && !LOCATIONS.contains(member.location())) {
                throw GameErrors.invalid("A monitoring location is stale or missing");
            }
            if (live != null && (outside == null || live.isBefore(outside))) {
                throw GameErrors.invalid("liveAt needs outsideSince and is not before it");
            }
            if (member.lastFixAt() != null && member.location() == null) {
                throw GameErrors.invalid("lastFixAt belongs to a stale or missing location");
            }
        }
    }

    private static long millis(String value) {
        return value == null ? -1 : GameTime.parse(value, "time").toEpochMilli();
    }

    /**
     * A hash of the content that does not depend on the order of grants, circles, circle members and monitoring
     * rows.
     */
    static String contentHash(List<GrantInput> grants, List<CircleInput> circles, List<MemberInput> members)
            throws Exception {
        List<String> lines = new ArrayList<>();
        for (GrantInput grant : grants) {
            lines.add("g|" + grant.episodeId() + "|" + grant.recipientMemberId() + "|" + grant.targetMemberId() + "|"
                    + GameTime.parse(grant.expiresAt(), "proximity expiry").toEpochMilli() + "|" + grant.phase() + "|"
                    + millis(grant.deadline()) + "|" + grant.remainingSeconds());
        }
        for (MemberInput member : members) {
            lines.add("m|" + member.memberId() + "|" + millis(member.outsideSince()) + "|" + millis(member.liveAt())
                    + "|" + member.location() + "|" + millis(member.lastFixAt()) + "|" + millis(member.expiresAt())
                    + "|" + member.huntersInside() + "|" + millis(member.huntersInsideSince())
                    + "|" + member.huntersOutdated());
        }
        for (CircleInput circle : circles) {
            lines.add("c|" + circle.id() + "|" + Double.doubleToLongBits(circle.latitude()) + "|"
                    + Double.doubleToLongBits(circle.longitude()) + "|"
                    + Double.doubleToLongBits(circle.diameterMeters()) + "|"
                    + GameTime.parse(circle.expiresAt(), "proximity expiry").toEpochMilli() + "|"
                    + new TreeSet<>(circle.memberIds()));
        }
        lines.sort(Comparator.naturalOrder());
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    /** Active players and supporters of a session, by member ID. */
    private static Map<Long, GameMember> participants(GameTransaction transaction, long sessionId) throws Exception {
        Map<Long, GameMember> result = new HashMap<>();
        for (GameMember member : GameMemberRepository.list(transaction, sessionId)) {
            if (member.active() && GameMember.hasState(member.role())) {
                result.put(member.id(), member);
            }
        }
        return result;
    }

    /** The unexpired circles of a session with their members; the counts come from the members' roles. */
    private static List<Circle> circles(GameTransaction transaction, long sessionId, Instant now,
                                        Map<Long, GameMember> participants) throws Exception {
        List<Circle> circles = new ArrayList<>();
        for (var circle : GameProximityRepository.circles(transaction, sessionId, now)) {
            List<Long> members = GameProximityRepository.circleMembers(transaction, sessionId, circle.circleId());
            int players = (int) members.stream().filter(id -> participants.containsKey(id)
                    && GameMember.PLAYER.equals(participants.get(id).role())).count();
            circles.add(new Circle(circle.circleId(), circle.latitude(), circle.longitude(),
                    circle.diameterMeters(), players, members.size() - players, circle.expiresAt(), members));
        }
        return circles;
    }

    static Snapshot read(GameTransaction transaction, long sessionId, Instant now) throws Exception {
        long revision = GameProximityRepository.state(transaction, sessionId)
                .map(GameProximityRepository.State::revision).orElse(0L);
        List<Grant> grants = new ArrayList<>();
        for (var grant : GameProximityRepository.grants(transaction, sessionId, now)) {
            grants.add(new Grant(grant.episodeId(), grant.recipientMemberId(), grant.targetMemberId(),
                    grant.userId(), grant.deviceId(), grant.expiresAt(), grant.phase(), grant.deadline(),
                    grant.remainingSeconds()));
        }
        List<Member> members = new ArrayList<>();
        for (var member : GameProximityRepository.members(transaction, sessionId, now)) {
            members.add(new Member(member.memberId(), member.outsideSince(), member.liveAt(), member.location(),
                    member.lastFixAt(), member.expiresAt(), member.huntersInside(), member.huntersInsideSince(),
                    member.huntersOutdated()));
        }
        return new Snapshot(revision, grants, circles(transaction, sessionId, now, participants(transaction,
                sessionId)), members);
    }

    /** The operators' view: revision, unexpired grants, circles with their members, and monitoring rows. */
    public Snapshot snapshot(long sessionId) throws Exception {
        return transactions.read(transaction -> {
            GameDocumentService.sessionExists(transaction, sessionId);
            return read(transaction, sessionId, transaction.now());
        });
    }

    /** The members' view of the circles. */
    public List<PublicCircle> circles(long sessionId) throws Exception {
        return snapshot(sessionId).circles().stream().map(circle -> new PublicCircle(circle.id(), circle.latitude(),
                circle.longitude(), circle.diameterMeters(), circle.playerCount(), circle.supporterCount(),
                circle.expiresAt())).toList();
    }

    /**
     * After commit, {@code game-status} for the participants whose projected proximity or monitoring state changed
     * and for the spectators, who see everyone's (PD3). Hunters are never told: they see only the consequences.
     */
    private void statusChanged(GameTransaction transaction, long sessionId, Set<Long> changed) throws Exception {
        if (changed.isEmpty()) {
            return;
        }
        Set<Long> members = new TreeSet<>(changed);
        members.addAll(GameMemberRepository.withRole(transaction, sessionId, GameMember.SPECTATOR));
        Set<Long> recipients = Set.copyOf(members);
        transaction.afterCommit(() -> publisher.invalidate(
                new GamePublisher.Invalidation(sessionId, GamePublisher.STATUS, recipients)));
    }

    /**
     * Replaces the published content based on {@code expectedRevision}. Grant recipients and targets must be active
     * players or supporters bound to an account and a tracker; circles and monitoring rows name active players and
     * supporters.
     *
     * <p>After commit, changed grants recompute their recipients' device access, changed circles invalidate
     * {@code game-proximity} (hunters and spectators), and {@code game-status} reaches only the participants whose
     * projected state changed, and the spectators. A lease renewal changes no projection and tells no member.
     */
    public Snapshot replace(long sessionId, long expectedRevision, List<GrantInput> grants, List<CircleInput> circles,
                            List<MemberInput> members) throws Exception {
        validate(grants, circles, members);
        String hash = contentHash(grants, circles, members);
        return transactions.write(transaction -> replace(transaction, sessionId, expectedRevision, hash, grants,
                circles, members));
    }

    private Snapshot replace(GameTransaction transaction, long sessionId, long expectedRevision, String hash,
                             List<GrantInput> grants, List<CircleInput> circles, List<MemberInput> members)
            throws Exception {
        transaction.lockSession(sessionId);
        var state = GameProximityRepository.state(transaction, sessionId);
        long current = state.map(GameProximityRepository.State::revision).orElse(0L);
        boolean sameContent = state.isPresent() && hash.equals(state.get().contentHash());
        Instant now = transaction.now();
        if (expectedRevision != current) {
            if (expectedRevision + 1 == current && sameContent) {
                return read(transaction, sessionId, now);
            }
            throw GameErrors.revisionConflict("Proximity", current);
        }
        if (sameContent) {
            return read(transaction, sessionId, now);
        }
        Map<Long, GameMember> participants = participants(transaction, sessionId);
        List<GameProximityRepository.Grant> resolved = new ArrayList<>();
        for (GrantInput grant : grants) {
            GameMember recipient = participants.get(grant.recipientMemberId());
            GameMember target = participants.get(grant.targetMemberId());
            if (recipient == null || target == null) {
                throw GameErrors.invalid("Proximity grants are between active players and supporters");
            }
            if (recipient.openUserId() == null || target.trackerId() == null) {
                throw GameErrors.conflict("A proximity grant names a member without account or tracker, or the"
                        + " session is not open");
            }
            EpisodeState episode = episodeState(grant);
            resolved.add(new GameProximityRepository.Grant(grant.episodeId(), recipient.id(), target.id(),
                    recipient.openUserId(), target.trackerId(), episode.expiresAt(), episode.phase(),
                    episode.deadline(), episode.remainingSeconds()));
        }
        for (CircleInput circle : circles) {
            if (!participants.keySet().containsAll(circle.memberIds())) {
                throw GameErrors.invalid("Proximity circles contain active players and supporters");
            }
        }
        for (MemberInput member : members) {
            if (!participants.containsKey(member.memberId())) {
                throw GameErrors.invalid("Monitoring rows name active players and supporters");
            }
        }
        var projectedBefore = GameStatusService.ProximityRows.read(transaction, sessionId, now);
        List<Circle> circlesBefore = circles(transaction, sessionId, now, participants);
        var grantsBefore = GameProximityRepository.grants(transaction, sessionId, null);
        Set<Long> users = new LinkedHashSet<>(GameProximityRepository.recipients(transaction, sessionId));
        GameProximityRepository.clear(transaction, sessionId);
        for (var grant : resolved) {
            GameProximityRepository.insertGrant(transaction, sessionId, grant);
            users.add(grant.userId());
        }
        for (CircleInput circle : circles) {
            GameProximityRepository.insertCircle(transaction, sessionId, new GameProximityRepository.Circle(
                    circle.id(), circle.latitude(), circle.longitude(), circle.diameterMeters(),
                    GameTime.parse(circle.expiresAt(), "proximity expiry")), circle.memberIds());
        }
        for (MemberInput member : members) {
            GameProximityRepository.insertMember(transaction, sessionId, new GameProximityRepository.Member(
                    member.memberId(), utc(member.outsideSince(), "outsideSince"), utc(member.liveAt(), "liveAt"),
                    member.location(), utc(member.lastFixAt(), "lastFixAt"),
                    utc(member.expiresAt(), "monitoring expiry"), member.huntersInside(),
                    utc(member.huntersInsideSince(), "huntersInsideSince"), member.huntersOutdated()));
        }
        GameProximityRepository.putState(transaction, sessionId, current + 1, hash);
        transaction.bumpSession();
        if (!grantsBefore.equals(GameProximityRepository.grants(transaction, sessionId, null))) {
            transaction.afterCommit(() -> publisher.proximityAccess(sessionId, users));
        }
        if (!circlesBefore.equals(circles(transaction, sessionId, now, participants))) {
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.PROXIMITY, null)));
        }
        statusChanged(transaction, sessionId, GameStatusService.ProximityRows.changed(projectedBefore,
                GameStatusService.ProximityRows.read(transaction, sessionId, now)));
        return read(transaction, sessionId, now);
    }

    /** Clears the proximity content of a session with the next revision (a reset; no generation). */
    public Snapshot reset(long sessionId) throws Exception {
        return transactions.write(transaction -> clear(transaction, sessionId));
    }

    /** {@link #reset} inside a transaction. */
    Snapshot clear(GameTransaction transaction, long sessionId) throws Exception {
        transaction.lockSession(sessionId);
        long revision = GameProximityRepository.state(transaction, sessionId)
                .map(GameProximityRepository.State::revision).orElse(0L);
        return replace(transaction, sessionId, revision, contentHash(List.of(), List.of(), List.of()), List.of(),
                List.of(), List.of());
    }

    /**
     * Deletes expired grants, circles and monitoring rows of every session. Readers never see expired rows, so this
     * changes no revision; it keeps the access tables small, after commit the recipients of expired grants have
     * their device access recomputed, so their WebSocket stops carrying the target's positions, and the
     * participants whose rows expired (and the spectators) read their status again: a lease the Tool stopped
     * renewing has ended their state.
     *
     * @return the number of deleted grants, circles and monitoring rows
     */
    public int purgeExpired() throws Exception {
        List<Long> sessions = transactions.read(transaction -> transaction.list(
                "SELECT DISTINCT gamesessionid FROM tc_game_proximity_grants WHERE expiresat <= ?"
                        + " UNION SELECT DISTINCT gamesessionid FROM tc_game_proximity_circles WHERE expiresat <= ?"
                        + " UNION SELECT DISTINCT gamesessionid FROM tc_game_monitoring_members WHERE expiresat <= ?",
                rows -> rows.getLong(1), transaction.now(), transaction.now(), transaction.now()));
        int deleted = 0;
        for (long sessionId : sessions) {
            try {
                deleted += purgeExpired(sessionId);
            } catch (jakarta.ws.rs.NotFoundException deletedMeanwhile) {
                // The session was deleted after the scan, together with its grants and circles.
            }
        }
        return deleted;
    }

    private int purgeExpired(long sessionId) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            Instant now = transaction.now();
            Set<Long> recipients = Set.copyOf(transaction.list("SELECT DISTINCT userid FROM tc_game_proximity_grants"
                    + " WHERE gamesessionid = ? AND expiresat <= ?", rows -> rows.getLong(1), sessionId, now));
            Set<Long> affected = new TreeSet<>(transaction.list("SELECT recipientmemberid FROM tc_game_proximity_grants"
                    + " WHERE gamesessionid = ? AND expiresat <= ?", rows -> rows.getLong(1), sessionId, now));
            affected.addAll(transaction.list("SELECT m.memberid FROM tc_game_proximity_circle_members m"
                    + " INNER JOIN tc_game_proximity_circles c ON c.gamesessionid = m.gamesessionid"
                    + " AND c.circleid = m.circleid WHERE m.gamesessionid = ? AND c.expiresat <= ?",
                    rows -> rows.getLong(1), sessionId, now));
            affected.addAll(transaction.list("SELECT memberid FROM tc_game_monitoring_members"
                    + " WHERE gamesessionid = ? AND expiresat <= ?", rows -> rows.getLong(1), sessionId, now));
            int grants = transaction.update("DELETE FROM tc_game_proximity_grants WHERE gamesessionid = ?"
                    + " AND expiresat <= ?", sessionId, now);
            int count = grants;
            if (grants > 0) {
                transaction.afterCommit(() -> publisher.proximityAccess(sessionId, recipients));
            }
            transaction.update("DELETE FROM tc_game_proximity_circle_members WHERE gamesessionid = ?"
                    + " AND circleid IN (SELECT circleid FROM tc_game_proximity_circles WHERE gamesessionid = ?"
                    + " AND expiresat <= ?)", sessionId, sessionId, now);
            count += transaction.update("DELETE FROM tc_game_proximity_circles WHERE gamesessionid = ?"
                    + " AND expiresat <= ?", sessionId, now);
            count += transaction.update("DELETE FROM tc_game_monitoring_members WHERE gamesessionid = ?"
                    + " AND expiresat <= ?", sessionId, now);
            statusChanged(transaction, sessionId, affected);
            return count;
        });
    }

}
