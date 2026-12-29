/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.WebApplicationException;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Applies typed game operations (plan §3.2) inside one write transaction that holds the session lock, validating
 * each against the current state of its row. It is shared by the effects delivery and the server's own execution,
 * and collects what the transaction must publish after commit ({@link #publish}).
 *
 * <p>Execution needs a running game: {@code pingDelivered}, {@code liveUploadStarted}, {@code liveUploadChanged} and
 * {@code hunterProximityStarted} (and an operator's hunter proximity start) answer 409
 * ({@value GameExecutionService#NOT_RUNNING}) on a stopped session, while ending and cleanup operations
 * ({@code liveUploadEnded}, {@code pingFailed}, {@code runEnded}, breaks, catches) stay allowed.
 *
 * <p>Live tracking is one stream per target: a manual or geofence live upload names exactly one audience, and a
 * member has at most one active manual or geofence upload per audience, whatever its purpose. Live speedhunt pings
 * and hunter relays keep one active upload per purpose and member.
 *
 * <p>Member state revisions advance only with changes that hunters and spectators can observe: catches, runs and
 * pings, breaks that start or end, and live uploads that reach hunters or belong to a speedhunt. Private changes
 * (planned, waiting, cancelled and missed breaks, fakes, joker uses, hunter relays, hunter proximity jokers) leave
 * them unchanged, because hunters see member revisions (plan §2.4).
 *
 * <p>Changes that only some members' status shows (game-status-panel-plan.md §4.4) are announced to those members
 * alone ({@link #statusMembers}): a manual or geofence live upload that starts, changes or ends to its source, the
 * players or supporters it reaches and the spectators; a live relay that starts, delivers for the first time or
 * ends, and a one-off relay that delivered, to its recipient; a hunter proximity joker that starts or ends to its
 * holder and the spectators, never to the hunters (hunter-proximity-joker-plan.md D8).
 */
public final class GameOperations {

    /** The result of one operation, operator data: it may name joker fakes. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Result(int index, String operation, Long id, Long runId, Integer number, String source,
                         String status) {
    }

    /** What happened to a joker fake or a pool joker with the operations. */
    public record FakeOutcome(long reservationId, String status) {
    }

    /** A joker fake the server applies to the target's hunter mirror positions of this delivery. */
    record AppliedFake(long memberId, double latitude, double longitude, boolean live) {
    }

    static final String BOUND = "bound";
    /** The longest interval of a live upload: one hour. */
    static final int MAX_INTERVAL_SECONDS = 3600;
    static final String BREAK_UNAVAILABLE = "A break cannot start right now; try again later";

    private static final ObjectMapper DEFAULT_MAPPER = new ObjectMapper();

    private final GameTransaction transaction;
    private final long session;
    private Map<String, String> groupNames;
    private final String actor;
    private final ObjectMapper objectMapper;
    private final GamePublisher publisher;
    private GameSettings settings;
    private Long epoch;

    private final List<Result> results = new ArrayList<>();
    private final List<FakeOutcome> fakes = new ArrayList<>();
    private final Set<Long> jokerMembers = new LinkedHashSet<>();
    private final Map<Long, AppliedFake> appliedFakes = new HashMap<>();
    private final Set<Long> immediateBreaks = new LinkedHashSet<>();
    private final Set<Long> succeededBreaks = new LinkedHashSet<>();
    private final Set<Long> succeededHunterProximity = new LinkedHashSet<>();
    private final Set<Long> startedHunterProximity = new LinkedHashSet<>();
    private final Set<Long> statusMembers = new TreeSet<>();
    private final Set<Long> sentMembers = new TreeSet<>();
    private final List<GameJokerRepository.Reservation> positionJokers = new ArrayList<>();
    private final Set<Long> penalties = new LinkedHashSet<>();
    private boolean statusChanged;
    private boolean historyChanged;
    private boolean requestsChanged;
    private boolean poolChanged;

    /**
     * Operations of one transaction that holds the session lock. {@code publisher} receives the execution events
     * of live uploads (written in the transaction, pushed after commit).
     */
    GameOperations(GameTransaction transaction, long session, String actor, ObjectMapper objectMapper,
                   GamePublisher publisher) {
        this.transaction = transaction;
        this.session = session;
        this.actor = actor;
        this.objectMapper = objectMapper == null ? DEFAULT_MAPPER : objectMapper;
        this.publisher = publisher;
    }

    /** The controller epoch that fenced these operations (an effects delivery); null for the server's own. */
    Long epoch() {
        return epoch;
    }

    GameOperations fencedBy(long value) {
        epoch = value;
        return this;
    }

    /** Who applies these operations: {@code Tool} for a delivery, {@code Server} for its own execution. */
    String actor() {
        return actor;
    }

    /** Receives the execution events of this transaction. */
    GamePublisher publisher() {
        return publisher;
    }

    // What the operations changed ---------------------------------------------------------------------------

    List<Result> results() {
        return results;
    }

    List<FakeOutcome> fakes() {
        return fakes;
    }

    /** Members whose jokers changed: only they (and the operators) are told. */
    Set<Long> jokerMembers() {
        return jokerMembers;
    }

    /** The joker fakes to apply to the targets' hunter mirror positions of this delivery, by member. */
    Map<Long, AppliedFake> appliedFakes() {
        return appliedFakes;
    }

    /** Immediate break requests whose break started with these operations. */
    Set<Long> immediateBreaks() {
        return immediateBreaks;
    }

    /** Immediate break requests that succeeded with this delivery; each must start its break with it. */
    Set<Long> succeededBreaks() {
        return succeededBreaks;
    }

    /**
     * {@code jokerHunterProximity} requests that succeeded with this delivery; each must start its hunter proximity
     * joker with it, and only these may.
     */
    Set<Long> succeededHunterProximity() {
        return succeededHunterProximity;
    }

    /** {@code jokerHunterProximity} requests whose hunter proximity joker started with these operations. */
    Set<Long> startedHunterProximity() {
        return startedHunterProximity;
    }

    boolean statusChanged() {
        return statusChanged;
    }

    /** Members whose status changed privately; every member's changed when {@link #statusChanged()}. */
    Set<Long> statusMembers() {
        return statusMembers;
    }

    /** A one-off hunter relay delivered to the recipient with these operations: only it sees the time. */
    void relayDelivered(long recipientMemberId) {
        statusMembers.add(recipientMemberId);
    }

    /** What the member reads about their own pings changed ({@link GamePublisher#SENT}); only they are told. */
    void sent(long memberId) {
        sentMembers.add(memberId);
    }

    /**
     * A "Get hunter positions" or group hunter ping joker was used: a succeeded request's, or a direct use.
     * {@link GameEffectsService} reports those that no relay of the delivery used.
     */
    void positionJokerUsed(GameJokerRepository.Reservation reservation) {
        positionJokers.add(reservation);
    }

    List<GameJokerRepository.Reservation> positionJokers() {
        return positionJokers;
    }

    boolean historyChanged() {
        return historyChanged;
    }

    boolean requestsChanged() {
        return requestsChanged;
    }

    boolean poolChanged() {
        return poolChanged;
    }

    void markRequestsChanged() {
        requestsChanged = true;
    }

    void markPoolChanged() {
        poolChanged = true;
    }

    /**
     * Registers what applied operations publish after commit. Status changes hunters can observe, history and
     * request changes are announced to every member alike; private status changes only to the members whose status
     * shows them, joker changes only to their owners (and the hunters for their pool).
     */
    static void publish(GameTransaction transaction, GamePublisher publisher, long sessionId, GameOperations applied)
            throws SQLException {
        List<GamePublisher.Invalidation> invalidations = new ArrayList<>();
        if (applied.statusChanged()) {
            invalidations.add(new GamePublisher.Invalidation(sessionId, GamePublisher.STATUS, null));
        } else if (!applied.statusMembers().isEmpty()) {
            invalidations.add(new GamePublisher.Invalidation(sessionId, GamePublisher.STATUS,
                    Set.copyOf(applied.statusMembers())));
        }
        if (!applied.sentMembers.isEmpty()) {
            invalidations.add(new GamePublisher.Invalidation(sessionId, GamePublisher.SENT,
                    Set.copyOf(applied.sentMembers)));
        }
        if (applied.historyChanged()) {
            invalidations.add(new GamePublisher.Invalidation(sessionId, GamePublisher.SPEEDHUNT_HISTORY, null));
        }
        if (applied.requestsChanged()) {
            invalidations.add(new GamePublisher.Invalidation(sessionId, GamePublisher.REQUESTS, null));
        }
        Set<Long> owners = new HashSet<>(applied.jokerMembers());
        if (applied.poolChanged()) {
            owners.addAll(GameMemberRepository.hunters(transaction, sessionId));
        }
        if (!owners.isEmpty()) {
            invalidations.add(new GamePublisher.Invalidation(sessionId, GamePublisher.JOKERS, Set.copyOf(owners)));
        }
        for (var invalidation : invalidations) {
            transaction.afterCommit(() -> publisher.invalidate(invalidation));
        }
    }

    private GameSettings settings() throws SQLException {
        if (settings == null) {
            settings = GameSettings.read(transaction, session);
        }
        return settings;
    }

    /**
     * Refuses what only the server applies: a live ping is delivered by its upload's first sample, and samples are
     * the server's own ticks ({@link GameLiveUploadRunner}). Checked for Tool-sent operations.
     */
    static void checkSent(List<GameOperation> operations) {
        for (GameOperation operation : operations) {
            if (operation instanceof GameOperation.PingDelivered ping && GameState.LIVE.equals(ping.mode())) {
                throw GameErrors.invalid("A live ping is delivered by the server with its live upload's first sample");
            }
            if (operation instanceof GameOperation.LiveUploadSample) {
                throw GameErrors.invalid("Live upload samples are the server's own ticks");
            }
        }
    }

    // Locking -----------------------------------------------------------------------------------------------

    /** The members whose state the operations touch, to lock in ascending order before applying them. */
    static Set<Long> members(GameTransaction transaction, long session, List<GameOperation> operations)
            throws SQLException {
        Set<Long> result = new TreeSet<>();
        for (GameOperation operation : operations) {
            switch (operation) {
                case GameOperation.Catch item -> result.add(item.memberId());
                case GameOperation.Release item -> result.add(item.memberId());
                case GameOperation.PingDelivered item -> result.add(item.targetMemberId());
                case GameOperation.PingFailed item -> result.add(item.targetMemberId());
                case GameOperation.RunEnded item -> result.add(item.targetMemberId());
                case GameOperation.LiveUploadStarted item -> {
                    if (item.sourceMemberId() != null) {
                        result.add(item.sourceMemberId());
                    }
                    if (item.recipientMemberId() != null) {
                        result.add(item.recipientMemberId());
                    }
                }
                case GameOperation.LiveUploadSample item -> GameStateRepository.upload(transaction, session,
                        item.liveUploadId()).ifPresent(upload -> result.add(upload.memberId()));
                case GameOperation.LiveUploadChanged item -> GameStateRepository.upload(transaction, session,
                        item.liveUploadId()).ifPresent(upload -> result.add(upload.memberId()));
                case GameOperation.LiveUploadEnded item -> GameStateRepository.upload(transaction, session,
                        item.liveUploadId()).ifPresent(upload -> result.add(upload.memberId()));
                case GameOperation.BreakStarted item -> {
                    if (item.requestId() != null) {
                        GameRequestRepository.find(transaction, session, item.requestId())
                                .map(GameRequest::targetMemberId).ifPresent(result::add);
                    }
                }
                case GameOperation.BreakCancelled item -> breakMember(transaction, session, item.breakId(), result);
                case GameOperation.HunterProximityStarted item -> {
                    if (item.requestId() != null) {
                        GameRequestRepository.find(transaction, session, item.requestId())
                                .map(GameRequest::targetMemberId).ifPresent(result::add);
                    }
                }
                case GameOperation.Checkpoint item -> {
                }
            }
        }
        result.removeIf(id -> id <= 0);
        return result;
    }

    private static void breakMember(GameTransaction transaction, long session, long breakId, Set<Long> result)
            throws SQLException {
        GameStateRepository.pause(transaction, session, breakId).ifPresent(item -> result.add(item.memberId()));
    }

    // Helpers -----------------------------------------------------------------------------------------------

    /** An active player or supporter of the session. */
    /** "Anarchist:in 3": the member's group name and number, for messages; the group names are read once. */
    private String label(GameMember member) throws SQLException {
        if (groupNames == null) {
            groupNames = GameMemberRepository.groupNames(transaction, session);
        }
        return GameMemberRepository.groupLabel(groupNames, member);
    }

    /** The hunters' group name ("Tschugger"), or "hunters" without one. */
    private String hunters() throws SQLException {
        return audience(TimetableInstruction.HUNTERS);
    }

    /** An audience in a sentence: its group name ("Tschugger"), or the audience ("players") without one. */
    private String audience(String audience) throws SQLException {
        if (groupNames == null) {
            groupNames = GameMemberRepository.groupNames(transaction, session);
        }
        String role = switch (audience) {
            case TimetableInstruction.HUNTERS -> GameMember.HUNTER;
            case TimetableInstruction.PLAYERS -> GameMember.PLAYER;
            default -> GameMember.SUPPORTER;
        };
        return groupNames.getOrDefault(role, audience);
    }

    /** Manual or geofence live tracking: one stream per member and audience. */
    private static boolean stream(String purpose) {
        return GameState.MANUAL.equals(purpose) || GameState.GEOFENCE_AUTO.equals(purpose);
    }

    private GameMember participant(long memberId) throws SQLException {
        GameMember member = GameMemberRepository.find(transaction, session, memberId)
                .orElseThrow(() -> GameErrors.invalid("Member " + memberId + " not found in this game session"));
        if (!GameMember.hasState(member.role())) {
            throw GameErrors.invalid(label(member) + " is not a player or supporter");
        }
        if (!member.active()) {
            throw GameErrors.conflict(label(member) + " is retired");
        }
        return member;
    }

    private boolean caught(long memberId) throws SQLException {
        return GameStateRepository.activeCatch(transaction, session, memberId).isPresent();
    }

    private boolean onBreak(long memberId) throws SQLException {
        return GameStateRepository.activeBreak(transaction, session, memberId)
                .map(item -> item.protects(transaction.now())).orElse(false);
    }

    /** Advances the member state revision for a change hunters can observe, and marks the status changed. */
    private void visible(long memberId) throws SQLException {
        transaction.bumpMemberState(memberId);
        statusChanged = true;
    }

    /**
     * Marks the members whose status shows a live upload that started, changed or ended: a manual or geofence upload's
     * source, the players or supporters it reaches and the spectators; a live relay's recipient. A live speedhunt
     * ping is speedhunt state, which every member's status shows ({@link #visible}). A penalty also marks the
     * hunters, unless a break withholds it from them: it does not advance the member's state revision, which hunters'
     * requests are based on.
     */
    private void uploadChanged(GameState.LiveUpload upload) throws SQLException {
        if (upload.relay()) {
            statusMembers.add(upload.recipientMemberId());
        } else if (!GameState.SPEEDHUNT_PING.equals(upload.purpose())) {
            statusMembers.add(upload.sourceMemberId());
            if (upload.toPlayers()) {
                statusMembers.addAll(GameMemberRepository.withRole(transaction, session, GameMember.PLAYER));
            }
            if (upload.toSupporters()) {
                statusMembers.addAll(GameMemberRepository.withRole(transaction, session, GameMember.SUPPORTER));
            }
            statusMembers.addAll(GameMemberRepository.withRole(transaction, session, GameMember.SPECTATOR));
            if (GameState.PENALTY.equals(upload.purpose())
                    && !GameTransportPenalties.withheld(transaction, session, upload)) {
                statusMembers.addAll(GameMemberRepository.withRole(transaction, session, GameMember.HUNTER));
            }
        }
    }

    private void result(int index, GameOperation operation, Long id, Long runId, Integer number, String source,
                        String status) {
        results.add(new Result(index, operation.name(), id, runId, number, source, status));
    }

    private GameState.Break pendingOrActiveBreak(long breakId) throws SQLException {
        return GameStateRepository.pause(transaction, session, breakId)
                .orElseThrow(() -> GameErrors.invalid("Break " + breakId + " not found in this game session"));
    }

    private GameState.LiveUpload upload(long id) throws SQLException {
        GameState.LiveUpload upload = GameStateRepository.upload(transaction, session, id)
                .orElseThrow(() -> GameErrors.invalid("Live upload " + id + " not found in this game session"));
        if (!upload.active()) {
            throw GameErrors.conflict("Live upload " + id + " has ended");
        }
        return upload;
    }

    private Instant deadline(String value, String label) {
        Instant deadline = GameTime.parseOptional(value, label);
        if (deadline != null && !deadline.isAfter(transaction.now())) {
            throw GameErrors.conflict("The " + label + " has passed");
        }
        return deadline;
    }

    // Applying ----------------------------------------------------------------------------------------------

    void apply(int index, GameOperation operation) throws Exception {
        switch (operation) {
            case GameOperation.Catch item -> catchMember(index, item);
            case GameOperation.Release item -> release(index, item);
            case GameOperation.PingDelivered item -> pingDelivered(index, item);
            case GameOperation.PingFailed item -> pingFailed(index, item);
            case GameOperation.RunEnded item -> runEnded(index, item);
            case GameOperation.LiveUploadStarted item -> liveUploadStarted(index, item);
            case GameOperation.LiveUploadSample item -> liveUploadSample(index, item);
            case GameOperation.LiveUploadChanged item -> liveUploadChanged(index, item);
            case GameOperation.LiveUploadEnded item -> liveUploadEnded(index, item);
            case GameOperation.BreakStarted item -> breakStarted(index, item);
            case GameOperation.BreakCancelled item -> breakCancelled(index, item);
            case GameOperation.HunterProximityStarted item -> hunterProximityStarted(index, item);
            case GameOperation.Checkpoint item -> {
                var checkpoint = GameDocumentService.putCheckpoint(transaction, objectMapper, session,
                        item.component(), item.expectedRevision(), item.schemaVersion(), item.document());
                result(index, item, checkpoint.revision(), null, null, null, null);
            }
        }
    }

    // Catches -----------------------------------------------------------------------------------------------

    private void catchMember(int index, GameOperation.Catch item) throws Exception {
        GameMember member = participant(item.memberId());
        if (caught(member.id())) {
            throw GameErrors.conflict(label(member) + " is already caught");
        }
        long id = GameStateRepository.insertCatch(transaction, session, member.id(),
                item.actor() == null ? actor : item.actor());
        GameChangeEvents.caught(transaction, publisher, session, member.id(), GameChangeEvents.ADDED, id,
                item.actor() == null ? actor : item.actor());
        visible(member.id());
        memberOut(member.id());
        result(index, item, id, null, null, null, null);
    }

    /**
     * A caught member's open requests end and return their jokers, their armed plans (fakes not bound yet,
     * planned breaks) are released, and an active break and hunter proximity joker end; their jokers stay used. Their
     * open ride or building visit ends, and no operator has to decide about a penalty any more.
     */
    private void memberOut(long memberId) throws Exception {
        var settled = GameRequestRepository.cancelOpen(transaction, publisher, session, memberId,
                GameRequest.CANCELLED, GameRequestService.OUT_OF_GAME);
        if (!settled.members().isEmpty() || settled.pool()) {
            requestsChanged = true;
        }
        jokerMembers.addAll(settled.members());
        poolChanged |= settled.pool();
        if (GameJokerService.releasePlans(transaction, publisher, session, memberId, "Its owner is out of the game")) {
            jokerMembers.add(memberId);
        }
        Optional<GameState.Break> active = GameStateRepository.activeBreak(transaction, session, memberId);
        if (active.isPresent()) {
            GameStateRepository.finishBreak(transaction, session, active.get().id(), GameState.ENDED);
        }
        memberLeft(memberId, GameHunterProximityRepository.CAUGHT);
        GameTransportPenalties.memberOut(transaction, publisher, session, participant(memberId), actor);
        // Their live uploads end, and so do the live relays to them.
        for (GameState.LiveUpload upload : GameStateRepository.activeUploads(transaction, session)) {
            if (upload.memberId() == memberId) {
                endUpload(upload, GameLiveEvents.CAUGHT);
            }
        }
    }

    private void release(int index, GameOperation.Release item) throws Exception {
        GameMember member = participant(item.memberId());
        String shown = label(member);
        GameState.Catch active = GameStateRepository.activeCatch(transaction, session, member.id())
                .orElseThrow(() -> GameErrors.conflict(shown + " is not caught"));
        GameStateRepository.release(transaction, session, active.id());
        GameChangeEvents.caught(transaction, publisher, session, member.id(), GameChangeEvents.REMOVED, active.id(),
                actor);
        visible(member.id());
        result(index, item, active.id(), null, null, null, null);
    }

    // Speedhunts --------------------------------------------------------------------------------------------

    private void pingDelivered(int index, GameOperation.PingDelivered item) throws Exception {
        boolean live = GameState.LIVE.equals(item.mode());
        if (!live && !GameState.STATIC.equals(item.mode())) {
            throw GameErrors.invalid("A ping is static or live");
        }
        if (!GameState.REAL.equals(item.source()) && !GameState.OPERATOR_FAKE.equals(item.source())) {
            throw GameErrors.invalid("A ping's source is real or operatorFake");
        }
        GameExecutionService.requireRunning(transaction, session);
        GameMember target = participant(item.targetMemberId());
        if (caught(target.id())) {
            throw GameErrors.conflict(label(target) + " is out of the game");
        }
        if (onBreak(target.id())) {
            throw GameErrors.conflict(label(target) + " is on a break");
        }
        if (item.requestId() != null
                && GameRequestRepository.find(transaction, session, item.requestId()).isEmpty()) {
            throw GameErrors.invalid("Request " + item.requestId() + " not found in this game session");
        }
        GameState.LiveUpload upload = null;
        if (live) {
            if (item.liveUploadId() == null) {
                throw GameErrors.invalid("A live ping names its live upload");
            }
            upload = upload(item.liveUploadId());
            if (!GameState.SPEEDHUNT_PING.equals(upload.purpose()) || upload.sourceMemberId() != target.id()) {
                throw GameErrors.invalid("Live upload " + upload.id() + " is not a live ping of "
                        + label(target));
            }
            if (upload.pingId() != null) {
                throw GameErrors.conflict("Live upload " + upload.id() + " already delivered its ping");
            }
        } else if (item.liveUploadId() != null) {
            throw GameErrors.invalid("A static ping has no live upload");
        }

        Optional<GameState.Run> active = GameStateRepository.activeRun(transaction, session, target.id());
        List<GameJokerRepository.Reservation> usedFakes = new ArrayList<>();
        long runId;
        if (active.isEmpty()) {
            if (item.number() != 1) {
                throw GameErrors.conflict(label(target) + " has no running speedhunt; ping "
                        + item.number() + " cannot be delivered");
            }
            runId = startRun(target, item, usedFakes);
        } else {
            runId = active.get().id();
            int next = GameStateRepository.lastPingNumber(transaction, session, runId) + 1;
            if (item.number() != next) {
                throw GameErrors.conflict("Ping " + item.number() + " is not the next ping (" + next
                        + ") of this speedhunt");
            }
        }

        // Armed fakes planned on this ping of a running speedhunt are used for every owner; only the target's own
        // applies. A request for one that is still open fails when its ping has passed.
        GameJokerRepository.Plan own = null;
        for (var plan : GameJokerRepository.plans(transaction, session,
                "p.boundrunid = ? AND p.pingnumber = ? AND " + GameJokerRepository.ARMED, runId, item.number())) {
            var reservation = GameJokerRepository.reservation(transaction, session, plan.reservationId())
                    .orElseThrow();
            GameJokerRepository.consume(transaction, reservation, "Tool", "Used on the planned speedhunt ping");
            usedFakes.add(reservation);
            fakes.add(new FakeOutcome(plan.reservationId(), GameJokerRepository.CONSUMED));
            jokerMembers.add(plan.memberId());
            if (plan.memberId() == target.id()) {
                own = plan;
            }
        }
        if (own == null) {
            own = GameJokerRepository.plans(transaction, session, "p.boundrunid = ? AND p.pingnumber = ?"
                    + " AND p.memberid = ? AND r.status = 'consumed'", runId, item.number(), target.id())
                    .stream().findFirst().orElse(null);
        }
        String source = item.source();
        Long fakePlan = null;
        if (own != null && GameState.REAL.equals(source)) {
            // An operator fake on the same ping wins; the joker is still used.
            source = GameState.JOKER_FAKE;
            fakePlan = own.reservationId();
            appliedFakes.put(target.id(), new AppliedFake(target.id(), own.latitude(), own.longitude(), live));
        }
        long pingId = GameStateRepository.insertPing(transaction, session, runId, item.number(), item.mode(), source,
                item.requestId(), fakePlan);
        for (var reservation : usedFakes) {
            // The ping's own event (or its live upload's) reports the fake it applies.
            if (!Long.valueOf(reservation.id()).equals(fakePlan)) {
                GameJokerEvents.used(transaction, publisher, reservation, "Tool", active.isEmpty()
                        ? "A speedhunt started" : "Its speedhunt ping was sent");
            }
        }
        if (upload == null) {
            GameChangeEvents.speedhuntPing(transaction, publisher, session,
                    GameStateRepository.run(transaction, session, runId).orElseThrow(), item.number(),
                    settings().pingsPerSpeedhunt(), source, item.requestId());
        } else {
            GameStateRepository.linkPing(transaction, session, upload.id(), pingId);
            GameStateRepository.sample(transaction, session, upload.id());
        }
        visible(target.id());
        historyChanged = true;
        result(index, item, pingId, runId, item.number(), source, null);
    }

    /**
     * Creates the run of a first delivered ping: uses the pool joker held for the target (by a hunter's request,
     * open or armed) or one more pool joker, and binds every armed speedhunt fake to the run, which uses its joker
     * ({@code usedFakes}).
     */
    private long startRun(GameMember target, GameOperation.PingDelivered item,
                          List<GameJokerRepository.Reservation> usedFakes) throws SQLException {
        GameJokerRepository.Reservation held = poolReservation(target.id(), false);
        GameJokerRepository.Reservation used;
        if (held != null) {
            GameJokerRepository.consume(transaction, held, item.startedBy() == null ? actor : item.startedBy(),
                    "Speedhunt started");
            used = held;
        } else {
            used = GameJokerRepository.useDirect(transaction, session, null, GameJokerRepository.SPEEDHUNT,
                    GameJokerRepository.UNTIMED, Boolean.TRUE.equals(item.overAllocate()),
                    item.startedBy() == null ? actor : item.startedBy(), "Speedhunt started");
        }
        poolChanged = true;
        Long requestId = item.requestId() != null ? item.requestId() : used.requestId();
        long runId = GameStateRepository.insertRun(transaction, session, target.id(),
                item.startedBy() == null ? actor : item.startedBy(), requestId, used.id());
        GameChangeEvents.speedhuntStarted(transaction, publisher, session,
                GameStateRepository.run(transaction, session, runId).orElseThrow(), used.overAllocated(),
                settings().pingsPerSpeedhunt());
        for (var plan : GameJokerRepository.plans(transaction, session,
                "p.unboundmemberid IS NOT NULL AND " + GameJokerRepository.ARMED)) {
            GameJokerRepository.bind(transaction, session, plan.reservationId(), runId);
            var reservation = GameJokerRepository.reservation(transaction, session, plan.reservationId())
                    .orElseThrow();
            GameJokerRepository.consume(transaction, reservation, "Tool", "Bound to a speedhunt");
            usedFakes.add(reservation);
            fakes.add(new FakeOutcome(plan.reservationId(), BOUND));
            jokerMembers.add(plan.memberId());
        }
        return runId;
    }

    /** The pool reservation held for a target: by an open or armed hunter's request (armed only, if asked). */
    private GameJokerRepository.Reservation poolReservation(long targetMemberId, boolean armedOnly)
            throws SQLException {
        for (var reservation : GameJokerRepository.reserved(transaction, session, null, true)) {
            if (reservation.requestId() == null || armedOnly && !reservation.armed()) {
                continue;
            }
            var request = GameRequestRepository.find(transaction, session, reservation.requestId());
            if (request.isPresent() && request.get().targetMemberId() != null
                    && request.get().targetMemberId() == targetMemberId) {
                return reservation;
            }
        }
        return null;
    }

    private void pingFailed(int index, GameOperation.PingFailed item) throws Exception {
        GameMember target = participant(item.targetMemberId());
        Long released = null;
        if (GameStateRepository.activeRun(transaction, session, target.id()).isEmpty()) {
            GameJokerRepository.Reservation armed = poolReservation(target.id(), true);
            if (armed != null) {
                GameJokerRepository.release(transaction, publisher, armed, "Tool",
                        item.reason() == null ? "The ping reached nobody" : item.reason());
                fakes.add(new FakeOutcome(armed.id(), GameJokerRepository.RELEASED));
                poolChanged = true;
                released = armed.id();
            }
        }
        result(index, item, released, null, null, null, null);
    }

    private void runEnded(int index, GameOperation.RunEnded item) throws Exception {
        GameMember target = participant(item.targetMemberId());
        if (!GameState.COMPLETED.equals(item.outcome()) && !GameState.TERMINATED.equals(item.outcome())) {
            throw GameErrors.invalid("A speedhunt is completed or terminated");
        }
        String shown = label(target);
        GameState.Run run = GameStateRepository.activeRun(transaction, session, target.id())
                .orElseThrow(() -> GameErrors.conflict(shown + " has no running speedhunt"));
        endRun(run, item.outcome(), item.reason());
        // The run's live ping ends with it.
        for (GameState.LiveUpload upload : GameStateRepository.activeUploads(transaction, session)) {
            if (GameState.SPEEDHUNT_PING.equals(upload.purpose()) && upload.memberId() == target.id()) {
                endUpload(upload, GameLiveEvents.RUN_ENDED);
            }
        }
        result(index, item, run.id(), run.id(), null, null, item.outcome());
    }

    /** Ends a run; armed fakes planned on pings it did not reach are returned (open requests for them fail later). */
    private void endRun(GameState.Run run, String outcome, String reason) throws SQLException {
        GameStateRepository.endRun(transaction, session, run.id(), outcome, reason);
        GameChangeEvents.speedhuntEnded(transaction, publisher, session, run, outcome, reason);
        for (var plan : GameJokerRepository.plans(transaction, session, "p.boundrunid = ? AND "
                + GameJokerRepository.ARMED, run.id())) {
            GameJokerRepository.release(transaction, publisher,
                    GameJokerRepository.reservation(transaction, session, plan.reservationId()).orElseThrow(),
                    "Tool", "The speedhunt ended before its ping");
            fakes.add(new FakeOutcome(plan.reservationId(), GameJokerRepository.RELEASED));
            jokerMembers.add(plan.memberId());
        }
        visible(run.targetMemberId());
        historyChanged = true;
    }

    // Live uploads ------------------------------------------------------------------------------------------

    private void liveUploadStarted(int index, GameOperation.LiveUploadStarted item) throws Exception {
        if (!GameState.PURPOSES.contains(item.purpose())) {
            throw GameErrors.invalid("Invalid live upload purpose");
        }
        boolean relay = GameState.HUNTER_RELAY.equals(item.purpose());
        boolean speedhunt = GameState.SPEEDHUNT_PING.equals(item.purpose());
        if (relay != (item.sourceMemberId() == null) || relay != (item.recipientMemberId() != null)) {
            throw GameErrors.invalid(relay ? "A hunter relay names its recipient" : "A live upload names its source");
        }
        if (item.intervalSeconds() < 1 || item.intervalSeconds() > MAX_INTERVAL_SECONDS) {
            throw GameErrors.invalid("Invalid live upload interval");
        }
        if (Boolean.TRUE.equals(item.useJoker()) && !relay) {
            throw GameErrors.invalid("Only a hunter relay uses a joker");
        }
        if (!speedhunt && (item.pingNumber() != null || item.startedBy() != null)) {
            throw GameErrors.invalid("Only a live speedhunt ping has a ping number");
        }
        if (relay && (item.toHunters() || item.toPlayers() || item.toSupporters())) {
            throw GameErrors.invalid("A hunter relay has no audiences");
        }
        if (speedhunt && (!item.toHunters() || item.toPlayers() || item.toSupporters())) {
            throw GameErrors.invalid(GamePingEngine.HUNTERS_ONLY);
        }
        if (!relay && !item.toHunters() && !item.toPlayers() && !item.toSupporters()) {
            throw GameErrors.invalid("A live upload names its audiences");
        }
        boolean stream = stream(item.purpose());
        if (stream && (item.toHunters() ? 1 : 0) + (item.toPlayers() ? 1 : 0) + (item.toSupporters() ? 1 : 0) != 1) {
            throw GameErrors.invalid("Live tracking names exactly one audience");
        }
        GameExecutionService.requireRunning(transaction, session);
        GameMember member = participant(relay ? item.recipientMemberId() : item.sourceMemberId());
        if (caught(member.id())) {
            throw GameErrors.conflict(label(member) + " is out of the game");
        }
        if (speedhunt && onBreak(member.id())) {
            throw GameErrors.conflict(label(member) + " is on a break");
        }
        String target = item.toHunters() ? TimetableInstruction.HUNTERS
                : item.toPlayers() ? TimetableInstruction.PLAYERS : TimetableInstruction.SUPPORTERS;
        for (GameState.LiveUpload other : GameStateRepository.activeUploads(transaction, session)) {
            if (other.memberId() != member.id()) {
                continue;
            }
            if (stream && stream(other.purpose()) && other.audiences().contains(target)) {
                throw GameErrors.conflict(label(member) + " already has live tracking to " + audience(target));
            }
            if (!stream && other.purpose().equals(item.purpose())) {
                throw GameErrors.conflict(label(member) + " already has an active " + item.purpose()
                        + " live upload");
            }
        }
        if (item.requestId() != null
                && GameRequestRepository.find(transaction, session, item.requestId()).isEmpty()) {
            throw GameErrors.invalid("Request " + item.requestId() + " not found in this game session");
        }
        boolean overAllocate = Boolean.TRUE.equals(item.overAllocate());
        Integer number = null;
        if (speedhunt) {
            number = nextPing(member, item.pingNumber(), overAllocate);
        }
        if (Boolean.TRUE.equals(item.useJoker()) && !overAllocate && GameJokerRepository.available(transaction,
                session, member.id(), GameJokerRepository.HUNTER_POSITIONS, GameJokerRepository.UNTIMED) <= 0) {
            throw GameErrors.conflict("No joker to get the " + hunters() + " positions is left for " + label(member)
                    + "; confirm a use beyond the allocation");
        }
        long id = GameStateRepository.insertUpload(transaction, session, item.purpose(),
                relay ? null : member.id(), relay ? member.id() : null, item.toHunters(), item.toPlayers(),
                item.toSupporters(), new GameStateRepository.UploadOptions(item.intervalSeconds(),
                        deadline(item.deadline(), "live upload deadline"), item.reason(), item.requestId(),
                        Boolean.TRUE.equals(item.useJoker()), overAllocate, number,
                        speedhunt ? (item.startedBy() == null ? actor : item.startedBy()) : null));
        GameState.LiveUpload upload = GameStateRepository.upload(transaction, session, id).orElseThrow();
        if (upload.visibleToHunters()) {
            visible(member.id());
        }
        uploadChanged(upload);
        GameLiveEvents.started(transaction, publisher, session, upload);
        result(index, item, id, null, number, null, GameState.ACTIVE);
    }

    /**
     * The ping a live speedhunt ping delivers with its first sample: the next of the target's running speedhunt,
     * or ping 1 of a new one, whose pool joker must be held for the target, available, or allowed beyond the
     * allocation.
     */
    private int nextPing(GameMember target, Integer requested, boolean overAllocate) throws SQLException {
        Optional<GameState.Run> run = GameStateRepository.activeRun(transaction, session, target.id());
        int next = run.isEmpty() ? 1 : GameStateRepository.lastPingNumber(transaction, session, run.get().id()) + 1;
        if (requested != null && requested != next) {
            throw GameErrors.conflict("Ping " + requested + " is not the next ping (" + next + ") of this speedhunt");
        }
        Integer limit = settings().pingsPerSpeedhunt();
        if (limit != null && next > limit) {
            throw GameErrors.conflict("The speedhunt of " + label(target) + " reached its ping limit");
        }
        if (run.isEmpty() && !overAllocate && poolReservation(target.id(), false) == null
                && GameJokerRepository.available(transaction, session, null, GameJokerRepository.SPEEDHUNT,
                        GameJokerRepository.UNTIMED) <= 0) {
            throw GameErrors.conflict("No speedhunt joker is left in the pool of the " + hunters()
                    + "; confirm a use beyond the allocation");
        }
        return next;
    }

    /** A live relay uses one "Get hunter positions" joker per activation, with its first tick that delivers. */
    private void relayJoker(GameState.LiveUpload upload, Boolean overAllocate) throws SQLException {
        if (!GameState.HUNTER_RELAY.equals(upload.purpose())) {
            throw GameErrors.invalid("Only a hunter relay uses a joker");
        }
        if (upload.reservationId() != null) {
            return;
        }
        var used = GameJokerRepository.useDirect(transaction, session, upload.recipientMemberId(),
                GameJokerRepository.HUNTER_POSITIONS, GameJokerRepository.UNTIMED, Boolean.TRUE.equals(overAllocate),
                actor, "Live " + GameMemberRepository.hunters(transaction, session, "hunter") + " relay");
        GameStateRepository.linkReservation(transaction, session, upload.id(), used.id());
        jokerMembers.add(upload.recipientMemberId());
    }

    /**
     * An active manual live upload's timer and reason change in place: both are replaced (a null deadline runs until
     * stopped, a null or blank reason is none). Its source, the members it reaches and the spectators see the change,
     * hunters too when it reaches them; a {@code changed} event is written.
     */
    private void liveUploadChanged(int index, GameOperation.LiveUploadChanged item) throws Exception {
        GameExecutionService.requireRunning(transaction, session);
        GameState.LiveUpload before = upload(item.liveUploadId());
        if (!GameState.MANUAL.equals(before.purpose())) {
            throw GameErrors.invalid("Only manual live tracking changes its timer and reason");
        }
        Instant deadline = deadline(item.deadline(), "live upload deadline");
        String reason = item.reason() == null || item.reason().isBlank() ? null : item.reason();
        GameStateRepository.changeUpload(transaction, session, before.id(), deadline, reason);
        GameState.LiveUpload after = GameStateRepository.upload(transaction, session, before.id()).orElseThrow();
        if (after.visibleToHunters()) {
            visible(after.memberId());
        }
        uploadChanged(after);
        GameLiveEvents.changed(transaction, publisher, session, before, after);
        result(index, item, after.id(), null, null, null, GameState.ACTIVE);
    }

    /** A delivering tick of a server-run upload (server-internal). */
    private void liveUploadSample(int index, GameOperation.LiveUploadSample item) throws Exception {
        GameState.LiveUpload upload = upload(item.liveUploadId());
        GameStateRepository.sample(transaction, session, upload.id());
        if (upload.relay() && upload.lastSampleAt() == null) {
            // The recipient's status shows that the live relay delivers.
            statusMembers.add(upload.recipientMemberId());
        }
        if (Boolean.TRUE.equals(item.useJoker())) {
            relayJoker(upload, item.overAllocate());
        }
        if (upload.pingId() != null) {
            var ping = GameStateRepository.ping(transaction, session, upload.pingId()).orElseThrow();
            if (GameState.JOKER_FAKE.equals(ping.source())) {
                var plan = GameJokerRepository.plan(transaction, session, ping.fakePlanId()).orElseThrow();
                appliedFakes.put(plan.memberId(), new AppliedFake(plan.memberId(), plan.latitude(), plan.longitude(),
                        true));
            }
        }
        result(index, item, upload.id(), null, null, null, GameState.ACTIVE);
    }

    /**
     * Stores the live upload of a penalty ({@link GameTransportPenalties}); {@link #penaltyStarted} reports it once its
     * violation names it. A penalty is never one of the member's ordinary live uploads: several can run at once and
     * beside them.
     */
    GameState.LiveUpload insertPenalty(long memberId, String reason, int intervalSeconds, Instant deadline)
            throws SQLException {
        long id = GameStateRepository.insertUpload(transaction, session, GameState.PENALTY, memberId, null, true,
                false, false, new GameStateRepository.UploadOptions(intervalSeconds, deadline, reason, null, false,
                        false, null, null));
        penalties.add(id);
        return GameStateRepository.upload(transaction, session, id).orElseThrow();
    }

    void penaltyStarted(GameState.LiveUpload upload) throws SQLException {
        uploadChanged(upload);
        GameLiveEvents.started(transaction, publisher, session, upload);
    }

    /** The penalties these operations started. */
    Set<Long> penalties() {
        return penalties;
    }

    private void liveUploadEnded(int index, GameOperation.LiveUploadEnded item) throws Exception {
        GameState.LiveUpload upload = upload(item.liveUploadId());
        String reason = item.endReason() == null || item.endReason().isBlank() ? "stopped" : item.endReason().strip();
        endUpload(upload, reason);
        result(index, item, upload.id(), null, null, null, GameState.ENDED);
    }

    /**
     * Ends an active live upload with its {@code ended} event, whatever ends it: a stop, its deadline, a catch, the
     * end of its speedhunt, the game stopping, the member retiring. A live speedhunt ping that never reached anyone
     * returns the pool joker armed for the speedhunt it would have started ({@code pingFailed}); one whose ping was
     * the last of its speedhunt completes that speedhunt ({@code runEnded completed}), as the Tool did when such a
     * Live Ping stopped. A catch, a retirement and the end of the speedhunt do neither.
     */
    void endUpload(GameState.LiveUpload upload, String reason) throws Exception {
        endUpload(upload, reason, null);
    }

    /** Ends an active live upload; {@code detail} explains a refusal that ended it. */
    void endUpload(GameState.LiveUpload upload, String reason, String detail) throws Exception {
        GameStateRepository.endUpload(transaction, session, upload.id(), reason);
        boolean penalty = GameState.PENALTY.equals(upload.purpose());
        if (upload.visibleToHunters() && !penalty) {
            visible(upload.memberId());
        }
        uploadChanged(upload);
        if (upload.lastSampleAt() != null && GameSentPositions.visible(GameLiveUploadRunner.path(upload))) {
            sent(upload.sourceMemberId());
        }
        GameLiveEvents.Ended effects = GameLiveEvents.Ended.NONE;
        if (GameState.SPEEDHUNT_PING.equals(upload.purpose())) {
            historyChanged = true;
            if (!GameLiveEvents.QUIET_ENDS.contains(reason)) {
                effects = finishLivePing(upload);
            }
        }
        GameState.LiveUpload ended = GameStateRepository.upload(transaction, session, upload.id()).orElseThrow();
        GameLiveEvents.ended(transaction, publisher, session, ended, reason, detail, effects);
        if (penalty) {
            GameTransportPenalties.ended(transaction, publisher, session, ended, reason);
        }
    }

    private GameLiveEvents.Ended finishLivePing(GameState.LiveUpload upload) throws Exception {
        long target = upload.memberId();
        Optional<GameState.Run> run = GameStateRepository.activeRun(transaction, session, target);
        if (upload.pingId() == null) {
            if (run.isPresent()) {
                return GameLiveEvents.Ended.NONE;
            }
            GameJokerRepository.Reservation armed = poolReservation(target, true);
            if (armed == null) {
                return GameLiveEvents.Ended.NONE;
            }
            GameJokerRepository.release(transaction, publisher, armed, "Server", "The Live Ping reached nobody");
            fakes.add(new FakeOutcome(armed.id(), GameJokerRepository.RELEASED));
            poolChanged = true;
            return new GameLiveEvents.Ended(armed.id(), null);
        }
        var ping = GameStateRepository.ping(transaction, session, upload.pingId()).orElseThrow();
        Integer limit = settings().pingsPerSpeedhunt();
        if (run.isEmpty() || run.get().id() != ping.runId() || limit == null
                || GameStateRepository.lastPingNumber(transaction, session, run.get().id()) < limit) {
            return GameLiveEvents.Ended.NONE;
        }
        endRun(run.get(), GameState.COMPLETED, "ping limit");
        return new GameLiveEvents.Ended(null, run.get().id());
    }

    // Breaks ------------------------------------------------------------------------------------------------

    /**
     * Why the member's break cannot start now, or null; an active break of the member that is past its deadline (it
     * no longer protects) ends first, as the deadline ends it ({@link #endBreak}).
     */
    String breakBlocked(GameMember member) throws Exception {
        if (caught(member.id())) {
            return label(member) + " is out of the game";
        }
        Optional<GameState.Break> active = GameStateRepository.activeBreak(transaction, session, member.id());
        if (active.isPresent() && !active.get().protects(transaction.now())) {
            endBreak(active.get());
            active = Optional.empty();
        }
        if (active.isPresent()) {
            return label(member) + " is already on a break";
        }
        if (GameStateRepository.speedhuntRunning(transaction, session)) {
            return BREAK_UNAVAILABLE;
        }
        return null;
    }

    private void checkBreakCanStart(GameMember member) throws Exception {
        String blocked = breakBlocked(member);
        if (blocked != null) {
            throw GameErrors.conflict(blocked);
        }
        // A break protects only while hunters see the participant through mirrors.
        GameAccessRule.checkBreakStart(transaction, session, member.id());
    }

    /**
     * What every break start does besides its row: armed timetable fakes of the member inside the break are released,
     * and the member's jokers and status change (hunters see it).
     *
     * @return the number of timetable fakes released
     */
    private int breakBegins(long memberId, Instant deadline) throws SQLException {
        int released = 0;
        for (var plan : GameJokerRepository.plans(transaction, session, "p.memberid = ? AND p.timetableentryid IS NOT"
                + " NULL AND " + GameJokerRepository.ARMED, memberId)) {
            var entry = GameTimetableRepository.find(transaction, session, plan.timetableEntryId());
            if (entry.isPresent() && !entry.get().scheduledAt().isAfter(deadline)) {
                GameJokerRepository.release(transaction, publisher,
                        GameJokerRepository.reservation(transaction, session, plan.reservationId()).orElseThrow(),
                        actor, "Its timetable ping falls inside a break");
                fakes.add(new FakeOutcome(plan.reservationId(), GameJokerRepository.RELEASED));
                released++;
            }
        }
        jokerMembers.add(memberId);
        visible(memberId);
        return released;
    }

    /**
     * The immediate break of a {@code jokerBreak} request that succeeds with this delivery. It lasts its
     * reservation's duration from now: the break row stores it, and it sets the deadline.
     */
    private void breakStarted(int index, GameOperation.BreakStarted item) throws Exception {
        if (item.requestId() == null) {
            throw GameErrors.invalid("A break start names the break request it starts");
        }
        GameRequest request = GameRequestRepository.find(transaction, session, item.requestId())
                .orElseThrow(() -> GameErrors.invalid("Request " + item.requestId() + " not found"));
        if (!GameRequest.BREAK.equals(request.type()) || request.plannedBreak()) {
            throw GameErrors.invalid("Request " + request.id() + " is not a break that starts now");
        }
        if (!GameRequest.SUCCEEDED.equals(request.status())) {
            throw GameErrors.conflict("Request " + request.id() + " did not succeed");
        }
        if (GameStateRepository.breaks(transaction, session).stream()
                .anyMatch(other -> java.util.Objects.equals(other.requestId(), request.id()))) {
            throw GameErrors.conflict("The break of request " + request.id() + " already started");
        }
        GameMember member = participant(request.targetMemberId());
        checkBreakCanStart(member);
        GameJokerRepository.Reservation reservation = GameJokerRepository.ofRequest(transaction, session,
                request.id()).stream().findFirst().orElseThrow(() -> GameErrors.conflict("Request " + request.id()
                + " holds no break joker"));
        Instant deadline = transaction.now().plusSeconds(reservation.durationSeconds());
        long breakId = GameStateRepository.insertActiveBreak(transaction, session, member.id(), deadline,
                reservation.durationSeconds(), GameState.BY_PARTICIPANT, request.id(), reservation.id());
        immediateBreaks.add(request.id());
        breakBegins(member.id(), deadline);
        result(index, item, breakId, null, null, null, GameState.ACTIVE);
    }

    private void breakCancelled(int index, GameOperation.BreakCancelled item) throws Exception {
        GameState.Break pause = pendingOrActiveBreak(item.breakId());
        if (!pause.pending()) {
            throw GameErrors.conflict("Break " + pause.id() + " is " + pause.state() + " and cannot become "
                    + GameState.CANCELLED);
        }
        returnBreak(pause, GameState.CANCELLED, item.detail() == null ? "Cancelled by an operator" : item.detail());
        result(index, item, pause.id(), null, null, null, GameState.CANCELLED);
    }

    /** A planned or waiting break that never started ends ({@code cancelled} or {@code missed}); its joker returns. */
    private void returnBreak(GameState.Break pause, String state, String detail) throws SQLException {
        GameStateRepository.finishBreak(transaction, session, pause.id(), state);
        var reservation = GameJokerRepository.reservation(transaction, session, pause.reservationId()).orElseThrow();
        if (reservation.reserved()) {
            GameJokerRepository.release(transaction, publisher, reservation, actor, detail);
        }
        jokerMembers.add(pause.memberId());
    }

    // Breaks the server runs ({@link GameBreakRunner}) ------------------------------------------------------------

    /**
     * An active break ends ({@code ended}): at its deadline, or before a new break of its member once the deadline
     * has passed. Hunters see it; an {@code ended} event is written.
     */
    void endBreak(GameState.Break pause) throws SQLException {
        GameStateRepository.finishBreak(transaction, session, pause.id(), GameState.ENDED);
        visible(pause.memberId());
        GameBreakEvents.ended(transaction, publisher, session, pause);
    }

    /** A planned break waits at its start: it becomes {@code waiting} (members see that it waits). */
    void waitBreak(GameState.Break pause) throws SQLException {
        if (GameState.PLANNED.equals(pause.state())) {
            GameStateRepository.waitBreak(transaction, session, pause.id());
            jokerMembers.add(pause.memberId());
        }
    }

    /** A planned or waiting break whose planned end passed before it could start is missed; its joker returns. */
    void missBreak(GameState.Break pause) throws SQLException {
        returnBreak(pause, GameState.MISSED, "The planned break was missed");
    }

    /**
     * A planned or waiting break starts and lasts until {@code deadline}: its joker is used, and it takes effect like
     * every break start ({@link #breakBegins}). The caller checked that it can start ({@link #breakBlocked} and the
     * access rule).
     *
     * @return the number of armed timetable fakes it released
     */
    int startPlannedBreak(GameState.Break pause, Instant deadline) throws SQLException {
        var reservation = GameJokerRepository.reservation(transaction, session, pause.reservationId()).orElseThrow();
        GameJokerRepository.consume(transaction, reservation, actor, "The planned break started");
        GameStateRepository.startBreak(transaction, session, pause, deadline);
        return breakBegins(pause.memberId(), deadline);
    }

    // Operator changes of breaks (API 16) -------------------------------------------------------------------

    private GameState.Break operatorBreak(long breakId) throws SQLException {
        return GameStateRepository.pause(transaction, session, breakId)
                .orElseThrow(() -> GameErrors.notFound("Break " + breakId + " not found"));
    }

    /** Why a break that is neither pending nor running cannot change any more (409). */
    private static WebApplicationException breakOver(GameState.Break pause) {
        return GameErrors.conflict(switch (pause.state()) {
            case GameState.CANCELLED -> "Break " + pause.id() + " was cancelled";
            case GameState.MISSED -> "Break " + pause.id() + " was missed";
            default -> "Break " + pause.id() + " has already ended";
        });
    }

    /**
     * An operator ends an active break now ({@code ended}, {@code endReason} {@code stopped}); its joker stays used.
     * Hunters see the end, as at the deadline. 409 for a planned or waiting break (cancel it instead) and for one
     * that has ended, also one past its deadline that the server has not ended yet.
     */
    GameState.Break stopBreak(long breakId) throws Exception {
        GameState.Break pause = operatorBreak(breakId);
        if (pause.pending()) {
            throw GameErrors.conflict("Break " + breakId + " has not started; cancel it instead");
        }
        if (!pause.protects(transaction.now())) {
            throw breakOver(pause);
        }
        transaction.lockMemberStates(Set.of(pause.memberId()));
        GameStateRepository.finishBreak(transaction, session, pause.id(), GameState.ENDED);
        visible(pause.memberId());
        GameBreakEvents.ended(transaction, publisher, session, pause, GameBreakEvents.STOPPED, actor);
        return GameStateRepository.pause(transaction, session, breakId).orElseThrow();
    }

    /**
     * Whether a new length of {@code seconds} makes the break overlap another break of its member. Only the time it
     * gains is checked, so a shorter break is never refused: an active break gains from its old deadline to its new
     * one, and must not reach a planned or waiting break of the member (also one already waiting behind it); a
     * planned or waiting break, which starts at its planned start, now, or once the member's active break ends
     * (whichever is latest), gains from its old end to its new end.
     */
    private boolean lengthens(GameState.Break pause, int seconds, Instant now) throws SQLException {
        Instant from;
        Instant oldEnd;
        if (pause.active()) {
            from = pause.startedAt();
            oldEnd = pause.deadline();
        } else {
            from = pause.plannedStart().isBefore(now) ? now : pause.plannedStart();
            Optional<GameState.Break> current = GameStateRepository.activeBreak(transaction, session,
                    pause.memberId()).filter(item -> item.protects(now));
            if (current.isPresent() && current.get().deadline().isAfter(from)) {
                from = current.get().deadline();
            }
            oldEnd = from.plusSeconds(pause.durationSeconds());
        }
        Instant newEnd = from.plusSeconds(seconds);
        if (!newEnd.isAfter(oldEnd)) {
            return false;
        }
        if (pause.active()) {
            // A planned or waiting break of the member due before the new end would wait longer behind it.
            for (GameState.Break other : GameStateRepository.currentBreaks(transaction, session, pause.memberId())) {
                if (other.pending() && other.id() != pause.id() && other.plannedStart().isBefore(newEnd)) {
                    return true;
                }
            }
        }
        Instant gained = oldEnd.isBefore(now) ? now : oldEnd;
        return GameJokerService.breakOverlaps(transaction, session, pause.memberId(), gained,
                Duration.between(gained, newEnd).getSeconds(), pause.id());
    }

    /**
     * An operator changes a break's length to {@code seconds} in all (API 16): an active break then ends at
     * {@code startedAt + seconds}, which must be after now (409: stop it instead); a planned or waiting break lasts
     * {@code seconds} once it starts. Its joker's reservation and the accounting stay as they are. A longer break
     * must not overlap another break of the member (409, {@link #lengthens}); a shorter one is never refused. An
     * active break's change is seen by the hunters (its end); a planned one's only by its owner and the operators.
     * Without a change nothing is written.
     */
    GameState.Break changeBreakDuration(long breakId, int seconds) throws Exception {
        GameState.Break pause = operatorBreak(breakId);
        Instant now = transaction.now();
        Instant previousDeadline = pause.deadline();
        if (pause.active()) {
            if (!pause.protects(now)) {
                throw breakOver(pause);
            }
            if (!pause.startedAt().plusSeconds(seconds).isAfter(now)) {
                throw GameErrors.conflict("The break has already lasted longer than that; stop it instead");
            }
        } else if (!pause.pending()) {
            throw breakOver(pause);
        }
        if (seconds == pause.durationSeconds()
                && (!pause.active() || pause.deadline().equals(pause.startedAt().plusSeconds(seconds)))) {
            return pause;
        }
        if (lengthens(pause, seconds, now)) {
            throw GameErrors.conflict("This break would overlap another break of this participant");
        }
        if (pause.active()) {
            transaction.lockMemberStates(Set.of(pause.memberId()));
        }
        GameStateRepository.changeBreakDuration(transaction, session, pause, seconds);
        GameState.Break changed = GameStateRepository.pause(transaction, session, breakId).orElseThrow();
        if (changed.active()) {
            visible(changed.memberId());
        } else {
            jokerMembers.add(changed.memberId());
            statusMembers.add(changed.memberId());
        }
        GameBreakEvents.durationChanged(transaction, publisher, session, changed, pause.durationSeconds(),
                previousDeadline, actor);
        return changed;
    }

    // Hunter proximity jokers -------------------------------------------------------------------------------

    /**
     * A hunter proximity joker started or ended: its holder's jokers and status change, and the spectators' status.
     * Hunters are never told (D8).
     */
    private void hunterProximityChanged(long memberId) throws SQLException {
        jokerMembers.add(memberId);
        statusMembers.add(memberId);
        statusMembers.addAll(GameMemberRepository.withRole(transaction, session, GameMember.SPECTATOR));
    }

    /**
     * Ends an active hunter proximity joker with {@code reason} ({@link GameHunterProximityRepository}) and writes its
     * {@code ended} event. A joker past its deadline always ends with {@code deadline}, since it ended then.
     */
    void endHunterProximity(GameState.HunterProximity row, String reason) throws SQLException {
        String ending = row.on(transaction.now()) ? reason : GameHunterProximityRepository.DEADLINE;
        GameHunterProximityRepository.end(transaction, session, row, ending);
        hunterProximityChanged(row.memberId());
        GameHunterProximityEvents.ended(transaction, publisher, session,
                GameHunterProximityRepository.find(transaction, session, row.id()).orElseThrow(), ending);
    }

    /** A caught or retired member's hunter proximity joker ends ({@code caught} or {@code retired}). */
    void memberLeft(long memberId, String reason) throws SQLException {
        Optional<GameState.HunterProximity> active = GameHunterProximityRepository.active(transaction, session,
                memberId);
        if (active.isPresent()) {
            endHunterProximity(active.get(), reason);
        }
    }

    /**
     * Refuses a new hunter proximity joker of the member (409): while the game is stopped, when the member is
     * caught, has no tracker (the Tool could not watch it) or their joker is still on, and without an alert radius in
     * the settings. A joker past its deadline ends
     * first, as the deadline ended it.
     */
    private void checkHunterProximityCanStart(GameMember member) throws Exception {
        GameExecutionService.requireRunning(transaction, session);
        if (caught(member.id())) {
            throw GameErrors.conflict(label(member) + " is out of the game");
        }
        if (member.trackerId() == null) {
            throw GameErrors.conflict(label(member) + " has no tracker");
        }
        Optional<GameState.HunterProximity> active = GameHunterProximityRepository.active(transaction, session,
                member.id());
        if (active.isPresent() && !active.get().on(transaction.now())) {
            endHunterProximity(active.get(), GameHunterProximityRepository.DEADLINE);
            active = Optional.empty();
        }
        if (active.isPresent()) {
            throw GameErrors.conflict(label(member) + " already has an active hunter proximity joker");
        }
        if (settings().hunterProximityRadiusMeters() == null) {
            throw GameErrors.conflict(GameJokerService.RADIUS_REQUIRED);
        }
    }

    /** Inserts the active joker of a used reservation and writes its {@code started} event. */
    private GameState.HunterProximity beginHunterProximity(long memberId, GameJokerRepository.Reservation used,
                                                           Long requestId) throws SQLException {
        long id = GameHunterProximityRepository.insert(transaction, session, memberId, used.durationSeconds(),
                requestId, used.id());
        GameState.HunterProximity row = GameHunterProximityRepository.find(transaction, session, id).orElseThrow();
        hunterProximityChanged(memberId);
        GameHunterProximityEvents.started(transaction, publisher, session, row);
        return row;
    }

    /**
     * The hunter proximity joker of a {@code jokerHunterProximity} request that succeeds in this delivery (400
     * otherwise) starts now and lasts the duration of the request's joker, which the request's success used.
     */
    private void hunterProximityStarted(int index, GameOperation.HunterProximityStarted item) throws Exception {
        if (item.requestId() == null) {
            throw GameErrors.invalid("A hunter proximity start names the request it starts");
        }
        GameRequest request = GameRequestRepository.find(transaction, session, item.requestId())
                .orElseThrow(() -> GameErrors.invalid("Request " + item.requestId() + " not found"));
        if (!GameRequest.HUNTER_PROXIMITY.equals(request.type())) {
            throw GameErrors.invalid("Request " + request.id() + " is not a hunter proximity joker request");
        }
        if (!succeededHunterProximity.contains(request.id())) {
            throw GameErrors.invalid("Request " + request.id() + " starts its hunter proximity joker only in the"
                    + " delivery that completes it with succeeded");
        }
        if (GameHunterProximityRepository.ofRequest(transaction, session, request.id()).isPresent()) {
            throw GameErrors.conflict("The hunter proximity joker of request " + request.id() + " already started");
        }
        GameMember member = participant(request.targetMemberId());
        checkHunterProximityCanStart(member);
        GameJokerRepository.Reservation reservation = GameJokerRepository.ofRequest(transaction, session,
                request.id()).stream().findFirst().orElseThrow(() -> GameErrors.conflict("Request " + request.id()
                + " holds no hunter proximity joker"));
        if (reservation.reserved()) {
            GameJokerRepository.consume(transaction, reservation, actor, "Hunter proximity joker started");
            reservation = GameJokerRepository.reservation(transaction, session, reservation.id()).orElseThrow();
        }
        if (!GameJokerRepository.CONSUMED.equals(reservation.status())) {
            throw GameErrors.conflict("Request " + request.id() + " holds no hunter proximity joker");
        }
        GameState.HunterProximity row = beginHunterProximity(member.id(), reservation, request.id());
        startedHunterProximity.add(request.id());
        result(index, item, row.id(), null, null, null, GameState.ACTIVE);
    }

    /**
     * An operator starts a member's hunter proximity joker now: it uses one joker of the duration
     * {@link GameJokerService#resolveDuration} resolves, or one beyond the allocation with {@code overAllocate}.
     */
    GameState.HunterProximity startHunterProximity(long memberId, Integer durationSeconds, boolean overAllocate)
            throws Exception {
        GameMember member = participant(memberId);
        checkHunterProximityCanStart(member);
        int duration = GameJokerService.resolveDuration(transaction, session, member.id(),
                GameJokerRepository.HUNTER_PROXIMITY, durationSeconds, overAllocate);
        boolean over = GameJokerRepository.available(transaction, session, member.id(),
                GameJokerRepository.HUNTER_PROXIMITY, duration) <= 0;
        GameJokerRepository.Reservation used = GameJokerRepository.useDirect(transaction, session, member.id(),
                GameJokerRepository.HUNTER_PROXIMITY, duration, overAllocate, actor, over
                        ? "Started by an operator beyond the allocation" : "Started by an operator");
        return beginHunterProximity(member.id(), used, null);
    }

    /** An operator stops an active hunter proximity joker ({@code stopped}); its joker is not returned. */
    GameState.HunterProximity stopHunterProximity(long id) throws Exception {
        GameState.HunterProximity row = GameHunterProximityRepository.find(transaction, session, id)
                .orElseThrow(() -> GameErrors.notFound("Hunter proximity joker " + id + " not found"));
        if (!row.on(transaction.now())) {
            throw GameErrors.conflict("Hunter proximity joker " + id + " has already ended");
        }
        endHunterProximity(row, GameHunterProximityRepository.STOPPED);
        return GameHunterProximityRepository.find(transaction, session, id).orElseThrow();
    }

    /**
     * An operator changes an active hunter proximity joker's length to {@code seconds} in all, counted from its
     * start (API 16); its deadline moves, its joker accounting stays. 404 when the session has no such joker, 409
     * when it has ended or the new deadline is not after now (stop it instead). Its holder and the spectators are
     * told, never the hunters. Without a change nothing is written.
     */
    GameState.HunterProximity changeHunterProximityDuration(long id, int seconds) throws Exception {
        GameState.HunterProximity row = GameHunterProximityRepository.find(transaction, session, id)
                .orElseThrow(() -> GameErrors.notFound("Hunter proximity joker " + id + " not found"));
        Instant now = transaction.now();
        if (!row.on(now)) {
            throw GameErrors.conflict("Hunter proximity joker " + id + " has already ended");
        }
        if (!row.startedAt().plusSeconds(seconds).isAfter(now)) {
            throw GameErrors.conflict("The hunter proximity joker has already lasted longer than that; stop it"
                    + " instead");
        }
        if (seconds == row.durationSeconds() && row.deadline().equals(row.startedAt().plusSeconds(seconds))) {
            return row;
        }
        GameHunterProximityRepository.changeDuration(transaction, session, row, seconds);
        GameState.HunterProximity changed = GameHunterProximityRepository.find(transaction, session, id)
                .orElseThrow();
        hunterProximityChanged(changed.memberId());
        GameHunterProximityEvents.durationChanged(transaction, publisher, session, changed, row.durationSeconds(),
                row.deadline(), actor);
        return changed;
    }

}
