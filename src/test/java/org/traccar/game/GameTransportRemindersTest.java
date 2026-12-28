package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.traccar.schedule.TaskGameExecution;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The server's reminders about rides and building visits (plan S3): time almost up, stations missing and open for a
 * long time, with their markers, stops of the game and of the server, and the reminder the Tool sends itself. Driven by
 * {@link TaskGameExecution} on virtual time. Runs on H2 ({@link GameTransportRemindersH2Test}) and MySQL
 * ({@link GameTransportRemindersMySqlTest}).
 */
public abstract class GameTransportRemindersTest extends GameTestBase {

    private static final String PT = GameTransport.PUBLIC_TRANSPORT;
    private static final String TAXI = GameTransport.TAXI;
    private static final String HITCHHIKING = GameTransport.HITCHHIKING;
    private static final String BUILDING = GameTransport.BUILDING;
    private static final String TIME = GameTransportReminders.TIME_ALMOST_UP;
    private static final String STATIONS = GameTransportReminders.STATIONS_MISSING;
    private static final String LONG = GameTransportReminders.OPEN_LONG;
    private static final String OPERATOR = "Olga";
    private static final String OFF = "";
    private static final long EPOCH = 7;

    private static final String BUILDING_LEFT = "Building: 2 minutes left.";
    private static final String TAXI_LEFT = "Taxi: 2 minutes left.";
    /** The games start at 14:00 in Zurich. */
    private static final String STATIONS_TEXT = "Please enter the number of stations of your ride at 14:00.";

    /** Visits of 15 minutes, 20 minutes of taxi per game and plenty of stations. */
    private static final String TRANSPORT = """
            {"publicTransport": {"active": true, "limit": "stations", "player_amount": 100, "supporter_amount": 100},
             "taxi": {"active": true, "limit": "minutes", "player_amount": 20, "supporter_amount": 20},
             "hitchhiking": {"active": true, "limit": "unlimited"},
             "building": {"active": true, "limit": "minutes", "player_visit_amount": 15,
                "supporter_visit_amount": 15, "on_exceeded": "automatic"}}""";

    private GameTransportService transport;
    private GameJokerService jokers;
    private GameStateFixture state;
    private GameNotificationService notifications;
    private GameExecutionService execution;
    private GameSessionService publishedSessions;
    private int admin;

    @Override
    protected void createServices() throws Exception {
        transport = new GameTransportService(transactions, publisher);
        jokers = new GameJokerService(transactions, publisher);
        state = new GameStateFixture(transactions, mapper, publisher);
        notifications = new GameNotificationService(transactions, publisher);
        execution = new GameExecutionService(transactions,
                new GameControllerService(transactions, 30, 5, null, publisher), publisher);
        publishedSessions = new GameSessionService(transactions, mapper, publisher);
        admin = user();
    }

    @AfterEach
    void reset() throws Exception {
        scheduler.shutdown();
        execute("UPDATE tc_game_session_state SET state = 'stopped', runningkey = NULL WHERE runningkey = 1");
        clock.set(T0);
        publisher.clear();
    }

    // Fixture -----------------------------------------------------------------------------------------------

    private record Game(long session, GameMember anna, GameMember ben, GameMember carl, GameMember hunter,
                        GameMember spectator) {
    }

    /** The settings with changed values, given as (type, setting, value); a null type is a setting beside them. */
    private String rules(Object open, Object... changes) throws Exception {
        ObjectNode result = (ObjectNode) json(TRANSPORT);
        if (open != null) {
            result.set("open_reminder_minutes", mapper.valueToTree(open));
        }
        for (int i = 0; i < changes.length; i += 3) {
            result.withObject("/" + changes[i]).set((String) changes[i + 1], mapper.valueToTree(changes[i + 2]));
        }
        return result.toString();
    }

    private String document(String transportSettings) {
        return "{\"local_tz\": \"Europe/Zurich\", \"game_settings\": {\"transport\": " + transportSettings + "}}";
    }

    /**
     * A game that has run for an hour, with the reminder for long entries after {@code open} minutes (null: the
     * default): Anna and Ben (players), Carl (supporter), a hunter and a spectator.
     */
    private Game game(Object open, Object... changes) throws Exception {
        long session = sessions.create("session-" + UUID.randomUUID(), 5, 1,
                json(document(rules(open, changes)))).id();
        lease(session, EPOCH);
        clock.advance(Duration.ofHours(1));
        Game game = new Game(session, named(session, GameMember.PLAYER, "Anna"),
                named(session, GameMember.PLAYER, "Ben"), named(session, GameMember.SUPPORTER, "Carl"),
                named(session, GameMember.HUNTER, "Hugo"), named(session, GameMember.SPECTATOR, "Sam"));
        publisher.clear();
        startServer();
        return game;
    }

    private GameMember named(long session, String role, String name) throws Exception {
        GameMember member = plan(session, role, name);
        member = members.bindAccount(session, member.id(), user());
        return GameMember.SPECTATOR.equals(role) ? member : members.bindTracker(session, member.id(), device());
    }

    private GameTransportRunner runner() {
        return new GameTransportRunner(transactions, publisher);
    }

    /** Starts the game execution as the server does; a second call is a restart of the server. */
    private void startServer() {
        scheduler.shutdown();
        new TaskGameExecution(transactions, scheduler, List.of(runner(),
                new GameLiveUploadRunner(transactions, publisher, engine()),
                new GameBreakRunner(transactions, publisher))).schedule(null);
    }

    /** Time that passes while the server is down; it starts again at the end, and checks a second later. */
    private void down(long seconds) {
        scheduler.shutdown();
        clock.advance(Duration.ofSeconds(seconds));
        startServer();
    }

    private void seconds(long seconds) {
        scheduler.advance(Duration.ofSeconds(seconds));
    }

    private void stop(Game game) throws Exception {
        execute("UPDATE tc_game_controller SET state = 'free' WHERE id = 1");
        execution.change(game.session(), GameExecutionService.STOPPED, admin, null);
    }

    private void start(Game game) throws Exception {
        startGame(game.session());
        startServer();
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

    private long enter(GameMember member, String type) throws Exception {
        return transport.enter(member, new GameTransportService.Enter(type, null, null, null, key(), null,
                null, null)).entryId();
    }

    private void leave(GameMember member, long id) throws Exception {
        transport.leave(member, id, null);
    }

    private void stations(GameMember member, long id, Integer stations) throws Exception {
        Integer shown = transport.own(member).members().getFirst().entries().stream()
                .filter(entry -> entry.id() == id).findFirst().orElseThrow().stations();
        transport.changeStations(member, id, new GameTransportService.Stations(stations, shown));
    }

    private long add(Game game, GameMember member, String type, Instant from, Instant to) throws Exception {
        return transport.add(game.session(), new GameTransportService.Add(member.id(), type, time(from), time(to),
                null, key()), OPERATOR).entryId();
    }

    private GameTransport.EntryView entry(Game game, long id) throws Exception {
        return transport.overview(game.session()).entries().stream().filter(item -> item.id() == id).findFirst()
                .orElseThrow();
    }

    private void edit(Game game, long id, String type, Instant from, Instant to) throws Exception {
        GameTransport.EntryView entry = entry(game, id);
        transport.edit(game.session(), id, new GameTransportService.Edit(entry.revision(), type, time(from),
                time(to), entry.stations()), OPERATOR);
    }

    private void grant(Game game, GameMember member, String type, int quantity) throws Exception {
        jokers.changeLimit(game.session(), new GameJokerService.Change(member.id(), type, quantity, null, null),
                OPERATOR);
    }

    private void settings(Game game, Object open, Object... changes) throws Exception {
        var current = sessions.get(game.session()).settings();
        publishedSessions.updateSettings(game.session(), current.revision(), current.schemaVersion(),
                json(document(rules(open, changes))));
    }

    // What is stored, shown and told ------------------------------------------------------------------------

    private List<GameNotificationService.Entry> alerts(Game game, GameMember member) throws Exception {
        String generation = notifications.initialize(game.session()).generation();
        return notifications.list(game.session(), generation, null, 100, member).items();
    }

    private static String plain(String message) {
        return message.replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d] ", "");
    }

    /** The reminders a member was sent, oldest first, without the time in front. */
    private List<String> reminders(Game game, GameMember member) throws Exception {
        return alerts(game, member).stream()
                .filter(item -> item.type().equals(GameNotificationService.TRANSPORT_REMINDER))
                .map(item -> plain(item.message())).toList();
    }

    private void assertReminded(Game game, GameMember member, String... texts) throws Exception {
        assertEquals(List.of(texts), reminders(game, member));
    }

    private List<JsonNode> events() {
        return publisher.events.stream().filter(event -> event.category().equals(GameEvent.TRANSPORT))
                .map(GameEvent::data)
                .filter(data -> data.path("type").asText().equals(GameTransportEvents.REMINDED)).toList();
    }

    private List<String> kinds() {
        return events().stream().map(data -> data.path("kind").asText()).toList();
    }

    /** Whether each reminder about a long entry was the first of its entry. */
    private List<Boolean> firstOfTheLongOnes() {
        return events().stream().filter(data -> data.path("kind").asText().equals(LONG))
                .map(data -> data.path("first").asBoolean()).toList();
    }

    private List<Long> due(Game game) throws Exception {
        return runner().due(game.session(), clock.instant());
    }

    private long marked(String column, long entry) throws Exception {
        return number("SELECT COUNT(*) FROM tc_game_transport_entries WHERE id = ? AND " + column + " IS NOT NULL",
                entry);
    }

    // Time almost up ----------------------------------------------------------------------------------------

    @Test
    void theWarningComesTwoMinutesBeforeTheTimeIsUpAndNotASecondEarlier() throws Exception {
        Game game = game(OFF);
        long visit = enter(game.anna(), BUILDING);
        down(13 * 60 - 2);
        seconds(1);
        assertReminded(game, game.anna());
        assertEquals(List.of(), due(game));
        long revision = number("SELECT revision FROM tc_game_transport_entries WHERE id = ?", visit);
        long memberRevision = memberRevision(game.anna().id());
        long sessionRevision = revision(game.session());
        publisher.clear();
        seconds(1);

        assertReminded(game, game.anna(), BUILDING_LEFT);
        assertEquals(1, marked("endwarnedat", visit));
        // Nothing that anyone can read changed: no revision moves, and only the alert is told about.
        assertEquals(revision, number("SELECT revision FROM tc_game_transport_entries WHERE id = ?", visit));
        assertEquals(memberRevision, memberRevision(game.anna().id()));
        assertEquals(sessionRevision, revision(game.session()));
        assertEquals(List.of(), publisher.topic(GamePublisher.TRANSPORT));
        assertEquals(List.of(Set.of(game.anna().id())), publisher.topic(GamePublisher.NOTIFICATIONS).stream()
                .map(GamePublisher.Invalidation::members).toList());

        GameNotificationService.Entry alert = alerts(game, game.anna()).getFirst();
        assertEquals("user", alert.audience());
        assertEquals(game.anna().id(), alert.sourceMemberId());
        assertEquals("[14:13:00] " + BUILDING_LEFT, alert.message());
        assertEquals("[14:13:00] Gebäude: noch 2 Minuten.", alert.messageDe());
        assertEquals(1, publisher.pushes.size());
        assertEquals("Transport and buildings|" + alert.message(),
                text("SELECT CONCAT(subject, '|', message) FROM tc_game_push_outbox WHERE id = ?",
                        publisher.pushes.getFirst()));

        assertEquals(List.of(TIME), kinds());
        JsonNode event = events().getFirst();
        assertEquals(game.anna().id(), event.path("memberId").asLong());
        assertEquals("Anna", event.path("memberLabel").asText());
        assertEquals(BUILDING, event.path("entryType").asText());
        assertEquals(visit, event.path("entry").path("id").asLong());
        assertEquals(clock.instant().plusSeconds(120).toString(), event.path("entry").path("timeLimitAt").asText());
        assertTrue(event.path("first").isMissingNode());

        // Once; when the time is up, the penalty starts and nothing else.
        seconds(119);
        assertEquals(List.of(), due(game));
        seconds(2);
        assertReminded(game, game.anna(), BUILDING_LEFT);
        assertEquals(1, transport.overview(game.session()).violations().size());
    }

    @Test
    void theWarningFollowsTheLimitPerGameAndOnlyLimitsInMinutesHaveOne() throws Exception {
        Game game = game(OFF);
        // Anna used 5 of her 20 minutes already; Ben rides where there is no limit, Carl with a limit in stations.
        add(game, game.anna(), TAXI, ago(30), ago(25));
        enter(game.anna(), TAXI);
        enter(game.ben(), HITCHHIKING);
        enter(game.carl(), PT);
        down(13 * 60 - 2);
        seconds(1);
        assertReminded(game, game.anna());
        seconds(1);
        assertReminded(game, game.anna(), TAXI_LEFT);
        down(3600);
        seconds(2);
        assertReminded(game, game.anna(), TAXI_LEFT);
        assertReminded(game, game.ben());
        assertReminded(game, game.carl());
    }

    @Test
    void anExtensionBringsTheWarningAgainOnceMoreThanTwoMinutesAreLeft() throws Exception {
        Game game = game(OFF);
        long ride = enter(game.anna(), TAXI);
        down(18 * 60 - 1);
        seconds(1);
        assertReminded(game, game.anna(), TAXI_LEFT);
        // A joker that leaves exactly two minutes brings nothing new.
        seconds(60);
        grant(game, game.anna(), TAXI, 1);
        seconds(5);
        assertReminded(game, game.anna(), TAXI_LEFT);
        assertEquals(1, marked("endwarnedat", ride));
        // Five more minutes: more than two are left again. 26 minutes in all, so the next warning is due after 24.
        grant(game, game.anna(), TAXI, 5);
        assertEquals(List.of(ride), due(game));
        seconds(1);
        assertEquals(0, marked("endwarnedat", ride));
        assertEquals(List.of(), due(game));
        down(24 * 60 - 19 * 60 - 6 - 2);
        seconds(1);
        assertReminded(game, game.anna(), TAXI_LEFT);
        seconds(1);
        assertReminded(game, game.anna(), TAXI_LEFT, TAXI_LEFT);
        assertEquals(List.of(TIME, TIME), kinds());
        // Also after the time was up: more time, and a new warning before it ends again.
        seconds(125);
        assertEquals(1, transport.overview(game.session()).violations().size());
        grant(game, game.anna(), TAXI, 3);
        seconds(1);
        down(52);
        seconds(1);
        assertReminded(game, game.anna(), TAXI_LEFT, TAXI_LEFT);
        seconds(1);
        assertReminded(game, game.anna(), TAXI_LEFT, TAXI_LEFT, TAXI_LEFT);
    }

    @Test
    void anEntryThatBeganWithLessThanTwoMinutesGetsNoWarning() throws Exception {
        Game game = game(OFF, BUILDING, "supporter_visit_amount", 1);
        // Anna has 90 seconds of taxi left, Ben exactly two minutes, Carl visits of one minute.
        add(game, game.anna(), TAXI, ago(30), ago(11.5));
        add(game, game.ben(), TAXI, ago(30), ago(12));
        long short1 = enter(game.anna(), TAXI);
        long exact = enter(game.ben(), TAXI);
        long short2 = enter(game.carl(), BUILDING);
        seconds(1);
        assertReminded(game, game.ben(), TAXI_LEFT);
        assertEquals(1, marked("endwarnedat", exact));
        seconds(80);
        assertReminded(game, game.anna());
        assertReminded(game, game.carl());
        assertEquals(0, marked("endwarnedat", short1) + marked("endwarnedat", short2));
        // A joker gives Anna enough time for a warning.
        grant(game, game.anna(), TAXI, 5);
        seconds(1);
        down(90 + 300 - 81 - 120 - 3);
        seconds(2);
        assertReminded(game, game.anna(), TAXI_LEFT);
    }

    @Test
    void noWarningForATimeThatIsUpAlready() throws Exception {
        Game game = game(OFF);
        add(game, game.anna(), TAXI, ago(30), ago(5));
        enter(game.anna(), TAXI);
        // Ben's visit ran out while the server was down: the penalty starts, without a warning.
        enter(game.ben(), BUILDING);
        down(16 * 60);
        seconds(3);
        assertReminded(game, game.anna());
        assertReminded(game, game.ben());
        assertEquals(1, transport.overview(game.session()).violations().stream()
                .filter(item -> item.memberId() == game.ben().id()).count());
        assertEquals(List.of(), kinds());
    }

    @Test
    void aStopOfTheGamePausesTheTimeSoTheWarningComesLaterAndOnce() throws Exception {
        Game game = game(OFF);
        long visit = enter(game.anna(), BUILDING);
        down(600);
        stop(game);
        down(3600);
        seconds(2);
        assertEquals(List.of(), due(game));
        assertReminded(game, game.anna());
        start(game);
        // Ten minutes counted, so three more.
        down(178);
        seconds(1);
        assertReminded(game, game.anna());
        seconds(1);
        assertReminded(game, game.anna(), BUILDING_LEFT);
        // A stop after the warning moves the end far away, but no time was added.
        stop(game);
        down(3600);
        start(game);
        seconds(60);
        assertReminded(game, game.anna(), BUILDING_LEFT);
        assertEquals(1, marked("endwarnedat", visit));
    }

    // Stations missing --------------------------------------------------------------------------------------

    @Test
    void stationsAreAskedForFiveMinutesAfterTheRideOnce() throws Exception {
        Game game = game(OFF);
        long ride = enter(game.anna(), PT);
        long given = enter(game.ben(), PT);
        long entered = enter(game.carl(), PT);
        // An open ride without stations is not asked about.
        down(600);
        seconds(5);
        leave(game.anna(), ride);
        transport.leave(game.ben(), given, new GameTransportService.Leave(3, null, null));
        leave(game.carl(), entered);
        down(298);
        seconds(1);
        assertReminded(game, game.anna());
        assertEquals(List.of(), due(game));
        // Carl gives them in time.
        stations(game.carl(), entered, 2);
        long revision = number("SELECT revision FROM tc_game_transport_entries WHERE id = ?", ride);
        publisher.clear();
        seconds(1);
        assertReminded(game, game.anna(), STATIONS_TEXT);
        assertReminded(game, game.ben());
        assertReminded(game, game.carl());
        assertEquals(List.of(STATIONS), kinds());
        assertEquals(ride, events().getFirst().path("entry").path("id").asLong());
        assertEquals(PT, events().getFirst().path("entryType").asText());
        assertEquals(1, publisher.pushes.size());
        assertEquals(revision, number("SELECT revision FROM tc_game_transport_entries WHERE id = ?", ride));
        assertEquals(1, marked("stationsremindedat", ride));
        // Once per ride, also when the number is taken back again, and after a restart.
        down(600);
        seconds(2);
        stations(game.anna(), ride, 4);
        stations(game.anna(), ride, null);
        seconds(2);
        assertReminded(game, game.anna(), STATIONS_TEXT);
        assertEquals(List.of(), due(game));
    }

    @Test
    void stationsAreOnlyAskedForWhileTheyAreLimitedForThePerson() throws Exception {
        Game game = game(OFF, PT, "supporter_amount", "");
        long ride = enter(game.anna(), PT);
        long supporter = enter(game.carl(), PT);
        leave(game.anna(), ride);
        leave(game.carl(), supporter);
        settings(game, OFF, PT, "active", false, PT, "supporter_amount", "");
        down(600);
        seconds(2);
        assertReminded(game, game.anna());
        assertEquals(List.of(), due(game));
        // Switched on again: the player is asked now; the supporter has no limit.
        settings(game, OFF, PT, "supporter_amount", "");
        seconds(1);
        assertReminded(game, game.anna(), STATIONS_TEXT);
        assertReminded(game, game.carl());
        // A limit for the supporter's group: theirs is missing too.
        settings(game, OFF);
        seconds(1);
        assertReminded(game, game.carl(), STATIONS_TEXT);
    }

    @Test
    void stationsAreNotAskedForWithAnotherUnit() throws Exception {
        Game game = game(OFF, PT, "limit", "rides");
        long ride = enter(game.anna(), PT);
        leave(game.anna(), ride);
        down(600);
        seconds(2);
        assertReminded(game, game.anna());
        assertEquals(List.of(), due(game));
        // The unit cannot change while there are entries ...
        assertThrows(GameTransport.Refused.class, () -> settings(game, OFF));
        // ... and it is what counts at the moment of the check.
        Game other = game(OFF);
        leave(other.anna(), enter(other.anna(), PT));
        execute("UPDATE tc_game_session_settings SET settings = ? WHERE gamesessionid = ?",
                document(rules(OFF, PT, "limit", "minutes")), other.session());
        down(600);
        seconds(2);
        assertReminded(game, other.anna());
    }

    // Who and when not --------------------------------------------------------------------------------------

    @Test
    void nobodyWhoIsCaughtOrRetiredIsReminded() throws Exception {
        Game game = game(5);
        leave(game.ben(), enter(game.ben(), PT));
        leave(game.carl(), enter(game.carl(), PT));
        enter(game.anna(), BUILDING);
        state.apply(game.session(), List.of(new GameOperation.Catch(game.anna().id(), null)));
        state.apply(game.session(), List.of(new GameOperation.Catch(game.ben().id(), null)));
        members.retire(game.session(), game.carl().id());
        down(1200);
        seconds(2);
        for (GameMember member : List.of(game.anna(), game.ben())) {
            assertReminded(game, member);
        }
        assertEquals(List.of(), kinds());
        assertEquals(List.of(), due(game));
        // Back in the game, the stations are still missing.
        state.apply(game.session(), List.of(new GameOperation.Release(game.ben().id())));
        seconds(1);
        assertReminded(game, game.ben(), STATIONS_TEXT);
    }

    @Test
    void anOpenEntryOfSomeoneOutOfTheGameIsLeftAlone() throws Exception {
        Game game = game(5);
        long visit = enter(game.anna(), BUILDING);
        // A catch closes the entry; this is what it would look like if it had not.
        execute("INSERT INTO tc_game_catches (gamesessionid, memberid, activememberid, caughtat, actor)"
                + " VALUES (?, ?, ?, ?, 'x')", game.session(), game.anna().id(), game.anna().id(), clock.instant());
        down(14 * 60);
        assertEquals(List.of(), due(game));
        runner().run(game.session(), visit);
        assertReminded(game, game.anna());
    }

    @Test
    void whileTheGameIsStoppedNothingIsSent() throws Exception {
        Game game = game(5);
        leave(game.anna(), enter(game.anna(), PT));
        long visit = enter(game.ben(), HITCHHIKING);
        down(100);
        stop(game);
        down(3600);
        seconds(2);
        assertEquals(List.of(), due(game));
        runner().run(game.session(), visit);
        assertEquals(List.of(), kinds());
        start(game);
        seconds(1);
        // The five minutes after the ride are not paused, those of the open entry are.
        assertReminded(game, game.anna(), STATIONS_TEXT);
        assertReminded(game, game.ben());
    }

    @Test
    void afterTimeWithoutTheServerEachReminderComesOnce() throws Exception {
        Game game = game(5);
        leave(game.anna(), enter(game.anna(), PT));
        long visit = enter(game.ben(), BUILDING);
        down(14 * 60 - 1);
        seconds(1);
        assertReminded(game, game.anna(), STATIONS_TEXT);
        // Two intervals of the open entry passed, and the warning was due a minute ago: one of each.
        assertReminded(game, game.ben(), "Building: 1 minute left.",
                "You have been in a building since 14:00. Did you forget to leave?");
        down(1);
        seconds(1);
        assertReminded(game, game.anna(), STATIONS_TEXT);
        assertEquals("[14:14:00] Bitte trag die Stationen deiner Fahrt um 14:00 nach.",
                alerts(game, game.anna()).getLast().messageDe());
        assertEquals(List.of(STATIONS, TIME, LONG), kinds());
        assertEquals(1, marked("openremindedat", visit));
    }

    // Open for a long time ----------------------------------------------------------------------------------

    @Test
    void aLongOpenEntryIsRemindedOfAtTheIntervalAndOnlyTheFirstTimeForTheOperator() throws Exception {
        Game game = game(null);
        long ride = enter(game.anna(), HITCHHIKING);
        String text = "You have been hitchhiking since 14:00. Did you forget to leave?";
        for (int i = 1; i <= 3; i++) {
            down(30 * 60 - 2);
            seconds(1);
            assertEquals(i - 1, reminders(game, game.anna()).size());
            assertEquals(List.of(), due(game));
            seconds(1);
            assertEquals(i, reminders(game, game.anna()).size());
        }
        assertReminded(game, game.anna(), text, text, text);
        assertEquals(List.of(LONG, LONG, LONG), kinds());
        assertEquals(List.of(true, false, false), firstOfTheLongOnes());
        assertEquals(ride, events().getFirst().path("entry").path("id").asLong());
        leave(game.anna(), ride);
        down(3600);
        seconds(2);
        assertReminded(game, game.anna(), text, text, text);
    }

    @Test
    void theTextNamesWhereThePersonIs() throws Exception {
        Game game = game(5, BUILDING, "player_visit_amount", 60, TAXI, "player_amount", 60);
        enter(game.anna(), PT);
        enter(game.ben(), TAXI);
        enter(game.carl(), BUILDING);
        down(299);
        seconds(1);
        assertReminded(game, game.anna(), "You have been on public transport since 14:00. Did you forget to leave?");
        assertReminded(game, game.ben(), "You have been in a taxi since 14:00. Did you forget to leave?");
        assertReminded(game, game.carl(), "You have been in a building since 14:00. Did you forget to leave?");
        assertEquals("[14:05:00] Du bist seit 14:00 mit dem ÖV unterwegs. Hast du vergessen, dich auszutragen?",
                alerts(game, game.anna()).getLast().messageDe());
        assertEquals("[14:05:00] Du bist seit 14:00 im Taxi unterwegs. Hast du vergessen, dich auszutragen?",
                alerts(game, game.ben()).getLast().messageDe());
        assertEquals("[14:05:00] Du bist seit 14:00 in einem Gebäude. Hast du vergessen, dich auszutragen?",
                alerts(game, game.carl()).getLast().messageDe());
    }

    @Test
    void theIntervalCountsTheTimeInWhichTheGameRanAndFollowsTheSetting() throws Exception {
        Game game = game(30);
        enter(game.anna(), HITCHHIKING);
        down(20 * 60);
        stop(game);
        down(7200);
        start(game);
        seconds(1);
        assertReminded(game, game.anna());
        down(10 * 60 - 3);
        seconds(1);
        assertReminded(game, game.anna());
        seconds(1);
        assertEquals(1, reminders(game, game.anna()).size());
        // Switched off, and then a shorter interval, counted from the last reminder.
        settings(game, OFF);
        down(3600);
        seconds(2);
        assertEquals(List.of(), due(game));
        settings(game, 10);
        seconds(1);
        assertEquals(2, reminders(game, game.anna()).size());
        down(10 * 60 - 2);
        seconds(1);
        assertEquals(2, reminders(game, game.anna()).size());
        seconds(1);
        assertEquals(3, reminders(game, game.anna()).size());
    }

    // Together with penalties and corrections ---------------------------------------------------------------

    @Test
    void aPenaltyAndAReminderInTheSameSecondAreBothSent() throws Exception {
        Game game = game(15);
        long visit = enter(game.anna(), BUILDING);
        down(13 * 60 - 1);
        seconds(1);
        down(119);
        publisher.clear();
        seconds(1);
        List<String> types = publisher.events.stream().map(event -> event.data().path("type").asText()).toList();
        assertEquals(List.of("exceeded", "started", "reminded"), types.subList(0, 3));
        assertEquals(List.of(LONG), kinds());
        // The limit comes first; no warning that it is almost up.
        assertEquals(List.of(BUILDING_LEFT,
                "Building: 16 of 15 min per visit. A live ping to the hunters started. It ends when you leave.",
                "You have been in a building since 14:00. Did you forget to leave?"),
                alerts(game, game.anna()).stream().map(item -> plain(item.message())).toList());
        assertEquals(1, marked("openremindedat", visit));
    }

    @Test
    void correctedTimesBringTheWarningAgainOnlyWithMoreTimeAndKeepTheOtherNotes() throws Exception {
        Game game = game(10);
        long visit = enter(game.anna(), BUILDING);
        down(13 * 60 - 1);
        seconds(1);
        assertReminded(game, game.anna(), BUILDING_LEFT,
                "You have been in a building since 14:00. Did you forget to leave?");
        // A little earlier: still within the two minutes, nothing new.
        edit(game, visit, BUILDING, entry(game, visit).enteredAt().minusSeconds(30), null);
        seconds(2);
        assertEquals(2, reminders(game, game.anna()).size());
        assertEquals(1, marked("endwarnedat", visit));
        // Entered five minutes later: more time again, and the warning comes again. The reminder for the long entry
        // still follows the last one, not the new start.
        edit(game, visit, BUILDING, entry(game, visit).enteredAt().plusSeconds(330), null);
        seconds(1);
        assertEquals(0, marked("endwarnedat", visit));
        assertEquals(1, marked("openremindedat", visit));
        down(5 * 60);
        seconds(5);
        assertEquals(2, reminders(game, game.anna()).stream().filter(BUILDING_LEFT::equals).count());
        // The last one came 13 minutes after the old start, so the next one comes 23 minutes after it.
        down(23 * 60 - (18 * 60 + 8) - 2);
        seconds(1);
        assertEquals(List.of(true), firstOfTheLongOnes());
        seconds(1);
        assertEquals(List.of(true, false), firstOfTheLongOnes());
    }

    @Test
    void aChangedTypeWarnsForItsOwnLimit() throws Exception {
        Game game = game(10, TAXI, "player_amount", 14);
        long visit = enter(game.anna(), BUILDING);
        down(13 * 60 - 1);
        seconds(1);
        assertEquals(2, reminders(game, game.anna()).size());
        // As a taxi ride it has less than a minute left: the warning for that limit is new, the others stay.
        edit(game, visit, TAXI, entry(game, visit).enteredAt(), null);
        assertEquals(0, marked("endwarnedat", visit));
        assertEquals(1, marked("openremindedat", visit));
        seconds(2);
        assertEquals("Taxi: 1 minute left.", reminders(game, game.anna()).getLast());
        assertEquals(3, reminders(game, game.anna()).size());
    }

    @Test
    void aCorrectedRideIsNotAskedAboutItsStationsAgain() throws Exception {
        Game game = game(OFF);
        long ride = enter(game.anna(), PT);
        down(60);
        leave(game.anna(), ride);
        down(300);
        seconds(1);
        assertReminded(game, game.anna(), STATIONS_TEXT);
        Instant from = entry(game, ride).enteredAt();
        Instant to = entry(game, ride).leftAt();
        edit(game, ride, PT, from, to.minusSeconds(10));
        edit(game, ride, TAXI, from, to);
        edit(game, ride, PT, from, to);
        seconds(2);
        assertReminded(game, game.anna(), STATIONS_TEXT);
        // A ride that an operator adds is new: asked about once, five minutes after it was left.
        long added = add(game, game.ben(), PT, ago(4), ago(3));
        down(100);
        seconds(1);
        assertReminded(game, game.ben());
        down(20);
        seconds(1);
        assertEquals(1, reminders(game, game.ben()).size());
        assertEquals(1, marked("stationsremindedat", added));
    }

    // Nothing to do, and the Tool's own reminder ------------------------------------------------------------

    @Test
    void nothingIsDueWithoutSomethingToDo() throws Exception {
        Game game = game(null);
        assertEquals(List.of(), due(game));
        long ride = enter(game.anna(), PT);
        long visit = enter(game.ben(), BUILDING);
        assertEquals(List.of(), due(game));
        down(60);
        leave(game.anna(), ride);
        assertEquals(List.of(), due(game));
        down(299);
        clock.advance(Duration.ofSeconds(1));
        assertEquals(List.of(ride), due(game));
        seconds(1);
        assertEquals(List.of(), due(game));
        leave(game.ben(), visit);
        down(7200);
        assertEquals(List.of(), due(game));
    }

    @Test
    void theToolSendsAReminderToAPlayerOrSupporterAboutThemselves() throws Exception {
        Game game = game(OFF);
        String generation = notifications.initialize(game.session()).generation();
        String text = "[14:00:00] Are you in a vehicle? Please register your ride.";
        for (GameMember member : List.of(game.anna(), game.carl())) {
            assertTrue(notifications.create(game.session(), generation, new GameNotificationService.Alert(key(),
                    "transportReminder", "user", clock.instant().toString(), "Europe/Zurich", text, null, member.id(),
                    member.id())).created());
            assertReminded(game, member, "Are you in a vehicle? Please register your ride.");
        }
        for (GameMember member : List.of(game.hunter(), game.spectator())) {
            assertStatus(400, () -> notifications.create(game.session(), generation,
                    new GameNotificationService.Alert(key(), "transportReminder", "user",
                            clock.instant().toString(), "Europe/Zurich", text, null, member.id(), member.id())));
        }
        assertStatus(400, () -> notifications.create(game.session(), generation, new GameNotificationService.Alert(
                key(), "transportReminder", "user", clock.instant().toString(), "Europe/Zurich", text, null,
                game.anna().id(), game.ben().id())));
        assertStatus(400, () -> notifications.create(game.session(), generation, new GameNotificationService.Alert(
                key(), "transportReminder", "session", clock.instant().toString(), "Europe/Zurich", text, null, null,
                null)));
    }

}
