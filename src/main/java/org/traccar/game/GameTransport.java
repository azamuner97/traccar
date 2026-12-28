/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Names and records of transport and buildings (API 22): players and supporters record rides (public transport, taxi,
 * hitchhiking) and visits to buildings as <em>entries</em>, which are counted against a limit per type.
 * {@link GameTransportCounter} calculates, {@link GameTransportRepository} stores and {@link GameTransportService}
 * changes them.
 */
public final class GameTransport {

    /** The entry types, always in this order. Their limit jokers have the same names. */
    public static final String PUBLIC_TRANSPORT = "publicTransport";
    public static final String TAXI = "taxi";
    public static final String HITCHHIKING = "hitchhiking";
    public static final String BUILDING = "building";
    public static final List<String> TYPES = List.of(PUBLIC_TRANSPORT, TAXI, HITCHHIKING, BUILDING);

    /** The units of a limit. */
    public static final String UNLIMITED = "unlimited";
    public static final String RIDES = "rides";
    public static final String STATIONS = "stations";
    public static final String MINUTES = "minutes";
    private static final Map<String, List<String>> UNITS = Map.of(
            PUBLIC_TRANSPORT, List.of(UNLIMITED, RIDES, STATIONS, MINUTES),
            TAXI, List.of(UNLIMITED, RIDES, MINUTES),
            HITCHHIKING, List.of(UNLIMITED, RIDES, MINUTES),
            BUILDING, List.of(UNLIMITED, MINUTES));

    /** The scopes of a limit; {@code visit} exists for buildings only. */
    public static final String GAME = "game";
    public static final String VISIT = "visit";

    /** What happens when a limit is exceeded at a live moment. */
    public static final String AUTOMATIC = "automatic";
    public static final String OPERATOR = "operator";
    /** An entry is created by its {@code member} or by an {@link #OPERATOR}. */
    public static final String MEMBER = "member";

    /** Why something changed: the causes a violation can have (plan 5.5). */
    public static final String CAUSE_ENTER = "enter";
    public static final String CAUSE_STATIONS = "stations";
    public static final String CAUSE_TIME = "time";
    public static final String CAUSE_LEAVE = "leave";
    public static final String CAUSE_CORRECTION = "correction";
    public static final String CAUSE_LATE = "late";
    public static final String CAUSE_OPERATOR = "operator";
    public static final String CAUSE_SETTINGS = "settings";
    /** Limit jokers changed. Never the cause of a violation: only unused jokers can be taken back. */
    public static final String CAUSE_JOKER = "joker";

    /** The refusal codes. */
    public static final String NOT_RUNNING = "notRunning";
    public static final String FUTURE = "future";
    public static final String ORDER = "order";
    public static final String OVERLAP = "overlap";
    public static final String OPEN_ENTRY = "openEntry";
    public static final String INACTIVE = "inactive";
    public static final String CAUGHT = "caught";
    public static final String CHANGED = "changed";
    public static final String NO_LIMIT = "noLimit";
    public static final String LIMIT_IN_USE = "limitInUse";
    public static final String GAME_STOPPED = "gameStopped";
    public static final String DECIDED = "decided";
    public static final String OTHER_MEMBER = "otherMember";

    /** The states of a violation. */
    public static final String WAITING = "waiting";
    public static final String PENALIZED = "penalized";
    public static final String IGNORED = "ignored";
    public static final String WITHDRAWN = "withdrawn";

    public static final int MAX_STATIONS = 999;
    /** A time up to this far ahead counts as now; the clocks of phones differ. */
    public static final int FUTURE_TOLERANCE_SECONDS = 60;
    /**
     * A tap for now that arrives within this time counts from its arrival, a later one from the phone's time of the
     * tap: that time is only as exact as the phone's idea of the server's clock.
     */
    public static final int TAP_SECONDS = 15;
    /** A tap that arrives later than this after its time is {@code late} in its event. */
    public static final int LATE_SECONDS = 60;

    private GameTransport() {
    }

    /** The units a type can be limited in. */
    public static List<String> units(String type) {
        return UNITS.get(type);
    }

    /** "public transport", inside a sentence. */
    public static String label(String type) {
        return PUBLIC_TRANSPORT.equals(type) ? "public transport" : type;
    }

    /** {@link #label} in German: "ÖV". */
    static String germanLabel(String type) {
        return switch (type) {
            case PUBLIC_TRANSPORT -> "ÖV";
            case TAXI -> "Taxi";
            case HITCHHIKING -> "Autostopp";
            default -> "Gebäude";
        };
    }

    /** "Stationen", "Fahrt": a unit in German, as many as {@code count}. */
    static String germanUnit(String unit, long count) {
        return switch (unit) {
            case STATIONS -> count == 1 ? "Station" : "Stationen";
            case RIDES -> count == 1 ? "Fahrt" : "Fahrten";
            default -> count == 1 ? "Minute" : "Minuten";
        };
    }

    /** "3 stations", "1 ride", "15 minutes". */
    static String amount(String unit, long count) {
        return count + " " + (count == 1 ? unit.substring(0, unit.length() - 1) : unit);
    }

    /**
     * "10 of 9 stations", "31 of 30 min", "16 of 15 min per visit": an exceeded amount, given as in a violation.
     * Minutes are rounded up and always above the allowed ones; the noun follows the allowed number.
     */
    static String exceededText(String unit, String scope, long used, long allowed) {
        return exceeded(unit, scope, used, allowed).english();
    }

    /** {@link #exceededText} in both languages: "31 von 30 Minuten". */
    static GameText exceeded(String unit, String scope, long used, long allowed) {
        boolean minutes = MINUTES.equals(unit);
        long limit = minutes ? allowed / 60 : allowed;
        long shown = minutes ? Math.max(Math.ceilDiv(used, 60L), limit + 1) : used;
        return new GameText(shown + " of " + (minutes ? limit + " min" : amount(unit, limit))
                + (VISIT.equals(scope) ? " per visit" : ""), shown + " von " + limit + " " + germanUnit(unit, limit)
                + (VISIT.equals(scope) ? " pro Besuch" : ""));
    }

    // Settings ----------------------------------------------------------------------------------------------

    /**
     * The settings of one type ({@code game_settings.transport}); a null amount means no limit. Amounts are in the
     * unit of the limit, visit amounts in minutes.
     */
    public record Rules(String type, boolean active, String unit, Integer playerAmount, Integer supporterAmount,
                        Integer playerVisitAmount, Integer supporterVisitAmount, String onExceeded,
                        int penaltyIntervalSeconds, double penaltyDurationMinutes, boolean breakProtects) {

        private boolean limited() {
            return active && !UNLIMITED.equals(unit);
        }

        /** The limit per game of a role in the unit; null without one, also while the type is off. */
        public Integer amount(String role) {
            return !limited() ? null : GameMember.PLAYER.equals(role) ? playerAmount : supporterAmount;
        }

        /** The limit per visit of a role in minutes; null without one. */
        public Integer visitAmount(String role) {
            return !limited() ? null : GameMember.PLAYER.equals(role) ? playerVisitAmount : supporterVisitAmount;
        }
    }

    /** The settings of every type; {@code openReminderMinutes} is null while the reminder is off. */
    public record Settings(Map<String, Rules> rules, Integer openReminderMinutes) {

        public Rules rules(String type) {
            return rules.get(type);
        }

        public boolean anyActive() {
            return rules.values().stream().anyMatch(Rules::active);
        }

        /** The types members can record now, in their order. */
        public List<TypeView> types() {
            return TYPES.stream().map(rules::get).filter(Rules::active)
                    .map(item -> new TypeView(item.type(), item.unit(), item.onExceeded())).toList();
        }
    }

    // Stored rows -------------------------------------------------------------------------------------------

    /** When the game ran; {@code stoppedAt} is null while it runs. */
    public record RunPeriod(Instant startedAt, Instant stoppedAt) {

        /** Whether the game ran at {@code time}. */
        public boolean contains(Instant time) {
            return !time.isBefore(startedAt) && (stoppedAt == null || time.isBefore(stoppedAt));
        }
    }

    /**
     * One ride or visit as stored; {@code leftAt} is null while it is open. ID 0 is an entry that is not stored
     * (yet). The three {@code …At} fields at the end note which reminders were sent.
     */
    public record Entry(long id, long memberId, String type, Instant enteredAt, Instant leftAt, Integer stations,
                        String createdBy, String changedBy, Instant changedAt, long revision, Instant endWarnedAt,
                        Instant stationsRemindedAt, Instant openRemindedAt) {

        /** An entry that is not stored. */
        static Entry create(long id, long memberId, String type, Instant enteredAt, Instant leftAt,
                            Integer stations, String createdBy) {
            return new Entry(id, memberId, type, enteredAt, leftAt, stations, createdBy, null, null, 1, null, null,
                    null);
        }

        public boolean open() {
            return leftAt == null;
        }

        /** This entry with other values, as {@link GameTransportRepository#update} stores it. */
        Entry with(String newType, Instant newEnteredAt, Instant newLeftAt, Integer newStations) {
            return new Entry(id, memberId, newType, newEnteredAt, newLeftAt, newStations, createdBy, changedBy,
                    changedAt, revision, endWarnedAt, stationsRemindedAt, openRemindedAt);
        }

        /** Whether two versions of an entry say the same. */
        boolean same(Entry other) {
            return type.equals(other.type) && enteredAt.equals(other.enteredAt)
                    && Objects.equals(leftAt, other.leftAt)
                    && Objects.equals(stations, other.stations);
        }
    }

    // API objects (plan 5.8) --------------------------------------------------------------------------------

    /** An active type. */
    public record TypeView(String type, String unit, String onExceeded) {
    }

    /**
     * An entry with what the counter says about it: {@code timeLimitAt} is when an open entry's time is (or was) up
     * if the game keeps running, {@code overFrom} from when it lies above a limit.
     */
    public record EntryView(long id, long memberId, String type, Instant enteredAt, Instant leftAt, Integer stations,
                            long countedSeconds, Instant timeLimitAt, Instant overFrom, String createdBy,
                            String changedBy, Instant changedAt, long revision) {
    }

    /**
     * What a member used of a type; {@code limit}, {@code jokers}, {@code allowed}, {@code used}, {@code left} and
     * {@code visitLimit} are seconds when the unit is {@code minutes}. {@code over}: the limit per game is exceeded,
     * or the limit per visit by one of the entries.
     */
    public record Total(long memberId, String type, String unit, Long limit, long jokers, Long allowed, long used,
                        Long left, Long visitLimit, boolean over, int rides, int stations, int missingStations,
                        long countedSeconds) {
    }

    /**
     * An exceeded limit and what was decided about it; {@code used} and {@code allowed} are seconds when the unit is
     * {@code minutes}.
     */
    public record Violation(long id, long memberId, String memberName, String type, Long entryId, String scope,
                            String unit, long used, long allowed, String cause, JsonNode changeDetail,
                            String decision, String state, Long liveUploadId, String decidedBy, Instant decidedAt,
                            Instant occurredAt, Instant clearedAt) {

        /** Whether the person is still above the limit, whatever was decided. */
        public boolean uncleared() {
            return clearedAt == null;
        }

        public boolean waiting() {
            return WAITING.equals(state);
        }

        public boolean automatic() {
            return AUTOMATIC.equals(decision);
        }

        /** The person is within the limit again; nobody has to decide any more. */
        Violation cleared(Instant at) {
            return new Violation(id, memberId, memberName, type, entryId, scope, unit, used, allowed, cause,
                    changeDetail, decision, waiting() ? WITHDRAWN : state, liveUploadId, decidedBy, decidedAt,
                    occurredAt, at);
        }

        /** In another state, without a decision of an operator. */
        Violation as(String newState) {
            return new Violation(id, memberId, memberName, type, entryId, scope, unit, used, allowed, cause,
                    changeDetail, decision, newState, liveUploadId, decidedBy, decidedAt, occurredAt, clearedAt);
        }

        Violation decided(String newState, String by, Instant at) {
            return new Violation(id, memberId, memberName, type, entryId, scope, unit, used, allowed, cause,
                    changeDetail, decision, newState, liveUploadId, by, at, occurredAt, clearedAt);
        }

        Violation linked(long uploadId) {
            return new Violation(id, memberId, memberName, type, entryId, scope, unit, used, allowed, cause,
                    changeDetail, decision, state, uploadId, decidedBy, decidedAt, occurredAt, clearedAt);
        }

        /** With another account of what changed. */
        Violation detailed(JsonNode detail) {
            return new Violation(id, memberId, memberName, type, entryId, scope, unit, used, allowed, cause,
                    detail, decision, state, liveUploadId, decidedBy, decidedAt, occurredAt, clearedAt);
        }

        /** With the amounts of now. */
        Violation counted(GameTransportCounter.Level level) {
            return new Violation(id, memberId, memberName, type, entryId, level.scope(), level.unit(),
                    level.apiUsed(), level.apiAllowed(), cause, changeDetail, decision, state, liveUploadId,
                    decidedBy, decidedAt, occurredAt, clearedAt);
        }
    }

    /**
     * A member's limit jokers of a type, in the unit itself (whole minutes). {@code available} can be taken back;
     * {@code grantable} is false while the type has no limit per game for the member.
     */
    public record JokerRow(long memberId, String type, String unit, Integer limit, int granted, Integer allowed,
                           long used, Long left, int available, boolean grantable) {
    }

    // Refusals ----------------------------------------------------------------------------------------------

    /** Why a change was refused; {@code entry} is the entry in the way, or the current one. */
    public record Refusal(String code, String message, @JsonInclude(JsonInclude.Include.NON_NULL) EntryView entry) {

        public Refusal(String code, String message) {
            this(code, message, null);
        }
    }

    /** A refused change: answered with 422 and the reasons. */
    public static final class Refused extends RuntimeException {
        private final transient List<Refusal> errors;

        public Refused(List<Refusal> errors) {
            super(errors.getFirst().message());
            this.errors = List.copyOf(errors);
        }

        public Refused(String code, String message) {
            this(List.of(new Refusal(code, message)));
        }

        public List<Refusal> errors() {
            return errors;
        }
    }

    // Changes -----------------------------------------------------------------------------------------------

    /** A member's count of a type. */
    public record Subject(long memberId, String type) {
    }

    /**
     * One committed or previewed change, for {@link GameTransportService#changed} and
     * {@link GameTransportService#asks}.
     *
     * @param cause one of the {@code CAUSE_…} names; {@link #CAUSE_TIME} never comes from a change, but from the
     * check every second ({@link GameTransportRunner})
     * @param byMember whether the participant made it (otherwise an operator)
     * @param actor who made it, as events and entries name them; null when unknown
     * @param subjects the members and types whose count the change may touch
     * @param before the counts before the change, at the same time as {@code after}
     * @param after the counts after it
     * @param previous the changed or deleted entry as it was; null for a new entry, jokers and settings
     * @param entry the new or changed entry; null for a deleted one, jokers and settings
     * @param endedPrevious the open entry that entering ended at the same moment, as it was; null otherwise
     * @param ended that entry after it ended. {@code Change line} is an entered entry of the same type as this one
     * @param violations the violations of a deleted entry as they were: they no longer name it
     */
    public record Change(String cause, boolean byMember, String actor, Set<Subject> subjects,
                         GameTransportCounter before, GameTransportCounter after, Entry previous, Entry entry,
                         Entry endedPrevious, Entry ended, List<Violation> violations) {

        /** Whether entering ended a ride or visit of the same type. */
        public boolean changedLine() {
            return ended != null && entry != null && ended.type().equals(entry.type());
        }
    }

}
