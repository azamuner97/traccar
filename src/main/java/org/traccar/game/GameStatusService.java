/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.ForbiddenException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The computed member status of data model 2 (plan §2.1, §3.3): role projections over the typed tables. Nothing
 * writes status; each read is one transaction.
 *
 * <p>The projections follow the visibility matrix of {@link GameStatus}. The "current" speedhunt that anonymous
 * progress describes is the latest speedhunt's target while it still runs, otherwise the newest running speedhunt,
 * otherwise a live speedhunt ping that has not reached anyone yet.
 *
 * <p>Live uploads and relays count while the game runs and before their deadline; proximity grants, circles and
 * monitoring rows count until their lease expires ({@code expiresAt > now}), so a lease the Tool stopped renewing
 * drops out at the next read, before the purge deletes it. No projection holds a lease expiry.
 */
@Singleton
public class GameStatusService {

    /** The limit on an operator's live share reason. */
    static final int MAX_REASON = 500;

    private static final ObjectMapper CANONICAL = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    private static final Comparator<GameMember> ROSTER_ORDER = Comparator
            .comparing((GameMember member) -> GameMember.PLAYER.equals(member.role()) ? 0 : 1)
            .thenComparingInt(GameMember::number);

    /**
     * The order of live uploads in every projection: by member, then by audience (hunters, players, supporters; a
     * relay last), then by age. A member's streams keep their places whatever order they started in, so the lists
     * and the status hash are stable.
     */
    private static final Comparator<GameState.LiveUpload> UPLOAD_ORDER = Comparator
            .comparingLong(GameState.LiveUpload::memberId)
            .thenComparingInt(upload -> upload.audiences().isEmpty() ? TimetableInstruction.AUDIENCES.size()
                    : TimetableInstruction.AUDIENCES.indexOf(upload.audiences().getFirst()))
            .thenComparingLong(GameState.LiveUpload::id);

    private final GameTransactions transactions;

    @Inject
    public GameStatusService(GameTransactions transactions) {
        this.transactions = transactions;
    }

    /**
     * The proximity and monitoring rows of a session that have not expired at a time: the source of the
     * participants' {@code proximity}, {@code exposed} and {@code monitoring} and of the spectators' lists. The
     * proximity publication compares what each participant's projection shows of them before and after a write
     * ({@link #changed}), so only participants whose projection changed are told (game-status-panel-plan.md PD3).
     */
    record ProximityRows(List<GameProximityRepository.Grant> grants, Set<Long> exposed,
                         Map<Long, GameProximityRepository.Member> members) {

        /** What a participant's projection shows of these rows; {@code names} label the other members. */
        record Projected(List<GameStatus.ProximityEpisode> proximity, boolean exposed,
                         GameStatus.Monitoring monitoring, Integer huntersInside, Instant huntersInsideSince,
                         boolean huntersOutdated) {
        }

        static ProximityRows read(GameTransaction transaction, long session, Instant now) throws SQLException {
            Map<Long, GameProximityRepository.Member> members = new LinkedHashMap<>();
            for (GameProximityRepository.Member member : GameProximityRepository.members(transaction, session, now)) {
                members.put(member.memberId(), member);
            }
            return new ProximityRows(GameProximityRepository.grants(transaction, session, now),
                    GameProximityRepository.exposed(transaction, session, now), members);
        }

        /** The participant's own episodes (as recipient), ordered by the other member. */
        List<GameStatus.ProximityEpisode> episodes(long memberId, Map<Long, String> names) {
            List<GameStatus.ProximityEpisode> result = new ArrayList<>();
            for (GameProximityRepository.Grant grant : grants) {
                if (grant.recipientMemberId() == memberId) {
                    result.add(new GameStatus.ProximityEpisode(grant.targetMemberId(),
                            names.get(grant.targetMemberId()), grant.phase(), GameTime.text(grant.deadline()),
                            grant.remainingSeconds()));
                }
            }
            result.sort(Comparator.comparingLong(GameStatus.ProximityEpisode::memberId));
            return result;
        }

        /**
         * The member's monitoring state; null without a row and for a row that only counts the hunters inside a
         * hunter proximity joker's alert radius.
         */
        GameStatus.Monitoring monitoring(long memberId) {
            GameProximityRepository.Member member = members.get(memberId);
            return member == null || !member.monitored() ? null
                    : new GameStatus.Monitoring(GameTime.text(member.outsideSince()), GameTime.text(member.liveAt()),
                            member.location(), GameTime.text(member.lastFixAt()));
        }

        /** What the participant's and the spectators' status show of these rows, the hunters inside included. */
        Projected projected(long memberId) {
            GameProximityRepository.Member member = members.get(memberId);
            return new Projected(episodes(memberId, Map.of()), exposed.contains(memberId), monitoring(memberId),
                    member == null ? null : member.huntersInside(),
                    member == null ? null : member.huntersInsideSince(),
                    member != null && Boolean.TRUE.equals(member.huntersOutdated()));
        }

        /** The participants these rows concern. */
        private Set<Long> concerned() {
            Set<Long> result = new TreeSet<>(exposed);
            result.addAll(members.keySet());
            grants.forEach(grant -> result.add(grant.recipientMemberId()));
            return result;
        }

        /** The participants whose projection differs between two readings of the rows. */
        static Set<Long> changed(ProximityRows before, ProximityRows after) {
            Set<Long> result = before.concerned();
            result.addAll(after.concerned());
            result.removeIf(member -> before.projected(member).equals(after.projected(member)));
            return result;
        }

    }

    private static GameMember caller(GameTransaction transaction, long userId) throws SQLException {
        return GameMemberRepository.byUser(transaction, userId)
                .orElseThrow(() -> new ForbiddenException("This account does not take part in a game"));
    }

    // Reads -------------------------------------------------------------------------------------------------

    /**
     * The status of the account's member, in one transaction. Without an open session 403 with a reason: the last game
     * is closed, or there is none. An account of a prepared session gets the answer of one without any.
     */
    public GameStatus.Status status(long userId) throws Exception {
        return transactions.read(transaction -> {
            Optional<GameMember> member = GameMemberRepository.byUser(transaction, userId);
            if (member.isEmpty()) {
                throw GameMemberAccounts.lastSession(transaction, userId)
                        .filter(session -> GamePhaseService.CLOSED.equals(session.phase()))
                        .map(session -> GameErrors.closed(session.name(), session.closedAt()))
                        .orElseGet(() -> GameErrors.noGame(GameMemberRepository.NO_MEMBER));
            }
            return status(transaction, member.get());
        });
    }

    /** The session's speedhunt history for a member of it: the same anonymous projection for every member. */
    public GameStatus.History speedhuntHistory(long userId) throws Exception {
        return transactions.read(transaction -> {
            long sessionId = caller(transaction, userId).gameSessionId();
            List<GameStatus.HistoryRun> runs = new ArrayList<>();
            for (GameState.Run run : GameStateRepository.runs(transaction, sessionId, false)) {
                List<GameStatus.HistoryPing> pings = new ArrayList<>();
                for (GameState.Ping ping : GameStateRepository.pings(transaction, sessionId, run.id())) {
                    pings.add(new GameStatus.HistoryPing(ping.id(), ping.number(), GameTime.text(ping.sentAt()),
                            ping.mode()));
                }
                runs.add(new GameStatus.HistoryRun(run.id(), GameTime.text(run.startedAt()),
                        run.active() ? "inProgress" : "finished", pings));
            }
            return new GameStatus.History(sessionId, runs);
        });
    }

    /**
     * Anonymous progress of the speedhunt in the running session, without ping history: of the given session
     * (a member's), or of whichever session runs when it is null (administrators). Inactive while that session's
     * game is stopped.
     */
    public GameStatus.SpeedhuntProgress speedhunt(Long sessionId) throws Exception {
        return transactions.read(transaction -> {
            Optional<Long> running = GameExecutionService.runningSession(transaction);
            if (running.isEmpty() || sessionId != null && !sessionId.equals(running.get())) {
                return GameStatus.SpeedhuntProgress.INACTIVE;
            }
            return new View(transaction, running.get()).progress(false);
        });
    }

    /** The status of a member inside a transaction. */
    static GameStatus.Status status(GameTransaction transaction, GameMember member) throws Exception {
        View view = new View(transaction, member.gameSessionId());
        GameStatus.Projection projection = switch (member.role()) {
            case GameMember.PLAYER, GameMember.SUPPORTER -> view.player(member);
            case GameMember.HUNTER -> view.hunter();
            case GameMember.SPECTATOR -> view.spectator();
            default -> throw new ForbiddenException("This account does not take part in a game");
        };
        boolean timetableRunning = view.active
                && GameTimetableRepository.header(transaction, member.gameSessionId()).enabled();
        Map<String, String> groups = GameMemberRepository.groupNames(transaction, member.gameSessionId());
        GameStatus.Drawings drawings = view.settings.drawings(member.role());
        return new GameStatus.Status(member.gameSessionId(), member.id(), member.role(), member.number(),
                member.displayName(), member.trackerId(), view.active, timetableRunning,
                transaction.now().toString(), hash(member.role(), member.trackerId(), view.active, timetableRunning,
                        groups, drawings, projection), groups, drawings, projection);
    }

    /**
     * A hash of what the member observes: role, own tracker, game state, timetable execution, group names, drawing
     * rights and projection; no other identity, time or revision.
     */
    static String hash(String role, Long trackerId, boolean running, boolean timetableRunning,
                       Map<String, String> groups, GameStatus.Drawings drawings,
                       GameStatus.Projection projection) throws Exception {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("role", role);
        content.put("trackerId", trackerId);
        content.put("running", running);
        content.put("timetableRunning", timetableRunning);
        content.put("groups", groups);
        content.put("drawings", drawings);
        content.put("status", projection);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                CANONICAL.writeValueAsString(content).getBytes(StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(digest).substring(0, 32);
    }

    // Projections -------------------------------------------------------------------------------------------

    /** The typed state of one session, read once for all projections. */
    private static final class View {

        private final GameTransaction transaction;
        private final long session;
        private final Instant now;
        private final boolean active;
        private final GameSettings settings;
        private final List<GameMember> participants = new ArrayList<>();
        private final Set<Long> caught = new HashSet<>();
        private final Map<Long, GameState.Run> runs = new LinkedHashMap<>();
        private final Map<Long, List<GameState.Ping>> pings = new HashMap<>();
        private final Map<Long, GameState.LiveUpload> livePings = new LinkedHashMap<>();
        /**
         * Participants' live uploads and live relays that count now: the game runs and their deadline is ahead;
         * ordered by member, then audience ({@code UPLOAD_ORDER}).
         */
        private final List<GameState.LiveUpload> uploads = new ArrayList<>();
        /** The violations the penalties among the live uploads belong to, by live upload. */
        private final Map<Long, GameTransport.Violation> penalties;
        private final Map<Long, GameState.Break> breaks = new HashMap<>();
        private final GameState.Run lastRun;
        private final ProximityRows proximity;
        /** Hunter proximity jokers that are on now, by member. */
        private final Map<Long, GameState.HunterProximity> hunterProximity = new HashMap<>();
        private final boolean controlled;

        View(GameTransaction transaction, long session) throws SQLException {
            this.transaction = transaction;
            this.session = session;
            this.now = transaction.now();
            this.active = GameExecutionService.running(transaction, session);
            this.settings = GameSettings.read(transaction, session);
            for (GameMember member : GameMemberRepository.list(transaction, session)) {
                // A participant is an active player or supporter with a tracker.
                if (member.active() && GameMember.hasState(member.role()) && member.trackerId() != null) {
                    participants.add(member);
                }
            }
            participants.sort(ROSTER_ORDER);
            for (GameState.Catch item : GameStateRepository.catches(transaction, session, true)) {
                caught.add(item.memberId());
            }
            for (GameState.Run run : GameStateRepository.runs(transaction, session, true)) {
                runs.put(run.targetMemberId(), run);
                pings.put(run.id(), GameStateRepository.pings(transaction, session, run.id()));
            }
            for (GameState.LiveUpload upload : GameStateRepository.activeUploads(transaction, session)) {
                if (GameState.SPEEDHUNT_PING.equals(upload.purpose())) {
                    livePings.putIfAbsent(upload.sourceMemberId(), upload);
                }
                if (active && (upload.deadline() == null || upload.deadline().isAfter(now))) {
                    uploads.add(upload);
                }
            }
            uploads.sort(UPLOAD_ORDER);
            this.penalties = GameTransportPenalties.owners(transaction, session, uploads);
            for (GameState.Break pause : GameStateRepository.currentBreaks(transaction, session, null)) {
                if (pause.active()) {
                    breaks.put(pause.memberId(), pause);
                }
            }
            this.lastRun = GameStateRepository.lastRun(transaction, session).orElse(null);
            this.proximity = ProximityRows.read(transaction, session, now);
            for (GameState.HunterProximity row : GameHunterProximityRepository.active(transaction, session)) {
                if (row.on(now)) {
                    hunterProximity.put(row.memberId(), row);
                }
            }
            this.controlled = !hunterProximity.isEmpty() && GameControllerService.controlled(transaction);
        }

        /**
         * Why the Tool does not watch the distances of a member's hunter proximity joker now, or null while it does:
         * {@code gameStopped}, {@code noController} (no unexpired lease) or {@code ownGps} (the member's monitoring
         * row reports a missing location), checked in that order. A stale location keeps being watched.
         */
        private String hunterProximityPaused(long memberId) {
            if (!active) {
                return "gameStopped";
            }
            if (!controlled) {
                return "noController";
            }
            GameProximityRepository.Member member = proximity.members().get(memberId);
            if (member != null && GameProximityService.MISSING.equals(member.location())) {
                return "ownGps";
            }
            return null;
        }

        /** The member's own hunter proximity joker; {@code {"active": false}} when none is on. */
        private GameStatus.HunterProximity hunterProximity(long memberId) {
            GameState.HunterProximity row = hunterProximity.get(memberId);
            if (row == null) {
                return GameStatus.HunterProximity.NONE;
            }
            String paused = hunterProximityPaused(memberId);
            Integer inside = paused == null ? huntersInside(memberId) : null;
            return new GameStatus.HunterProximity(true, GameTime.text(row.startedAt()), GameTime.text(row.deadline()),
                    settings.hunterProximityRadiusMeters(), paused == null, paused, inside,
                    huntersInsideSince(memberId, inside), paused == null ? outdated(memberId) : null);
        }

        /**
         * Which old locations a watched joker's result relies on, from the member's unexpired monitoring row:
         * {@code own} (the row says stale), {@code hunters} or {@code both}; null when all are fresh.
         */
        private String outdated(long memberId) {
            GameProximityRepository.Member member = proximity.members().get(memberId);
            if (member == null) {
                return null;
            }
            boolean own = GameProximityService.STALE.equals(member.location());
            if (Boolean.TRUE.equals(member.huntersOutdated())) {
                return own ? "both" : "hunters";
            }
            return own ? "own" : null;
        }

        /**
         * The hunters inside the alert radius of the member's watched joker, from their unexpired monitoring row; null
         * when the row is missing or does not count them (§15.2).
         */
        private Integer huntersInside(long memberId) {
            GameProximityRepository.Member member = proximity.members().get(memberId);
            return member == null ? null : member.huntersInside();
        }

        /** When the count last went above 0, only while {@code inside} is above 0. */
        private String huntersInsideSince(long memberId, Integer inside) {
            return inside == null || inside == 0 ? null
                    : GameTime.text(proximity.members().get(memberId).huntersInsideSince());
        }

        private List<GameStatus.PingTime> pingTimes(GameState.Run run) {
            List<GameStatus.PingTime> result = new ArrayList<>();
            if (run != null) {
                for (GameState.Ping ping : pings.get(run.id())) {
                    result.add(new GameStatus.PingTime(ping.number(), GameTime.text(ping.sentAt())));
                }
            }
            return result;
        }

        /** The member whose speedhunt anonymous progress describes, or null when none runs. */
        private Long current() {
            if (lastRun != null && (runs.containsKey(lastRun.targetMemberId())
                    || livePings.containsKey(lastRun.targetMemberId()))) {
                return lastRun.targetMemberId();
            }
            if (!runs.isEmpty()) {
                return runs.keySet().iterator().next();
            }
            return livePings.isEmpty() ? null : livePings.keySet().iterator().next();
        }

        /** Anonymous progress, the same for every member; inactive while the game is stopped. */
        GameStatus.SpeedhuntProgress progress(boolean history) {
            Long target = active ? current() : null;
            if (target == null) {
                return GameStatus.SpeedhuntProgress.INACTIVE;
            }
            List<GameStatus.PingTime> times = pingTimes(runs.get(target));
            return new GameStatus.SpeedhuntProgress(true, times.isEmpty() ? null : times.size(),
                    settings.pingsPerSpeedhunt(), history ? times : null);
        }

        private GameStatus.Break pause(long memberId) {
            GameState.Break pause = breaks.get(memberId);
            return pause == null ? GameStatus.Break.NONE
                    : new GameStatus.Break(true, GameTime.text(pause.startedAt()), GameTime.text(pause.deadline()));
        }

        private GameStatus.Limits limits() {
            return new GameStatus.Limits(settings.pingsPerSpeedhunt(), settings.fixedLiveMinutes(),
                    settings.allowConsecutiveSpeedhunts(), settings.limitEnforcement(),
                    new GameStatus.RequestApprovals(
                            settings.approvalRequired(GameRequest.APPROVAL_SETTINGS.get(GameRequest.STATIC_PING)),
                            settings.approvalRequired(GameRequest.APPROVAL_SETTINGS.get(GameRequest.LIVE_PING))));
        }

        private List<GameStatus.Participant> participants(Map<Long, String> labels, boolean trackers) {
            List<GameStatus.Participant> result = new ArrayList<>();
            for (GameMember member : participants) {
                GameState.Run run = runs.get(member.id());
                GameState.LiveUpload live = livePings.get(member.id());
                List<GameStatus.PingTime> times = pingTimes(run);
                GameStatus.ParticipantSpeedhunt speedhunt = new GameStatus.ParticipantSpeedhunt(run != null,
                        times.size(), times, run == null, live != null,
                        live == null ? null : GameTime.text(live.deadline()), member.stateRevision());
                result.add(new GameStatus.Participant(member.id(), member.role(), member.number(),
                        labels == null ? member.displayName() : labels.get(member.id()),
                        trackers ? member.trackerId() : null, caught.contains(member.id()), speedhunt,
                        pause(member.id())));
            }
            return result;
        }

        GameStatus.HunterView hunter() throws SQLException {
            Map<Long, String> labels = GameRequestService.rosterLabels(transaction, session);
            Set<Long> listed = new HashSet<>();
            participants.forEach(member -> listed.add(member.id()));
            List<GameStatus.LiveShare> shares = new ArrayList<>();
            for (GameStateRepository.LiveShare share : GameStateRepository.liveShares(transaction, session)) {
                if (!listed.contains(share.memberId())) {
                    continue;
                }
                shares.add(new GameStatus.LiveShare(share.memberId(), labels.get(share.memberId()),
                        GameTime.text(share.endsAt()), share.source(), reason(share.reason()), null,
                        share.penaltyType()));
            }
            return new GameStatus.HunterView(progress(true), participants(labels, false), limits(),
                    lastRun == null ? null : lastRun.targetMemberId(), shares, nextField(GameMember.HUNTER));
        }

        private GameStatus.NextField nextField(String role) throws SQLException {
            return GamePlayingFieldRepository.next(transaction, session, role).map(GameStatus.NextField::of)
                    .orElse(null);
        }

        /** The operator's reason of a live upload as members see it: null when blank or too long. */
        private static String reason(String value) {
            String reason = value == null ? "" : value.strip();
            return reason.isEmpty() || reason.codePointCount(0, reason.length()) > MAX_REASON ? null : reason;
        }

        private Map<Long, String> names() {
            Map<Long, String> result = new HashMap<>();
            participants.forEach(member -> result.put(member.id(), member.displayName()));
            return result;
        }

        /**
         * The audiences a participant's upload reaches now, in the engine's order: a break that protects the source
         * withholds the hunters (as {@link GamePingEngine#decide} does), except from a penalty that its type's settings
         * let through, and a caught source reaches nobody.
         */
        private List<String> reached(GameState.LiveUpload upload) {
            long member = upload.sourceMemberId();
            if (caught.contains(member)) {
                return List.of();
            }
            GameState.Break pause = breaks.get(member);
            boolean protectedNow = pause != null && pause.protects(now) && GameTransportPenalties
                    .breakProtects(settings.transport(), upload, penalties.get(upload.id()));
            return upload.audiences().stream()
                    .filter(audience -> !protectedNow || !TimetableInstruction.HUNTERS.equals(audience)).toList();
        }

        /** A manual or geofence live upload, never a live speedhunt ping, a penalty or a relay. */
        private static boolean ownLive(GameState.LiveUpload upload) {
            return GameState.MANUAL.equals(upload.purpose()) || GameState.GEOFENCE_AUTO.equals(upload.purpose());
        }

        GameStatus.SpectatorView spectator() {
            Map<Long, String> names = names();
            List<GameStatus.LiveShare> shares = new ArrayList<>();
            for (GameState.LiveUpload upload : uploads) {
                List<String> audiences = upload.relay() ? List.of() : reached(upload);
                if (!audiences.isEmpty() && names.containsKey(upload.sourceMemberId())) {
                    GameTransport.Violation penalty = penalties.get(upload.id());
                    shares.add(new GameStatus.LiveShare(upload.sourceMemberId(), names.get(upload.sourceMemberId()),
                            GameTime.text(upload.deadline()), GameStateRepository.shareSource(upload),
                            reason(upload.reason()), audiences, penalty == null ? null : penalty.type()));
                }
            }
            List<GameStatus.MemberMonitoring> monitoring = new ArrayList<>();
            for (GameProximityRepository.Member member : proximity.members().values()) {
                if (names.containsKey(member.memberId()) && member.monitored()) {
                    monitoring.add(new GameStatus.MemberMonitoring(member.memberId(),
                            GameTime.text(member.outsideSince()), GameTime.text(member.liveAt()), member.location(),
                            GameTime.text(member.lastFixAt())));
                }
            }
            Map<String, GameStatus.ProximityPair> pairs = new LinkedHashMap<>();
            for (GameProximityRepository.Grant grant : proximity.grants()) {
                long first = Math.min(grant.recipientMemberId(), grant.targetMemberId());
                long second = Math.max(grant.recipientMemberId(), grant.targetMemberId());
                if (names.containsKey(first) && names.containsKey(second)) {
                    pairs.putIfAbsent(grant.episodeId(), new GameStatus.ProximityPair(List.of(first, second),
                            grant.phase(), GameTime.text(grant.deadline()), grant.remainingSeconds()));
                }
            }
            List<GameStatus.ProximityPair> episodes = new ArrayList<>(pairs.values());
            episodes.sort(Comparator.comparing((GameStatus.ProximityPair pair) -> pair.memberIds().get(0))
                    .thenComparing(pair -> pair.memberIds().get(1)));
            List<GameStatus.MemberHunterProximity> jokers = new ArrayList<>();
            for (GameMember member : participants) {
                GameState.HunterProximity row = hunterProximity.get(member.id());
                if (row != null) {
                    boolean watching = hunterProximityPaused(member.id()) == null;
                    Integer inside = watching ? huntersInside(member.id()) : null;
                    jokers.add(new GameStatus.MemberHunterProximity(member.id(), GameTime.text(row.startedAt()),
                            GameTime.text(row.deadline()), settings.hunterProximityRadiusMeters(), watching, inside,
                            huntersInsideSince(member.id(), inside), watching ? outdated(member.id()) : null));
                }
            }
            jokers.sort(Comparator.comparingLong(GameStatus.MemberHunterProximity::memberId));
            return new GameStatus.SpectatorView(progress(true), participants(null, true), limits(), shares,
                    monitoring, episodes, jokers);
        }

        /**
         * The member's own manual and geofence live pings and penalties that reach anyone now. A live speedhunt ping
         * is not among them.
         */
        private List<GameStatus.OwnLive> live(long memberId) {
            List<GameStatus.OwnLive> result = new ArrayList<>();
            for (GameState.LiveUpload upload : uploads) {
                GameTransport.Violation penalty = penalties.get(upload.id());
                if ((ownLive(upload) || penalty != null) && upload.sourceMemberId() == memberId) {
                    List<String> audiences = reached(upload);
                    if (!audiences.isEmpty()) {
                        result.add(new GameStatus.OwnLive(GameStateRepository.shareSource(upload), audiences,
                                GameTime.text(upload.deadline()), reason(upload.reason()),
                                penalty == null ? null : penalty.type(), penalty == null ? null : penalty.unit(),
                                penalty == null ? null : penalty.scope()));
                    }
                }
            }
            return result;
        }

        /** Other participants' manual and geofence live pings that reach the member's role. */
        private List<GameStatus.Receiving> receiving(GameMember member, Map<Long, String> names) {
            boolean player = GameMember.PLAYER.equals(member.role());
            List<GameStatus.Receiving> result = new ArrayList<>();
            for (GameState.LiveUpload upload : uploads) {
                if (ownLive(upload) && upload.sourceMemberId() != member.id()
                        && names.containsKey(upload.sourceMemberId())
                        && reached(upload).contains(player ? TimetableInstruction.PLAYERS
                                : TimetableInstruction.SUPPORTERS)) {
                    result.add(new GameStatus.Receiving(upload.sourceMemberId(), names.get(upload.sourceMemberId()),
                            GameStateRepository.shareSource(upload), GameTime.text(upload.deadline())));
                }
            }
            return result;
        }

        /** The live relay to the member and its newest one-off relay, while the game runs; null when neither. */
        private GameStatus.HunterPositions hunterPositions(long memberId) throws SQLException {
            if (!active) {
                return null;
            }
            GameState.LiveUpload relay = uploads.stream()
                    .filter(upload -> upload.relay() && upload.recipientMemberId() == memberId)
                    .findFirst().orElse(null);
            GameState.Relay last = GameStateRepository.lastRelay(transaction, session, memberId).orElse(null);
            if (relay == null && last == null) {
                return null;
            }
            return new GameStatus.HunterPositions(relay != null,
                    relay == null ? null : GameTime.text(relay.deadline()),
                    relay != null && relay.lastSampleAt() != null,
                    last == null ? null : GameTime.text(last.deliveredAt()));
        }

        GameStatus.PlayerView player(GameMember member) throws SQLException {
            GameStatus.RunningFake running = null;
            if (active) {
                for (GameRequestService.RunningWindow window : GameRequestService.runningWindows(transaction,
                        session)) {
                    if (window.firstPing() > 1 && window.firstPing() <= window.lastPing()) {
                        running = new GameStatus.RunningFake(window.runToken(), window.firstPing(),
                                window.lastPing());
                        break;
                    }
                }
            }
            List<GameStatus.RosterEntry> roster = new ArrayList<>();
            for (GameMember participant : participants) {
                roster.add(new GameStatus.RosterEntry(participant.id(), participant.role(), participant.number(),
                        participant.displayName(), caught.contains(participant.id())));
            }
            Map<Long, String> names = names();
            return new GameStatus.PlayerView(progress(true), pause(member.id()), running, roster,
                    fakes(member.id()), plannedBreaks(member.id()), live(member.id()), hunterPositions(member.id()),
                    receiving(member, names), proximity.episodes(member.id(), names),
                    proximity.exposed().contains(member.id()), proximity.monitoring(member.id()),
                    nextField(member.role()), hunterProximity(member.id()));
        }

        /** The owner's armed fakes; a fake on a running speedhunt names the run token the owner chose. */
        private List<GameStatus.OwnFake> fakes(long memberId) throws SQLException {
            List<GameStatus.OwnFake> result = new ArrayList<>();
            for (var item : GameJokerRepository.reserved(transaction, session, memberId, false)) {
                if (!item.armed() || !GameJokerRepository.FAKE_PING.equals(item.type())) {
                    continue;
                }
                GameJokerService.Reservation view = GameJokerService.view(transaction, session, item, true);
                GameJokerService.FakePlan plan = view.fake();
                if (plan == null) {
                    continue;
                }
                String token = null;
                if (GameJokerService.USE_RUNNING_SPEEDHUNT.equals(view.use()) && plan.boundRunId() != null) {
                    token = GameStateRepository.run(transaction, session, plan.boundRunId())
                            .map(run -> GameRequestService.runToken(session, run)).orElse(null);
                }
                result.add(new GameStatus.OwnFake(item.id(), view.use(), plan.latitude(), plan.longitude(),
                        plan.entryId(), GameTime.text(plan.scheduledAt()), plan.pingNumber(), token));
            }
            return result;
        }

        private List<GameStatus.PlannedBreak> plannedBreaks(long memberId) throws SQLException {
            List<GameStatus.PlannedBreak> result = new ArrayList<>();
            for (GameState.Break pause : GameStateRepository.currentBreaks(transaction, session, memberId)) {
                if (pause.pending()) {
                    result.add(new GameStatus.PlannedBreak(pause.id(), pause.reservationId(),
                            GameTime.text(pause.plannedStart()), pause.durationSeconds(), pause.state(),
                            pause.plannedBy()));
                }
            }
            return result;
        }

    }

}
