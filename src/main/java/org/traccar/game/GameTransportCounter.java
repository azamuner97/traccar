/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The only calculation of transport and buildings (plan 5.4): what members used, what they may use, and from when they
 * are above a limit, from entries, run periods, settings, jokers and one moment. It has no access to the database and
 * never changes; {@link #with}, {@link #without}, {@link #withJokers}, {@link #withSettings} and {@link #at} answer
 * what would be if.
 *
 * <p>Amounts are exact here: milliseconds for {@code minutes}, else the count. The API's seconds are rounded down,
 * and up above the limit, so an exceeded amount in seconds is never below the allowed one.
 *
 * <ul>
 * <li>An entry counts the time in which the game ran.</li>
 * <li>Rides and stations are exceeded above the allowed amount; minutes too, and while the person is inside already
 * when the time is up.</li>
 * <li>Jokers extend the limit per game, never the limit per visit.</li>
 * </ul>
 */
public final class GameTransportCounter {

    private static final long MINUTE = 60_000;
    private static final long SECOND = 1000;

    /** A player or supporter with the limit jokers they were granted, by type and in the unit of the limit. */
    public record Person(long memberId, String role, Map<String, Integer> jokers) {
    }

    /**
     * What was used against one limit; {@code entryId} names the visit of a limit per visit. {@code allowed} is null
     * without a limit.
     */
    public record Level(String scope, Long entryId, String unit, long used, Long allowed, boolean exceeded) {

        /** {@link #used} as the API and violations show it: in seconds for {@code minutes}. */
        public long apiUsed() {
            return api(unit, used, exceeded);
        }

        /** {@link #allowed} as the API and violations show it: in seconds for {@code minutes}. */
        public Long apiAllowed() {
            return allowed == null ? null : (Long) api(unit, allowed, false);
        }
    }

    /** What an entry adds: {@code visit} is null without a limit per visit. */
    public record EntryUsage(GameTransport.Entry entry, long countedMillis, Level visit, Instant overFrom,
                             Instant timeLimitAt) {

        public boolean over() {
            return overFrom != null;
        }

        public GameTransport.EntryView view() {
            return new GameTransport.EntryView(entry.id(), entry.memberId(), entry.type(), entry.enteredAt(),
                    entry.leftAt(), entry.stations(), api(GameTransport.MINUTES, countedMillis,
                            visit != null && visit.exceeded()), timeLimitAt, overFrom, entry.createdBy(),
                    entry.changedBy(), entry.changedAt(), entry.revision());
        }
    }

    /** What a member used of a type, with their entries of it in the order they were entered. */
    public record Usage(long memberId, String type, String unit, Long limit, int granted, Level game, Long visitLimit,
                        List<EntryUsage> entries, int stations, int missingStations, long countedMillis) {

        /** Every exceeded limit: per game first, then of each visit in order. */
        public List<Level> exceeded() {
            List<Level> result = new ArrayList<>();
            if (game.exceeded()) {
                result.add(game);
            }
            for (EntryUsage entry : entries) {
                if (entry.visit() != null && entry.visit().exceeded()) {
                    result.add(entry.visit());
                }
            }
            return result;
        }

        public boolean over() {
            return !exceeded().isEmpty();
        }

        public EntryUsage entry(long entryId) {
            return entries.stream().filter(item -> item.entry().id() == entryId).findFirst().orElse(null);
        }

        /** Jokers that can be taken back without exceeding the limit per game; whole ones, in the unit. */
        public int available() {
            if (game.allowed() == null) {
                return granted;
            }
            long left = game.allowed() - game.used();
            boolean inside = GameTransport.MINUTES.equals(unit) && !entries.isEmpty()
                    && entries.getLast().entry().open();
            // Someone inside must keep some time: at the allowed amount, their time is up.
            long whole = Math.floorDiv(left - (inside ? 1 : 0), factor(unit));
            return (int) Math.max(0, Math.min(granted, whole));
        }

        public GameTransport.Total total() {
            Long allowed = game.apiAllowed();
            long used = game.apiUsed();
            return new GameTransport.Total(memberId, type, unit, limit == null ? null : (Long) api(unit, limit, false),
                    api(unit, granted * factor(unit), false), allowed, used,
                    allowed == null ? null : (Long) Math.max(0, allowed - used),
                    visitLimit == null ? null : (Long) api(unit, visitLimit, false), over(), entries.size(), stations,
                    missingStations, api(GameTransport.MINUTES, countedMillis, false));
        }

        /** The joker row: whole minutes, rounded as in an amount's text ("31 of 30 min" as soon as it is over). */
        public GameTransport.JokerRow jokers() {
            long factor = factor(unit);
            Integer allowed = game.allowed() == null ? null : (Integer) (int) (game.allowed() / factor);
            long used = game.exceeded() ? Math.max(Math.ceilDiv(game.used(), factor), allowed + 1)
                    : game.used() / factor;
            return new GameTransport.JokerRow(memberId, type, unit,
                    limit == null ? null : (Integer) (int) (limit / factor), granted, allowed, used,
                    allowed == null ? null : (Long) Math.max(0, allowed - used), available(), limit != null);
        }
    }

    private final GameTransport.Settings settings;
    private final List<GameTransport.RunPeriod> periods;
    private final Map<Long, Person> people;
    private final List<GameTransport.Entry> entries;
    private final Instant now;

    public GameTransportCounter(GameTransport.Settings settings, List<GameTransport.RunPeriod> periods,
                                Collection<Person> people, Collection<GameTransport.Entry> entries, Instant now) {
        this.settings = settings;
        this.periods = periods.stream().sorted(Comparator.comparing(GameTransport.RunPeriod::startedAt)).toList();
        this.people = new TreeMap<>();
        people.forEach(person -> this.people.put(person.memberId(), person));
        this.entries = entries.stream().sorted(Comparator.comparing(GameTransport.Entry::enteredAt)
                .thenComparing(GameTransport.Entry::id)).toList();
        this.now = now;
    }

    // What would be if --------------------------------------------------------------------------------------

    /** With this entry added, or replaced when it has the ID of one. */
    public GameTransportCounter with(GameTransport.Entry entry) {
        List<GameTransport.Entry> changed = new ArrayList<>(entries);
        changed.removeIf(item -> item.id() == entry.id());
        changed.add(entry);
        return new GameTransportCounter(settings, periods, people.values(), changed, now);
    }

    public GameTransportCounter without(long entryId) {
        return new GameTransportCounter(settings, periods, people.values(),
                entries.stream().filter(item -> item.id() != entryId).toList(), now);
    }

    /** With {@code granted} jokers of a type in all. */
    public GameTransportCounter withJokers(long memberId, String type, int granted) {
        Map<Long, Person> changed = new HashMap<>(people);
        Person person = person(memberId);
        Map<String, Integer> jokers = new HashMap<>(person.jokers());
        jokers.put(type, granted);
        changed.put(memberId, new Person(memberId, person.role(), jokers));
        return new GameTransportCounter(settings, periods, changed.values(), entries, now);
    }

    public GameTransportCounter withSettings(GameTransport.Settings changed) {
        return new GameTransportCounter(changed, periods, people.values(), entries, now);
    }

    /** At another moment, with the same entries and run periods. */
    public GameTransportCounter at(Instant moment) {
        return new GameTransportCounter(settings, periods, people.values(), entries, moment);
    }

    // Facts -------------------------------------------------------------------------------------------------

    public Instant now() {
        return now;
    }

    public GameTransport.Settings settings() {
        return settings;
    }

    /** Whether the game ran at {@code time}. */
    public boolean ran(Instant time) {
        return periods.stream().anyMatch(period -> period.contains(time));
    }

    public List<GameTransport.RunPeriod> periods() {
        return periods;
    }

    /** The members it knows, by ID. */
    public Collection<Person> people() {
        return List.copyOf(people.values());
    }

    private Person person(long memberId) {
        Person person = people.get(memberId);
        if (person == null) {
            throw new IllegalArgumentException("Member " + memberId + " is not counted");
        }
        return person;
    }

    /** Every entry, in the order they were entered. */
    public List<GameTransport.Entry> entries() {
        return entries;
    }

    public List<GameTransport.Entry> entries(long memberId) {
        return entries.stream().filter(item -> item.memberId() == memberId).toList();
    }

    // Counting ----------------------------------------------------------------------------------------------

    private static long factor(String unit) {
        return GameTransport.MINUTES.equals(unit) ? MINUTE : 1;
    }

    private static long api(String unit, long amount, boolean exceeded) {
        return !GameTransport.MINUTES.equals(unit) ? amount
                : exceeded ? Math.ceilDiv(amount, SECOND) : amount / SECOND;
    }

    private static Instant max(Instant first, Instant second) {
        return first.isAfter(second) ? first : second;
    }

    private static Instant min(Instant first, Instant second) {
        return first == null || second != null && second.isBefore(first) ? second : first;
    }

    /** The part of a run period that counts for an entry: its start and its length, 0 without overlap. */
    private long overlap(GameTransport.RunPeriod period, GameTransport.Entry entry) {
        Instant from = max(period.startedAt(), entry.enteredAt());
        Instant to = min(period.stoppedAt() == null ? now : period.stoppedAt(),
                entry.leftAt() == null ? now : entry.leftAt());
        return Math.max(0, Duration.between(from, to).toMillis());
    }

    /** The counted time of an entry in milliseconds. */
    public long countedMillis(GameTransport.Entry entry) {
        return periods.stream().mapToLong(period -> overlap(period, entry)).sum();
    }

    /** When an entry's counted time reaches {@code millis}; for one that has not yet, if the game keeps running. */
    private Instant reaches(GameTransport.Entry entry, long millis) {
        if (millis <= 0) {
            return entry.enteredAt();
        }
        long rest = millis;
        for (GameTransport.RunPeriod period : periods) {
            long counted = overlap(period, entry);
            if (counted >= rest) {
                return max(period.startedAt(), entry.enteredAt()).plusMillis(rest);
            }
            rest -= counted;
        }
        return now.plusMillis(rest);
    }

    private static boolean above(long used, Long allowed, boolean inside) {
        return allowed != null && (inside ? used >= allowed : used > allowed);
    }

    /** What a member used of a type. */
    public Usage usage(long memberId, String type) {
        Person person = person(memberId);
        GameTransport.Rules rules = settings.rules(type);
        String unit = rules.unit();
        boolean minutes = GameTransport.MINUTES.equals(unit);
        Integer amount = rules.amount(person.role());
        Integer visitAmount = rules.visitAmount(person.role());
        int granted = person.jokers().getOrDefault(type, 0);
        Long limit = amount == null ? null : (Long) (amount * factor(unit));
        Long allowed = limit == null ? null : (Long) (limit + granted * factor(unit));
        Long visitLimit = visitAmount == null ? null : (Long) (visitAmount * MINUTE);

        long used = 0;
        long total = 0;
        int stations = 0;
        int missing = 0;
        boolean inside = false;
        List<EntryUsage> result = new ArrayList<>();
        for (GameTransport.Entry entry : entries) {
            if (entry.memberId() != memberId || !entry.type().equals(type)) {
                continue;
            }
            long counted = countedMillis(entry);
            long before = used;
            used += minutes ? counted : !GameTransport.STATIONS.equals(unit) ? 1
                    : entry.stations() == null ? 0 : entry.stations();
            total += counted;
            stations += entry.stations() == null ? 0 : entry.stations();
            missing += GameTransport.PUBLIC_TRANSPORT.equals(type) && entry.stations() == null ? 1 : 0;
            inside = minutes && entry.open();

            Instant overFrom = null;
            Instant timeLimitAt = null;
            if (above(used, allowed, inside)) {
                overFrom = minutes ? reaches(entry, allowed - before) : entry.enteredAt();
            }
            if (inside && allowed != null) {
                timeLimitAt = reaches(entry, allowed - before);
            }
            Level visit = null;
            if (visitLimit != null) {
                visit = new Level(GameTransport.VISIT, entry.id(), unit, counted, visitLimit,
                        above(counted, visitLimit, inside));
                if (visit.exceeded()) {
                    overFrom = min(overFrom, reaches(entry, visitLimit));
                }
                if (inside) {
                    timeLimitAt = min(timeLimitAt, reaches(entry, visitLimit));
                }
            }
            result.add(new EntryUsage(entry, counted, visit, overFrom, timeLimitAt));
        }
        Level game = new Level(GameTransport.GAME, null, unit, used, allowed, above(used, allowed, inside));
        return new Usage(memberId, type, unit, limit, granted, game, visitLimit, List.copyOf(result), stations,
                missing, total);
    }

    /** A member's active types, and the types they have entries of. */
    private List<Usage> usages(long memberId) {
        List<Usage> result = new ArrayList<>();
        for (String type : GameTransport.TYPES) {
            Usage usage = usage(memberId, type);
            if (settings.rules(type).active() || !usage.entries().isEmpty()) {
                result.add(usage);
            }
        }
        return result;
    }

    // API objects -------------------------------------------------------------------------------------------

    /** A member's totals: of the active types, and of those they have entries of. */
    public List<GameTransport.Total> totals(long memberId) {
        return usages(memberId).stream().map(Usage::total).toList();
    }

    public List<GameTransport.Total> totals() {
        return people.keySet().stream().flatMap(memberId -> totals(memberId).stream()).toList();
    }

    /** An entry it counts, for the API; null when it knows none with this ID. */
    public GameTransport.EntryView view(long entryId) {
        return entries.stream().filter(item -> item.id() == entryId).findFirst()
                .map(item -> usage(item.memberId(), item.type()).entry(entryId).view()).orElse(null);
    }

    private static final Comparator<GameTransport.EntryView> ORDER = Comparator
            .comparing(GameTransport.EntryView::enteredAt).thenComparing(GameTransport.EntryView::id);

    /** A member's entries, in the order they were entered. */
    public List<GameTransport.EntryView> views(long memberId) {
        return usages(memberId).stream().flatMap(usage -> usage.entries().stream()).map(EntryUsage::view)
                .sorted(ORDER).toList();
    }

    public List<GameTransport.EntryView> views() {
        return people.keySet().stream().flatMap(memberId -> views(memberId).stream()).sorted(ORDER).toList();
    }

}
