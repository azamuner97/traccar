package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/**
 * Transport and buildings (API 22): entries of participants and operators with every refusal, limits, limit jokers,
 * run periods, events and whom changes are announced to. Runs on H2 ({@link GameTransportH2Test}) and MySQL
 * ({@link GameTransportMySqlTest}); {@link GameTransportCounterTest} tests the counting itself.
 */
public abstract class GameTransportTest extends GameTestBase {

    private static final String PT = GameTransport.PUBLIC_TRANSPORT;
    private static final String TAXI = GameTransport.TAXI;
    private static final String BUILDING = GameTransport.BUILDING;
    private static final String TRANSPORT = "{\"publicTransport\": {\"active\": true, \"limit\": \"stations\","
            + " \"player_amount\": 10}, \"taxi\": {\"active\": true, \"limit\": \"rides\", \"player_amount\": 1,"
            + " \"supporter_amount\": 2}, \"building\": {\"active\": true, \"limit\": \"minutes\","
            + " \"player_amount\": 30, \"player_visit_amount\": 15, \"on_exceeded\": \"automatic\"}}";
    private static final String SETTINGS = "{\"transport\": " + TRANSPORT + "}";
    private static final String OPERATOR = "Olga";

    private GameTransportService transport;
    private GameJokerService jokers;
    private GameExecutionService execution;
    private GameControllerService controller;
    private GameResetService resets;
    /** The session service of the base class publishes nothing. */
    private GameSessionService publishedSessions;
    private int admin;

    @Override
    protected void createServices() throws Exception {
        transport = new GameTransportService(transactions, publisher);
        jokers = new GameJokerService(transactions, publisher);
        controller = new GameControllerService(transactions, 30, 5, null, publisher);
        execution = new GameExecutionService(transactions, controller, publisher);
        resets = new GameResetService(transactions, new GameProximityService(transactions, publisher), publisher);
        publishedSessions = new GameSessionService(transactions, mapper, publisher);
        admin = user();
    }

    @BeforeEach
    void clear() {
        clock.set(T0);
        publisher.clear();
    }

    // Helpers -----------------------------------------------------------------------------------------------

    private record Game(long session, GameMember anna, GameMember ben, GameMember carl, GameMember hunter,
                        GameMember spectator) {
    }

    /** A game that has run for an hour. */
    private Game game(String settings) throws Exception {
        long session = session(settings);
        lease(session, 1);
        clock.advance(Duration.ofHours(1));
        Game game = new Game(session, bound(session, "player"), bound(session, "player"),
                bound(session, "supporter"), bound(session, "hunter"), bound(session, "spectator"));
        publisher.clear();
        return game;
    }

    private Game game() throws Exception {
        return game(SETTINGS);
    }

    /** Stops the game as the server does, without a controlling Tool. */
    private void stop(Game game) throws Exception {
        execute("UPDATE tc_game_controller SET state = 'free' WHERE id = 1");
        execution.change(game.session(), GameExecutionService.STOPPED, admin, null);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String time(Instant value) {
        return value == null ? null : value.toString();
    }

    private Instant ago(double minutes) {
        return clock.instant().minusMillis(Math.round(minutes * 60_000));
    }

    private void minutes(long minutes) {
        clock.advance(Duration.ofMinutes(minutes));
    }

    private static GameTransportService.Enter tap(String type, Integer stations, Instant enteredAt, Instant leftAt,
                                                  GameTransportService.LeaveFirst leave) {
        return new GameTransportService.Enter(type, stations, time(enteredAt), time(leftAt), key(), leave, null, null);
    }

    private long enter(GameMember member, String type) throws Exception {
        return transport.enter(member, tap(type, null, null, null, null)).entryId();
    }

    private long enter(GameMember member, String type, Integer stations) throws Exception {
        return transport.enter(member, tap(type, stations, null, null, null)).entryId();
    }

    private long saved(GameMember member, String type, Instant enteredAt, Instant leftAt) throws Exception {
        return transport.enter(member, tap(type, null, enteredAt, leftAt, null)).entryId();
    }

    private void leave(GameMember member, long id) throws Exception {
        transport.leave(member, id, null);
    }

    private long add(Game game, GameMember member, String type, Instant enteredAt, Instant leftAt) throws Exception {
        return transport.add(game.session(), new GameTransportService.Add(member.id(), type, time(enteredAt),
                time(leftAt), null, key()), OPERATOR).entryId();
    }

    private static GameTransportService.Edit edit(long revision, String type, Instant enteredAt, Instant leftAt,
                                                  Integer stations) {
        return new GameTransportService.Edit(revision, type, time(enteredAt), time(leftAt), stations);
    }

    private static GameTransport.EntryView entry(GameTransportService.OwnDocument document, long id) {
        return document.members().stream().flatMap(member -> member.entries().stream())
                .filter(item -> item.id() == id).findFirst().orElseThrow();
    }

    private GameTransport.EntryView entry(Game game, long id) throws Exception {
        return transport.overview(game.session()).entries().stream().filter(item -> item.id() == id).findFirst()
                .orElseThrow();
    }

    private GameTransport.Total total(Game game, GameMember member, String type) throws Exception {
        return transport.overview(game.session()).totals().stream()
                .filter(item -> item.memberId() == member.id() && item.type().equals(type)).findFirst().orElseThrow();
    }

    /** The refusals of a call; it must be refused. */
    private static List<GameTransport.Refusal> refused(Executable call) {
        return assertThrows(GameTransport.Refused.class, call).errors();
    }

    private static List<String> codes(Executable call) {
        return refused(call).stream().map(GameTransport.Refusal::code).toList();
    }

    private void assertRefused(String code, Executable call) throws Exception {
        long rows = number("SELECT COUNT(*) FROM tc_game_transport_entries");
        long events = number("SELECT COUNT(*) FROM tc_game_session_logs");
        assertEquals(List.of(code), codes(call));
        assertEquals(rows, number("SELECT COUNT(*) FROM tc_game_transport_entries"));
        assertEquals(events, number("SELECT COUNT(*) FROM tc_game_session_logs"));
    }

    private List<GameEvent> events() {
        return publisher.events.stream().filter(event -> event.category().equals("transport")).toList();
    }

    private List<String> eventTypes() {
        return events().stream().map(event -> event.data().path("type").asText()).toList();
    }

    private GameTransport.JokerRow row(Game game, GameMember member, String type) throws Exception {
        return jokers.overview(game.session()).transport().stream()
                .filter(item -> item.memberId() == member.id() && item.type().equals(type)).findFirst().orElse(null);
    }

    private GameTransport.JokerRow grant(Game game, GameMember member, String type, int quantity) throws Exception {
        return jokers.changeLimit(game.session(), new GameJokerService.Change(member.id(), type, quantity, null,
                "Test"), OPERATOR);
    }

    /** Saves the settings with a new {@code transport} object. */
    private void settings(long session, String transportSettings) throws Exception {
        var current = sessions.get(session).settings();
        publishedSessions.updateSettings(session, current.revision(), current.schemaVersion(),
                json("{\"game_settings\": {\"transport\": " + transportSettings + "}}"));
    }

    // Entering and leaving ----------------------------------------------------------------------------------

    @Test
    void aRideIsEnteredAndLeft() throws Exception {
        Game game = game();
        long revision = memberRevision(game.anna().id());
        var first = new GameTransportService.Enter(PT, 3, null, null, key(), null, null, game.anna().id());
        var entered = transport.enter(game.anna(), first);
        long id = entered.entryId();
        assertEquals(new GameTransport.EntryView(id, game.anna().id(), PT, clock.instant(), null, 3, 0, null, null,
                "member", null, null, 1), entry(entered, id));
        assertEquals(game.session(), entered.gameSessionId());
        assertEquals(game.anna().id(), entered.memberId());
        assertEquals("player", entered.role());
        assertEquals(clock.instant(), entered.serverTime());
        assertTrue(entered.running());
        assertEquals(List.of(PT, TAXI, BUILDING), entered.types().stream().map(GameTransport.TypeView::type).toList());
        assertEquals(1, entered.members().size());
        assertEquals(game.anna().displayName(), entered.members().getFirst().name());

        minutes(5);
        var left = transport.leave(game.anna(), id, new GameTransportService.Leave(4, null, null));
        assertEquals(new GameTransport.EntryView(id, game.anna().id(), PT, ago(5), clock.instant(), 4, 300, null,
                null, "member", game.anna().displayName(), clock.instant(), 2), entry(left, id));
        assertEquals(4L, total(game, game.anna(), PT).used());
        // Rides must not show in the revision that hunters receive.
        assertEquals(revision, memberRevision(game.anna().id()));
        // Both taps sent again change nothing.
        publisher.clear();
        long session = revision(game.session());
        assertEquals(id, transport.enter(game.anna(), first).entryId());
        minutes(1);
        assertEquals(entry(left, id), entry(transport.leave(game.anna(), id,
                new GameTransportService.Leave(9, null, null)), id));
        assertEquals(session, revision(game.session()));
        assertEquals(List.of(), publisher.events);
        assertEquals(List.of(), publisher.invalidations);
    }

    @Test
    void membersSeeTheirOwnEntriesSpectatorsEveryonesAndHuntersNone() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), TAXI);
        long visit = enter(game.carl(), BUILDING);
        assertEquals(List.of(game.anna().id()), transport.own(game.anna()).members().stream()
                .map(GameTransportService.MemberView::memberId).toList());
        assertEquals(List.of(), transport.own(game.ben()).members().getFirst().entries());
        var everyone = transport.own(game.spectator());
        assertEquals("spectator", everyone.role());
        assertEquals(List.of(game.anna().id(), game.ben().id(), game.carl().id()), everyone.members().stream()
                .map(GameTransportService.MemberView::memberId).toList());
        assertEquals(ride, entry(everyone, ride).id());
        assertEquals(visit, entry(everyone, visit).id());
        assertNull(everyone.entryId());
        assertStatus(403, () -> transport.own(game.hunter()));
        for (GameMember reader : List.of(game.hunter(), game.spectator())) {
            assertStatus(403, () -> enter(reader, TAXI));
            assertStatus(403, () -> leave(reader, ride));
            assertStatus(403, () -> transport.changeStations(reader, ride, new GameTransportService.Stations(1, null)));
        }
        // Another member's entry answers like a missing one.
        assertStatus(404, () -> leave(game.ben(), ride));
        assertStatus(404, () -> leave(game.ben(), 987654));
        assertStatus(404, () -> transport.changeStations(game.ben(), ride,
                new GameTransportService.Stations(1, null)));
        assertStatus(404, () -> transport.enter(game.ben(), tap(TAXI, null, null, null,
                new GameTransportService.LeaveFirst(ride, null))));
    }

    @Test
    void twoTapsAtOnceMakeOneEntry() throws Exception {
        Game game = game();
        String key = key();
        CyclicBarrier barrier = new CyclicBarrier(2);
        // The same tap sent twice at once is one entry; two different taps refuse the later one.
        for (boolean same : new boolean[] {true, false}) {
            GameMember member = same ? game.anna() : game.ben();
            Callable<Object> call = () -> {
                barrier.await();
                try {
                    return transport.enter(member, new GameTransportService.Enter(TAXI, null, null, null,
                            same ? key : key(), null, null, null)).entryId();
                } catch (GameTransport.Refused refused) {
                    return refused.errors().getFirst().code();
                }
            };
            try (var executor = Executors.newFixedThreadPool(2)) {
                List<Object> results = new ArrayList<>();
                for (Future<Object> future : executor.invokeAll(List.of(call, call))) {
                    results.add(future.get());
                }
                assertEquals(same ? 1 : 2, new HashSet<>(results).size(), results.toString());
                assertEquals(!same, results.contains("openEntry"), results.toString());
            }
            assertEquals(1, number("SELECT COUNT(*) FROM tc_game_transport_entries WHERE memberid = ?", member.id()));
        }
    }

    @Test
    void enteringIsRefusedByRule() throws Exception {
        Game game = game();
        // Before the game ran, too far ahead, ended before it started.
        assertRefused("notRunning", () -> saved(game.anna(), TAXI, T0.minusSeconds(1), null));
        assertRefused("future", () -> saved(game.anna(), TAXI, ago(-1.01), null));
        assertRefused("future", () -> saved(game.anna(), TAXI, ago(5), ago(-1.01)));
        assertRefused("order", () -> saved(game.anna(), TAXI, ago(5), ago(5)));
        assertRefused("order", () -> saved(game.anna(), TAXI, ago(5), ago(6)));
        // A type that is off.
        assertRefused("inactive", () -> enter(game.anna(), GameTransport.HITCHHIKING));

        long ride = saved(game.anna(), TAXI, ago(30), ago(20));
        List<GameTransport.Refusal> overlap = refused(() -> saved(game.anna(), BUILDING, ago(25), ago(10)));
        assertEquals(List.of("overlap"), overlap.stream().map(GameTransport.Refusal::code).toList());
        assertEquals(ride, overlap.getFirst().entry().id());
        assertRefused("overlap", () -> saved(game.anna(), BUILDING, ago(40), ago(10)));
        assertRefused("overlap", () -> saved(game.anna(), BUILDING, ago(25), null));
        // Entries may touch, and another member's do not matter.
        saved(game.anna(), BUILDING, ago(20), ago(15));
        saved(game.anna(), BUILDING, ago(35), ago(30));
        saved(game.ben(), TAXI, ago(25), ago(10));

        long open = enter(game.anna(), BUILDING);
        List<GameTransport.Refusal> second = refused(() -> enter(game.anna(), TAXI));
        assertEquals("openEntry", second.getFirst().code());
        assertEquals(open, second.getFirst().entry().id());
        assertEquals(clock.instant(), second.getFirst().entry().enteredAt());
        minutes(1);
        // A saved tap that ended while the open entry had begun.
        assertRefused("overlap", () -> saved(game.anna(), TAXI, ago(2), ago(0.5)));

        stop(game);
        minutes(1);
        assertRefused("notRunning", () -> enter(game.ben(), TAXI));
        // A tap from while the game still ran is accepted.
        saved(game.ben(), TAXI, ago(1.5), ago(1.2));
        // A time right ahead is now.
        startGame(game.session());
        Instant now = clock.instant();
        assertEquals(now, entry(game, saved(game.ben(), TAXI, now.plusSeconds(60), null)).enteredAt());
    }

    @Test
    void severalReasonsAreAllNamed() throws Exception {
        Game game = game();
        long open = enter(game.anna(), TAXI);
        minutes(5);
        List<GameTransport.Refusal> errors = refused(() -> saved(game.anna(), TAXI, T0.minusSeconds(60), null));
        assertEquals(List.of("notRunning", "openEntry"), errors.stream().map(GameTransport.Refusal::code).toList());
        assertEquals(open, errors.getLast().entry().id());
    }

    @Test
    void malformedTapsAreRefusedWith400() throws Exception {
        Game game = game();
        assertStatus(400, () -> transport.enter(game.anna(), null));
        assertStatus(400, () -> enter(game.anna(), "boat"));
        assertStatus(400, () -> enter(game.anna(), null));
        assertStatus(400, () -> enter(game.anna(), TAXI, 2));
        assertStatus(400, () -> enter(game.anna(), PT, -1));
        assertStatus(400, () -> enter(game.anna(), PT, 1000));
        for (String key : new String[] {null, "", "with space", "x".repeat(65)}) {
            assertStatus(400, () -> transport.enter(game.anna(), new GameTransportService.Enter(TAXI, null, null, null,
                    key, null, null, null)));
        }
        assertStatus(400, () -> transport.enter(game.anna(), new GameTransportService.Enter(TAXI, null, "yesterday",
                null, key(), null, null, null)));
        assertStatus(400, () -> transport.enter(game.anna(), tap(TAXI, null, null, null,
                new GameTransportService.LeaveFirst(null, null))));
        // A key names one entry of one member.
        String key = key();
        transport.enter(game.anna(), new GameTransportService.Enter(TAXI, null, null, null, key, null, null, null));
        assertStatus(409, () -> transport.enter(game.ben(), new GameTransportService.Enter(TAXI, null, null, null,
                key, null, null, null)));
        long taxi = transport.own(game.anna()).members().getFirst().entries().getFirst().id();
        assertStatus(400, () -> transport.leave(game.anna(), taxi, new GameTransportService.Leave(3, null, null)));
        assertStatus(400, () -> transport.changeStations(game.anna(), taxi,
                new GameTransportService.Stations(3, null)));
        assertStatus(400, () -> transport.changeStations(game.anna(), taxi, null));
    }

    @Test
    void leavingAtATimeIsCheckedAndLeavingNowAlwaysWorks() throws Exception {
        Game game = game();
        long id = enter(game.anna(), TAXI);
        // In the same millisecond, the entry still gets a length.
        leave(game.anna(), id);
        assertEquals(clock.instant().plusMillis(1), entry(game, id).leftAt());

        minutes(1);
        long second = enter(game.anna(), TAXI);
        minutes(10);
        assertRefused("order", () -> transport.leave(game.anna(), second, new GameTransportService.Leave(null,
                time(ago(10)), null)));
        assertRefused("future", () -> transport.leave(game.anna(), second, new GameTransportService.Leave(null,
                time(ago(-2)), null)));
        // The phone saved the tap.
        assertEquals(ago(4), entry(transport.leave(game.anna(), second, new GameTransportService.Leave(null,
                time(ago(4)), null)), second).leftAt());

        // While the game is stopped, entries stay open and can be left.
        long third = enter(game.anna(), TAXI);
        stop(game);
        minutes(3);
        assertNull(entry(game, third).leftAt());
        assertEquals(0, entry(game, third).countedSeconds());
        leave(game.anna(), third);
        assertEquals(clock.instant(), entry(game, third).leftAt());
        assertFalse(transport.own(game.anna()).running());
    }

    /** The phone gave up waiting and saved the tap, but the request still arrives, long after it was sent. */
    @Test
    void aTapThatWasOnItsWayForLongKeepsItsTime() throws Exception {
        Game game = game();
        String entered = time(clock.instant());
        var late = new GameTransportService.Enter(BUILDING, null, null, null, key(), null, entered, null);
        clock.advance(Duration.ofSeconds(45));
        long visit = transport.enter(game.anna(), late).entryId();
        assertEquals(clock.instant().minusSeconds(45), entry(game, visit).enteredAt());
        // The person left 20 s after entering; this tap follows from the queue of the phone.
        Instant left = clock.instant().minusSeconds(25);
        transport.leave(game.anna(), visit, new GameTransportService.Leave(null, time(left), null));
        assertEquals(left, entry(game, visit).leftAt());

        // Up to 15 s the server's own time counts.
        minutes(1);
        long ride = transport.enter(game.anna(), new GameTransportService.Enter(PT, 2, null, null, key(), null,
                time(clock.instant().minusSeconds(15)), null)).entryId();
        assertEquals(clock.instant(), entry(game, ride).enteredAt());
        // Leaving late, also with a phone clock that is behind: never before the start.
        clock.advance(Duration.ofSeconds(40));
        String tapped = time(clock.instant().minusSeconds(30));
        long second = transport.enter(game.anna(), new GameTransportService.Enter(PT, 1, null, null, key(),
                new GameTransportService.LeaveFirst(ride, null), tapped, null)).entryId();
        assertEquals(clock.instant().minusSeconds(30), entry(game, ride).leftAt());
        assertEquals(clock.instant().minusSeconds(30), entry(game, second).enteredAt());
        Instant start = entry(game, second).enteredAt();
        assertEquals(start.plusMillis(1), entry(transport.leave(game.anna(), second, new GameTransportService.Leave(
                null, null, time(start.minusSeconds(3)))), second).leftAt());
        long third = enter(game.anna(), TAXI);
        clock.advance(Duration.ofSeconds(20));
        long fourth = transport.enter(game.anna(), new GameTransportService.Enter(PT, null, null, null, key(),
                new GameTransportService.LeaveFirst(third, null), time(clock.instant().minusSeconds(25)), null))
                .entryId();
        assertEquals(entry(game, third).leftAt(), entry(game, fourth).enteredAt());
        assertEquals(entry(game, third).enteredAt().plusMillis(1), entry(game, third).leftAt());
    }

    @Test
    void aTapForAnotherAccountIsRefused() throws Exception {
        Game game = game();
        assertRefused("otherMember", () -> transport.enter(game.ben(), new GameTransportService.Enter(TAXI, null, null,
                null, key(), null, null, game.anna().id())));
        assertEquals(List.of(), transport.own(game.ben()).members().getFirst().entries());
    }

    @Test
    void savedTapsKeepTheirTimes() throws Exception {
        Game game = game();
        long finished = saved(game.anna(), BUILDING, ago(20), ago(10));
        assertEquals(List.of("entered", "left"), eventTypes());
        assertTrue(events().getFirst().data().path("late").asBoolean());
        assertTrue(events().getLast().data().path("late").asBoolean());
        assertEquals(600, entry(game, finished).countedSeconds());
        publisher.clear();
        long open = saved(game.anna(), TAXI, ago(1), null);
        assertEquals(List.of("entered"), eventTypes());
        assertFalse(events().getFirst().data().path("late").asBoolean());
        assertEquals(ago(1), entry(game, open).enteredAt());
    }

    @Test
    void changingTheLineEndsTheRideAtTheSameMoment() throws Exception {
        Game game = game();
        long first = enter(game.anna(), PT, 3);
        minutes(5);
        publisher.clear();
        var document = transport.enter(game.anna(), tap(PT, 2, null, null,
                new GameTransportService.LeaveFirst(first, 4)));
        long second = document.entryId();
        assertNotEquals(first, second);
        assertEquals(clock.instant(), entry(document, first).leftAt());
        assertEquals(4, entry(document, first).stations());
        assertEquals(clock.instant(), entry(document, second).enteredAt());
        assertNull(entry(document, second).leftAt());
        assertEquals(List.of("changed", "left", "entered"), eventTypes());
        assertFalse(events().get(0).data().path("lowered").asBoolean());
        assertTrue(events().get(2).data().path("changedLine").asBoolean());
        assertEquals(1, publisher.eventBatches.size());
        // The tap again: the ride has ended already and stays as it is.
        minutes(5);
        var again = transport.enter(game.anna(), tap(PT, 1, null, null,
                new GameTransportService.LeaveFirst(second, null)));
        assertEquals(2, entry(again, second).stations());
        publisher.clear();
        // Another type is no change of line, and a ride that has ended stays as it is.
        minutes(1);
        leave(game.anna(), again.entryId());
        publisher.clear();
        minutes(1);
        var taxi = transport.enter(game.anna(), tap(TAXI, null, null, null,
                new GameTransportService.LeaveFirst(again.entryId(), 7)));
        assertEquals(ago(1), entry(taxi, again.entryId()).leftAt());
        assertEquals(1, entry(taxi, again.entryId()).stations());
        assertEquals(List.of("entered"), eventTypes());
        assertFalse(events().getFirst().data().path("changedLine").asBoolean());
        minutes(1);
        var building = transport.enter(game.anna(), tap(BUILDING, null, null, null,
                new GameTransportService.LeaveFirst(taxi.entryId(), null)));
        assertEquals(List.of("entered", "left", "entered"), eventTypes());
        assertFalse(events().getLast().data().path("changedLine").asBoolean());
        // Nothing of a refused change is stored.
        minutes(2);
        List<GameTransport.Refusal> refusals = refused(() -> transport.enter(game.anna(), tap(TAXI, null, ago(3), null,
                new GameTransportService.LeaveFirst(building.entryId(), null))));
        assertEquals("order", refusals.getFirst().code());
        assertEquals(building.entryId(), refusals.getFirst().entry().id());
        assertNull(entry(game, building.entryId()).leftAt());
        assertStatus(400, () -> transport.enter(game.anna(), tap(TAXI, null, null, null,
                new GameTransportService.LeaveFirst(building.entryId(), 3))));
    }

    @Test
    void stationsCanBeCorrected() throws Exception {
        Game game = game();
        long id = enter(game.anna(), PT);
        assertEquals(1, total(game, game.anna(), PT).missingStations());
        publisher.clear();
        minutes(1);
        transport.changeStations(game.anna(), id, new GameTransportService.Stations(5, null));
        assertEquals(5, entry(game, id).stations());
        assertEquals(2, entry(game, id).revision());
        assertEquals(game.anna().displayName(), entry(game, id).changedBy());
        assertFalse(events().getLast().data().path("lowered").asBoolean());
        transport.changeStations(game.anna(), id, new GameTransportService.Stations(3, 5));
        assertTrue(events().getLast().data().path("lowered").asBoolean());
        assertEquals(5, events().getLast().data().path("before").path("stations").asInt());
        assertEquals(3, events().getLast().data().path("entry").path("stations").asInt());
        // The same tap again changes nothing.
        transport.changeStations(game.anna(), id, new GameTransportService.Stations(3, 5));
        assertEquals(3, entry(game, id).revision());
        assertEquals(2, events().size());
        assertStatus(400, () -> transport.changeStations(game.anna(), id,
                new GameTransportService.Stations(1000, 3)));
        // Someone corrected it since the phone showed 5: this tap does not undo that.
        assertRefused("changed", () -> transport.changeStations(game.anna(), id,
                new GameTransportService.Stations(8, 5)));
        assertRefused("changed", () -> transport.changeStations(game.anna(), id,
                new GameTransportService.Stations(8, null)));
        assertEquals(3, entry(game, id).stations());
        // Also after the ride, after the game stopped, and to a missing number.
        minutes(1);
        leave(game.anna(), id);
        stop(game);
        transport.changeStations(game.anna(), id, new GameTransportService.Stations(null, 3));
        assertNull(entry(game, id).stations());
        assertTrue(events().getLast().data().path("lowered").asBoolean());
    }

    @Test
    void someoneOutOfTheGameRecordsNothing() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 2);
        long finished = enter(game.ben(), PT, 2);
        minutes(1);
        leave(game.ben(), finished);
        caught(game.session(), game.anna());
        caught(game.session(), game.ben());
        assertRefused("caught", () -> enter(game.ben(), TAXI));
        assertRefused("caught", () -> leave(game.anna(), ride));
        assertRefused("caught", () -> transport.changeStations(game.anna(), ride,
                new GameTransportService.Stations(1, null)));
        // They still see their entries, and leaving again an entry that ended is no error.
        assertEquals(1, transport.own(game.anna()).members().getFirst().entries().size());
        leave(game.ben(), finished);
        // Operators correct their finished entries but open none.
        assertRefused("caught", () -> add(game, game.ben(), TAXI, clock.instant(), null));
        assertRefused("caught", () -> transport.edit(game.session(), finished, edit(2, PT, ago(1), null, 2),
                OPERATOR));
        add(game, game.ben(), TAXI, ago(20), ago(15));
        minutes(1);
        transport.edit(game.session(), ride, edit(1, PT, ago(2), ago(0.5), 2), OPERATOR);
        assertEquals(ago(0.5), entry(game, ride).leftAt());
    }

    @Test
    void theRepositoryClosesAnOpenEntry() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), TAXI);
        minutes(3);
        transactions.write(transaction -> {
            transaction.lockSession(game.session());
            var open = GameTransportRepository.open(transaction, game.session(), game.anna().id()).orElseThrow();
            assertEquals(List.of(open), GameTransportRepository.open(transaction, game.session()));
            var closed = GameTransportRepository.close(transaction, game.session(), open, null);
            assertEquals(clock.instant(), closed.leftAt());
            assertTrue(GameTransportRepository.open(transaction, game.session(), game.anna().id()).isEmpty());
            return closed;
        });
        assertEquals(180, entry(game, ride).countedSeconds());
    }

    // Operators ---------------------------------------------------------------------------------------------

    @Test
    void operatorsAddCorrectAndDeleteEntries() throws Exception {
        Game game = game();
        var input = new GameTransportService.Add(game.carl().id(), PT, time(ago(30)), time(ago(20)), 4, key());
        var added = transport.add(game.session(), input, OPERATOR);
        long id = added.entryId();
        GameTransport.EntryView first = new GameTransport.EntryView(id, game.carl().id(), PT, ago(30), ago(20), 4, 600,
                null, null, "operator", null, null, 1);
        assertEquals(List.of(first), added.entries());
        assertTrue(added.running());
        assertEquals(List.of(new GameTransport.RunPeriod(T0, null)), added.runPeriods());
        assertEquals(List.of(), added.violations());
        assertEquals(List.of("added"), eventTypes());
        assertEquals(OPERATOR, events().getFirst().data().path("by").asText());
        // Sent again it is the stored entry.
        assertEquals(id, transport.add(game.session(), input, OPERATOR).entryId());
        assertEquals(1, events().size());

        var edited = transport.edit(game.session(), id, edit(1, TAXI, ago(30), ago(15), null), OPERATOR);
        assertEquals(new GameTransport.EntryView(id, game.carl().id(), TAXI, ago(30), ago(15), null, 900, null, null,
                "operator", OPERATOR, clock.instant(), 2), edited.entries().getFirst());
        assertEquals(id, edited.entryId());
        assertEquals("changed", eventTypes().getLast());
        assertEquals(PT, events().getLast().data().path("before").path("type").asText());
        assertFalse(events().getLast().data().path("lowered").asBoolean());
        // The same correction sent again, and one that changes nothing, are answered with the stored entry.
        transport.edit(game.session(), id, edit(1, TAXI, ago(30), ago(15), null), OPERATOR);
        transport.edit(game.session(), id, edit(2, TAXI, ago(30), ago(15), null), OPERATOR);
        assertEquals(2, entry(game, id).revision());
        assertEquals(2, events().size());

        List<GameTransport.Refusal> outdated = refused(() -> transport.edit(game.session(), id,
                edit(1, TAXI, ago(30), ago(14), null), OPERATOR));
        assertEquals("changed", outdated.getFirst().code());
        assertEquals(2, outdated.getFirst().entry().revision());
        assertRefused("changed", () -> transport.delete(game.session(), id, 1L, OPERATOR));
        assertStatus(400, () -> transport.delete(game.session(), id, null, OPERATOR));

        var deleted = transport.delete(game.session(), id, 2L, OPERATOR);
        assertEquals(List.of(), deleted.entries());
        assertEquals("deleted", eventTypes().getLast());
        assertEquals(id, events().getLast().data().path("entry").path("id").asLong());
        assertStatus(404, () -> transport.delete(game.session(), id, 2L, OPERATOR));
        assertStatus(404, () -> transport.edit(game.session(), id, edit(2, TAXI, ago(30), ago(14), null), OPERATOR));
    }

    @Test
    void operatorChangesFollowTheSameRules() throws Exception {
        Game game = game();
        long ride = add(game, game.anna(), TAXI, ago(30), ago(20));
        long open = add(game, game.anna(), TAXI, ago(5), null);
        assertNull(entry(game, open).leftAt());
        assertRefused("overlap", () -> add(game, game.anna(), TAXI, ago(25), ago(15)));
        assertRefused("openEntry", () -> add(game, game.anna(), TAXI, ago(2), null));
        assertRefused("notRunning", () -> add(game, game.anna(), TAXI, T0.minusSeconds(60), ago(40)));
        assertRefused("future", () -> add(game, game.ben(), TAXI, ago(-5), null));
        assertRefused("order", () -> add(game, game.ben(), TAXI, ago(5), ago(7)));
        assertRefused("inactive", () -> add(game, game.ben(), GameTransport.HITCHHIKING, ago(5), ago(3)));
        assertRefused("inactive", () -> transport.edit(game.session(), ride,
                edit(1, GameTransport.HITCHHIKING, ago(30), ago(20), null), OPERATOR));
        assertRefused("overlap", () -> transport.edit(game.session(), ride, edit(1, TAXI, ago(30), ago(4), null),
                OPERATOR));
        assertRefused("openEntry", () -> transport.edit(game.session(), ride, edit(1, TAXI, ago(30), null, null),
                OPERATOR));
        assertStatus(400, () -> add(game, game.hunter(), TAXI, ago(5), ago(3)));
        assertStatus(400, () -> add(game, game.ben(), TAXI, null, ago(3)));
        assertStatus(400, () -> transport.edit(game.session(), ride,
                new GameTransportService.Edit(null, TAXI, time(ago(30)), time(ago(20)), null), OPERATOR));
        assertStatus(404, () -> transport.overview(987654));
        // A finished entry can be opened again, and an entry of a type that is off now can still be corrected.
        transport.delete(game.session(), open, 1L, OPERATOR);
        transport.edit(game.session(), ride, edit(1, TAXI, ago(30), null, null), OPERATOR);
        assertNull(entry(game, ride).leftAt());
        settings(game.session(), "{\"taxi\": {\"limit\": \"rides\"}}");
        transport.edit(game.session(), ride, edit(2, TAXI, ago(31), ago(20), null), OPERATOR);
        assertEquals(ago(31), entry(game, ride).enteredAt());
        // Entries of someone who left the session can be corrected too.
        members.retire(game.session(), game.anna().id());
        transport.edit(game.session(), ride, edit(3, TAXI, ago(32), ago(20), null), OPERATOR);
        assertEquals(1, transport.overview(game.session()).entries().size());
        assertTrue(transport.overview(game.session()).totals().stream()
                .anyMatch(item -> item.memberId() == game.anna().id()));
    }

    @Test
    void operatorsWithoutANameLeaveNoEMailAddress() throws Exception {
        Game game = game();
        long id = transport.add(game.session(), new GameTransportService.Add(game.anna().id(), TAXI, time(ago(5)),
                time(ago(3)), null, key()), "olga@example.com").entryId();
        transport.edit(game.session(), id, edit(1, TAXI, ago(5), ago(2), null), "olga@example.com");
        assertEquals("administrator", entry(game, id).changedBy());
        assertFalse(events().toString().contains("example.com"));
    }

    @Test
    void aPreviewShowsTheTotalsAndChangesNothing() throws Exception {
        Game game = game();
        long ride = add(game, game.anna(), TAXI, ago(30), ago(20));
        long session = revision(game.session());
        publisher.clear();
        var second = new GameTransportService.PreviewInput(null, game.anna().id(), TAXI, time(ago(10)), time(ago(5)),
                null, null);
        var preview = transport.preview(game.session(), second, OPERATOR);
        GameTransport.Total taxi = preview.totals().stream().filter(item -> item.type().equals(TAXI)).findFirst()
                .orElseThrow();
        assertEquals(2, taxi.used());
        assertTrue(taxi.over());
        assertTrue(preview.asks());
        assertFalse(transport.preview(game.session(), new GameTransportService.PreviewInput(null, game.ben().id(), TAXI,
                time(ago(10)), time(ago(5)), null, null), OPERATOR).asks());
        // Correcting the ride to a visit, and deleting it.
        var visit = transport.preview(game.session(), new GameTransportService.PreviewInput(ride, game.anna().id(),
                BUILDING, time(ago(30)), time(ago(20)), null, false), OPERATOR);
        assertEquals(List.of(0L, 0L, 600L), visit.totals().stream().map(GameTransport.Total::used).toList());
        var deleted = transport.preview(game.session(), new GameTransportService.PreviewInput(ride, game.anna().id(),
                null, null, null, null, true), OPERATOR);
        assertTrue(deleted.totals().stream().allMatch(item -> item.used() == 0));
        // It refuses what saving would refuse.
        assertRefused("overlap", () -> transport.preview(game.session(), new GameTransportService.PreviewInput(null,
                game.anna().id(), TAXI, time(ago(25)), time(ago(5)), null, null), OPERATOR));
        assertStatus(404, () -> transport.preview(game.session(), new GameTransportService.PreviewInput(ride,
                game.ben().id(), TAXI, time(ago(25)), time(ago(5)), null, null), OPERATOR));
        assertStatus(400, () -> transport.preview(game.session(), new GameTransportService.PreviewInput(null,
                game.anna().id(), null, null, null, null, true), OPERATOR));
        assertEquals(1, entry(game, ride).revision());
        assertEquals(session, revision(game.session()));
        assertEquals(List.of(), publisher.events);
        assertEquals(List.of(), publisher.invalidations);
    }

    @Test
    void deletingAnEntryKeepsItsViolations() throws Exception {
        Game game = game();
        long ride = add(game, game.anna(), TAXI, ago(30), ago(20));
        insert("INSERT INTO tc_game_transport_violations (gamesessionid, memberid, type, entryid, scope, unit, used,"
                + " allowed, cause, changedetail, decision, state, occurredat) VALUES (?, ?, 'taxi', ?, 'game',"
                + " 'rides', 2, 1, 'enter', '{\"note\": 1}', 'operator', 'waiting', ?)", game.session(),
                game.anna().id(), ride, clock.instant());
        GameTransport.Violation violation = transport.overview(game.session()).violations().getFirst();
        assertEquals(new GameTransport.Violation(violation.id(), game.anna().id(), game.anna().displayName(), TAXI,
                ride, "game", "rides", 2, 1, "enter", json("{\"note\": 1}"), "operator", "waiting", null, null, null,
                clock.instant(), null), violation);
        transactions.read(transaction -> {
            assertEquals(List.of(violation), GameTransportRepository.violationsOf(transaction, game.session(), ride));
            return null;
        });
        var after = transport.delete(game.session(), ride, 1L, OPERATOR);
        assertNull(after.violations().getFirst().entryId());
        sessions.delete(deletable(game));
    }

    private long deletable(Game game) throws Exception {
        stopGame(game.session());
        return game.session();
    }

    // Privacy, events and announcements ---------------------------------------------------------------------

    @Test
    void changesAreNeverAnnouncedToHunters() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 2);
        transport.changeStations(game.anna(), ride, new GameTransportService.Stations(3, 2));
        minutes(1);
        leave(game.anna(), ride);
        transport.edit(game.session(), ride, edit(3, PT, ago(1), ago(0.5), 3), OPERATOR);
        transport.delete(game.session(), ride, 4L, OPERATOR);
        grant(game, game.anna(), TAXI, 1);
        assertEquals(6, publisher.topic(GamePublisher.TRANSPORT).size());
        for (GamePublisher.Invalidation invalidation : publisher.topic(GamePublisher.TRANSPORT)) {
            assertEquals(new GamePublisher.Invalidation(game.session(), GamePublisher.TRANSPORT,
                    Set.of(game.anna().id(), game.spectator().id())), invalidation);
        }
        // Beside that only the notice of the joker, to its holder.
        assertEquals(7, publisher.invalidations.size());
        assertEquals(Set.of(game.anna().id()), publisher.topic(GamePublisher.NOTIFICATIONS).getFirst().members());
        // What concerns everyone goes to every player and supporter.
        publisher.clear();
        settings(game.session(), TRANSPORT.replace("\"player_amount\": 1,", "\"player_amount\": 3,"));
        stop(game);
        resets.reset(game.session(), UUID.randomUUID().toString(), admin);
        Set<Long> everyone = Set.of(game.anna().id(), game.ben().id(), game.carl().id(), game.spectator().id());
        List<GamePublisher.Invalidation> told = publisher.topic(GamePublisher.TRANSPORT);
        assertEquals(3, told.size());
        told.forEach(item -> assertEquals(everyone, item.members()));
    }

    @Test
    void eventsNameTheMemberAndTheWholeEntry() throws Exception {
        Game game = game();
        long id = enter(game.anna(), PT, 2);
        minutes(3);
        transport.leave(game.anna(), id, new GameTransportService.Leave(3, null, null));
        for (GameEvent event : events()) {
            JsonNode data = event.data();
            assertEquals(game.anna().id(), data.path("memberId").asLong());
            assertEquals(game.anna().displayName(), data.path("memberLabel").asText());
            assertEquals(game.anna().trackerId(), data.path("trackerId").asLong());
            assertEquals(PT, data.path("entryType").asText());
            assertEquals(id, data.path("entry").path("id").asLong());
            assertEquals("transport", event.category());
        }
        assertEquals(List.of("entered", "changed", "left"), eventTypes());
        JsonNode left = events().getLast().data();
        Set<String> fields = new HashSet<>();
        left.path("entry").fieldNames().forEachRemaining(fields::add);
        assertEquals(Set.of("id", "memberId", "type", "enteredAt", "leftAt", "stations", "countedSeconds",
                "timeLimitAt", "overFrom", "createdBy", "changedBy", "changedAt", "revision"), fields);
        assertEquals(180, left.path("entry").path("countedSeconds").asInt());
        assertEquals(clock.instant().toString(), left.path("entry").path("leftAt").asText());
        assertEquals(List.of(game.anna().displayName() + " entered public transport for 2 stations.",
                "The ride at " + ago(3) + " (public transport) of " + game.anna().displayName() + " was changed by "
                        + game.anna().displayName() + ".",
                game.anna().displayName() + " left public transport after 3 minutes and 3 stations."),
                events().stream().map(GameEvent::message).toList());
        // They are rows of the session log, which only administrators read.
        assertEquals(3, number("SELECT COUNT(*) FROM tc_game_session_logs WHERE gamesessionid = ?"
                + " AND category = 'transport' AND source = 'server'", game.session()));
    }

    // Run periods, reset and types that are off -------------------------------------------------------------

    @Test
    void theGamesRunPeriodsAreRecorded() throws Exception {
        long session = session(SETTINGS);
        execute("UPDATE tc_game_session_state SET state = 'stopped', runningkey = NULL WHERE runningkey = 1");
        execute("UPDATE tc_game_controller SET state = 'free', userid = NULL, instanceid = NULL WHERE id = 1");
        long epoch = controller.acquire(admin, "transport-instance-1", "Laptop").lease().epoch();
        execution.change(session, GameExecutionService.RUNNING, admin, epoch);
        // The same state again adds nothing.
        execution.change(session, GameExecutionService.RUNNING, admin, epoch);
        clock.advance(Duration.ofSeconds(10));
        execution.change(session, GameExecutionService.STOPPED, admin, epoch);
        execution.change(session, GameExecutionService.STOPPED, admin, epoch);
        clock.advance(Duration.ofSeconds(5));
        execution.change(session, GameExecutionService.RUNNING, admin, epoch);
        assertEquals(List.of(new GameTransport.RunPeriod(T0, T0.plusSeconds(10)),
                new GameTransport.RunPeriod(T0.plusSeconds(15), null)), transport.overview(session).runPeriods());
        assertTrue(transport.overview(session).running());
        // An open entry counts neither before nor after the stop.
        GameMember anna = bound(session, "player");
        long id = enter(anna, BUILDING);
        clock.advance(Duration.ofSeconds(4));
        execution.change(session, GameExecutionService.STOPPED, admin, epoch);
        clock.advance(Duration.ofSeconds(9));
        assertEquals(4, transport.own(anna).members().getFirst().entries().getFirst().countedSeconds());
        assertEquals(clock.instant().plusSeconds(15 * 60 - 4), entry(transport.own(anna), id).timeLimitAt());
        resets.reset(session, UUID.randomUUID().toString(), admin);
        assertEquals(List.of(), transport.overview(session).runPeriods());
        execute("UPDATE tc_game_controller SET state = 'free', userid = NULL, instanceid = NULL WHERE id = 1");
    }

    @Test
    void aResetEmptiesTheEntriesAndKeepsTheJokers() throws Exception {
        Game game = game();
        grant(game, game.anna(), TAXI, 2);
        long ride = enter(game.anna(), TAXI);
        minutes(1);
        leave(game.anna(), ride);
        minutes(1);
        leave(game.anna(), enter(game.anna(), TAXI));
        assertEquals(new GameTransport.JokerRow(game.anna().id(), TAXI, "rides", 1, 2, 3, 2, 1L, 1, true),
                row(game, game.anna(), TAXI));
        stopGame(game.session());
        publisher.clear();
        resets.reset(game.session(), UUID.randomUUID().toString(), admin);
        assertEquals(List.of(), transport.overview(game.session()).entries());
        assertEquals(new GameTransport.JokerRow(game.anna().id(), TAXI, "rides", 1, 2, 3, 0, 3L, 2, true),
                row(game, game.anna(), TAXI));
        assertEquals(List.of(), reconcile(game.session()));
        JsonNode reset = publisher.events.getLast().data();
        assertEquals("gameReset", reset.path("type").asText());
        assertFalse(reset.toString().contains(TAXI), reset.toString());
    }

    @Test
    void withEveryTypeOffNothingChanges() throws Exception {
        Game game = game("{}");
        assertEquals(List.of(), transport.own(game.anna()).types());
        assertEquals(List.of(), transport.own(game.anna()).members().getFirst().totals());
        assertRefused("inactive", () -> enter(game.anna(), TAXI));
        stop(game);
        resets.reset(game.session(), UUID.randomUUID().toString(), admin);
        var current = sessions.get(game.session()).settings();
        publishedSessions.updateSettings(game.session(), current.revision(), 1, json("{\"game_settings\": {\"a\": 1}}"));
        assertEquals(List.of(), publisher.topic(GamePublisher.TRANSPORT));
        assertEquals(List.of(), events());
        var overview = transport.overview(game.session());
        assertEquals(List.of(), overview.totals());
        assertEquals(List.of(), overview.types());
        assertEquals(List.of(), jokers.overview(game.session()).transport());
        assertEquals(overview, new GameSnapshotService(transactions, mapper).snapshot(game.session()).transport());
    }

    // Limits ------------------------------------------------------------------------------------------------

    @Test
    void limitsAreShownWithTheirTimes() throws Exception {
        Game game = game();
        long visit = enter(game.anna(), BUILDING);
        Instant entered = clock.instant();
        assertEquals(entered.plusSeconds(900), entry(game, visit).timeLimitAt());
        assertNull(entry(game, visit).overFrom());
        minutes(16);
        assertEquals(entered.plusSeconds(900), entry(game, visit).overFrom());
        GameTransport.Total total = total(game, game.anna(), BUILDING);
        assertEquals(new GameTransport.Total(game.anna().id(), BUILDING, "minutes", 1800L, 0, 1800L, 960, 840L, 900L,
                true, 1, 0, 0, 960), total);
        // Exceeding a limit does not stop anyone, and hides nothing.
        leave(game.anna(), visit);
        minutes(1);
        enter(game.anna(), TAXI);
        minutes(1);
        leave(game.anna(), transport.own(game.anna()).members().getFirst().entries().getLast().id());
        minutes(1);
        long over = enter(game.anna(), TAXI);
        assertEquals(clock.instant(), entry(game, over).overFrom());
        assertTrue(total(game, game.anna(), TAXI).over());
    }

    // The hook for exceeded limits --------------------------------------------------------------------------

    /** The changes a call reports to {@link GameTransportService#changed}. */
    private List<GameTransport.Change> reported(Executable call) throws Exception {
        List<GameTransport.Change> result = new ArrayList<>();
        try (var hook = mockStatic(GameTransportService.class, CALLS_REAL_METHODS)) {
            hook.when(() -> GameTransportService.changed(any(), any(), anyLong(), any())).thenAnswer(invocation -> {
                result.add(invocation.getArgument(3));
                return null;
            });
            call.execute();
        } catch (Exception | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException(error);
        }
        return result;
    }

    private GameTransport.Change reportedOnce(String cause, boolean byMember, Executable call) throws Exception {
        List<GameTransport.Change> changes = reported(call);
        assertEquals(1, changes.size());
        assertEquals(cause, changes.getFirst().cause());
        assertEquals(byMember, changes.getFirst().byMember());
        assertEquals(changes.getFirst().before().now(), changes.getFirst().after().now());
        return changes.getFirst();
    }

    private static long used(GameTransportCounter counter, GameMember member, String type) {
        return counter.usage(member.id(), type).game().used();
    }

    @Test
    void everyChangeIsReportedOnceWithItsCauseAndCounts() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameTransport.Change enter = reportedOnce("enter", true, () -> enter(anna, PT, 4));
        long first = enter.entry().id();
        assertEquals(Set.of(new GameTransport.Subject(anna.id(), PT)), enter.subjects());
        assertEquals(anna.displayName(), enter.actor());
        assertNull(enter.previous());
        assertFalse(enter.changedLine());
        assertEquals(0, used(enter.before(), anna, PT));
        assertEquals(4, used(enter.after(), anna, PT));

        minutes(1);
        GameTransport.Change stations = reportedOnce("stations", true, () -> transport.changeStations(anna, first,
                new GameTransportService.Stations(12, 4)));
        assertFalse(stations.before().usage(anna.id(), PT).over());
        assertTrue(stations.after().usage(anna.id(), PT).over());
        assertEquals(10L, stations.after().usage(anna.id(), PT).exceeded().getFirst().apiAllowed());
        assertEquals(4, stations.previous().stations());

        GameTransport.Change line = reportedOnce("enter", true, () -> transport.enter(anna, tap(PT, 1, null, null,
                new GameTransportService.LeaveFirst(first, null))));
        assertTrue(line.changedLine());
        assertTrue(line.endedPrevious().open());
        assertEquals(first, line.ended().id());
        assertEquals(line.entry().enteredAt(), line.ended().leftAt());
        assertEquals(12, used(line.before(), anna, PT));
        assertEquals(13, used(line.after(), anna, PT));
        long second = line.entry().id();

        minutes(1);
        GameTransport.Change left = reportedOnce("leave", true, () -> transport.leave(anna, second,
                new GameTransportService.Leave(3, null, null)));
        assertEquals(15, used(left.after(), anna, PT));
        assertTrue(left.previous().open());
        reportedOnce("correction", true, () -> transport.changeStations(anna, second,
                new GameTransportService.Stations(2, 3)));
        assertEquals(TAXI, reportedOnce("late", true, () -> saved(anna, TAXI, ago(30), ago(20))).entry().type());

        GameTransport.Change edited = reportedOnce("operator", false, () -> transport.edit(game.session(), second,
                edit(3, TAXI, ago(1), ago(0.5), null), OPERATOR));
        assertEquals(OPERATOR, edited.actor());
        assertEquals(Set.of(new GameTransport.Subject(anna.id(), PT), new GameTransport.Subject(anna.id(), TAXI)),
                edited.subjects());
        GameTransport.Change deleted = reportedOnce("operator", false, () -> transport.delete(game.session(), second,
                4L, OPERATOR));
        assertNull(deleted.entry());
        assertEquals(second, deleted.previous().id());
        assertEquals(1, used(deleted.after(), anna, TAXI));

        GameTransport.Change joker = reportedOnce("joker", false, () -> grant(game, anna, PT, 5));
        assertTrue(joker.before().usage(anna.id(), PT).over());
        assertFalse(joker.after().usage(anna.id(), PT).over());
        GameTransport.Change settings = reportedOnce("settings", false, () -> settings(game.session(),
                TRANSPORT.replace("\"player_amount\": 10}", "\"player_amount\": 2}")));
        assertEquals(Set.of(new GameTransport.Subject(anna.id(), PT)), settings.subjects());
        assertFalse(settings.before().usage(anna.id(), PT).over());
        assertTrue(settings.after().usage(anna.id(), PT).over());

        // Nothing is reported when nothing changes, or when it is only previewed.
        assertEquals(List.of(), reported(() -> leave(anna, first)));
        assertEquals(List.of(), reported(() -> transport.changeStations(anna, first,
                new GameTransportService.Stations(12, 4))));
        assertEquals(List.of(), reported(() -> transport.preview(game.session(), new GameTransportService.PreviewInput(
                null, anna.id(), TAXI, time(ago(10)), time(ago(5)), null, null), OPERATOR)));
    }

    // Settings ----------------------------------------------------------------------------------------------

    @Test
    void settingsAreValidated() throws Exception {
        long session = session("{}");
        for (String invalid : List.of("1", "{\"taxi\": 1}", "{\"taxi\": {\"active\": 1}}",
                "{\"taxi\": {\"break_protects\": \"yes\"}}", "{\"taxi\": {\"limit\": \"stations\"}}",
                "{\"building\": {\"limit\": \"rides\"}}", "{\"publicTransport\": {\"limit\": \"hours\"}}",
                "{\"taxi\": {\"player_amount\": -1}}", "{\"taxi\": {\"player_amount\": 1.5}}",
                "{\"taxi\": {\"supporter_amount\": 10001}}", "{\"taxi\": {\"supporter_amount\": \"3\"}}",
                "{\"taxi\": {\"player_visit_amount\": 3}}", "{\"building\": {\"player_visit_amount\": 1441}}",
                "{\"taxi\": {\"on_exceeded\": \"never\"}}", "{\"taxi\": {\"penalty_interval_seconds\": 0}}",
                "{\"taxi\": {\"penalty_interval_seconds\": 3601}}", "{\"taxi\": {\"penalty_interval_seconds\": 1.5}}",
                "{\"taxi\": {\"penalty_interval_seconds\": \"\"}}", "{\"taxi\": {\"penalty_duration_minutes\": 0}}",
                "{\"taxi\": {\"penalty_duration_minutes\": 1441}}", "{\"open_reminder_minutes\": 0}",
                "{\"open_reminder_minutes\": 1441}", "{\"open_reminder_minutes\": 2.5}")) {
            assertStatus(400, () -> settings(session, invalid));
        }
        for (String valid : List.of("null", "{}", "{\"taxi\": null}", "{\"taxi\": {\"player_amount\": \"\","
                + " \"player_visit_amount\": \"\", \"supporter_amount\": null}}", "{\"open_reminder_minutes\": \"\"}",
                "{\"open_reminder_minutes\": 1440, \"hitchhiking\": {\"penalty_duration_minutes\": 0.5}}",
                TRANSPORT)) {
            settings(session, valid);
        }
    }

    @Test
    void theUnitOfALimitInUseCannotChange() throws Exception {
        Game game = game();
        grant(game, game.anna(), PT, 1);
        long ride = add(game, game.anna(), TAXI, ago(30), ago(20));
        String minutes = TRANSPORT.replace("\"rides\"", "\"minutes\"");
        assertRefused("limitInUse", () -> settings(game.session(), minutes));
        String both = minutes.replace("\"stations\"", "\"rides\"");
        assertEquals(List.of("limitInUse", "limitInUse"), codes(() -> settings(game.session(), both)));
        // The default "unlimited" is a unit too: switching the limit off would leave the jokers without one.
        assertRefused("limitInUse", () -> settings(game.session(), TRANSPORT.replace("\"stations\"",
                "\"unlimited\"")));
        // Amounts, types that are off and buildings without entries can change.
        settings(game.session(), TRANSPORT.replace("\"minutes\"", "\"unlimited\"").replace("\"player_amount\": 1,",
                "\"player_amount\": 5,").replace("\"player_amount\": 10}", "\"player_amount\": 11}"));
        transport.delete(game.session(), ride, 1L, OPERATOR);
        settings(game.session(), minutes.replace("\"stations\"", "\"stations\""));
        assertEquals("minutes", total(game, game.anna(), TAXI).unit());
        // Jokers of someone who left the session do not matter.
        assertRefused("limitInUse", () -> settings(game.session(), both));
        members.retire(game.session(), game.anna().id());
        settings(game.session(), both);
    }

    // Limit jokers ------------------------------------------------------------------------------------------

    @Test
    void limitJokersExtendTheLimitAndLeaveTheOtherJokersAlone() throws Exception {
        Game game = game();
        jokers.change(game.session(), new GameJokerService.Change(game.anna().id(), GameJokerRepository.FAKE_PING, 2,
                null, null), OPERATOR);
        var before = jokers.overview(game.session());
        var own = jokers.own(game.anna());
        long revision = memberRevision(game.anna().id());
        publisher.clear();

        assertEquals(new GameTransport.JokerRow(game.anna().id(), BUILDING, "minutes", 30, 20, 50, 0, 50L, 20, true),
                grant(game, game.anna(), BUILDING, 20));
        assertEquals(3000L, total(game, game.anna(), BUILDING).allowed());
        assertEquals(1200, total(game, game.anna(), BUILDING).jokers());
        var after = jokers.overview(game.session());
        assertEquals(before.inventories(), after.inventories());
        assertEquals(before.reservations(), after.reservations());
        assertEquals(own, jokers.own(game.anna()));
        assertEquals(List.of(), reconcile(game.session()));
        assertEquals(revision, memberRevision(game.anna().id()));
        assertEquals(List.of(), publisher.topic(GamePublisher.JOKERS));
        assertEquals(List.of(GamePublisher.JOKERS), publisher.operatorTopics);
        JsonNode event = publisher.events.getFirst().data();
        assertEquals(GameJokerEvents.GRANTED, event.path("type").asText());
        assertEquals(BUILDING, event.path("joker").asText());
        assertEquals("minutes", event.path("unit").asText());
        assertEquals(20, event.path("quantity").asInt());
        assertEquals("joker", publisher.events.getFirst().category());
        assertTrue(publisher.events.getFirst().message().startsWith("Olga granted 20 minutes of building to "),
                publisher.events.getFirst().message());
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_joker_ledger WHERE gamesessionid = ?"
                + " AND type = 'building' AND kind = 'grant' AND quantity = 20", game.session()));

        // 34.5 of 50 minutes are used: 15 whole ones can go, and the person inside keeps half a minute.
        long visit = enter(game.anna(), BUILDING);
        clock.advance(Duration.ofSeconds(34 * 60 + 30));
        assertEquals(new GameTransport.JokerRow(game.anna().id(), BUILDING, "minutes", 30, 20, 50, 34, 16L, 15, true),
                row(game, game.anna(), BUILDING));
        assertStatus(409, () -> grant(game, game.anna(), BUILDING, -16));
        assertEquals(5, grant(game, game.anna(), BUILDING, -15).granted());
        assertEquals(GameJokerEvents.REVOKED, publisher.events.stream()
                .filter(item -> item.category().equals("joker")).toList().getLast().data().path("type").asText());
        leave(game.anna(), visit);
    }

    @Test
    void limitJokersNeedALimitAndAHolder() throws Exception {
        Game game = game();
        // Supporters have no limit of stations here; hitchhiking is off.
        assertRefused("noLimit", () -> grant(game, game.carl(), PT, 1));
        assertRefused("noLimit", () -> grant(game, game.anna(), GameTransport.HITCHHIKING, 1));
        assertStatus(409, () -> grant(game, game.anna(), TAXI, -1));
        assertStatus(400, () -> grant(game, game.anna(), TAXI, 0));
        assertStatus(400, () -> grant(game, game.anna(), TAXI, 1001));
        assertStatus(400, () -> grant(game, game.anna(), "boat", 1));
        for (var change : List.of(new GameJokerService.Change(null, TAXI, 1, null, null),
                new GameJokerService.Change(game.anna().id(), TAXI, 1, 600, null))) {
            assertStatus(400, () -> jokers.changeLimit(game.session(), change, OPERATOR));
        }
        assertTrue(assertThrows(RuntimeException.class, () -> grant(game, game.hunter(), TAXI, 1))
                instanceof jakarta.ws.rs.WebApplicationException);
        // The list shows every active player and supporter with a limited type, also without a limit for the role.
        List<GameTransport.JokerRow> rows = jokers.overview(game.session()).transport();
        assertEquals(9, rows.size());
        assertEquals(new GameTransport.JokerRow(game.carl().id(), PT, "stations", null, 0, null, 0, null, 0, false),
                row(game, game.carl(), PT));
        // Jokers of a type that is off now stay visible and can be taken back.
        grant(game, game.anna(), TAXI, 2);
        settings(game.session(), "{\"taxi\": {\"limit\": \"rides\", \"player_amount\": 1}}");
        assertEquals(List.of(new GameTransport.JokerRow(game.anna().id(), TAXI, "rides", null, 2, null, 0, null, 2,
                false)), jokers.overview(game.session()).transport());
        grant(game, game.anna(), TAXI, -2);
        assertEquals(List.of(), jokers.overview(game.session()).transport());
    }

    @Test
    void someoneWhoLeftWithLimitJokersOnlyDoesNotShowInTheJokerLists() throws Exception {
        Game game = game();
        grant(game, game.ben(), TAXI, 2);
        members.retire(game.session(), game.ben().id());
        var overview = jokers.overview(game.session());
        assertTrue(overview.inventories().stream().noneMatch(item -> Objects.equals(item.memberId(),
                game.ben().id())));
        assertNull(row(game, game.ben(), TAXI));
    }

}
