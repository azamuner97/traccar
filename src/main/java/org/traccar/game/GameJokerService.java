/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Jokers of data model 2: players and supporters hold "Get hunter positions", fake ping, break and hunter proximity
 * jokers; the hunters share a pool of speedhunt jokers.
 *
 * <ul>
 * <li>Operators grant and revoke unused quantities; every change is in the ledger in the same transaction.</li>
 * <li>Break and hunter proximity jokers are timed ({@link GameJokerRepository#TIMED_TYPES}): each grant fixes their
 * duration, inventories are kept per type and duration, and a use names its duration
 * ({@link #resolveDuration}).</li>
 * <li>A request reserves a use; a succeeded request uses it, except that fake pings, planned breaks and pool
 * jokers are armed and used when they take effect. Any other end returns it.</li>
 * <li>A fake ping is planned on one of the owner's timetable pings, on a ping of the next speedhunt (it binds to
 * the next run that starts and is used for every owner, never refunded), or on a ping of a running speedhunt.</li>
 * <li>A planned break lives in its break row; its reservation holds the joker until it starts.</li>
 * <li>Fake plans, unused inventories and planned breaks are private to their owner and the operators; joker
 * invalidations reach only them (and the hunters for their pool).</li>
 * <li>A hunter proximity joker starts now, with a {@code jokerHunterProximity} request or by an operator
 * ({@link #startHunterProximity}), and ends at its deadline, with a catch or retirement, or when an operator stops
 * it ({@link #stopHunterProximity}); a used joker is never returned. Its holder, the operators and the spectators
 * see it; the hunters never do.</li>
 * <li>Limit jokers extend a limit of transport and buildings ({@link #changeLimit}): they are granted and taken back,
 * never requested, reserved or used, and appear in no inventory.</li>
 * </ul>
 */
@Singleton
public class GameJokerService {

    public static final String USE_TIMETABLE = "timetable";
    public static final String USE_SPEEDHUNT = "speedhunt";
    public static final String USE_RUNNING_SPEEDHUNT = "runningSpeedhunt";
    public static final String USE_PLANNED_BREAK = "plannedBreak";
    /** Bound speedhunt fakes listed for an owner, and for the operators across the session. */
    static final int BOUND_FAKES_OWN = 5;
    static final int BOUND_FAKES_OVERVIEW = 50;
    /** How long an ended hunter proximity joker stays in the operators' overview. */
    static final long ENDED_HUNTER_PROXIMITY_SECONDS = 3600;
    public static final GameText RADIUS_REQUIRED = new GameText("Set an alert radius in the game settings first",
            "Es ist noch kein Warnradius eingestellt; frag die Spielleitung");
    static final GameText INVALID_DURATION = new GameText("A joker duration is a whole number of seconds from 1 to "
            + GameJokerRepository.MAX_DURATION_SECONDS, "Eine Dauer liegt zwischen 1 Sekunde und 24 Stunden");
    private static final GameText TOO_LATE = new GameText("This can no longer be cancelled",
            "Das lässt sich nicht mehr abbrechen");
    public static final String RADIUS_IN_USE = "The alert radius cannot be cleared while members hold, have reserved"
            + " or have on hunter proximity jokers";

    /**
     * One inventory: a member's type and duration, or the pool. {@code durationSeconds} is null for untimed types,
     * and for the empty item a timed type shows while the member holds no duration of it.
     */
    public record Inventory(Long memberId, String type, Integer durationSeconds, int granted, int used, int reserved,
                            int available, int overAllocated) {
    }

    /** A fake's plan; {@code boundRunId} is the opaque run reference, shown to operators only. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FakePlan(double latitude, double longitude, Long entryId, Instant scheduledAt, Integer pingNumber,
                           boolean bound, Long boundRunId) {
    }

    /**
     * A planned or waiting break: {@code durationSeconds} is the break's own length once it starts, its joker's
     * duration unless an operator changed it (API 16); the reservation's {@code durationSeconds} stays the joker's.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlannedBreak(long breakId, Instant startsAt, int durationSeconds, String state, String plannedBy) {
    }

    /**
     * A reservation with its plan: {@code armed} plans have no open request any more. {@code durationSeconds} is
     * the reserved joker's duration, null for untimed types.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Reservation(long id, Long memberId, String type,
                              @JsonInclude(JsonInclude.Include.ALWAYS) Integer durationSeconds, Long requestId,
                              String status, boolean armed,
                              boolean overAllocated, Instant createdAt, String use, FakePlan fake,
                              PlannedBreak plannedBreak) {
    }

    public record FakeEntry(long entryId, Instant scheduledAt, boolean taken) {
    }

    /**
     * A hunter proximity joker for the operators: {@code state} {@code active} or {@code ended} (one past its
     * deadline is shown ended at its deadline, with {@code endReason} {@code deadline}); {@code requestId} is null for
     * an operator's start; {@code overAllocated} when its use was beyond the allocation.
     */
    public record HunterProximity(long id, long memberId, String state, Instant startedAt, Instant deadline,
                                  int durationSeconds, Instant endedAt, String endReason, Long requestId,
                                  Long reservationId, boolean overAllocated) {
    }

    /** The holder's active hunter proximity joker: the operators' object without the request and reservation. */
    public record OwnHunterProximity(long id, long memberId, String state, Instant startedAt, Instant deadline,
                                     int durationSeconds, Instant endedAt, String endReason, boolean overAllocated) {
    }

    /**
     * {@code hunterProximity}: the active hunter proximity jokers and those that ended in the last hour, newest
     * first; {@code transport}: the limit jokers of transport and buildings, which are no inventories.
     */
    public record Overview(List<Inventory> inventories, List<Reservation> reservations,
                           List<Reservation> boundFakes, List<HunterProximity> hunterProximity,
                           List<GameTransport.JokerRow> transport) {
    }

    /**
     * {@code pingsPerSpeedhunt}: the ping limit a speedhunt fake must stay within (null: no limit);
     * {@code hunterProximity}: the owner's active hunter proximity joker, or null;
     * {@code groupHunterPingRecipients}: who a group hunter ping reaches ({@link GameSettings#OWN_GROUP} or
     * {@link GameSettings#BOTH_GROUPS}).
     */
    public record Own(List<Inventory> inventories, List<Reservation> reservations, List<FakeEntry> timetableEntries,
                      Integer pingsPerSpeedhunt, OwnHunterProximity hunterProximity,
                      String groupHunterPingRecipients) {
    }

    /** The hunters' pool: {@link Own} without what only the participants' jokers need, which hunters never see. */
    public record Pool(List<Inventory> inventories, List<Reservation> reservations, List<FakeEntry> timetableEntries,
                       Integer pingsPerSpeedhunt) {
    }

    /** A ledger entry; {@code durationSeconds} is null for untimed types. */
    public record LedgerEntry(long id, Long memberId, String type, Integer durationSeconds, String kind, int quantity,
                              Long requestId, Long reservationId, String actor, String detail, Instant occurredAt) {
    }

    /**
     * A grant (positive) or revocation (negative) for a member, or for the hunters' pool (no member).
     * {@code durationSeconds} names the duration of timed types: a grant without one takes the default from the
     * settings; a revocation without one takes the member's only duration with unused jokers. Untimed types have
     * none.
     */
    public record Change(Long memberId, String type, Integer quantity, Integer durationSeconds, String reason) {
    }

    /** An operator's direct use, such as a manual hunter relay. */
    public record Use(Long memberId, String type, Boolean overAllocate, String detail) {
    }

    public record UseOutcome(Long memberId, String type, boolean overAllocated, long reservationId) {
    }

    /** A balance that does not equal the sum of its ledger entries. */
    private final GameTransactions transactions;
    private final GamePublisher publisher;

    @Inject
    public GameJokerService(GameTransactions transactions, GamePublisher publisher) {
        this.transactions = transactions;
        this.publisher = publisher;
    }

    static String type(String value, Long memberId) {
        if (value == null || !GameJokerRepository.MEMBER_TYPES.contains(value)
                && !GameJokerRepository.POOL_TYPES.contains(value)) {
            throw GameErrors.invalid("Unknown joker type");
        }
        if (GameJokerRepository.poolType(value) != (memberId == null)) {
            throw GameErrors.invalid("Speedhunt jokers belong to the hunters' pool; other jokers to players and"
                    + " supporters");
        }
        return value;
    }

    /** An active player or supporter of the session, who can hold jokers. */
    static GameMember holder(GameTransaction transaction, long sessionId, long memberId) throws SQLException {
        GameMember member = GameMemberRepository.find(transaction, sessionId, memberId)
                .orElseThrow(() -> GameErrors.invalid("Jokers belong to players and supporters of this session"));
        if (!GameMember.hasState(member.role())) {
            throw GameErrors.invalid("Jokers belong to players and supporters of this session");
        }
        if (!member.active()) {
            throw GameErrors.conflict(GameMemberRepository.groupLabel(transaction, member) + " is retired");
        }
        return member;
    }

    /** Registers the after-commit joker invalidation for owners, and for the hunters when the pool changed. */
    void notifyOwners(GameTransaction transaction, long sessionId, Set<Long> members, boolean pool)
            throws SQLException {
        Set<Long> owners = new HashSet<>(members);
        if (pool) {
            owners.addAll(GameMemberRepository.hunters(transaction, sessionId));
        }
        if (!owners.isEmpty()) {
            Set<Long> recipients = Set.copyOf(owners);
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.JOKERS, recipients)));
        }
    }

    // Durations ---------------------------------------------------------------------------------------------

    /** A duration as the API shows it: null for untimed types. */
    static Integer apiDuration(String type, int durationSeconds) {
        return GameJokerRepository.timed(type) ? durationSeconds : null;
    }

    private static String label(String type) {
        return GameJokerRepository.HUNTER_PROXIMITY.equals(type) ? "hunter proximity" : type;
    }

    /** The answer to a member who has no joker of a timed type, or none of the duration they chose. */
    private static GameText noJoker(String type, List<Integer> available) {
        String german = GameJokerRepository.HUNTER_PROXIMITY.equals(type) ? "Joker für die Nähewarnung"
                : "Pausen-Joker";
        if (available.isEmpty()) {
            return new GameText("No " + label(type) + " joker is available", "Du hast keinen " + german + " mehr");
        }
        String choices = choices(available);
        return new GameText("No " + label(type) + " joker of this duration is available; choose " + choices,
                "Du hast keinen " + german + " mit dieser Dauer; wähl " + choices);
    }

    /** A duration a client gave: null, or whole seconds from 1 to 24 h (400 otherwise). */
    static Integer durationParameter(Integer durationSeconds) {
        if (durationSeconds != null && (durationSeconds < 1
                || durationSeconds > GameJokerRepository.MAX_DURATION_SECONDS)) {
            throw GameErrors.invalid(INVALID_DURATION);
        }
        return durationSeconds;
    }

    /** The default duration in seconds of a timed type from the settings; 409 when it is unset. */
    static int defaultDuration(GameTransaction transaction, long sessionId, String type) throws SQLException {
        Integer seconds = GameSettings.read(transaction, sessionId).defaultJokerSeconds(type);
        if (seconds == null) {
            throw GameErrors.conflict("Set a default " + label(type) + " duration in the game settings or give a"
                    + " duration");
        }
        return seconds;
    }

    /**
     * Resolves the duration of one use of a member's timed joker (plan 4.3): a {@code jokerBreak} or
     * {@code jokerHunterProximity} request, an operator's break plan, or an operator's hunter proximity start. The
     * caller holds the session lock and then reserves or uses one joker of the result.
     * <ul>
     * <li><b>Given:</b> {@code requested} must be a duration the member holds with at least one available joker;
     * otherwise 409, unless {@code overAllocate} is set: then any duration from 1 s to 24 h is allowed.</li>
     * <li><b>Single:</b> without {@code requested}, the member's only duration with an available joker.</li>
     * <li><b>Ambiguous:</b> several such durations answer 409 "Choose a duration".</li>
     * <li><b>Beyond the allocation:</b> with none available, {@code overAllocate} takes the default duration from
     * the settings (409 without one); without {@code overAllocate} the answer is 409.</li>
     * </ul>
     * An out-of-range {@code requested} answers 400.
     *
     * @param type a type of {@link GameJokerRepository#TIMED_TYPES}
     * @return the duration in whole seconds
     */
    public static int resolveDuration(GameTransaction transaction, long sessionId, long memberId, String type,
                                      Integer requested, boolean overAllocate) throws SQLException {
        if (!GameJokerRepository.timed(type)) {
            throw new IllegalArgumentException("Not a timed joker type: " + type);
        }
        durationParameter(requested);
        List<Integer> available = GameJokerRepository.availableDurations(transaction, sessionId, memberId, type);
        if (requested != null) {
            if (available.contains(requested) || overAllocate) {
                return requested;
            }
            throw GameErrors.conflict(noJoker(type, available));
        }
        if (available.size() == 1) {
            return available.get(0);
        }
        if (available.size() > 1) {
            throw GameErrors.conflict(new GameText("Choose a duration: " + choices(available),
                    "Wähl eine Dauer: " + choices(available)));
        }
        if (!overAllocate) {
            throw GameErrors.conflict(noJoker(type, available));
        }
        return defaultDuration(transaction, sessionId, type);
    }

    /** Durations for a message, such as "10 min, 20 min" or "90 s". */
    private static String choices(List<Integer> durations) {
        List<String> result = new ArrayList<>();
        for (int seconds : durations) {
            result.add(seconds % 60 == 0 ? seconds / 60 + " min" : seconds + " s");
        }
        return String.join(", ", result);
    }

    // Views -------------------------------------------------------------------------------------------------

    private static Inventory inventory(GameTransaction transaction, long sessionId, Long memberId, String type,
                                       int durationSeconds) throws SQLException {
        int[] balance = GameJokerRepository.balance(transaction, sessionId, memberId, type, durationSeconds);
        int reserved = GameJokerRepository.reservedCount(transaction, sessionId, memberId, type, durationSeconds);
        return new Inventory(memberId, type, apiDuration(type, durationSeconds), balance[0], balance[1], reserved,
                Math.max(0, balance[0] - balance[1] - reserved), Math.max(0, balance[1] - balance[0]));
    }

    /**
     * A member's inventories: one item per untimed type, and for a timed type one per duration ordered by
     * duration, or one empty item without a duration when the member holds none.
     */
    private static List<Inventory> inventories(GameTransaction transaction, long sessionId, List<Long> memberIds)
            throws SQLException {
        List<Inventory> result = new ArrayList<>();
        for (long memberId : memberIds) {
            for (String type : GameJokerRepository.MEMBER_TYPES) {
                if (!GameJokerRepository.timed(type)) {
                    result.add(inventory(transaction, sessionId, memberId, type, GameJokerRepository.UNTIMED));
                    continue;
                }
                List<Integer> durations = GameJokerRepository.durations(transaction, sessionId, memberId, type);
                if (durations.isEmpty()) {
                    result.add(new Inventory(memberId, type, null, 0, 0, 0, 0, 0));
                }
                for (int duration : durations) {
                    result.add(inventory(transaction, sessionId, memberId, type, duration));
                }
            }
        }
        return result;
    }

    static Reservation view(GameTransaction transaction, long sessionId, GameJokerRepository.Reservation item,
                            boolean operator) throws SQLException {
        FakePlan fake = null;
        PlannedBreak planned = null;
        String use = null;
        Optional<GameJokerRepository.Plan> plan = GameJokerRepository.plan(transaction, sessionId, item.id());
        if (plan.isPresent()) {
            var value = plan.get();
            Instant scheduled = value.timetable() ? GameTimetableRepository.find(transaction, sessionId,
                    value.timetableEntryId()).map(GameTimetableRepository.Entry::scheduledAt).orElse(null) : null;
            boolean bound = value.boundRunId() != null && GameJokerRepository.CONSUMED.equals(item.status());
            fake = new FakePlan(value.latitude(), value.longitude(), value.timetableEntryId(), scheduled,
                    value.pingNumber(), bound, operator ? value.boundRunId() : null);
            if (value.timetable()) {
                use = USE_TIMETABLE;
            } else {
                // A fake on a running speedhunt was requested with that speedhunt's run token.
                boolean running = item.requestId() != null && GameRequestRepository.find(transaction, sessionId,
                        item.requestId()).map(request -> request.parameters().hasNonNull("runToken")).orElse(false);
                use = running ? USE_RUNNING_SPEEDHUNT : USE_SPEEDHUNT;
            }
        }
        Optional<GameState.Break> pause = GameStateRepository.breakOfReservation(transaction, sessionId, item.id());
        if (pause.isPresent() && pause.get().plannedStart() != null) {
            planned = new PlannedBreak(pause.get().id(), pause.get().plannedStart(), pause.get().durationSeconds(),
                    pause.get().state(), pause.get().plannedBy());
            use = USE_PLANNED_BREAK;
        }
        return new Reservation(item.id(), item.memberId(), item.type(),
                apiDuration(item.type(), item.durationSeconds()), item.held() ? item.requestId() : null,
                item.status(), item.armed(), item.overAllocated(), item.createdAt(), use, fake, planned);
    }

    private static List<Reservation> views(GameTransaction transaction, long sessionId,
                                           List<GameJokerRepository.Reservation> items, boolean operator)
            throws SQLException {
        List<Reservation> result = new ArrayList<>();
        for (var item : items) {
            result.add(view(transaction, sessionId, item, operator));
        }
        return result;
    }

    /** The latest fakes bound to a speedhunt (used), of one owner or of the session. */
    private static List<Reservation> boundFakes(GameTransaction transaction, long sessionId, Long memberId,
                                                int limit, boolean operator) throws SQLException {
        List<Reservation> result = new ArrayList<>();
        for (var item : GameJokerRepository.latest(transaction, sessionId, GameJokerRepository.FAKE_PING,
                GameJokerRepository.CONSUMED, 0)) {
            if (result.size() >= limit) {
                break;
            }
            if (memberId != null && !memberId.equals(item.memberId())) {
                continue;
            }
            var plan = GameJokerRepository.plan(transaction, sessionId, item.id());
            if (plan.isPresent() && plan.get().boundRunId() != null) {
                result.add(view(transaction, sessionId, item, operator));
            }
        }
        return result;
    }

    /** The operators' overview: every inventory and the pool, open reservations and the latest bound fakes. */
    public Overview overview(long sessionId) throws Exception {
        return transactions.read(transaction -> {
            GameDocumentService.sessionExists(transaction, sessionId);
            return overview(transaction, sessionId);
        });
    }

    /** The operators' overview inside a transaction (also for the operator snapshot). */
    static Overview overview(GameTransaction transaction, long sessionId) throws SQLException {
        Set<Long> holders = new LinkedHashSet<>();
        for (GameMember member : GameMemberRepository.list(transaction, sessionId)) {
            if (member.active() && GameMember.hasState(member.role())) {
                holders.add(member.id());
            }
        }
        holders.addAll(transaction.list("SELECT DISTINCT memberid FROM tc_game_jokers WHERE gamesessionid = ?"
                + " AND type IN ('" + String.join("', '", GameJokerRepository.MEMBER_TYPES) + "')"
                + " ORDER BY memberid", rows -> rows.getLong(1), sessionId));
        List<Inventory> inventories = inventories(transaction, sessionId, List.copyOf(holders));
        for (String type : GameJokerRepository.POOL_TYPES) {
            inventories.add(inventory(transaction, sessionId, null, type, GameJokerRepository.UNTIMED));
        }
        List<HunterProximity> proximity = new ArrayList<>();
        Instant since = transaction.now().minusSeconds(ENDED_HUNTER_PROXIMITY_SECONDS);
        for (GameState.HunterProximity row : GameHunterProximityRepository.since(transaction, sessionId, since)) {
            HunterProximity item = hunterProximity(transaction, sessionId, row);
            if (item.endedAt() == null || !item.endedAt().isBefore(since)) {
                proximity.add(item);
            }
        }
        return new Overview(inventories,
                views(transaction, sessionId, GameJokerRepository.reserved(transaction, sessionId, null, false), true),
                boundFakes(transaction, sessionId, null, BOUND_FAKES_OVERVIEW, true), proximity,
                GameTransportService.jokers(transaction, sessionId));
    }

    /**
     * A hunter proximity joker as the API shows it. An active row past its deadline counts as ended: it shows
     * {@code ended} at its deadline with {@code endReason} {@code deadline}, as the server will mark it.
     */
    static HunterProximity hunterProximity(GameTransaction transaction, long sessionId, GameState.HunterProximity row)
            throws SQLException {
        boolean expired = row.active() && !row.on(transaction.now());
        boolean overAllocated = row.reservationId() != null && GameJokerRepository.reservation(transaction,
                sessionId, row.reservationId()).map(GameJokerRepository.Reservation::overAllocated).orElse(false);
        return new HunterProximity(row.id(), row.memberId(), expired ? GameState.ENDED : row.state(),
                row.startedAt(), row.deadline(), row.durationSeconds(), expired ? row.deadline() : row.endedAt(),
                expired ? GameHunterProximityRepository.DEADLINE : row.endReason(), row.requestId(),
                row.reservationId(), overAllocated);
    }

    /** The member's hunter proximity joker that is on now, as its holder sees it; null when none is. */
    private static OwnHunterProximity ownHunterProximity(GameTransaction transaction, long sessionId, long memberId)
            throws SQLException {
        Optional<GameState.HunterProximity> row = GameHunterProximityRepository.active(transaction, sessionId,
                memberId).filter(item -> item.on(transaction.now()));
        if (row.isEmpty()) {
            return null;
        }
        HunterProximity item = hunterProximity(transaction, sessionId, row.get());
        return new OwnHunterProximity(item.id(), item.memberId(), item.state(), item.startedAt(), item.deadline(),
                item.durationSeconds(), item.endedAt(), item.endReason(), item.overAllocated());
    }

    /**
     * A player's or supporter's own jokers: inventory, open reservations with their plans, the latest own fakes
     * that bound to a speedhunt (without the run reference), and the timetable pings a fake can still replace.
     */
    public Own own(GameMember owner) throws Exception {
        if (!GameMember.hasState(owner.role())) {
            throw new jakarta.ws.rs.ForbiddenException("Only players and supporters hold jokers");
        }
        return transactions.read(transaction -> {
            long sessionId = owner.gameSessionId();
            List<Reservation> reservations = views(transaction, sessionId,
                    GameJokerRepository.reserved(transaction, sessionId, owner.id(), false), false);
            reservations.addAll(boundFakes(transaction, sessionId, owner.id(), BOUND_FAKES_OWN, false));
            Set<Long> taken = new HashSet<>(GameJokerRepository.openFakeEntries(transaction, sessionId, owner.id()));
            List<FakeEntry> entries = new ArrayList<>();
            for (var entry : GameTimetableRepository.upcoming(transaction, sessionId, owner.id(),
                    transaction.now().plusSeconds(GameTimetableService.FAKE_CUTOFF_SECONDS))) {
                if (TimetableInstruction.fakeEligible(entry.content())) {
                    entries.add(new FakeEntry(entry.id(), entry.scheduledAt(), taken.contains(entry.id())));
                }
            }
            GameSettings settings = GameSettings.read(transaction, sessionId);
            return new Own(inventories(transaction, sessionId, List.of(owner.id())), reservations, entries,
                    settings.pingsPerSpeedhunt(), ownHunterProximity(transaction, sessionId, owner.id()),
                    settings.groupHunterPingRecipients());
        });
    }

    /** The hunters' pool: its inventory and the pool jokers held by requests or armed. Every hunter sees it. */
    public Pool pool(long sessionId) throws Exception {
        return transactions.read(transaction -> {
            GameDocumentService.sessionExists(transaction, sessionId);
            List<Inventory> inventories = new ArrayList<>();
            for (String type : GameJokerRepository.POOL_TYPES) {
                inventories.add(inventory(transaction, sessionId, null, type, GameJokerRepository.UNTIMED));
            }
            return new Pool(inventories, views(transaction, sessionId,
                    GameJokerRepository.reserved(transaction, sessionId, null, true), false), List.of(),
                    GameSettings.read(transaction, sessionId).pingsPerSpeedhunt());
        });
    }

    public List<LedgerEntry> ledger(long sessionId, int requestedLimit) throws Exception {
        int limit = requestedLimit <= 0 ? 200 : Math.min(requestedLimit, 1000);
        return transactions.read(transaction -> {
            GameDocumentService.sessionExists(transaction, sessionId);
            return transaction.list("SELECT id, memberid, type, durationseconds, kind, quantity, requestid,"
                    + " reservationid, actor, detail, occurredat FROM tc_game_joker_ledger WHERE gamesessionid = ?"
                    + " ORDER BY id DESC", limit,
                    rows -> new LedgerEntry(rows.getLong("id"), GameTransaction.longOrNull(rows, "memberid"),
                            rows.getString("type"), apiDuration(rows.getString("type"), rows.getInt("durationseconds")),
                            rows.getString("kind"), rows.getInt("quantity"),
                            GameTransaction.longOrNull(rows, "requestid"),
                            GameTransaction.longOrNull(rows, "reservationid"), rows.getString("actor"),
                            rows.getString("detail"), GameTime.get(rows, "occurredat")), sessionId);
        });
    }

    // Operator changes --------------------------------------------------------------------------------------

    private static int quantity(Change change) {
        if (change == null || change.quantity() == null || change.quantity() == 0
                || Math.abs(change.quantity()) > 1000) {
            throw GameErrors.invalid("A non-zero quantity is required");
        }
        return change.quantity();
    }

    /**
     * Grants (positive quantity) or revokes (negative) unused jokers; revoking never takes used or reserved ones.
     * Timed types change the inventory of one duration ({@link Change}): a grant needs a duration or a default in the
     * settings, a hunter proximity joker grant also an alert radius, and a revocation needs a duration while the
     * member holds unused jokers of several. A grant is told to the holder, or to every hunter for the pool.
     */
    public Inventory change(long sessionId, Change change, String actor) throws Exception {
        quantity(change);
        String type = type(change.type(), change.memberId());
        boolean timed = GameJokerRepository.timed(type);
        if (!timed && change.durationSeconds() != null) {
            throw GameErrors.invalid("Only break and hunter proximity jokers have a duration");
        }
        durationParameter(change.durationSeconds());
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            if (change.memberId() != null) {
                holder(transaction, sessionId, change.memberId());
            }
            int duration = GameJokerRepository.UNTIMED;
            if (timed && change.quantity() > 0) {
                if (GameJokerRepository.HUNTER_PROXIMITY.equals(type)
                        && GameSettings.read(transaction, sessionId).hunterProximityRadiusMeters() == null) {
                    throw GameErrors.conflict(RADIUS_REQUIRED);
                }
                duration = change.durationSeconds() != null ? change.durationSeconds()
                        : defaultDuration(transaction, sessionId, type);
            } else if (timed) {
                duration = revokedDuration(transaction, sessionId, change.memberId(), type, change.durationSeconds());
            }
            if (change.quantity() > 0) {
                GameAccessRule.checkGrant(transaction, sessionId, type);
            }
            int available = GameJokerRepository.available(transaction, sessionId, change.memberId(), type, duration);
            if (change.quantity() < 0 && -change.quantity() > available) {
                throw GameErrors.conflict("Only " + available + " unused joker(s) can be revoked");
            }
            int[] balance = GameJokerRepository.balance(transaction, sessionId, change.memberId(), type, duration);
            GameJokerRepository.store(transaction, sessionId, change.memberId(), type, duration,
                    balance[0] + change.quantity(), balance[1]);
            GameJokerRepository.ledger(transaction, sessionId, change.memberId(), type, duration,
                    change.quantity() > 0 ? GameJokerRepository.GRANT : GameJokerRepository.REVOKE,
                    Math.abs(change.quantity()), null, null, actor, change.reason());
            GameJokerEvents.changed(transaction, publisher, sessionId, change.memberId(), type, duration,
                    change.quantity(), actor, change.reason());
            transaction.bumpSession();
            notifyOwners(transaction, sessionId, change.memberId() == null ? Set.of() : Set.of(change.memberId()),
                    change.memberId() == null);
            Inventory inventory = inventory(transaction, sessionId, change.memberId(), type, duration);
            if (change.quantity() > 0) {
                GameNotices.jokersGranted(transaction, publisher, sessionId, change.memberId(), type, duration,
                        change.quantity(), inventory.available());
            }
            return inventory;
        });
    }

    /** Whether a joker type extends a limit of transport and buildings ({@link #changeLimit}). */
    public static boolean limitType(String type) {
        return type != null && GameTransport.TYPES.contains(type);
    }

    /**
     * Grants or takes back limit jokers of a member: an entry type of {@link GameTransport#TYPES}, the quantity in the
     * unit of its limit. They extend the limit at once and are never reserved or booked as used, so only what the
     * member has not used up yet can be taken back. A grant needs an active type with a limit per game for the
     * member ({@code noLimit}).
     */
    public GameTransport.JokerRow changeLimit(long sessionId, Change change, String actor) throws Exception {
        int quantity = quantity(change);
        String type = change.type();
        if (!limitType(type) || change.memberId() == null) {
            throw GameErrors.invalid("Limit jokers belong to players and supporters");
        }
        if (change.durationSeconds() != null) {
            throw GameErrors.invalid("Only break and hunter proximity jokers have a duration");
        }
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameMember member = holder(transaction, sessionId, change.memberId());
            transaction.lockMemberStates(List.of(member.id()));
            GameTransportCounter before = GameTransportRepository.counter(transaction, sessionId, member);
            GameTransportCounter.Usage usage = before.usage(member.id(), type);
            if (quantity > 0 && usage.limit() == null) {
                throw new GameTransport.Refused(GameTransport.NO_LIMIT, GameMemberRepository.groupLabel(transaction,
                        member) + " has no limit per game for " + GameTransport.label(type));
            }
            if (-quantity > usage.available()) {
                throw GameErrors.conflict("Only " + usage.available() + " unused joker(s) can be revoked");
            }
            int granted = usage.granted() + quantity;
            GameJokerRepository.store(transaction, sessionId, member.id(), type, GameJokerRepository.UNTIMED, granted,
                    0);
            GameJokerRepository.ledger(transaction, sessionId, member.id(), type, GameJokerRepository.UNTIMED,
                    quantity > 0 ? GameJokerRepository.GRANT : GameJokerRepository.REVOKE, Math.abs(quantity), null,
                    null, actor, change.reason());
            GameJokerEvents.limitChanged(transaction, publisher, sessionId, member.id(), type, usage.unit(), quantity,
                    actor, change.reason());
            GameTransportService.jokersChanged(transaction, publisher, sessionId, member.id(), type, before, granted,
                    GameEventData.name(actor));
            transaction.bumpSession();
            // The holder's joker list does not show them; the operators' does.
            transaction.afterCommit(() -> publisher.operators(GamePublisher.JOKERS));
            return GameTransportRepository.counter(transaction, sessionId, member).usage(member.id(), type).jokers();
        });
    }

    /**
     * The duration a revocation of a timed type takes: the given one, or else the member's only duration with
     * unused jokers (409 when there are several).
     */
    private static int revokedDuration(GameTransaction transaction, long sessionId, long memberId, String type,
                                       Integer requested) throws SQLException {
        if (requested != null) {
            return requested;
        }
        List<Integer> durations = GameJokerRepository.availableDurations(transaction, sessionId, memberId, type);
        if (durations.size() > 1) {
            throw GameErrors.conflict("Choose the duration to revoke: " + choices(durations));
        }
        return durations.isEmpty() ? GameJokerRepository.UNTIMED : durations.get(0);
    }

    /**
     * Uses one joker directly for an operator action inside a delivery (a manual hunter relay). Reserved uses are
     * never taken; without an available joker the use needs {@code overAllocate}.
     */
    static UseOutcome use(GameTransaction transaction, long sessionId, Use use, GameOperations applied)
            throws SQLException {
        if (use == null || use.memberId() == null) {
            throw GameErrors.invalid("A joker use names its member");
        }
        if (!GameJokerRepository.HUNTER_POSITIONS.equals(use.type())) {
            throw GameErrors.invalid("Operator actions use only Get hunter positions jokers; a speedhunt uses its"
                    + " pool joker with its first ping");
        }
        holder(transaction, sessionId, use.memberId());
        var used = GameJokerRepository.useDirect(transaction, sessionId, use.memberId(), use.type(),
                GameJokerRepository.UNTIMED, Boolean.TRUE.equals(use.overAllocate()), applied.actor(), use.detail());
        applied.positionJokerUsed(used);
        return new UseOutcome(use.memberId(), use.type(), used.overAllocated(), used.id());
    }

    // Planned breaks ----------------------------------------------------------------------------------------

    /**
     * Whether a break of a member from {@code start} lasting {@code seconds} would overlap their active break,
     * another planned or waiting break, or a break they requested. A start that has passed counts from now; each
     * break takes its own duration, and a requested break the duration of its reservation.
     */
    static boolean breakOverlaps(GameTransaction transaction, long sessionId, long memberId, Instant start,
                                 long seconds) throws SQLException {
        return breakOverlaps(transaction, sessionId, memberId, start, seconds, null);
    }

    /** {@link #breakOverlaps(GameTransaction, long, long, Instant, long)} without the break {@code except}. */
    static boolean breakOverlaps(GameTransaction transaction, long sessionId, long memberId, Instant start,
                                 long seconds, Long except) throws SQLException {
        Instant now = transaction.now();
        Instant from = start.isBefore(now) ? now : start;
        Instant to = from.plusSeconds(seconds);
        List<Instant[]> intervals = new ArrayList<>();
        for (GameState.Break pause : GameStateRepository.currentBreaks(transaction, sessionId, memberId)) {
            if (except != null && pause.id() == except) {
                continue;
            }
            if (pause.active()) {
                if (pause.deadline().isAfter(now)) {
                    intervals.add(new Instant[] {pause.startedAt(), pause.deadline()});
                }
            } else {
                Instant other = pause.plannedStart().isBefore(now) ? now : pause.plannedStart();
                intervals.add(new Instant[] {other, other.plusSeconds(pause.durationSeconds())});
            }
        }
        for (GameRequest request : GameRequestRepository.open(transaction, sessionId)) {
            if (GameRequest.BREAK.equals(request.type()) && request.requesterMemberId() != null
                    && request.requesterMemberId() == memberId) {
                Instant other = request.plannedBreak()
                        ? GameTime.parse(request.parameters().get("startsAt").asText(), "break start") : now;
                Instant otherFrom = other.isBefore(now) ? now : other;
                int duration = GameJokerRepository.ofRequest(transaction, sessionId, request.id()).stream()
                        .mapToInt(GameJokerRepository.Reservation::durationSeconds).findFirst()
                        .orElse(request.parameters().path("durationSeconds").asInt(0));
                intervals.add(new Instant[] {otherFrom, otherFrom.plusSeconds(duration)});
            }
        }
        for (Instant[] interval : intervals) {
            if (interval[0].isBefore(to) && from.isBefore(interval[1])) {
                return true;
            }
        }
        return false;
    }

    /**
     * An operator plans a member's break inside a transaction that holds the session lock: from {@code startsAt},
     * or now when it is missing or has passed, lasting the duration {@link #resolveDuration} resolves from
     * {@code durationSeconds}. A break joker of that duration is reserved for the break row (no request); without
     * an available joker the plan needs {@code overAllocate}, and its use counts beyond the allocation once the break
     * starts.
     *
     * @return the planned break's ID
     */
    private static long planBreak(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                                  Instant startsAt, Integer durationSeconds, boolean overAllocate, String actor)
            throws SQLException {
        GameMember member = holder(transaction, sessionId, memberId);
        if (GameStateRepository.activeCatch(transaction, sessionId, member.id()).isPresent()) {
            throw GameErrors.conflict("This participant is out of the game");
        }
        int duration = resolveDuration(transaction, sessionId, member.id(), GameJokerRepository.BREAK,
                durationSeconds, overAllocate);
        Instant now = transaction.now();
        Instant start = (startsAt != null && startsAt.isAfter(now) ? startsAt : now).truncatedTo(ChronoUnit.SECONDS);
        if (breakOverlaps(transaction, sessionId, member.id(), start, duration)) {
            throw GameErrors.conflict("This break would overlap another break of this participant");
        }
        // Planning a break beyond the allocation grants a break joker in effect: hunters must see only mirrors.
        GameAccessRule.checkGrant(transaction, sessionId, GameJokerRepository.BREAK);
        boolean over = GameJokerRepository.available(transaction, sessionId, member.id(),
                GameJokerRepository.BREAK, duration) <= 0;
        long reservation = GameJokerRepository.reserve(transaction, sessionId, member.id(), GameJokerRepository.BREAK,
                duration, null, overAllocate, actor, over ? "Planned by an operator beyond the allocation"
                        : "Planned by an operator");
        long breakId = GameStateRepository.insertPlannedBreak(transaction, sessionId, member.id(), start, duration,
                GameState.BY_OPERATOR, null, reservation);
        GameJokerRepository.arm(transaction, publisher,
                GameJokerRepository.reservation(transaction, sessionId, reservation).orElseThrow(), actor);
        return breakId;
    }

    /**
     * An operator plans a member's break (see {@link #planBreak(GameTransaction, GamePublisher, long, long, Instant,
     * Integer, boolean, String)}); {@code startsAt} and {@code durationSeconds} are optional.
     */
    public Reservation planBreak(long sessionId, long memberId, String startsAt, Integer durationSeconds,
                                 boolean overAllocate, String actor) throws Exception {
        Instant start = GameTime.parseOptional(startsAt, "break start");
        durationParameter(durationSeconds);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            long breakId = planBreak(transaction, publisher, sessionId, memberId, start, durationSeconds, overAllocate,
                    actor);
            transaction.bumpSession();
            notifyOwners(transaction, sessionId, Set.of(memberId), false);
            long reservation = GameStateRepository.pause(transaction, sessionId, breakId).orElseThrow()
                    .reservationId();
            return view(transaction, sessionId,
                    GameJokerRepository.reservation(transaction, sessionId, reservation).orElseThrow(), true);
        });
    }

    // Hunter proximity jokers -------------------------------------------------------------------------------

    /**
     * Whether a member of the session holds an available hunter proximity joker, has one reserved or has one on: then
     * the alert radius cannot be cleared ({@link #RADIUS_IN_USE}).
     */
    static boolean hunterProximityInUse(GameTransaction transaction, long sessionId) throws SQLException {
        Instant now = transaction.now();
        return transaction.exists("SELECT 1 FROM tc_game_jokers WHERE gamesessionid = ? AND type = ?"
                + " AND granted > used", sessionId, GameJokerRepository.HUNTER_PROXIMITY)
                || transaction.exists("SELECT 1 FROM tc_game_joker_reservations WHERE gamesessionid = ? AND type = ?"
                + " AND status = ?", sessionId, GameJokerRepository.HUNTER_PROXIMITY, GameJokerRepository.RESERVED)
                || GameHunterProximityRepository.active(transaction, sessionId).stream()
                        .anyMatch(row -> row.on(now));
    }

    /**
     * An operator starts a member's hunter proximity joker now (§5.2), with one joker of the duration
     * {@link #resolveDuration} resolves from {@code durationSeconds}, or one beyond the allocation with
     * {@code overAllocate}. 409 while one is on, the member is caught or retired, has no tracker, or the game is
     * stopped.
     */
    public HunterProximity startHunterProximity(long sessionId, long memberId, Integer durationSeconds,
                                                boolean overAllocate, String actor) throws Exception {
        durationParameter(durationSeconds);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameOperations operations = new GameOperations(transaction, sessionId, actor, null, publisher);
            GameState.HunterProximity row = operations.startHunterProximity(memberId, durationSeconds, overAllocate);
            transaction.bumpSession();
            GameOperations.publish(transaction, publisher, sessionId, operations);
            return hunterProximity(transaction, sessionId, row);
        });
    }

    /**
     * An operator stops an active hunter proximity joker ({@code endReason} {@code stopped}); its joker is not
     * returned. 409 when it has already ended, 404 when the session has no such joker.
     */
    public HunterProximity stopHunterProximity(long sessionId, long id, String actor) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameOperations operations = new GameOperations(transaction, sessionId, actor, null, publisher);
            GameState.HunterProximity row = operations.stopHunterProximity(id);
            transaction.bumpSession();
            GameOperations.publish(transaction, publisher, sessionId, operations);
            return hunterProximity(transaction, sessionId, row);
        });
    }

    /**
     * An operator changes the length of an active hunter proximity joker (API 16): it lasts
     * {@code durationSeconds} in all, counted from its start, so its deadline moves. The joker accounting stays as
     * it is. 400 for a missing or out-of-range duration, 404 when the session has no such joker, 409 when it has
     * ended or the new deadline is not after now (stop it instead).
     */
    public HunterProximity changeHunterProximityDuration(long sessionId, long id, Integer durationSeconds,
                                                         String actor) throws Exception {
        int seconds = requiredDuration(durationSeconds);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameOperations operations = new GameOperations(transaction, sessionId, actor, null, publisher);
            GameState.HunterProximity row = operations.changeHunterProximityDuration(id, seconds);
            transaction.bumpSession();
            GameOperations.publish(transaction, publisher, sessionId, operations);
            return hunterProximity(transaction, sessionId, row);
        });
    }

    // Operator break changes (API 16) -----------------------------------------------------------------------

    /** A duration the operator must give: whole seconds from 1 to 24 h (400 otherwise). */
    private static int requiredDuration(Integer durationSeconds) {
        if (durationSeconds == null) {
            throw GameErrors.invalid("durationSeconds is required");
        }
        return durationParameter(durationSeconds);
    }

    /**
     * An operator ends an active break now ({@code ended}, {@code endReason} {@code stopped}); its joker stays used.
     * 404 when the session has no such break, 409 when it is not running.
     *
     * @return the ended break
     */
    public GameState.Break stopBreak(long sessionId, long breakId, String actor) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameOperations operations = new GameOperations(transaction, sessionId, actor, null, publisher);
            GameState.Break pause = operations.stopBreak(breakId);
            transaction.bumpSession();
            GameOperations.publish(transaction, publisher, sessionId, operations);
            return pause;
        });
    }

    /**
     * An operator changes the length of a planned, waiting or active break (API 16): it lasts
     * {@code durationSeconds} in all, counted from its start (a planned break's from its planned start). An
     * operator override: the joker accounting stays as it is. 400 for a missing or out-of-range duration, 404 when
     * the session has no such break, 409 when it has ended, was cancelled or missed, when an active break's new end
     * is not after now (stop it instead), or when the new length would overlap another break of the member.
     *
     * @return the changed break
     */
    public GameState.Break changeBreakDuration(long sessionId, long breakId, Integer durationSeconds, String actor)
            throws Exception {
        int seconds = requiredDuration(durationSeconds);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameOperations operations = new GameOperations(transaction, sessionId, actor, null, publisher);
            GameState.Break pause = operations.changeBreakDuration(breakId, seconds);
            transaction.bumpSession();
            GameOperations.publish(transaction, publisher, sessionId, operations);
            return pause;
        });
    }

    // Owner cancellation ------------------------------------------------------------------------------------

    /**
     * The owner cancels an armed fake or planned break until it takes effect; its joker returns. Another owner's
     * reservation answers exactly like a missing one (404), so probing tells a participant nothing.
     */
    public Reservation cancel(GameMember owner, long reservationId) throws Exception {
        long sessionId = owner.gameSessionId();
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameMemberRepository.caller(transaction, owner);
            var reservation = GameJokerRepository.reservation(transaction, sessionId, reservationId)
                    .filter(item -> item.memberId() != null && item.memberId() == owner.id())
                    .orElseThrow(() -> GameErrors.notFound(new GameText("Joker reservation not found",
                            "Diese Planung gibt es nicht mehr")));
            if (!reservation.armed()) {
                throw GameErrors.conflict(TOO_LATE);
            }
            Optional<GameState.Break> pause = GameStateRepository.breakOfReservation(transaction, sessionId,
                    reservationId);
            if (pause.isPresent()) {
                if (!pause.get().pending()) {
                    throw GameErrors.conflict(TOO_LATE);
                }
                GameStateRepository.finishBreak(transaction, sessionId, pause.get().id(), GameState.CANCELLED);
            } else if (GameJokerRepository.plan(transaction, sessionId, reservationId).isEmpty()) {
                throw GameErrors.conflict(TOO_LATE);
            }
            GameJokerRepository.release(transaction, publisher, reservation, owner.displayName(),
                    "Cancelled by the owner");
            transaction.bumpSession();
            notifyOwners(transaction, sessionId, Set.of(owner.id()), false);
            return view(transaction, sessionId,
                    GameJokerRepository.reservation(transaction, sessionId, reservationId).orElseThrow(), false);
        });
    }

    /**
     * Releases a member's armed fakes that have not bound yet and cancels their planned and waiting breaks, inside
     * a transaction that holds the session lock.
     *
     * @return whether anything was released
     */
    static boolean releasePlans(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                                String detail) throws SQLException {
        boolean released = false;
        for (var plan : GameJokerRepository.plans(transaction, sessionId,
                "p.memberid = ? AND " + GameJokerRepository.ARMED, memberId)) {
            GameJokerRepository.release(transaction, publisher,
                    GameJokerRepository.reservation(transaction, sessionId, plan.reservationId()).orElseThrow(),
                    null, detail);
            released = true;
        }
        for (GameState.Break pause : GameStateRepository.currentBreaks(transaction, sessionId, memberId)) {
            if (pause.pending()) {
                GameStateRepository.finishBreak(transaction, sessionId, pause.id(), GameState.CANCELLED);
                var reservation = GameJokerRepository.reservation(transaction, sessionId, pause.reservationId());
                if (reservation.isPresent() && reservation.get().reserved()) {
                    GameJokerRepository.release(transaction, publisher, reservation.get(), null, detail);
                }
                released = true;
            }
        }
        return released;
    }

}
