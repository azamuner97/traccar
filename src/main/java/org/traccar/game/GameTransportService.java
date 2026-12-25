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
import jakarta.ws.rs.ForbiddenException;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Transport and buildings (API 22): players and supporters enter and leave rides and buildings, operators add, correct
 * and delete entries. {@link GameTransportCounter} counts them against the limits of the settings, which limit jokers
 * extend.
 *
 * <ul>
 * <li>Participants see and change only their own entries: they enter, leave and correct the number of stations.
 * Spectators read everyone's, hunters nothing.</li>
 * <li>An entry starts while the game runs, never lies in the future and never overlaps another one of the member;
 * a member has at most one open entry. Leaving always works. What breaks a rule is refused with its code
 * ({@link GameTransport.Refused}, 422).</li>
 * <li>A tap names its {@code clientKey}, and leaving names its entry, so a tap sent again changes nothing and answers
 * the stored entry.</li>
 * <li>Every write locks the session and then the member's state, whose revision stays: hunters see that revision, and
 * must not learn of rides. Invalidations ({@link GamePublisher#TRANSPORT}) therefore reach only the member, the
 * spectators and the operators.</li>
 * <li>After every change of entries, limit jokers or transport settings, {@link #changed} runs in its
 * transaction.</li>
 * </ul>
 */
@Singleton
public class GameTransportService {

    private static final Pattern CLIENT_KEY = Pattern.compile("[A-Za-z0-9:._-]{1,64}");

    // Requests ----------------------------------------------------------------------------------------------

    /** Ends the open entry when another one starts; without {@code stations} their number stays. */
    public record LeaveFirst(Long entryId, Integer stations) {
    }

    /**
     * A tap on {@code Enter}, now without {@code enteredAt}; {@code leftAt} makes a finished entry. {@code tappedAt}
     * is when the phone was tapped, for a tap that arrives late. {@code memberId} names whom the tap is for: another
     * account can have signed in on the same phone.
     */
    public record Enter(String type, Integer stations, String enteredAt, String leftAt, String clientKey,
                        LeaveFirst leave, String tappedAt, Long memberId) {
    }

    /**
     * A tap on {@code Leave}, now without {@code leftAt} (see {@code tappedAt} of {@link Enter}); without
     * {@code stations} their number stays.
     */
    public record Leave(Integer stations, String leftAt, String tappedAt) {
    }

    /**
     * The number of stations of an entry, and the one the phone showed before; null when it is missing. Another
     * stored number means that someone corrected it meanwhile, or that this tap is older than a later one.
     */
    public record Stations(Integer stations, Integer expectedStations) {
    }

    /** An operator's new entry; without {@code leftAt} it is open. */
    public record Add(Long memberId, String type, String enteredAt, String leftAt, Integer stations,
                      String clientKey) {
    }

    /** An operator's correction: every value of the entry, based on its revision. */
    public record Edit(Long expectedRevision, String type, String enteredAt, String leftAt, Integer stations) {
    }

    /** What adding, correcting ({@code entryId}) or deleting ({@code delete}) an entry would give. */
    public record PreviewInput(Long entryId, Long memberId, String type, String enteredAt, String leftAt,
                               Integer stations, Boolean delete) {
    }

    // Answers -----------------------------------------------------------------------------------------------

    /** A player or supporter with their totals and entries. */
    public record MemberView(long memberId, String name, String role, int number, List<GameTransport.Total> totals,
                             List<GameTransport.EntryView> entries) {
    }

    /** What a member sees; {@code entryId} is the entry a write was about. */
    public record OwnDocument(long gameSessionId, long memberId, String role, Instant serverTime, boolean running,
                              List<GameTransport.TypeView> types, List<MemberView> members,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Long entryId) {
    }

    /** What operators see; {@code entryId} is the entry a write was about. */
    public record Overview(Instant readAt, boolean running, List<GameTransport.RunPeriod> runPeriods,
                           List<GameTransport.TypeView> types, List<GameTransport.Total> totals,
                           List<GameTransport.EntryView> entries, List<GameTransport.Violation> violations,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Long entryId) {
    }

    /** The member's totals after a change, and whether a decision about a penalty would follow. */
    public record Preview(List<GameTransport.Total> totals, boolean asks) {
    }

    private final GameTransactions transactions;
    private final GamePublisher publisher;

    @Inject
    public GameTransportService(GameTransactions transactions, GamePublisher publisher) {
        this.transactions = transactions;
        this.publisher = publisher;
    }

    // Penalties ---------------------------------------------------------------------------------------------

    /**
     * The place where exceeded limits are handled: called once in the transaction of every change of entries, limit
     * jokers or transport settings, after the change is stored and its event written, and before the session
     * revision advances. The session and the state of every subject's member are locked.
     */
    static void changed(GameTransaction transaction, GamePublisher publisher, long sessionId,
                        GameTransport.Change change) throws Exception {
        GameTransportPenalties.changed(transaction, publisher, sessionId, change);
    }

    /**
     * Whether the operators would have to decide about a penalty after a change that is only previewed: nothing is
     * locked or stored.
     */
    static boolean asks(GameTransaction transaction, long sessionId, GameTransport.Change change)
            throws SQLException {
        return GameTransportPenalties.asks(transaction, sessionId, change);
    }

    /** How an operator starts a penalty; without {@code durationSeconds} it runs until the person leaves. */
    public record Penalty(Integer intervalSeconds, Integer durationSeconds) {
    }

    /** An operator starts the penalty of a violation that waits for a decision. */
    public Overview penalize(long sessionId, long violationId, Penalty input, String operator) throws Exception {
        required(input, "Penalty");
        int interval = GameTransportPenalties.interval(input.intervalSeconds());
        Integer duration = GameTransportPenalties.duration(input.durationSeconds());
        return decide(sessionId, violationId, transaction -> {
            GameTransportPenalties.penalize(transaction, publisher, sessionId, violationId, interval, duration,
                    GameEventData.name(operator));
            return null;
        });
    }

    /** An operator decides that a violation has no consequence. */
    public Overview ignore(long sessionId, long violationId, String operator) throws Exception {
        return decide(sessionId, violationId, transaction -> {
            GameTransportPenalties.ignore(transaction, publisher, sessionId, violationId,
                    GameEventData.name(operator));
            return null;
        });
    }

    private Overview decide(long sessionId, long violationId, GameTransactions.Work<Void> decision) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            decision.run(transaction);
            transaction.bumpSession();
            announce(transaction, publisher, sessionId, List.of(GameTransportRepository.violation(transaction,
                    sessionId, violationId).orElseThrow().memberId()));
            return overview(transaction, sessionId, null);
        });
    }

    // Publishing --------------------------------------------------------------------------------------------

    /** Tells these members, the spectators and the operators after commit that the entries or counts changed. */
    static void announce(GameTransaction transaction, GamePublisher publisher, long sessionId,
                         Collection<Long> memberIds) throws SQLException {
        Set<Long> recipients = new HashSet<>(memberIds);
        recipients.addAll(GameMemberRepository.withRole(transaction, sessionId, GameMember.SPECTATOR));
        Set<Long> told = Set.copyOf(recipients);
        transaction.afterCommit(() -> publisher.invalidate(
                new GamePublisher.Invalidation(sessionId, GamePublisher.TRANSPORT, told)));
    }

    /** {@link #announce} to every player and supporter. The hunters never learn of a change. */
    static void announceAll(GameTransaction transaction, GamePublisher publisher, long sessionId)
            throws SQLException {
        Set<Long> members = new HashSet<>(GameMemberRepository.withRole(transaction, sessionId, GameMember.PLAYER));
        members.addAll(GameMemberRepository.withRole(transaction, sessionId, GameMember.SUPPORTER));
        announce(transaction, publisher, sessionId, members);
    }

    /** Whether a session uses transport and buildings: a type is active, or its current game has an entry. */
    static boolean inUse(GameTransaction transaction, long sessionId) throws SQLException {
        return GameSettings.read(transaction, sessionId).transport().anyActive()
                || GameTransportRepository.hasEntries(transaction, sessionId, null);
    }

    private void store(GameTransaction transaction, long sessionId, long memberId, GameTransport.Change change)
            throws Exception {
        changed(transaction, publisher, sessionId, change);
        transaction.bumpSession();
        announce(transaction, publisher, sessionId, Set.of(memberId));
    }

    // Reads -------------------------------------------------------------------------------------------------

    private static OwnDocument document(GameTransaction transaction, GameMember member, Long entryId)
            throws SQLException {
        long sessionId = member.gameSessionId();
        Map<Long, GameMember> known = new HashMap<>();
        GameTransportCounter counter;
        if (GameMember.SPECTATOR.equals(member.role())) {
            GameMemberRepository.list(transaction, sessionId).forEach(item -> known.put(item.id(), item));
            counter = GameTransportRepository.counter(transaction, sessionId);
        } else {
            known.put(member.id(), member);
            counter = GameTransportRepository.counter(transaction, sessionId, member);
        }
        List<MemberView> members = new ArrayList<>();
        for (GameTransportCounter.Person person : counter.people()) {
            GameMember item = known.get(person.memberId());
            members.add(new MemberView(item.id(), item.displayName(), item.role(), item.number(),
                    counter.totals(item.id()), counter.views(item.id())));
        }
        return new OwnDocument(sessionId, member.id(), member.role(), transaction.now(),
                GameExecutionService.running(transaction, sessionId), counter.settings().types(), members, entryId);
    }

    /** A participant's own entries and totals, or everyone's for a spectator; 403 for hunters. */
    public OwnDocument own(GameMember member) throws Exception {
        if (GameMember.HUNTER.equals(member.role())) {
            throw new ForbiddenException("Hunters do not see rides and building visits");
        }
        return transactions.read(transaction -> document(transaction, member, null));
    }

    private static Overview overview(GameTransaction transaction, long sessionId, Long entryId) throws SQLException {
        GameTransportCounter counter = GameTransportRepository.counter(transaction, sessionId);
        return new Overview(transaction.now(), GameExecutionService.running(transaction, sessionId),
                counter.periods(), counter.settings().types(), counter.totals(), counter.views(),
                GameTransportRepository.violations(transaction, sessionId), entryId);
    }

    /** The operators' view inside a transaction (also for the operator snapshot). */
    static Overview overview(GameTransaction transaction, long sessionId) throws SQLException {
        return overview(transaction, sessionId, null);
    }

    /** Every entry, total and violation of the current game, for operators. */
    public Overview overview(long sessionId) throws Exception {
        return transactions.read(transaction -> {
            GameDocumentService.sessionExists(transaction, sessionId);
            return overview(transaction, sessionId, null);
        });
    }

    /**
     * The limit jokers of the active players and supporters, by member and type: of every type with a limit, and of
     * those they hold jokers of.
     */
    static List<GameTransport.JokerRow> jokers(GameTransaction transaction, long sessionId) throws SQLException {
        GameTransportCounter counter = GameTransportRepository.counter(transaction, sessionId);
        Set<Long> active = new HashSet<>();
        for (GameMember member : GameMemberRepository.list(transaction, sessionId)) {
            if (member.active()) {
                active.add(member.id());
            }
        }
        List<GameTransport.JokerRow> result = new ArrayList<>();
        for (GameTransportCounter.Person person : counter.people()) {
            for (String type : GameTransport.TYPES) {
                GameTransport.Rules rules = counter.settings().rules(type);
                boolean limited = rules.active() && !GameTransport.UNLIMITED.equals(rules.unit());
                if (active.contains(person.memberId())
                        && (limited || person.jokers().getOrDefault(type, 0) > 0)) {
                    result.add(counter.usage(person.memberId(), type).jokers());
                }
            }
        }
        return result;
    }

    // Rules -------------------------------------------------------------------------------------------------

    private static <T> T required(T value, String label) {
        if (value == null) {
            throw GameErrors.invalid(label + " is required");
        }
        return value;
    }

    private static String type(String value) {
        if (value == null || !GameTransport.TYPES.contains(value)) {
            throw GameErrors.invalid("Unknown entry type");
        }
        return value;
    }

    private static Integer stations(String type, Integer value) {
        if (value != null && !GameTransport.PUBLIC_TRANSPORT.equals(type)) {
            throw GameErrors.invalid("Only public transport has stations");
        }
        if (value != null && (value < 0 || value > GameTransport.MAX_STATIONS)) {
            throw GameErrors.invalid("Stations are a whole number from 0 to " + GameTransport.MAX_STATIONS);
        }
        return value;
    }

    private static String clientKey(String value) {
        if (value == null || !CLIENT_KEY.matcher(value).matches()) {
            throw GameErrors.invalid("Invalid clientKey");
        }
        return value;
    }

    /** A time of a request: one slightly ahead of the server's clock is now. */
    private static Instant present(Instant time, Instant now) {
        return time != null && time.isAfter(now)
                && !time.isAfter(now.plusSeconds(GameTransport.FUTURE_TOLERANCE_SECONDS)) ? now : time;
    }

    /** When a tap for now happened: at its arrival, unless it was on its way for long. */
    private static Instant tapped(Instant tappedAt, Instant now) {
        return tappedAt != null && tappedAt.isBefore(now.minusSeconds(GameTransport.TAP_SECONDS)) ? tappedAt : now;
    }

    private static boolean late(Instant time, Instant now) {
        return time.plusSeconds(GameTransport.LATE_SECONDS).isBefore(now);
    }

    private static void refuse(List<GameTransport.Refusal> errors) {
        if (!errors.isEmpty()) {
            throw new GameTransport.Refused(errors);
        }
    }

    /** What is wrong with the times of an entry beside the member's other entries (plan 5.4). */
    private static List<GameTransport.Refusal> check(GameTransportCounter others, GameTransport.Entry entry) {
        List<GameTransport.Refusal> errors = new ArrayList<>();
        Instant now = others.now();
        Instant entered = entry.enteredAt();
        Instant left = entry.leftAt();
        if (entered.isAfter(now) || left != null && left.isAfter(now)) {
            errors.add(new GameTransport.Refusal(GameTransport.FUTURE, "An entry cannot lie in the future"));
        }
        if (!entered.isAfter(now) && !others.ran(entered)) {
            errors.add(new GameTransport.Refusal(GameTransport.NOT_RUNNING, "The game was not running at this time"));
        }
        if (left != null && !left.isAfter(entered)) {
            errors.add(new GameTransport.Refusal(GameTransport.ORDER, "The end must be after the start"));
            return errors;
        }
        for (GameTransport.Entry other : others.entries(entry.memberId())) {
            if (entry.open() && other.open()) {
                errors.add(new GameTransport.Refusal(GameTransport.OPEN_ENTRY, "Another entry is still open",
                        others.view(other.id())));
            } else if ((other.leftAt() == null || entered.isBefore(other.leftAt()))
                    && (left == null || other.enteredAt().isBefore(left))) {
                errors.add(new GameTransport.Refusal(GameTransport.OVERLAP, "Another entry lies in this time",
                        others.view(other.id())));
            }
        }
        return errors;
    }

    /** Locks the session and then the member's state, and reads the calling participant again. */
    private static GameMember lock(GameTransaction transaction, GameMember owner) throws SQLException {
        transaction.lockSession(owner.gameSessionId());
        GameMember member = GameMemberRepository.caller(transaction, owner);
        transaction.lockMemberStates(List.of(member.id()));
        return member;
    }

    private static void participant(GameMember member) {
        if (!GameMember.hasState(member.role())) {
            throw new ForbiddenException("Only players and supporters record rides and building visits");
        }
    }

    /** Whether a member is caught or retired. */
    static boolean outOfTheGame(GameTransaction transaction, GameMember member) throws SQLException {
        return !member.active()
                || GameStateRepository.activeCatch(transaction, member.gameSessionId(), member.id()).isPresent();
    }

    private static void inGame(GameTransaction transaction, GameMember member) throws SQLException {
        if (outOfTheGame(transaction, member)) {
            throw new GameTransport.Refused(GameTransport.CAUGHT, "You are out of the game");
        }
    }

    private static void activeType(GameTransportCounter counter, String type) {
        if (!counter.settings().rules(type).active()) {
            throw new GameTransport.Refused(GameTransport.INACTIVE, "This session does not record this type now");
        }
    }

    /** The entry a key was used for already; a key of another member answers 409. */
    private static Long stored(GameTransaction transaction, long sessionId, long memberId, String clientKey)
            throws SQLException {
        var entry = GameTransportRepository.ofClientKey(transaction, sessionId, clientKey);
        if (entry.isPresent() && entry.get().memberId() != memberId) {
            throw GameErrors.conflict("This clientKey belongs to another entry");
        }
        return entry.map(GameTransport.Entry::id).orElse(null);
    }

    /** An entry of this member; another member's answers like a missing one. */
    private static GameTransport.Entry owned(GameTransaction transaction, GameMember member, long entryId)
            throws SQLException {
        return GameTransportRepository.entry(transaction, member.gameSessionId(), entryId)
                .filter(entry -> entry.memberId() == member.id())
                .orElseThrow(() -> GameErrors.notFound("Entry not found"));
    }

    private static Set<GameTransport.Subject> subjects(GameTransport.Entry... entries) {
        Set<GameTransport.Subject> result = new LinkedHashSet<>();
        for (GameTransport.Entry entry : entries) {
            if (entry != null) {
                result.add(new GameTransport.Subject(entry.memberId(), entry.type()));
            }
        }
        return result;
    }

    // Participants ------------------------------------------------------------------------------------------

    /**
     * Writes the events of an entry its participant ended: {@code left}, and before it {@code changed} when leaving
     * also corrected the number of stations.
     */
    private void leftEvents(GameTransaction transaction, long sessionId, GameTransportCounter before,
                            GameTransportCounter after, GameTransport.Entry previous, GameTransport.Entry entry,
                            String actor) throws SQLException {
        GameTransport.EntryView view = after.view(entry.id());
        if (previous.stations() != null && !previous.stations().equals(entry.stations())) {
            GameTransportEvents.changed(transaction, publisher, sessionId, before.view(previous.id()), view, actor);
        }
        GameTransportEvents.left(transaction, publisher, sessionId, view, late(entry.leftAt(), transaction.now()));
    }

    /**
     * A participant enters a ride or building, now or at {@code enteredAt}. {@code leave} ends their open entry at the
     * same moment; one that has ended already stays as it is. With {@code leftAt} the entry is finished: a tap that
     * the phone saved.
     */
    public OwnDocument enter(GameMember owner, Enter input) throws Exception {
        participant(owner);
        required(input, "Entry");
        String type = type(input.type());
        stations(type, input.stations());
        String key = clientKey(input.clientKey());
        Instant enteredAt = GameTime.parseOptional(input.enteredAt(), "enteredAt");
        Instant leftAt = GameTime.parseOptional(input.leftAt(), "leftAt");
        Instant tappedAt = GameTime.parseOptional(input.tappedAt(), "tappedAt");
        Long leaveId = input.leave() == null ? null : required(input.leave().entryId(), "leave.entryId");
        if (input.memberId() != null && input.memberId() != owner.id()) {
            throw new GameTransport.Refused(GameTransport.OTHER_MEMBER, "Another account is signed in");
        }
        return transactions.write(transaction -> {
            long sessionId = owner.gameSessionId();
            GameMember member = lock(transaction, owner);
            Long known = stored(transaction, sessionId, member.id(), key);
            if (known != null) {
                return document(transaction, member, known);
            }
            inGame(transaction, member);
            GameTransportCounter before = GameTransportRepository.counter(transaction, sessionId, member);
            activeType(before, type);
            Instant now = transaction.now();
            Instant start = enteredAt == null ? tapped(tappedAt, now) : present(enteredAt, now);
            List<GameTransport.Refusal> errors = new ArrayList<>();

            GameTransport.Entry endedPrevious = null;
            GameTransport.Entry ended = null;
            GameTransportCounter others = before;
            if (leaveId != null) {
                GameTransport.Entry open = owned(transaction, member, leaveId);
                Integer count = stations(open.type(), input.leave().stations());
                if (open.open()) {
                    if (enteredAt == null && !start.isAfter(open.enteredAt())) {
                        start = open.enteredAt().plusMillis(1);
                    }
                    if (start.isAfter(open.enteredAt())) {
                        ended = open.with(open.type(), open.enteredAt(), start,
                                count == null ? open.stations() : count);
                        endedPrevious = open;
                        others = before.with(ended);
                    } else {
                        errors.add(new GameTransport.Refusal(GameTransport.ORDER,
                                "The entry to leave started later", before.view(open.id())));
                        others = before.without(open.id());
                    }
                }
            }
            GameTransport.Entry entry = GameTransport.Entry.create(0, member.id(), type, start,
                    present(leftAt, now), input.stations(), GameTransport.MEMBER);
            errors.addAll(check(others, entry));
            refuse(errors);

            String actor = member.displayName();
            GameTransportCounter after = before;
            if (ended != null) {
                ended = GameTransportRepository.update(transaction, sessionId, ended, actor);
                after = after.with(ended);
            }
            entry = GameTransportRepository.insert(transaction, sessionId, entry, key);
            after = after.with(entry);
            GameTransport.Change change = new GameTransport.Change(
                    entry.open() ? GameTransport.CAUSE_ENTER : GameTransport.CAUSE_LATE, true, actor,
                    subjects(ended, entry), before, after, null, entry, endedPrevious, ended, List.of());
            if (ended != null) {
                leftEvents(transaction, sessionId, before, after, endedPrevious, ended, actor);
            }
            GameTransport.EntryView view = after.view(entry.id());
            GameTransportEvents.entered(transaction, publisher, sessionId, view, late(entry.enteredAt(), now),
                    change.changedLine());
            if (!entry.open()) {
                GameTransportEvents.left(transaction, publisher, sessionId, view, late(entry.leftAt(), now));
            }
            store(transaction, sessionId, member.id(), change);
            return document(transaction, member, entry.id());
        });
    }

    /** A participant leaves, now or at {@code leftAt}; an entry that has ended already stays as it is. */
    public OwnDocument leave(GameMember owner, long entryId, Leave input) throws Exception {
        participant(owner);
        Integer count = input == null ? null : input.stations();
        Instant leftAt = input == null ? null : GameTime.parseOptional(input.leftAt(), "leftAt");
        Instant tappedAt = input == null ? null : GameTime.parseOptional(input.tappedAt(), "tappedAt");
        return transactions.write(transaction -> {
            long sessionId = owner.gameSessionId();
            GameMember member = lock(transaction, owner);
            GameTransport.Entry previous = owned(transaction, member, entryId);
            stations(previous.type(), count);
            if (!previous.open()) {
                return document(transaction, member, entryId);
            }
            inGame(transaction, member);
            GameTransportCounter before = GameTransportRepository.counter(transaction, sessionId, member);
            Instant now = transaction.now();
            Instant tapped = tapped(tappedAt, now);
            GameTransport.Entry entry = previous.with(previous.type(), previous.enteredAt(),
                    leftAt == null ? GameTransportRepository.leaveTime(previous, tapped) : present(leftAt, now),
                    count == null ? previous.stations() : count);
            if (leftAt != null || tapped.isBefore(now)) {
                refuse(check(before.without(entryId), entry));
            }
            String actor = member.displayName();
            entry = GameTransportRepository.update(transaction, sessionId, entry, actor);
            GameTransportCounter after = before.with(entry);
            leftEvents(transaction, sessionId, before, after, previous, entry, actor);
            store(transaction, sessionId, member.id(), new GameTransport.Change(GameTransport.CAUSE_LEAVE, true, actor,
                    subjects(entry), before, after, previous, entry, null, null, List.of()));
            return document(transaction, member, entryId);
        });
    }

    /**
     * A participant corrects the number of stations of an open or finished ride; null means missing. It is refused
     * if another number than the one they saw is stored.
     */
    public OwnDocument changeStations(GameMember owner, long entryId, Stations input) throws Exception {
        participant(owner);
        Integer count = required(input, "Stations").stations();
        Integer expected = input.expectedStations();
        return transactions.write(transaction -> {
            long sessionId = owner.gameSessionId();
            GameMember member = lock(transaction, owner);
            GameTransport.Entry previous = owned(transaction, member, entryId);
            if (!GameTransport.PUBLIC_TRANSPORT.equals(previous.type())) {
                throw GameErrors.invalid("Only public transport has stations");
            }
            stations(previous.type(), count);
            if (Objects.equals(previous.stations(), count)) {
                return document(transaction, member, entryId);
            }
            inGame(transaction, member);
            GameTransportCounter before = GameTransportRepository.counter(transaction, sessionId, member);
            if (!Objects.equals(previous.stations(), expected)) {
                throw outdated(before, entryId);
            }
            String actor = member.displayName();
            GameTransport.Entry entry = GameTransportRepository.update(transaction, sessionId,
                    previous.with(previous.type(), previous.enteredAt(), previous.leftAt(), count), actor);
            GameTransportCounter after = before.with(entry);
            GameTransportEvents.changed(transaction, publisher, sessionId, before.view(entryId), after.view(entryId),
                    actor);
            store(transaction, sessionId, member.id(), new GameTransport.Change(
                    entry.open() ? GameTransport.CAUSE_STATIONS : GameTransport.CAUSE_CORRECTION, true, actor,
                    subjects(entry), before, after, previous, entry, null, null, List.of()));
            return document(transaction, member, entryId);
        });
    }

    // Operators ---------------------------------------------------------------------------------------------

    /** A player or supporter of the session, also a retired one: their entries can still be corrected. */
    private static GameMember person(GameTransaction transaction, long sessionId, long memberId) throws SQLException {
        return GameMemberRepository.find(transaction, sessionId, memberId)
                .filter(member -> GameMember.hasState(member.role()))
                .orElseThrow(() -> GameErrors.invalid("Entries belong to players and supporters of this session"));
    }

    private static GameTransport.Entry stored(GameTransaction transaction, long sessionId, long entryId)
            throws SQLException {
        return GameTransportRepository.entry(transaction, sessionId, entryId)
                .orElseThrow(() -> GameErrors.notFound("Entry not found"));
    }

    /**
     * An operator's new or corrected entry, checked: an entry gets no type that is off and is not (re)opened for a
     * member who is out of the game.
     */
    private static GameTransport.Entry checked(GameTransaction transaction, GameMember member,
                                               GameTransportCounter before, GameTransport.Entry previous,
                                               String type, Instant enteredAt, Instant leftAt, Integer stations)
            throws SQLException {
        if (previous == null || !previous.type().equals(type)) {
            activeType(before, type);
        }
        Instant start = present(enteredAt, before.now());
        Instant end = present(leftAt, before.now());
        if (end == null && (previous == null || !previous.open()) && outOfTheGame(transaction, member)) {
            throw new GameTransport.Refused(GameTransport.CAUGHT,
                    GameMemberRepository.groupLabel(transaction, member) + " is out of the game");
        }
        GameTransport.Entry entry = previous == null
                ? GameTransport.Entry.create(0, member.id(), type, start, end, stations, GameTransport.OPERATOR)
                : previous.with(type, start, end, stations);
        refuse(check(before.without(entry.id()), entry));
        return entry;
    }

    private static GameTransport.Change operatorChange(String actor, GameTransportCounter before,
                                                       GameTransport.Entry previous, GameTransport.Entry entry,
                                                       List<GameTransport.Violation> violations) {
        return new GameTransport.Change(GameTransport.CAUSE_OPERATOR, false, actor, subjects(previous, entry), before,
                entry == null ? before.without(previous.id()) : before.with(entry), previous, entry, null, null,
                violations);
    }

    /** An operator adds an entry; the answer for a key that was used already is the stored entry. */
    public Overview add(long sessionId, Add input, String operator) throws Exception {
        required(input, "Entry");
        long memberId = required(input.memberId(), "memberId");
        String type = type(input.type());
        stations(type, input.stations());
        String key = clientKey(input.clientKey());
        Instant enteredAt = GameTime.parse(input.enteredAt(), "enteredAt");
        Instant leftAt = GameTime.parseOptional(input.leftAt(), "leftAt");
        String actor = GameEventData.name(operator);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameMember member = person(transaction, sessionId, memberId);
            transaction.lockMemberStates(List.of(memberId));
            Long known = stored(transaction, sessionId, memberId, key);
            if (known != null) {
                return overview(transaction, sessionId, known);
            }
            GameTransportCounter before = GameTransportRepository.counter(transaction, sessionId, member);
            GameTransport.Entry entry = GameTransportRepository.insert(transaction, sessionId,
                    checked(transaction, member, before, null, type, enteredAt, leftAt, input.stations()), key);
            GameTransport.Change change = operatorChange(actor, before, null, entry, List.of());
            GameTransportEvents.added(transaction, publisher, sessionId, change.after().view(entry.id()), actor);
            store(transaction, sessionId, memberId, change);
            return overview(transaction, sessionId, entry.id());
        });
    }

    private static GameTransport.Refused outdated(GameTransportCounter counter, long entryId) {
        return new GameTransport.Refused(List.of(new GameTransport.Refusal(GameTransport.CHANGED,
                "The entry was changed in the meantime", counter.view(entryId))));
    }

    /**
     * An operator corrects an entry based on its revision. A retry of the correction that already succeeded, and one
     * that changes nothing, answer the current state.
     */
    public Overview edit(long sessionId, long entryId, Edit input, String operator) throws Exception {
        required(input, "Entry");
        long expected = required(input.expectedRevision(), "expectedRevision");
        String type = type(input.type());
        stations(type, input.stations());
        Instant enteredAt = GameTime.parse(input.enteredAt(), "enteredAt");
        Instant leftAt = GameTime.parseOptional(input.leftAt(), "leftAt");
        String actor = GameEventData.name(operator);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameTransport.Entry previous = stored(transaction, sessionId, entryId);
            transaction.lockMemberStates(List.of(previous.memberId()));
            boolean same = previous.same(previous.with(type, enteredAt, leftAt, input.stations()));
            if (same && (expected == previous.revision() || expected + 1 == previous.revision())) {
                return overview(transaction, sessionId, entryId);
            }
            GameMember member = person(transaction, sessionId, previous.memberId());
            GameTransportCounter before = GameTransportRepository.counter(transaction, sessionId, member);
            if (expected != previous.revision()) {
                throw outdated(before, entryId);
            }
            GameTransport.Entry entry = GameTransportRepository.update(transaction, sessionId,
                    checked(transaction, member, before, previous, type, enteredAt, leftAt, input.stations()), actor);
            GameTransport.Change change = operatorChange(actor, before, previous, entry, List.of());
            GameTransportEvents.changed(transaction, publisher, sessionId, before.view(entryId),
                    change.after().view(entryId), actor);
            store(transaction, sessionId, member.id(), change);
            return overview(transaction, sessionId, entryId);
        });
    }

    /** An operator deletes an entry based on its revision. */
    public Overview delete(long sessionId, long entryId, Long expectedRevision, String operator) throws Exception {
        long expected = required(expectedRevision, "expectedRevision");
        String actor = GameEventData.name(operator);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameTransport.Entry previous = stored(transaction, sessionId, entryId);
            transaction.lockMemberStates(List.of(previous.memberId()));
            GameMember member = person(transaction, sessionId, previous.memberId());
            GameTransportCounter before = GameTransportRepository.counter(transaction, sessionId, member);
            if (expected != previous.revision()) {
                throw outdated(before, entryId);
            }
            GameTransport.Change change = operatorChange(actor, before, previous, null,
                    GameTransportRepository.violationsOf(transaction, sessionId, entryId));
            GameTransportRepository.delete(transaction, sessionId, entryId);
            GameTransportEvents.deleted(transaction, publisher, sessionId, before.view(entryId), actor);
            store(transaction, sessionId, member.id(), change);
            return overview(transaction, sessionId, entryId);
        });
    }

    /** What adding, correcting or deleting an entry would give, with the same refusals; nothing changes. */
    public Preview preview(long sessionId, PreviewInput input, String operator) throws Exception {
        required(input, "Entry");
        long memberId = required(input.memberId(), "memberId");
        boolean delete = Boolean.TRUE.equals(input.delete());
        if (delete) {
            required(input.entryId(), "entryId");
        } else {
            stations(type(input.type()), input.stations());
        }
        Instant enteredAt = delete ? null : GameTime.parse(input.enteredAt(), "enteredAt");
        Instant leftAt = delete ? null : GameTime.parseOptional(input.leftAt(), "leftAt");
        return transactions.read(transaction -> {
            GameDocumentService.sessionExists(transaction, sessionId);
            GameMember member = person(transaction, sessionId, memberId);
            GameTransport.Entry previous = input.entryId() == null ? null
                    : owned(transaction, member, input.entryId());
            GameTransportCounter before = GameTransportRepository.counter(transaction, sessionId, member);
            GameTransport.Change change = operatorChange(GameEventData.name(operator), before, previous,
                    delete ? null : checked(transaction, member, before, previous, input.type(), enteredAt, leftAt,
                            input.stations()),
                    delete ? GameTransportRepository.violationsOf(transaction, sessionId, previous.id())
                            : List.of());
            return new Preview(change.after().totals(memberId), asks(transaction, sessionId, change));
        });
    }

    // Jokers and settings -----------------------------------------------------------------------------------

    /**
     * An operator granted or took back limit jokers of a member, inside the transaction that stored them and holds
     * the member's state lock. The member is told about new ones.
     */
    static void jokersChanged(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                              String type, GameTransportCounter before, int granted, String actor)
            throws Exception {
        GameTransportCounter after = before.withJokers(memberId, type, granted);
        int quantity = granted - before.usage(memberId, type).granted();
        if (quantity > 0) {
            GameNotices.jokerGranted(transaction, publisher, sessionId, memberId, quantity,
                    after.usage(memberId, type).jokers());
        }
        changed(transaction, publisher, sessionId, new GameTransport.Change(GameTransport.CAUSE_JOKER, false, actor,
                Set.of(new GameTransport.Subject(memberId, type)), before, after, null, null, null, null, List.of()));
        announce(transaction, publisher, sessionId, Set.of(memberId));
    }

    /**
     * Refuses new settings that change what a type is limited in while the current game has entries of it, or a member
     * who takes part holds its limit jokers ({@code limitInUse}).
     */
    static void checkSettings(GameTransaction transaction, long sessionId, GameTransport.Settings before,
                              GameTransport.Settings after) throws SQLException {
        List<GameTransport.Refusal> errors = new ArrayList<>();
        for (String type : GameTransport.TYPES) {
            if (before.rules(type).unit().equals(after.rules(type).unit())) {
                continue;
            }
            String what = GameTransportRepository.hasEntries(transaction, sessionId, type) ? "it has entries"
                    : GameTransportRepository.jokersGranted(transaction, sessionId, type)
                            ? "someone holds jokers of it" : null;
            if (what != null) {
                errors.add(new GameTransport.Refusal(GameTransport.LIMIT_IN_USE, "The limit type of "
                        + GameTransport.label(type) + " cannot change while " + what));
            }
        }
        refuse(errors);
    }

    /** New settings were stored in this transaction, which holds the session lock and no member lock yet. */
    static void settingsChanged(GameTransaction transaction, GamePublisher publisher, long sessionId,
                                GameTransport.Settings previous, GameTransport.Settings current)
            throws Exception {
        if (previous.equals(current)) {
            return;
        }
        Set<GameTransport.Subject> subjects = new LinkedHashSet<>();
        Set<Long> members = new TreeSet<>();
        for (GameTransport.Entry entry : GameTransportRepository.entries(transaction, sessionId)) {
            if (!previous.rules(entry.type()).equals(current.rules(entry.type()))) {
                subjects.add(new GameTransport.Subject(entry.memberId(), entry.type()));
                members.add(entry.memberId());
            }
        }
        transaction.lockMemberStates(members);
        GameTransportCounter after = GameTransportRepository.counter(transaction, sessionId);
        changed(transaction, publisher, sessionId, new GameTransport.Change(GameTransport.CAUSE_SETTINGS, false, null,
                subjects, after.withSettings(previous), after, null, null, null, null, List.of()));
        announceAll(transaction, publisher, sessionId);
    }

}
