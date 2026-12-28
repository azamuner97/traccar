/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * What happens when a limit of transport and buildings is exceeded (plan 5.5): <em>violations</em> and
 * <em>penalties</em>, live uploads with the purpose {@link GameState#PENALTY} that send a person's positions to the
 * hunters. Everything here runs inside the transaction of the change that exceeds or keeps a limit
 * ({@link GameTransportService#changed}) or of the check every second ({@link GameTransportRunner}); the session and
 * the member's state are locked.
 *
 * <p><b>Live moments</b> are entering, the number of stations of an open entry, and time that is up during an open
 * entry. The setting {@code on_exceeded} decides: the penalty starts by itself, or the violation waits for an
 * operator. Everything else is a change afterwards, which an operator always decides, and only if it raised the used
 * amount, lowered the allowed one, or put the person inside again (an operator reopened an entry).
 *
 * <p>A violation with scope {@code game} belongs to the open entry of its type, if there is one, so the check every
 * second does not add an automatic penalty for the same excess. One with scope {@code visit} always belongs to its
 * own visit. An open entry that has a violation which is not cleared gets no second one.
 *
 * <p>A penalty belongs to the newest violation that names it, and its type never changes. One <em>without a
 * deadline</em> runs while the entry it started in is open: it ends with it ({@code left}, {@code deleted}), except
 * that {@code Change line} moves an automatic one to the new ride if that exceeds the limit too. Interval and reason
 * stay as they were at its start; whether a break withholds it follows the current setting {@code break_protects}.
 */
final class GameTransportPenalties {

    /** End reasons of a penalty without a deadline ({@link GameLiveEvents}). */
    static final String LEFT = "left";
    static final String DELETED = "deleted";

    private static final String REASON = "Penalty: ";
    private static final int MAX_DURATION_SECONDS = GameSettings.MAX_TRANSPORT_MINUTES * 60;

    /** A penalty that runs, with the violation it belongs to. */
    private record Running(GameState.LiveUpload upload, GameTransport.Violation owner) {
    }

    /** An exceeded limit that needs a violation; {@code live}: the setting decides, otherwise an operator. */
    private record Found(GameTransportCounter.Level level, Long entryId, String cause, JsonNode detail,
                         Instant occurredAt, boolean live) {
    }

    /** What a change means for one member and type; {@code found} is null without a new excess. */
    private record Verdict(List<GameTransport.Violation> uncleared, List<GameTransport.Violation> cleared,
                           Found found) {
    }

    private GameTransportPenalties() {
    }

    // Reading -----------------------------------------------------------------------------------------------

    /** The reason of a penalty's live upload, which hunters see. */
    static String reason(String type) {
        return REASON + GameTransport.label(type);
    }

    /** A {@link #reason} in German: "Strafe: ÖV". */
    static String germanReason(String reason) {
        return GameTransport.TYPES.stream().filter(type -> reason(type).equals(reason)).findFirst()
                .map(type -> "Strafe: " + GameTransport.germanLabel(type)).orElse(reason);
    }

    /** The violation each penalty belongs to, by live upload. */
    static Map<Long, GameTransport.Violation> owners(List<GameTransport.Violation> violations) {
        Map<Long, GameTransport.Violation> result = new HashMap<>();
        for (GameTransport.Violation violation : violations) {
            if (violation.liveUploadId() != null) {
                result.put(violation.liveUploadId(), violation);
            }
        }
        return result;
    }

    /**
     * {@link #owners(List)} of a session, for reading its live uploads; empty without reading anything when none of
     * them is a penalty.
     */
    static Map<Long, GameTransport.Violation> owners(GameTransaction transaction, long sessionId,
                                                     List<GameState.LiveUpload> uploads) throws SQLException {
        return uploads.stream().noneMatch(upload -> GameState.PENALTY.equals(upload.purpose())) ? Map.of()
                : owners(GameTransportRepository.violations(transaction, sessionId));
    }

    /**
     * Whether a break withholds a live upload from the hunters: every one, except a penalty for a type whose
     * setting {@code break_protects} is off. {@code owner} is the violation of a penalty.
     */
    static boolean breakProtects(GameTransport.Settings settings, GameState.LiveUpload upload,
                                 GameTransport.Violation owner) {
        return !GameState.PENALTY.equals(upload.purpose()) || owner == null
                || settings.rules(owner.type()).breakProtects();
    }

    private static Optional<GameState.Break> currentBreak(GameTransaction transaction, long sessionId, long memberId)
            throws SQLException {
        return GameStateRepository.activeBreak(transaction, sessionId, memberId)
                .filter(pause -> pause.protects(transaction.now()));
    }

    /** Whether a break withholds this penalty from the hunters now. */
    static boolean withheld(GameTransaction transaction, long sessionId, GameState.LiveUpload upload)
            throws SQLException {
        return currentBreak(transaction, sessionId, upload.memberId()).isPresent()
                && breakProtects(GameSettings.read(transaction, sessionId).transport(), upload,
                        GameTransportRepository.violationOf(transaction, sessionId, upload.id()).orElse(null));
    }

    private static List<GameState.LiveUpload> active(GameTransaction transaction, long sessionId, long memberId)
            throws SQLException {
        return GameStateRepository.activeUploads(transaction, sessionId).stream()
                .filter(upload -> GameState.PENALTY.equals(upload.purpose()) && upload.memberId() == memberId)
                .toList();
    }

    private static List<Running> running(GameTransaction transaction, long sessionId, long memberId,
                                         List<GameTransport.Violation> violations) throws SQLException {
        Map<Long, GameTransport.Violation> owners = owners(violations);
        return active(transaction, sessionId, memberId).stream()
                .map(upload -> new Running(upload, owners.get(upload.id()))).toList();
    }

    // Deciding ----------------------------------------------------------------------------------------------

    /**
     * The exceeded limit a violation stands for: its own, or the other limit of its entry when no other violation
     * stands for that one. Null when the person is within the limit again.
     */
    private static GameTransportCounter.Level standing(GameTransport.Violation violation,
                                                       GameTransportCounter.Usage usage,
                                                       List<GameTransport.Violation> uncleared) {
        GameTransportCounter.EntryUsage entry = violation.entryId() == null ? null
                : usage.entry(violation.entryId());
        GameTransportCounter.Level game = usage.game().exceeded() ? usage.game() : null;
        GameTransportCounter.Level visit = entry != null && entry.visit() != null && entry.visit().exceeded()
                ? entry.visit() : null;
        boolean ofVisit = GameTransport.VISIT.equals(violation.scope());
        GameTransportCounter.Level own = ofVisit ? visit : game;
        GameTransportCounter.Level other = ofVisit ? game : visit;
        if (own != null || other == null) {
            return own;
        }
        boolean covered = uncleared.stream().anyMatch(item -> item.id() != violation.id()
                && item.scope().equals(other.scope())
                && (ofVisit || Objects.equals(item.entryId(), violation.entryId())));
        return covered ? null : other;
    }

    /** The exceeded limit of an open entry: per game first, then per visit. Null within the limit. */
    private static GameTransportCounter.Level exceeded(GameTransportCounter.Usage usage,
                                                       GameTransportCounter.EntryUsage entry) {
        return usage.game().exceeded() ? usage.game()
                : entry.visit() != null && entry.visit().exceeded() ? entry.visit() : null;
    }

    private static GameTransportCounter.EntryUsage openEntry(GameTransportCounter.Usage usage) {
        return usage.entries().stream().filter(item -> item.entry().open()).findFirst().orElse(null);
    }

    /** Whether a change afterwards raised what was used against a limit, or lowered what is allowed. */
    private static boolean raised(GameTransportCounter.Usage before, GameTransportCounter.Level level) {
        long used = 0;
        Long allowed = before.visitLimit();
        if (GameTransport.GAME.equals(level.scope())) {
            used = before.game().used();
            allowed = before.game().allowed();
        } else {
            GameTransportCounter.EntryUsage visit = before.entry(level.entryId());
            used = visit == null ? 0 : visit.countedMillis();
        }
        return level.used() > used || allowed == null || level.allowed() < allowed;
    }

    /** Whether a change concerns a type only because entering another one ended an entry of it. */
    private static boolean ofEnded(GameTransport.Change change, GameTransport.Subject subject) {
        return change.ended() != null && !subject.type().equals(change.entry().type());
    }

    /**
     * What changed, as {@code changeDetail} of the violation: the entry before and after it, or the allowed amount
     * when no entry changed; and who changed it.
     */
    private static JsonNode detail(GameTransport.Change change, GameTransport.Subject subject,
                                   GameTransportCounter.Level level) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        if (change.previous() == null && change.entry() == null) {
            GameTransportCounter.Usage before = change.before().usage(subject.memberId(), subject.type());
            Long allowed = GameTransport.GAME.equals(level.scope()) ? before.game().apiAllowed()
                    : before.visitLimit() == null ? null : (Long) (before.visitLimit() / 1000);
            result.put("allowedBefore", allowed);
            result.put("allowedAfter", level.apiAllowed());
        } else {
            boolean left = ofEnded(change, subject);
            GameTransport.Entry before = left ? change.endedPrevious() : change.previous();
            GameTransport.Entry after = left ? change.ended() : change.entry();
            result.set("before", GameTransportEvents.json(before == null ? null
                    : change.before().view(before.id())));
            result.set("after", GameTransportEvents.json(after == null ? null : change.after().view(after.id())));
        }
        return result.put("by", change.actor());
    }

    /** What a change means for one member and type; nothing is stored. */
    private static Verdict verdict(GameTransaction transaction, long sessionId, GameTransport.Change change,
                                   GameTransport.Subject subject, List<GameTransport.Violation> violations)
            throws SQLException {
        GameTransportCounter.Usage before = change.before().usage(subject.memberId(), subject.type());
        GameTransportCounter.Usage after = change.after().usage(subject.memberId(), subject.type());
        List<GameTransport.Violation> uncleared = new ArrayList<>(uncleared(violations, subject.memberId(),
                subject.type()));
        List<GameTransport.Violation> cleared = new ArrayList<>();
        for (GameTransport.Violation violation : List.copyOf(uncleared)) {
            if (standing(violation, after, uncleared) == null) {
                uncleared.remove(violation);
                cleared.add(violation);
            }
        }
        GameMember member = GameMemberRepository.find(transaction, sessionId, subject.memberId()).orElseThrow();
        Found found = !after.over() || GameTransportService.outOfTheGame(transaction, member) ? null
                : found(change, subject, before, after, uncleared);
        return new Verdict(uncleared, cleared, found);
    }

    private static Found found(GameTransport.Change change, GameTransport.Subject subject,
                               GameTransportCounter.Usage before, GameTransportCounter.Usage after,
                               List<GameTransport.Violation> uncleared) {
        Instant now = change.after().now();
        String cause = ofEnded(change, subject) ? GameTransport.CAUSE_LEAVE : change.cause();
        GameTransportCounter.EntryUsage open = openEntry(after);
        boolean live = open != null
                && (GameTransport.CAUSE_ENTER.equals(cause) || GameTransport.CAUSE_STATIONS.equals(cause));
        GameTransportCounter.Level excess = live ? exceeded(after, open) : null;
        // The time of the entry that was open before was up already, and the check every second did not come yet.
        GameTransportCounter.EntryUsage previous = openEntry(before);
        if (previous != null && previous.over() && GameTransport.MINUTES.equals(after.unit())
                && uncleared.stream().noneMatch(item -> Objects.equals(item.entryId(), previous.entry().id()))) {
            GameTransportCounter.EntryUsage current = after.entry(previous.entry().id());
            // A new ride above the limit stands for the one it replaced.
            if (current != null && current.over() && (current.entry().open() || excess == null)) {
                return new Found(exceeded(after, current), current.entry().id(), GameTransport.CAUSE_TIME, null,
                        current.overFrom(), current.entry().open());
            }
        }
        if (live) {
            if (excess == null || uncleared.stream()
                    .anyMatch(item -> Objects.equals(item.entryId(), open.entry().id()))) {
                return null;
            }
            // A saved tap arrived so late that the time of its entry was up meanwhile.
            return GameTransport.MINUTES.equals(after.unit()) && open.overFrom().isAfter(open.entry().enteredAt())
                    ? new Found(excess, open.entry().id(), GameTransport.CAUSE_TIME, null, open.overFrom(), true)
                    : new Found(excess, open.entry().id(), cause, detail(change, subject, excess), now, true);
        }
        if (GameTransport.CAUSE_JOKER.equals(cause)) {
            return null;
        }
        List<GameTransportCounter.Level> levels = new ArrayList<>(after.exceeded());
        levels.sort(Comparator.comparingInt(level -> level.entryId() == null ? 0
                : open != null && level.entryId() == open.entry().id() ? 1 : 2));
        // Someone who left and is inside again, above the limit: the penalty ended when they left.
        boolean reopened = open != null && previous == null;
        for (GameTransportCounter.Level level : levels) {
            if (raised(before, level) || reopened
                    && (level.entryId() == null || level.entryId() == open.entry().id())) {
                Long entryId = level.entryId();
                if (entryId == null) {
                    GameTransport.Entry changed = ofEnded(change, subject) ? change.ended() : change.entry();
                    entryId = open != null ? open.entry().id()
                            : changed != null && changed.type().equals(subject.type()) ? changed.id()
                                    : after.entries().getLast().entry().id();
                }
                return new Found(level, entryId, cause, detail(change, subject, level), now, false);
            }
        }
        return null;
    }

    /** Whether a change ended or deleted the entry that was open. */
    private static boolean leaves(GameTransport.Change change) {
        GameTransport.Entry previous = change.ended() != null ? change.endedPrevious() : change.previous();
        GameTransport.Entry current = change.ended() != null ? change.ended() : change.entry();
        return previous != null && previous.open() && (current == null || !current.open());
    }

    /**
     * A penalty of this person and type that already runs and serves the new violation too: one that runs on although
     * the person came within the limit in the meantime, or an automatic one that {@code Change line} takes along
     * ({@code change}; null for the check every second). An automatic penalty lasts until the person leaves, so one
     * with a deadline does not replace it.
     */
    private static Running continued(List<Running> running, GameTransport.Subject subject, Found found,
                                     boolean automatic, GameTransport.Change change,
                                     List<GameTransport.Violation> uncleared) {
        boolean leaves = change != null && leaves(change);
        for (Running item : running) {
            if (item.owner() == null || !item.owner().type().equals(subject.type())) {
                continue;
            }
            boolean cleared = uncleared.stream().noneMatch(violation -> violation.id() == item.owner().id());
            if (item.upload().deadline() != null ? cleared && !(found.live() && automatic)
                    : !leaves ? cleared
                            : change.changedLine() && found.live() && item.owner().automatic()) {
                return item;
            }
        }
        return null;
    }

    /**
     * Whether an operator would have to decide about a penalty after a change that is only previewed: nothing is
     * locked or stored.
     */
    static boolean asks(GameTransaction transaction, long sessionId, GameTransport.Change change)
            throws SQLException {
        List<GameTransport.Violation> violations = GameTransportRepository.violations(transaction, sessionId);
        for (GameTransport.Subject subject : change.subjects()) {
            Verdict verdict = verdict(transaction, sessionId, change, subject, violations);
            if (verdict.found() != null) {
                boolean automatic = verdict.found().live() && automatic(change.after(), subject.type());
                Running continued = continued(running(transaction, sessionId, subject.memberId(), violations),
                        subject, verdict.found(), automatic, change, verdict.uncleared());
                if (!automatic && continued == null) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean automatic(GameTransportCounter counter, String type) {
        return GameTransport.AUTOMATIC.equals(counter.settings().rules(type).onExceeded());
    }

    // Changes -----------------------------------------------------------------------------------------------

    /** Applies the rules after a change that is stored. */
    static void changed(GameTransaction transaction, GamePublisher publisher, long sessionId,
                        GameTransport.Change change) throws Exception {
        List<GameTransport.Violation> violations = GameTransportRepository.violations(transaction, sessionId);
        GameOperations uploads = new GameOperations(transaction, sessionId, "Server", null, publisher);
        Set<Long> kept = new HashSet<>();
        for (GameTransport.Subject subject : change.subjects()) {
            Verdict verdict = verdict(transaction, sessionId, change, subject, violations);
            List<Running> running = running(transaction, sessionId, subject.memberId(), violations);
            for (GameTransport.Violation violation : verdict.cleared()) {
                GameTransport.Violation stored = GameTransportRepository.update(transaction, sessionId,
                        violation.cleared(transaction.now()));
                if (!GameTransport.WITHDRAWN.equals(violation.state())) {
                    // Entering can only add; what the person corrected about the ride they left brought them back.
                    GameTransportEvents.withinLimit(transaction, publisher, sessionId, stored,
                            view(change.after(), stored), GameTransport.CAUSE_ENTER.equals(change.cause())
                                    ? GameTransport.CAUSE_LEAVE : change.cause());
                }
            }
            GameTransport.Violation waiting = verdict.uncleared().stream()
                    .filter(GameTransport.Violation::waiting).findFirst().orElse(null);
            Found found = verdict.found();
            if (found != null) {
                boolean automatic = found.live() && automatic(change.after(), subject.type());
                Running continued = continued(running, subject, found, automatic, change, verdict.uncleared());
                if (continued != null) {
                    kept.add(continued.upload().id());
                }
                if (exceeded(transaction, publisher, sessionId, uploads, change.after(), subject, found, automatic,
                        continued, waiting)) {
                    waiting = null;
                }
            }
            if (waiting != null) {
                GameTransport.Violation updated = updated(waiting, change, standing(waiting, change.after()
                        .usage(subject.memberId(), subject.type()), verdict.uncleared()));
                if (!updated.equals(waiting)) {
                    GameTransportRepository.update(transaction, sessionId, updated);
                }
            }
        }
        ended(transaction, sessionId, uploads, change, kept);
        GameOperations.publish(transaction, publisher, sessionId, uploads);
    }

    /**
     * A waiting violation after a further change of the person's count: an operator decides on the current numbers.
     * It keeps how it began; a change of its entry becomes part of it ({@code after} and {@code by}).
     */
    private static GameTransport.Violation updated(GameTransport.Violation waiting, GameTransport.Change change,
                                                   GameTransportCounter.Level level) {
        GameTransport.Violation counted = waiting.counted(level);
        if (counted.equals(waiting) || !(waiting.changeDetail() instanceof ObjectNode began)) {
            return counted;
        }
        ObjectNode detail = began.deepCopy();
        GameTransport.Entry entry = change.ended() != null && waiting.entryId() != null
                && change.ended().id() == waiting.entryId() ? change.ended() : change.entry();
        if (detail.has("after") && entry != null && waiting.entryId() != null && entry.id() == waiting.entryId()) {
            detail.set("after", GameTransportEvents.json(change.after().view(entry.id())));
            detail.put("by", change.actor());
        } else if (detail.has("allowedAfter") && GameTransport.CAUSE_SETTINGS.equals(change.cause())) {
            detail.put("allowedAfter", level.apiAllowed());
            detail.put("by", change.actor());
        }
        return counted.detailed(detail);
    }

    private static GameTransport.EntryView view(GameTransportCounter counter, GameTransport.Violation violation) {
        return violation.entryId() == null ? null : counter.view(violation.entryId());
    }

    /**
     * Ends the penalties that run until the person leaves when the change ended or deleted their open entry; the
     * {@code kept} ones moved to the entry that replaced it. A penalty that started with the same change runs
     * already, so nobody is told about an end while the hunters still see the person.
     */
    private static void ended(GameTransaction transaction, long sessionId, GameOperations uploads,
                              GameTransport.Change change, Set<Long> kept) throws Exception {
        if (!leaves(change)) {
            return;
        }
        long memberId = (change.ended() != null ? change.ended() : change.previous()).memberId();
        Set<Long> started = uploads.penalties();
        for (GameState.LiveUpload upload : active(transaction, sessionId, memberId)) {
            if (upload.deadline() == null && !kept.contains(upload.id()) && !started.contains(upload.id())) {
                uploads.endUpload(upload, change.entry() == null ? DELETED : LEFT);
            }
        }
    }

    /**
     * Stores an excess: as an automatic penalty, which starts now or as soon as the game runs, as a violation that a
     * running penalty serves already ({@code continued}), or for the operators to decide. They have at most one
     * violation per person and type to decide on: {@code waiting} takes over an excess of another entry (then the
     * answer is true) and stays the same for more of its own.
     */
    private static boolean exceeded(GameTransaction transaction, GamePublisher publisher, long sessionId,
                                    GameOperations uploads, GameTransportCounter counter,
                                    GameTransport.Subject subject, Found found, boolean automatic,
                                    Running continued, GameTransport.Violation waiting) throws Exception {
        boolean asks = !automatic && continued == null;
        if (asks && waiting != null && Objects.equals(waiting.entryId(), found.entryId())) {
            return false;
        }
        GameTransport.Violation violation = new GameTransport.Violation(asks && waiting != null ? waiting.id() : 0,
                subject.memberId(), null, subject.type(), found.entryId(), found.level().scope(),
                found.level().unit(), found.level().apiUsed(), found.level().apiAllowed(), found.cause(),
                found.detail(), automatic ? GameTransport.AUTOMATIC
                        : continued != null ? continued.owner().decision() : GameTransport.OPERATOR,
                asks ? GameTransport.WAITING : GameTransport.PENALIZED,
                continued == null ? null : continued.upload().id(), null, null, found.occurredAt(), null);
        if (asks && waiting != null) {
            GameTransportRepository.update(transaction, sessionId, violation);
            GameTransportEvents.exceeded(transaction, publisher, sessionId, GameTransportRepository
                    .violation(transaction, sessionId, violation.id()).orElseThrow(), view(counter, violation));
            return true;
        }
        violation = GameTransportRepository.insert(transaction, sessionId, violation);
        GameState.LiveUpload upload = null;
        if (automatic && continued == null && GameExecutionService.running(transaction, sessionId)) {
            upload = insert(transaction, sessionId, uploads, counter, violation);
            violation = GameTransportRepository.update(transaction, sessionId, violation.linked(upload.id()));
        }
        GameTransportEvents.exceeded(transaction, publisher, sessionId, violation, view(counter, violation));
        if (upload != null) {
            started(transaction, publisher, sessionId, uploads, upload, violation);
        }
        return false;
    }

    // Penalties ---------------------------------------------------------------------------------------------

    /** The live upload of an automatic penalty, with the interval of the settings and until the person leaves. */
    private static GameState.LiveUpload insert(GameTransaction transaction, long sessionId, GameOperations uploads,
                                               GameTransportCounter counter, GameTransport.Violation violation)
            throws SQLException {
        return uploads.insertPenalty(violation.memberId(), reason(violation.type()),
                counter.settings().rules(violation.type()).penaltyIntervalSeconds(), null);
    }

    /** Writes the event of a penalty that started and is linked to its violation, and tells the person. */
    private static void started(GameTransaction transaction, GamePublisher publisher, long sessionId,
                                GameOperations uploads, GameState.LiveUpload upload,
                                GameTransport.Violation violation) throws SQLException {
        uploads.penaltyStarted(upload);
        GameNotices.penaltyStarted(transaction, publisher, sessionId, violation, upload,
                currentBreak(transaction, sessionId, upload.memberId()).orElse(null),
                breakProtects(GameSettings.read(transaction, sessionId).transport(), upload, violation));
    }

    /**
     * Tells the person, the hunters and the spectators that a penalty ended, unless another one of the person still
     * shows them to the hunters. The hunters and spectators were told of its start with its first delivered position,
     * so they are told of the end only if their positions had not stopped before (a break that withheld them).
     */
    static void ended(GameTransaction transaction, GamePublisher publisher, long sessionId,
                      GameState.LiveUpload upload, String reason) throws SQLException {
        long memberId = upload.memberId();
        List<GameState.LiveUpload> others = active(transaction, sessionId, memberId);
        if (others.isEmpty() && !GameLiveEvents.RETIRED.equals(reason)) {
            GameNotices.penaltyEnded(transaction, publisher, sessionId, memberId,
                    tracked(transaction, sessionId, memberId));
        }
        for (GameState.LiveUpload other : others) {
            if (!withheld(transaction, sessionId, other)) {
                return;
            }
        }
        // Several that end together, such as when the game stops, are one end.
        boolean received = GameStateRepository.uploads(transaction, sessionId).stream()
                .anyMatch(item -> GameState.PENALTY.equals(item.purpose()) && item.memberId() == memberId
                        && transaction.now().equals(item.endedAt()) && receiving(item));
        if (received) {
            GameNotices.penaltyLivePing(transaction, publisher, sessionId, memberId, null);
        }
    }

    /** Whether live tracking shows the person to the hunters now, beside any penalty; the person knows of it. */
    private static boolean tracked(GameTransaction transaction, long sessionId, long memberId) throws SQLException {
        return currentBreak(transaction, sessionId, memberId).isEmpty()
                && GameStateRepository.activeUploads(transaction, sessionId).stream()
                        .anyMatch(upload -> upload.toHunters() && Objects.equals(upload.sourceMemberId(), memberId)
                                && (GameState.MANUAL.equals(upload.purpose())
                                        || GameState.GEOFENCE_AUTO.equals(upload.purpose())));
    }

    /** Whether the hunters received the latest tick of a penalty that delivered at all. */
    private static boolean receiving(GameState.LiveUpload upload) {
        return upload.lastSampleAt() != null && !GamePingEngine.BREAK.equals(upload.lastReason());
    }

    /**
     * A tick of a penalty reached the hunters: they and the spectators are told with its first one, and again when a
     * break had withheld it from them (unless another penalty reached them meanwhile). {@code before} is the live
     * upload as it was before the tick.
     */
    static void delivered(GameTransaction transaction, GamePublisher publisher, long sessionId,
                          GameState.LiveUpload before) throws SQLException {
        if (receiving(before) || before.lastSampleAt() != null && active(transaction, sessionId, before.memberId())
                .stream().anyMatch(other -> other.id() != before.id() && receiving(other))) {
            return;
        }
        GameNotices.penaltyLivePing(transaction, publisher, sessionId, before.memberId(), before.reason());
    }

    // The check every second --------------------------------------------------------------------------------

    private static List<GameTransport.Violation> uncleared(List<GameTransport.Violation> violations, long memberId,
                                                           String type) {
        return violations.stream().filter(item -> item.uncleared() && item.memberId() == memberId
                && item.type().equals(type)).toList();
    }

    /**
     * The violation of an open entry whose automatic penalty has to start: the game was stopped when the limit was
     * exceeded, or stopping it ended the penalty.
     */
    private static Optional<GameTransport.Violation> interrupted(GameTransaction transaction, long sessionId,
                                                                 GameTransport.Entry entry,
                                                                 List<GameTransport.Violation> violations)
            throws SQLException {
        for (GameTransport.Violation item : uncleared(violations, entry.memberId(), entry.type())) {
            if (Objects.equals(item.entryId(), entry.id()) && item.automatic()
                    && GameTransport.PENALIZED.equals(item.state()) && (item.liveUploadId() == null
                    || GameStateRepository.upload(transaction, sessionId, item.liveUploadId())
                            .filter(upload -> !upload.active()
                                    && GameExecutionService.GAME_STOPPED.equals(upload.endReason())).isPresent())) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }

    /** Whether the time of an open entry is up and it has no violation for that yet. */
    private static boolean timeUp(GameTransport.Entry entry, GameTransportCounter counter,
                                  List<GameTransport.Violation> violations) {
        GameTransportCounter.Usage usage = counter.usage(entry.memberId(), entry.type());
        return GameTransport.MINUTES.equals(usage.unit()) && usage.entry(entry.id()).over()
                && uncleared(violations, entry.memberId(), entry.type()).stream()
                        .noneMatch(item -> Objects.equals(item.entryId(), entry.id()));
    }

    /** Whether {@link #check} has something to do for an open entry; nothing is locked. */
    static boolean due(GameTransaction transaction, long sessionId, GameTransport.Entry entry,
                       GameTransportCounter counter, List<GameTransport.Violation> violations) throws SQLException {
        return timeUp(entry, counter, violations)
                || interrupted(transaction, sessionId, entry, violations).isPresent();
    }

    /**
     * Handles an open entry whose time is up, or starts its automatic penalty that waited for the game to run. The
     * member's state is locked. Returns whether there was anything to do.
     */
    static boolean check(GameTransaction transaction, GamePublisher publisher, long sessionId, GameMember member,
                         GameTransport.Entry entry) throws Exception {
        GameTransportCounter counter = GameTransportRepository.counter(transaction, sessionId, member);
        List<GameTransport.Violation> violations = GameTransportRepository.violations(transaction, sessionId);
        GameTransport.Violation interrupted = interrupted(transaction, sessionId, entry, violations).orElse(null);
        if (interrupted == null && !timeUp(entry, counter, violations)
                || GameTransportService.outOfTheGame(transaction, member)) {
            return false;
        }
        GameOperations uploads = new GameOperations(transaction, sessionId, "Server", null, publisher);
        if (interrupted != null) {
            GameState.LiveUpload upload = insert(transaction, sessionId, uploads, counter, interrupted);
            started(transaction, publisher, sessionId, uploads, upload, GameTransportRepository.update(transaction,
                    sessionId, interrupted.linked(upload.id())));
        } else {
            GameTransport.Subject subject = new GameTransport.Subject(member.id(), entry.type());
            GameTransportCounter.Usage usage = counter.usage(member.id(), entry.type());
            GameTransportCounter.EntryUsage own = usage.entry(entry.id());
            Found found = new Found(exceeded(usage, own), entry.id(), GameTransport.CAUSE_TIME, null,
                    own.overFrom(), true);
            List<GameTransport.Violation> uncleared = uncleared(violations, member.id(), entry.type());
            boolean automatic = automatic(counter, entry.type());
            exceeded(transaction, publisher, sessionId, uploads, counter, subject, found, automatic,
                    continued(running(transaction, sessionId, member.id(), violations), subject, found, automatic,
                            null, uncleared),
                    uncleared.stream().filter(GameTransport.Violation::waiting).findFirst().orElse(null));
        }
        GameOperations.publish(transaction, publisher, sessionId, uploads);
        return true;
    }

    // Operators ---------------------------------------------------------------------------------------------

    /** The violation an operator decides on; refused when nothing is left to decide. */
    private static GameTransport.Violation open(GameTransaction transaction, long sessionId, long violationId)
            throws SQLException {
        GameTransport.Violation violation = GameTransportRepository.violation(transaction, sessionId, violationId)
                .orElseThrow(() -> GameErrors.notFound("Violation not found"));
        transaction.lockMemberStates(List.of(violation.memberId()));
        if (!violation.waiting()) {
            throw new GameTransport.Refused(GameTransport.DECIDED,
                    GameTransport.WITHDRAWN.equals(violation.state()) ? "Nothing has to be decided any more"
                            : violation.decidedBy() == null ? "This was decided already"
                                    : violation.decidedBy() + " decided this already");
        }
        return violation;
    }

    /**
     * An operator starts the penalty of a waiting violation: for {@code durationSeconds}, or until the person leaves
     * when it is null and the violation's entry is open. Only while the game runs.
     */
    static void penalize(GameTransaction transaction, GamePublisher publisher, long sessionId, long violationId,
                         int intervalSeconds, Integer durationSeconds, String actor) throws Exception {
        GameTransport.Violation violation = open(transaction, sessionId, violationId);
        if (!GameExecutionService.running(transaction, sessionId)) {
            throw new GameTransport.Refused(GameTransport.GAME_STOPPED,
                    "The game is stopped, so no penalty can start");
        }
        GameMember member = GameMemberRepository.find(transaction, sessionId, violation.memberId()).orElseThrow();
        if (GameTransportService.outOfTheGame(transaction, member)) {
            throw new GameTransport.Refused(GameTransport.CAUGHT,
                    GameMemberRepository.groupLabel(transaction, member) + " is out of the game");
        }
        GameTransportCounter counter = GameTransportRepository.counter(transaction, sessionId, member);
        GameTransport.EntryView entry = view(counter, violation);
        if (durationSeconds == null && (entry == null || entry.leftAt() != null)) {
            throw new GameTransport.Refused(List.of(new GameTransport.Refusal(GameTransport.CHANGED,
                    GameMemberRepository.groupLabel(transaction, member)
                            + " has left already, so the penalty needs a duration", entry)));
        }
        GameOperations uploads = new GameOperations(transaction, sessionId, actor, null, publisher);
        GameState.LiveUpload upload = uploads.insertPenalty(member.id(), reason(violation.type()), intervalSeconds,
                durationSeconds == null ? null : transaction.now().plusSeconds(durationSeconds));
        GameTransport.Violation decided = GameTransportRepository.update(transaction, sessionId, violation
                .decided(GameTransport.PENALIZED, actor, transaction.now()).linked(upload.id()));
        GameTransportEvents.decided(transaction, publisher, sessionId, decided, entry, actor);
        started(transaction, publisher, sessionId, uploads, upload, decided);
        GameOperations.publish(transaction, publisher, sessionId, uploads);
    }

    /** An operator decides that a waiting violation has no consequence. */
    static void ignore(GameTransaction transaction, GamePublisher publisher, long sessionId, long violationId,
                       String actor) throws SQLException {
        GameTransport.Violation violation = open(transaction, sessionId, violationId);
        GameMember member = GameMemberRepository.find(transaction, sessionId, violation.memberId()).orElseThrow();
        GameTransport.Violation decided = GameTransportRepository.update(transaction, sessionId,
                violation.decided(GameTransport.IGNORED, actor, transaction.now()));
        GameTransportEvents.decided(transaction, publisher, sessionId, decided,
                view(GameTransportRepository.counter(transaction, sessionId, member), decided), actor);
    }

    static int interval(Integer value) {
        if (value == null || value < 1 || value > GameSettings.MAX_PENALTY_INTERVAL) {
            throw GameErrors.invalid("The interval must be between 1 and " + GameSettings.MAX_PENALTY_INTERVAL
                    + " seconds");
        }
        return value;
    }

    /** A penalty's duration; null lasts until the person leaves. */
    static Integer duration(Integer value) {
        if (value != null && (value < 1 || value > MAX_DURATION_SECONDS)) {
            throw GameErrors.invalid("The duration must be between 1 and " + MAX_DURATION_SECONDS + " seconds");
        }
        return value;
    }

    // Leaving the game --------------------------------------------------------------------------------------

    /**
     * A member was caught or is being retired: nobody has to decide about their violations any more, and their open
     * entry ends now, without a new violation. Their penalties end with their other live uploads.
     */
    static void memberOut(GameTransaction transaction, GamePublisher publisher, long sessionId, GameMember member,
                          String actor) throws SQLException {
        boolean changed = false;
        for (GameTransport.Violation violation : GameTransportRepository.violations(transaction, sessionId)) {
            if (violation.memberId() == member.id() && violation.waiting()) {
                GameTransportRepository.update(transaction, sessionId, violation.as(GameTransport.WITHDRAWN));
                changed = true;
            }
        }
        Optional<GameTransport.Entry> open = GameTransportRepository.open(transaction, sessionId, member.id());
        if (open.isPresent()) {
            GameTransport.Entry entry = GameTransportRepository.close(transaction, sessionId, open.get(), actor);
            GameTransportEvents.left(transaction, publisher, sessionId, GameTransportRepository.counter(transaction,
                    sessionId, member).view(entry.id()), false);
            changed = true;
        }
        if (changed) {
            GameTransportService.announce(transaction, publisher, sessionId, List.of(member.id()));
        }
    }

}
