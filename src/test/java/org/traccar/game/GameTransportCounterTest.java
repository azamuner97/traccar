package org.traccar.game;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The rules of {@link GameTransportCounter} without a database. Times are minutes after the game's start. */
public class GameTransportCounterTest {

    private static final Instant START = Instant.parse("2026-01-15T12:00:00Z");
    private static final long ANNA = 7;
    private static final long CARL = 9;
    private static final String PT = GameTransport.PUBLIC_TRANSPORT;
    private static final String BUILDING = GameTransport.BUILDING;

    private static Instant at(double minutes) {
        return START.plusMillis(Math.round(minutes * 60_000));
    }

    private static GameTransport.Settings settings(String json) {
        try {
            return GameSettings.of(new ObjectMapper().readTree("{\"game_settings\": {\"transport\": " + json + "}}"))
                    .transport();
        } catch (Exception error) {
            throw new IllegalArgumentException(error);
        }
    }

    private static GameTransport.Settings limit(String type, String unit, String amounts) {
        return settings("{\"" + type + "\": {\"active\": true, \"limit\": \"" + unit + "\"" + amounts + "}}");
    }

    private static GameTransport.Entry entry(long id, String type, double entered, Double left, Integer stations) {
        return GameTransport.Entry.create(id, ANNA, type, at(entered), left == null ? null : at(left), stations,
                GameTransport.MEMBER);
    }

    private static GameTransport.RunPeriod ran(double from, Double to) {
        return new GameTransport.RunPeriod(at(from), to == null ? null : at(to));
    }

    private static GameTransportCounter counter(GameTransport.Settings settings, List<GameTransport.RunPeriod> periods,
                                                Map<String, Integer> jokers, double now,
                                                GameTransport.Entry... entries) {
        return new GameTransportCounter(settings, periods, List.of(
                new GameTransportCounter.Person(ANNA, "player", jokers),
                new GameTransportCounter.Person(CARL, "supporter", Map.of())), List.of(entries), at(now));
    }

    private static GameTransportCounter counter(GameTransport.Settings settings, double now,
                                                GameTransport.Entry... entries) {
        return counter(settings, List.of(ran(0, null)), Map.of(), now, entries);
    }

    private static final double MS = 1.0 / 60_000;

    // Settings ----------------------------------------------------------------------------------------------

    @Test
    void settingsHaveTheirDefaults() {
        GameTransport.Settings defaults = settings("{}");
        assertFalse(defaults.anyActive());
        assertEquals(List.of(), defaults.types());
        assertEquals(30, defaults.openReminderMinutes());
        assertEquals(GameTransport.TYPES, List.copyOf(defaults.rules().keySet()));
        for (String type : GameTransport.TYPES) {
            assertEquals(new GameTransport.Rules(type, false, "unlimited", null, null, null, null, "operator", 10, 10,
                    false), defaults.rules(type));
        }
        assertNull(settings("{\"open_reminder_minutes\": \"\"}").openReminderMinutes());
        assertNull(settings("{\"open_reminder_minutes\": null}").openReminderMinutes());
        assertEquals(5, settings("{\"open_reminder_minutes\": 5}").openReminderMinutes());
        assertEquals(new GameTransport.Rules(BUILDING, true, "minutes", 30, null, 0, 15, "automatic", 20, 2.5, true),
                settings("{\"building\": {\"active\": true, \"limit\": \"minutes\", \"player_amount\": 30,"
                        + " \"supporter_amount\": \"\", \"player_visit_amount\": 0, \"supporter_visit_amount\": 15,"
                        + " \"on_exceeded\": \"automatic\", \"penalty_interval_seconds\": 20,"
                        + " \"penalty_duration_minutes\": 2.5, \"break_protects\": true}}").rules(BUILDING));
    }

    @Test
    void amountsBelongToTheRoleAndNeedAnActiveLimit() {
        GameTransport.Rules rules = limit("taxi", "rides", ", \"player_amount\": 2, \"supporter_amount\": 4")
                .rules("taxi");
        assertEquals(2, rules.amount("player"));
        assertEquals(4, rules.amount("supporter"));
        assertNull(limit("taxi", "unlimited", ", \"player_amount\": 2").rules("taxi").amount("player"));
        assertNull(settings("{\"taxi\": {\"limit\": \"rides\", \"player_amount\": 2}}").rules("taxi")
                .amount("player"));
    }

    // Counted time ------------------------------------------------------------------------------------------

    @Test
    void onlyTheTimeInWhichTheGameRanCounts() {
        // 10 to 40, but the game stood still from 20 to 30, and ran a moment before.
        List<GameTransport.RunPeriod> periods = List.of(ran(30, null), ran(0, 20.0));
        GameTransportCounter counter = counter(limit("taxi", "minutes", ", \"player_amount\": 30"), periods, Map.of(),
                60, entry(1, "taxi", 10, 40.0, null), entry(2, "taxi", 50, null, null));
        assertEquals(20 * 60_000, counter.countedMillis(counter.entries().getFirst()));
        GameTransportCounter.Usage usage = counter.usage(ANNA, "taxi");
        assertEquals(30 * 60_000, usage.countedMillis());
        assertEquals(20 * 60, usage.entry(1).view().countedSeconds());
        assertEquals(10 * 60, usage.entry(2).view().countedSeconds());
        assertTrue(counter.ran(at(0)));
        assertFalse(counter.ran(at(20)));
        assertTrue(counter.ran(at(30)));
        assertFalse(counter.ran(at(-1)));
    }

    @Test
    void aStoppedGameHoldsTheTimeOfAnOpenEntry() {
        List<GameTransport.RunPeriod> periods = List.of(ran(0, 20.0));
        GameTransportCounter counter = counter(limit("taxi", "minutes", ", \"player_amount\": 30"), periods, Map.of(),
                90, entry(1, "taxi", 5, null, null));
        GameTransportCounter.EntryUsage open = counter.usage(ANNA, "taxi").entry(1);
        assertEquals(15 * 60_000, open.countedMillis());
        assertFalse(open.over());
        // 15 of 30 minutes are left, as if the game went on now.
        assertEquals(at(105), open.timeLimitAt());
        // Reaching the limit over two periods.
        GameTransportCounter resumed = counter(limit("taxi", "minutes", ", \"player_amount\": 30"),
                List.of(ran(0, 20.0), ran(90, null)), Map.of(), 110, entry(1, "taxi", 5, null, null));
        assertEquals(at(105), resumed.usage(ANNA, "taxi").entry(1).overFrom());
        assertEquals(at(105), resumed.usage(ANNA, "taxi").entry(1).timeLimitAt());
    }

    // Limits per game ---------------------------------------------------------------------------------------

    @Test
    void ridesAreExceededAboveTheAllowedNumber() {
        GameTransport.Settings two = limit("taxi", "rides", ", \"player_amount\": 2");
        GameTransportCounter counter = counter(two, 60, entry(1, "taxi", 1, 2.0, null), entry(2, "taxi", 3, 4.0, null));
        GameTransport.Total total = counter.usage(ANNA, "taxi").total();
        assertEquals(new GameTransport.Total(ANNA, "taxi", "rides", 2L, 0, 2L, 2, 0L, null, false, 2, 0, 0, 120),
                total);
        GameTransportCounter third = counter.with(entry(0, "taxi", 5, null, null));
        GameTransportCounter.Usage usage = third.usage(ANNA, "taxi");
        assertTrue(usage.over());
        assertEquals(List.of(new GameTransportCounter.Level("game", null, "rides", 3, 2L, true)), usage.exceeded());
        assertNull(usage.entry(1).overFrom());
        assertNull(usage.entry(2).overFrom());
        assertEquals(at(5), usage.entry(0).overFrom());
        assertNull(usage.entry(0).timeLimitAt());
        assertEquals(0L, usage.total().left());
        // The counter itself did not change, and removing the first ride moves the overrun away.
        assertFalse(counter.usage(ANNA, "taxi").over());
        assertFalse(third.without(1).usage(ANNA, "taxi").over());
        assertNull(third.without(1).usage(ANNA, "taxi").entry(0).overFrom());
    }

    @Test
    void stationsAreSummedAndMissingOnesCountNothing() {
        GameTransportCounter counter = counter(limit(PT, "stations", ", \"player_amount\": 5"), 60,
                entry(1, PT, 1, 2.0, 3), entry(2, PT, 3, 4.0, null), entry(3, PT, 5, null, 2));
        assertEquals(new GameTransport.Total(ANNA, PT, "stations", 5L, 0, 5L, 5, 0L, null, false, 3, 5, 1,
                60 + 60 + 55 * 60), counter.usage(ANNA, PT).total());
        GameTransportCounter more = counter.with(entry(2, PT, 3, 4.0, 1));
        assertEquals(6, more.usage(ANNA, PT).game().used());
        assertTrue(more.usage(ANNA, PT).over());
        assertEquals(at(5), more.usage(ANNA, PT).entry(3).overFrom());
        assertNull(more.usage(ANNA, PT).entry(2).overFrom());
        assertEquals(0, more.usage(ANNA, PT).total().missingStations());
    }

    @Test
    void anOpenEntryIsOverWhenTheTimeIsUpAndAFinishedOneOnlyAboveIt() {
        GameTransport.Settings ten = limit("taxi", "minutes", ", \"player_amount\": 10");
        GameTransport.Entry open = entry(1, "taxi", 5, null, null);
        assertFalse(counter(ten, 15 - MS, open).usage(ANNA, "taxi").over());
        GameTransportCounter.Usage exact = counter(ten, 15, open).usage(ANNA, "taxi");
        assertTrue(exact.over());
        assertEquals(at(15), exact.entry(1).overFrom());
        assertEquals(at(15), exact.entry(1).timeLimitAt());
        assertEquals(600, exact.total().used());

        GameTransportCounter.Usage finished = counter(ten, 60, entry(1, "taxi", 5, 15.0, null)).usage(ANNA, "taxi");
        assertFalse(finished.over());
        assertNull(finished.entry(1).overFrom());
        assertNull(finished.entry(1).timeLimitAt());
        // One millisecond above: shown as a whole second more, never as "600 of 600, over".
        GameTransportCounter.Usage above = counter(ten, 60, entry(1, "taxi", 5, 15 + MS, null)).usage(ANNA, "taxi");
        assertTrue(above.over());
        assertEquals(601, above.total().used());
        assertEquals(601, above.exceeded().getFirst().apiUsed());
        assertEquals(600, above.exceeded().getFirst().apiAllowed());
        assertEquals(at(15), above.entry(1).overFrom());
        assertNull(above.entry(1).timeLimitAt());
    }

    @Test
    void laterEntriesUseWhatEarlierOnesLeft() {
        GameTransport.Settings ten = limit("taxi", "minutes", ", \"player_amount\": 10");
        GameTransportCounter.Usage usage = counter(ten, 21, entry(1, "taxi", 1, 8.0, null),
                entry(2, "taxi", 20, null, null)).usage(ANNA, "taxi");
        assertFalse(usage.over());
        assertEquals(at(23), usage.entry(2).timeLimitAt());
        assertEquals(120, usage.total().left());
        // Nothing left: the next one is over from its start.
        GameTransportCounter.Usage none = counter(ten, 21, entry(1, "taxi", 1, 11.0, null),
                entry(2, "taxi", 20, null, null)).usage(ANNA, "taxi");
        assertEquals(at(20), none.entry(2).overFrom());
        assertEquals(at(20), none.entry(2).timeLimitAt());
    }

    @Test
    void aLimitOfZeroAllowsNothingAndABlankOneEverything() {
        for (String unit : List.of("rides", "minutes")) {
            GameTransportCounter.Usage usage = counter(limit("taxi", unit, ", \"player_amount\": 0"), 5,
                    entry(1, "taxi", 5, null, null)).usage(ANNA, "taxi");
            assertTrue(usage.over(), unit);
            assertEquals(at(5), usage.entry(1).overFrom());
            assertEquals(0L, usage.total().allowed());
        }
        GameTransportCounter blank = counter(limit("taxi", "minutes", ", \"player_amount\": 10"), 500,
                GameTransport.Entry.create(1, CARL, "taxi", at(1), null, null, "member"));
        assertEquals(new GameTransport.Total(CARL, "taxi", "minutes", null, 0, null, 499 * 60, null, null, false, 1,
                0, 0, 499 * 60), blank.usage(CARL, "taxi").total());
        assertNull(blank.usage(CARL, "taxi").entry(1).timeLimitAt());
    }

    @Test
    void anUnlimitedOrInactiveTypeIsCountedWithoutALimit() {
        GameTransportCounter unlimited = counter(limit(PT, "unlimited", ", \"player_amount\": 1"), 60,
                entry(1, PT, 1, 2.0, 4), entry(2, PT, 3, 4.0, null));
        assertEquals(new GameTransport.Total(ANNA, PT, "unlimited", null, 0, null, 2, null, null, false, 2, 4, 1, 120),
                unlimited.usage(ANNA, PT).total());
        GameTransportCounter off = unlimited.withSettings(settings("{\"publicTransport\": {\"limit\": \"rides\","
                + " \"player_amount\": 1}}"));
        assertEquals(new GameTransport.Total(ANNA, PT, "rides", null, 0, null, 2, null, null, false, 2, 4, 1, 120),
                off.usage(ANNA, PT).total());
    }

    // Jokers ------------------------------------------------------------------------------------------------

    @Test
    void jokersExtendTheLimitPerGame() {
        GameTransport.Settings ten = limit(BUILDING, "minutes", ", \"player_amount\": 10, \"player_visit_amount\": 8");
        GameTransportCounter counter = counter(ten, List.of(ran(0, null)), Map.of(BUILDING, 5), 20,
                entry(1, BUILDING, 1, 7.0, null), entry(2, BUILDING, 12, null, null));
        GameTransportCounter.Usage usage = counter.usage(ANNA, BUILDING);
        GameTransport.Total total = usage.total();
        assertEquals(600L, total.limit());
        assertEquals(300, total.jokers());
        assertEquals(900L, total.allowed());
        assertEquals(480L, total.visitLimit());
        // 14 of 15 minutes, but the visit reached its 8, which no joker extends.
        assertTrue(total.over());
        assertFalse(usage.game().exceeded());
        assertEquals(List.of(new GameTransportCounter.Level("visit", 2L, "minutes", 480_000, 480_000L, true)),
                usage.exceeded());
        assertEquals(at(20), usage.entry(2).overFrom());
        assertTrue(counter.withJokers(ANNA, BUILDING, 0).usage(ANNA, BUILDING).game().exceeded());
    }

    @Test
    void jokersThatAreNotUsedUpCanBeTakenBack() {
        GameTransport.Settings two = limit("taxi", "rides", ", \"player_amount\": 2");
        Map<String, Integer> three = Map.of("taxi", 3);
        GameTransport.Entry[] rides = new GameTransport.Entry[6];
        int[] available = {3, 3, 3, 2, 1, 0, 0};
        for (int i = 0; i <= 6; i++) {
            GameTransport.Entry[] some = java.util.Arrays.copyOf(rides, i);
            for (int j = 0; j < i; j++) {
                some[j] = entry(j + 1, "taxi", 2 * j + 1, 2.0 * j + 2, null);
            }
            assertEquals(available[i], counter(two, List.of(ran(0, null)), three, 60, some).usage(ANNA, "taxi")
                    .available(), i + " rides");
        }
        GameTransport.JokerRow row = counter(two, List.of(ran(0, null)), three, 60, entry(1, "taxi", 1, 2.0, null))
                .usage(ANNA, "taxi").jokers();
        assertEquals(new GameTransport.JokerRow(ANNA, "taxi", "rides", 2, 3, 5, 1, 4L, 3, true), row);

        // Minutes: only whole ones, and someone inside keeps some time.
        GameTransport.Settings ten = limit("taxi", "minutes", ", \"player_amount\": 10");
        Map<String, Integer> five = Map.of("taxi", 5);
        List<GameTransport.RunPeriod> run = List.of(ran(0, null));
        assertEquals(3, counter(ten, run, five, 60, entry(1, "taxi", 1, 13.0, null)).usage(ANNA, "taxi").available());
        assertEquals(2, counter(ten, run, five, 60, entry(1, "taxi", 1, 13.0 + MS, null)).usage(ANNA, "taxi")
                .available());
        GameTransportCounter inside = counter(ten, run, five, 13, entry(1, "taxi", 1, null, null));
        assertEquals(2, inside.usage(ANNA, "taxi").available());
        assertFalse(inside.withJokers(ANNA, "taxi", 3).usage(ANNA, "taxi").over());
        assertTrue(inside.withJokers(ANNA, "taxi", 2).usage(ANNA, "taxi").over());
        assertEquals(new GameTransport.JokerRow(ANNA, "taxi", "minutes", 10, 5, 15, 12, 3L, 2, true),
                inside.usage(ANNA, "taxi").jokers());
        // Above the limit nothing can be taken back, and the used amount reads above the allowed one.
        assertEquals(new GameTransport.JokerRow(ANNA, "taxi", "minutes", 10, 5, 15, 16, 0L, 0, true),
                inside.at(at(16)).usage(ANNA, "taxi").jokers());
        // Without a limit they have no effect, so all of them can go.
        assertEquals(new GameTransport.JokerRow(ANNA, "taxi", "minutes", null, 5, null, 12, null, 5, false),
                inside.withSettings(limit("taxi", "minutes", "")).usage(ANNA, "taxi").jokers());
    }

    // Limits per visit --------------------------------------------------------------------------------------

    @Test
    void theLimitPerVisitAppliesToEachVisitAlone() {
        GameTransport.Settings settings = limit(BUILDING, "minutes", ", \"player_visit_amount\": 5");
        GameTransportCounter counter = counter(settings, 30, entry(1, BUILDING, 1, 6.0, null),
                entry(2, BUILDING, 7, 13.0, null), entry(3, BUILDING, 27, null, null));
        GameTransportCounter.Usage usage = counter.usage(ANNA, BUILDING);
        assertNull(usage.entry(1).overFrom());
        assertEquals(at(12), usage.entry(2).overFrom());
        assertNull(usage.entry(3).overFrom());
        assertEquals(at(32), usage.entry(3).timeLimitAt());
        assertEquals(List.of(2L), usage.exceeded().stream().map(GameTransportCounter.Level::entryId).toList());
        assertTrue(usage.total().over());
        assertNull(usage.total().allowed());
        assertEquals(300L, usage.total().visitLimit());
    }

    @Test
    void theEarlierOfBothLimitsDecides() {
        GameTransport.Settings both = limit(BUILDING, "minutes",
                ", \"player_amount\": 10, \"player_visit_amount\": 5");
        GameTransport.Entry open = entry(2, BUILDING, 10, null, null);
        // 6 minutes of the game are left, but 5 of the visit.
        GameTransportCounter visit = counter(both, 11, entry(1, BUILDING, 1, 5.0, null), open);
        assertEquals(at(15), visit.usage(ANNA, BUILDING).entry(2).timeLimitAt());
        GameTransportCounter.Usage over = visit.at(at(20)).usage(ANNA, BUILDING);
        assertEquals(List.of("game", "visit"), over.exceeded().stream().map(GameTransportCounter.Level::scope)
                .toList());
        assertEquals(at(15), over.entry(2).overFrom());
        // 4 minutes of the game are left.
        GameTransportCounter game = visit.with(entry(3, BUILDING, 6, 8.0, null));
        assertEquals(at(14), game.usage(ANNA, BUILDING).entry(2).timeLimitAt());
        assertEquals(at(14), game.at(at(20)).usage(ANNA, BUILDING).entry(2).overFrom());
    }

    // API objects -------------------------------------------------------------------------------------------

    @Test
    void totalsCoverActiveTypesAndTypesWithEntries() {
        GameTransport.Settings settings = settings("{\"publicTransport\": {\"active\": true},"
                + " \"building\": {\"active\": true}}");
        GameTransportCounter counter = counter(settings, 10, entry(3, "taxi", 5, 6.0, null),
                entry(4, BUILDING, 2, 3.0, null));
        assertEquals(List.of("7 publicTransport", "7 taxi", "7 building", "9 publicTransport", "9 building"),
                counter.totals().stream().map(total -> total.memberId() + " " + total.type()).toList());
        assertEquals(List.of(4L, 3L), counter.views().stream().map(GameTransport.EntryView::id).toList());
        assertEquals(List.of(), counter.views(CARL));
        assertNull(counter.view(99));
        assertEquals(60, counter.view(3).countedSeconds());
        assertEquals(List.of(new GameTransport.TypeView(PT, "unlimited", "operator"),
                new GameTransport.TypeView(BUILDING, "unlimited", "operator")), settings.types());
        assertThrows(IllegalArgumentException.class, () -> counter.usage(99, "taxi"));
    }

    @Test
    void anotherMomentCountsTheSameEntries() {
        GameTransport.Settings ten = limit("taxi", "minutes", ", \"player_amount\": 10");
        GameTransportCounter counter = counter(ten, 6, entry(1, "taxi", 5, null, null));
        Instant limit = counter.usage(ANNA, "taxi").entry(1).timeLimitAt();
        assertEquals(at(15), limit);
        assertTrue(counter.at(limit).usage(ANNA, "taxi").over());
        assertFalse(counter.at(limit.minus(Duration.ofMillis(1))).usage(ANNA, "taxi").over());
    }

}
