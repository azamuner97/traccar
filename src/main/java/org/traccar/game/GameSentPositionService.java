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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a player or supporter reads about their own pings: every location of them that other groups received, except
 * speedhunt pings ({@link GameSentPositions}). Hunters, spectators and operators get the same refusal whatever was
 * logged, so hunters do not learn here that their positions were sent to somebody.
 *
 * <p>The answers hold no IDs, numbers or totals: a gap in them would give a hidden ping away.
 */
@Singleton
public class GameSentPositionService {

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 100;
    static final Duration MAX_SPAN = Duration.ofDays(7);
    static final GameText REFUSED = new GameText("Sent pings belong to players and supporters",
            "Du hast keine gesendeten Pings");
    /**
     * Live streams to several groups tick one after the other; the same location sent this close together is one ping.
     */
    private static final Duration SAME_TICK = Duration.ofSeconds(1);

    /** The order in which groups are named. */
    private static final List<String> ROLES = List.of(GameMember.HUNTER, GameMember.PLAYER, GameMember.SUPPORTER);

    /** A location that these audiences received; {@code fake} is true or left out, and does not say whose. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Position(List<String> audiences, String kind, Instant sentAt, Instant fixTime, double latitude,
                           double longitude, Boolean fake) {
    }

    /** The last place of an entry that these audiences received. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Place(List<String> audiences, Instant sentAt, Instant fixTime, double latitude, double longitude,
                        Boolean fake) {
    }

    /**
     * A single ping, or a live ping or penalty with all groups it started for together ({@code live}); that one has
     * no {@code endedAt} while it runs.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Entry(String kind, boolean live, Instant startedAt, Instant endedAt, List<Place> places) {
    }

    /** A page of entries, newest first, and the newest ping of each group whatever the page. */
    public record Sent(long gameSessionId, long memberId, Instant serverTime, List<Position> latest,
                       List<Entry> entries, boolean more) {
    }

    public record Track(List<Position> positions) {
    }

    /** What makes locations one entry. */
    private record Key(String kind, Instant startedAt, long id) {
        static Key of(GameSentPositions.Sent sent) {
            if (!sent.live()) {
                return new Key(sent.kind(), sent.sentAt(), sent.ping());
            }
            // A live ping to several groups is one upload per group; every penalty is an entry of its own.
            return new Key(sent.kind(), sent.liveStartedAt(),
                    GamePingEngine.PENALTY.equals(sent.path()) ? sent.liveUploadId() : 0);
        }
    }

    private record Coordinate(double latitude, double longitude, boolean fake) {
        static Coordinate of(GameSentPositions.Sent sent) {
            return new Coordinate(sent.latitude(), sent.longitude(), sent.fake());
        }
    }

    private static final Comparator<GameSentPositions.Sent> BY_TIME = Comparator
            .comparing(GameSentPositions.Sent::sentAt).thenComparingLong(GameSentPositions.Sent::id);

    private final GameTransactions transactions;

    @Inject
    public GameSentPositionService(GameTransactions transactions) {
        this.transactions = transactions;
    }

    private static GameMember participant(GameTransaction transaction, long userId) throws SQLException {
        return GameMemberRepository.byUser(transaction, userId)
                .filter(member -> GameMember.hasState(member.role()))
                .orElseThrow(() -> GameErrors.forbidden(REFUSED));
    }

    // The history -------------------------------------------------------------------------------------------

    /**
     * The newest ping per group and one page of entries that started before {@code before}. Entries with the same
     * start stay on one page, so a page can hold more than {@code limit}.
     */
    public Sent sent(long userId, String before, Integer limit) throws Exception {
        return transactions.read(transaction -> {
            GameMember member = participant(transaction, userId);
            Instant end = GameTime.parseOptional(before, "before");
            int count = limit == null ? DEFAULT_LIMIT : limit;
            if (count < 1 || count > MAX_LIMIT) {
                throw GameErrors.invalid("limit must be between 1 and " + MAX_LIMIT);
            }

            List<Entry> entries = new ArrayList<>(entries(GameSentPositions.live(transaction, member)));
            entries.removeIf(entry -> end != null && !entry.startedAt().isBefore(end));
            List<Instant> starts = new ArrayList<>(
                    GameSentPositions.singleTimes(transaction, member, end, count + 1));
            entries.forEach(entry -> starts.add(entry.startedAt()));
            starts.sort(Comparator.reverseOrder());
            Instant last = starts.size() > count ? starts.get(count - 1) : null;
            boolean more = last != null && (starts.getLast().isBefore(last)
                    || !GameSentPositions.singleTimes(transaction, member, last, 1).isEmpty());

            entries.removeIf(entry -> last != null && entry.startedAt().isBefore(last));
            entries.addAll(entries(GameSentPositions.singles(transaction, member, last, end)));
            entries.sort(Comparator.comparing(Entry::startedAt).reversed().thenComparing(Entry::kind));
            return new Sent(member.gameSessionId(), member.id(), transaction.now(),
                    latest(GameSentPositions.newest(transaction, member)), entries, more);
        });
    }

    private static List<GameSentPositions.Sent> newestPerRole(Collection<GameSentPositions.Sent> rows) {
        Map<String, GameSentPositions.Sent> newest = new LinkedHashMap<>();
        for (String role : ROLES) {
            rows.stream().filter(row -> role.equals(row.role())).max(BY_TIME)
                    .ifPresent(row -> newest.put(role, row));
        }
        return List.copyOf(newest.values());
    }

    private static List<List<GameSentPositions.Sent>> grouped(Collection<GameSentPositions.Sent> rows,
            java.util.function.Function<GameSentPositions.Sent, Object> key) {
        Map<Object, List<GameSentPositions.Sent>> result = new LinkedHashMap<>();
        rows.forEach(row -> result.computeIfAbsent(key.apply(row), value -> new ArrayList<>()).add(row));
        return List.copyOf(result.values());
    }

    private static List<String> audiences(List<GameSentPositions.Sent> rows) {
        return ROLES.stream().filter(role -> rows.stream().anyMatch(row -> role.equals(row.role())))
                .map(GameSentPositionService::audience).toList();
    }

    private static String audience(String role) {
        return switch (role) {
            case GameMember.HUNTER -> TimetableInstruction.HUNTERS;
            case GameMember.PLAYER -> TimetableInstruction.PLAYERS;
            default -> TimetableInstruction.SUPPORTERS;
        };
    }

    private static Boolean fake(GameSentPositions.Sent row) {
        return row.fake() ? Boolean.TRUE : null;
    }

    private static List<Position> latest(List<GameSentPositions.Sent> rows) {
        record Shown(Key key, Coordinate coordinate) {
        }
        return grouped(newestPerRole(rows), row -> new Shown(Key.of(row), Coordinate.of(row))).stream()
                .map(group -> position(audiences(group), group.stream().max(BY_TIME).orElseThrow())).toList();
    }

    private static Position position(List<String> audiences, GameSentPositions.Sent row) {
        return new Position(audiences, row.kind(), row.sentAt(), row.located(), row.latitude(), row.longitude(),
                fake(row));
    }

    private static List<Entry> entries(List<GameSentPositions.Sent> rows) {
        List<Entry> result = new ArrayList<>();
        for (List<GameSentPositions.Sent> entry : grouped(rows, Key::of)) {
            List<Place> places = new ArrayList<>();
            for (List<GameSentPositions.Sent> place : grouped(newestPerRole(entry), Coordinate::of)) {
                GameSentPositions.Sent row = place.stream().max(BY_TIME).orElseThrow();
                places.add(new Place(audiences(place), row.sentAt(), row.located(), row.latitude(), row.longitude(),
                        fake(row)));
            }
            GameSentPositions.Sent first = entry.getFirst();
            boolean ended = first.live() && entry.stream().map(GameSentPositions.Sent::liveEndedAt)
                    .noneMatch(Objects::isNull);
            result.add(new Entry(first.kind(), first.live(), Key.of(first).startedAt(), ended ? entry.stream()
                    .map(GameSentPositions.Sent::liveEndedAt).max(Comparator.naturalOrder()).orElseThrow() : null,
                    places));
        }
        return result;
    }

    // The track ---------------------------------------------------------------------------------------------

    /** Every location sent between two times (both included), in the order of sending. */
    public Track positions(long userId, String from, String to) throws Exception {
        return transactions.read(transaction -> {
            GameMember member = participant(transaction, userId);
            Instant start = GameTime.parse(from, "from");
            Instant end = GameTime.parse(to, "to");
            if (end.isBefore(start) || Duration.between(start, end).compareTo(MAX_SPAN) > 0) {
                throw GameErrors.invalid("from must be before to, by at most " + MAX_SPAN.toDays() + " days");
            }
            return new Track(track(GameSentPositions.between(transaction, member, start, end)));
        });
    }

    private static List<Position> track(List<GameSentPositions.Sent> rows) {
        record Shown(Key key, Coordinate coordinate, Instant located) {
        }
        Map<Shown, List<GameSentPositions.Sent>> open = new LinkedHashMap<>();
        List<List<GameSentPositions.Sent>> points = new ArrayList<>();
        for (GameSentPositions.Sent row : rows) {
            Shown shown = new Shown(Key.of(row), Coordinate.of(row), row.located());
            List<GameSentPositions.Sent> point = open.get(shown);
            if (point == null || point.stream().anyMatch(other -> other.role().equals(row.role()))
                    || row.sentAt().isAfter(point.getFirst().sentAt().plus(SAME_TICK))) {
                point = new ArrayList<>();
                open.put(shown, point);
                points.add(point);
            }
            point.add(row);
        }
        return points.stream().map(point -> position(audiences(point), point.getFirst())).toList();
    }

}
