package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.traccar.schedule.TaskGameExecution;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What happens when a limit of transport and buildings is exceeded (plan 5.5): the 14 rules for violations and penalty
 * live pings, the check every second, what each role sees and is told, breaks, joker fakes, stops of the game and of
 * the server, the operators' decisions and the events. Driven by {@link TaskGameExecution} on virtual time. Runs on H2
 * ({@link GameTransportPenaltiesH2Test}) and MySQL ({@link GameTransportPenaltiesMySqlTest}).
 */
public abstract class GameTransportPenaltiesTest extends GameTestBase {

    private static final String PT = GameTransport.PUBLIC_TRANSPORT;
    private static final String TAXI = GameTransport.TAXI;
    private static final String BUILDING = GameTransport.BUILDING;
    private static final String AUTOMATIC = GameTransport.AUTOMATIC;
    private static final String WAITING = GameTransport.WAITING;
    private static final String PENALIZED = GameTransport.PENALIZED;
    private static final String OPERATOR = "Olga";
    private static final long EPOCH = 7;

    /** Stations and minutes with automatic penalties, rides on which an operator decides. */
    private static final String TRANSPORT = """
            {"publicTransport": {"active": true, "limit": "stations", "player_amount": 9, "supporter_amount": 9,
                "on_exceeded": "automatic", "penalty_interval_seconds": 5},
             "taxi": {"active": true, "limit": "rides", "player_amount": 1, "supporter_amount": 1,
                "on_exceeded": "operator", "penalty_interval_seconds": 5},
             "hitchhiking": {"active": true, "limit": "unlimited"},
             "building": {"active": true, "limit": "minutes", "player_amount": 30, "player_visit_amount": 15,
                "on_exceeded": "automatic", "penalty_interval_seconds": 5}}""";

    private GameTransportService transport;
    private GameJokerService jokers;
    private GameStateFixture state;
    private GameEffectsService effects;
    private GameStatusService status;
    private GameNotificationService notifications;
    private GameExecutionService execution;
    private GameControllerService controller;
    private GameSessionService publishedSessions;
    private GameLiveUploadRunner liveUploads;
    private int admin;

    @Override
    protected void createServices() throws Exception {
        transport = new GameTransportService(transactions, publisher);
        jokers = new GameJokerService(transactions, publisher);
        state = new GameStateFixture(transactions, mapper, publisher);
        effects = effectsService();
        status = new GameStatusService(transactions);
        notifications = new GameNotificationService(transactions, publisher);
        controller = new GameControllerService(transactions, 30, 5, null, publisher);
        execution = new GameExecutionService(transactions, controller, publisher);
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

    /** Transport settings with changed values, given as (type, setting, value). */
    private String rules(Object... changes) throws Exception {
        ObjectNode result = (ObjectNode) json(TRANSPORT);
        for (int i = 0; i < changes.length; i += 3) {
            result.withObject("/" + changes[i]).set((String) changes[i + 1], mapper.valueToTree(changes[i + 2]));
        }
        return result.toString();
    }

    /**
     * A game that has run for an hour: Anna and Ben (players), Carl (supporter), a hunter and a spectator, with
     * mirrors to the hunters and the players, and the positions of everyone's own tracker.
     */
    private Game game(Object... changes) throws Exception {
        long session = sessions.create("session-" + UUID.randomUUID(), 5, 1, json("{\"local_tz\": \"Europe/Zurich\","
                + " \"game_settings\": {\"transport\": " + rules(changes) + "}}")).id();
        lease(session, EPOCH);
        clock.advance(Duration.ofHours(1));
        long group = insert("INSERT INTO tc_groups (name) VALUES ('Tschugger')");
        execute("INSERT INTO tc_game_session_groups (gamesessionid, groupid, purpose, state)"
                + " VALUES (?, ?, 'hunter', 'active')", session, group);
        Game game = new Game(session, named(session, GameMember.PLAYER, "Anna"),
                named(session, GameMember.PLAYER, "Ben"), named(session, GameMember.SUPPORTER, "Carl"),
                named(session, GameMember.HUNTER, "Hugo"), named(session, GameMember.SPECTATOR, "Sam"));
        for (GameMember member : List.of(game.anna(), game.ben(), game.carl())) {
            for (String role : List.of(GameMember.HUNTER, GameMember.PLAYER)) {
                resources.addMirror(session, device(), member.id(), role, null);
            }
            trackerPosition(member.trackerId(), 46.0, 7.0, clock.instant());
        }
        publisher.clear();
        startServer();
        return game;
    }

    private GameMember named(long session, String role, String name) throws Exception {
        GameMember member = plan(session, role, name);
        member = members.bindAccount(session, member.id(), user());
        return GameMember.SPECTATOR.equals(role) ? member : members.bindTracker(session, member.id(), device());
    }

    /** Starts the game execution as the server does; a second call is a restart of the server. */
    private void startServer() {
        scheduler.shutdown();
        liveUploads = new GameLiveUploadRunner(transactions, publisher, engine());
        new TaskGameExecution(transactions, scheduler, List.of(new GameTransportRunner(transactions, publisher),
                liveUploads, new GameBreakRunner(transactions, publisher))).schedule(null);
    }

    /** Time that passes while the server is down; it starts again at the end. */
    private void down(Duration time) {
        scheduler.shutdown();
        clock.advance(time);
        startServer();
    }

    private void seconds(long seconds) {
        scheduler.advance(Duration.ofSeconds(seconds));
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

    private long enter(GameMember member, String type, Integer stations, Instant at,
                       GameTransportService.LeaveFirst leave) throws Exception {
        return transport.enter(member, new GameTransportService.Enter(type, stations, time(at), null, key(), leave,
                        null, null))
                .entryId();
    }

    private long enter(GameMember member, String type, Integer stations) throws Exception {
        return enter(member, type, stations, null, null);
    }

    private void stations(GameMember member, long id, int stations) throws Exception {
        Integer shown = transport.own(member).members().getFirst().entries().stream()
                .filter(entry -> entry.id() == id).findFirst().orElseThrow().stations();
        transport.changeStations(member, id, new GameTransportService.Stations(stations, shown));
    }

    private void leave(GameMember member, long id) throws Exception {
        transport.leave(member, id, null);
    }

    private long add(Game game, GameMember member, String type, Instant from, Instant to, Integer stations)
            throws Exception {
        return transport.add(game.session(), new GameTransportService.Add(member.id(), type, time(from), time(to),
                stations, key()), OPERATOR).entryId();
    }

    private GameTransport.EntryView entry(Game game, long id) throws Exception {
        return transport.overview(game.session()).entries().stream().filter(item -> item.id() == id).findFirst()
                .orElseThrow();
    }

    /** An operator saves an entry with other times or stations. */
    private void edit(Game game, long id, Instant from, Instant to, Integer stations, String operator)
            throws Exception {
        GameTransport.EntryView entry = entry(game, id);
        transport.edit(game.session(), id, new GameTransportService.Edit(entry.revision(), entry.type(), time(from),
                time(to), stations), operator);
    }

    private void delete(Game game, long id) throws Exception {
        transport.delete(game.session(), id, entry(game, id).revision(), OPERATOR);
    }

    private void grant(Game game, GameMember member, String type, int quantity) throws Exception {
        jokers.changeLimit(game.session(), new GameJokerService.Change(member.id(), type, quantity, null, null),
                OPERATOR);
    }

    private void settings(Game game, Object... changes) throws Exception {
        var current = sessions.get(game.session()).settings();
        publishedSessions.updateSettings(game.session(), current.revision(), current.schemaVersion(),
                json("{\"local_tz\": \"Europe/Zurich\", \"game_settings\": {\"transport\": " + rules(changes)
                        + "}}"));
    }

    private void penalize(Game game, GameTransport.Violation violation, Integer seconds) throws Exception {
        transport.penalize(game.session(), violation.id(), new GameTransportService.Penalty(5, seconds), OPERATOR);
    }

    private void tool(Game game, GameOperation... operations) throws Exception {
        effects.apply(game.session(), EPOCH, new GameEffectsService.Delivery("delivery-" + key(),
                List.of(operations), null, null, null, null, null, null));
    }

    private static GameOperation.LiveUploadStarted manual(GameMember member, Instant deadline) {
        return new GameOperation.LiveUploadStarted(GameState.MANUAL, member.id(), null, true, false, false, 5,
                time(deadline), "Left the zone", null, null, null, null, null);
    }

    // What is stored, shown and told ------------------------------------------------------------------------

    private List<GameTransport.Violation> violations(Game game) throws Exception {
        return transactions.read(transaction -> GameTransportRepository.violations(transaction, game.session()))
                .stream().sorted(java.util.Comparator.comparingLong(GameTransport.Violation::id)).toList();
    }

    private GameTransport.Violation violation(Game game) throws Exception {
        List<GameTransport.Violation> violations = violations(game);
        assertEquals(1, violations.size(), violations.toString());
        return violations.getFirst();
    }

    private static void assertViolation(GameTransport.Violation violation, Long entry, String scope, long used,
                                        long allowed, String cause, String decision, String expected) {
        assertEquals(List.of(String.valueOf(entry), scope, used, allowed, cause, decision, expected),
                List.of(String.valueOf(violation.entryId()), violation.scope(), violation.used(),
                        violation.allowed(), violation.cause(), violation.decision(), violation.state()));
    }

    /** Every penalty of a session, also ended ones, oldest first. */
    private List<GameState.LiveUpload> penalties(Game game) throws Exception {
        return transactions.read(transaction -> GameStateRepository.uploads(transaction, game.session())).stream()
                .filter(item -> GameState.PENALTY.equals(item.purpose()))
                .sorted(java.util.Comparator.comparingLong(GameState.LiveUpload::id)).toList();
    }

    private List<GameState.LiveUpload> running(Game game) throws Exception {
        return penalties(game).stream().filter(GameState.LiveUpload::active).toList();
    }

    private GameState.LiveUpload penalty(Game game) throws Exception {
        List<GameState.LiveUpload> penalties = penalties(game);
        assertEquals(1, penalties.size(), penalties.toString());
        return penalties.getFirst();
    }

    private long mirror(Game game, GameMember source, String role) throws Exception {
        return transactions.read(transaction -> GameResourceRepository.mirrorByRoute(transaction, game.session(),
                source.id(), role, null).orElseThrow().deviceId());
    }

    /** How many positions of a member the hunters received. */
    private long received(Game game, GameMember member) throws Exception {
        return number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?",
                mirror(game, member, GameMember.HUNTER));
    }

    private List<GameEvent> events(String category) {
        return publisher.events.stream().filter(event -> event.category().equals(category)).toList();
    }

    private List<JsonNode> events(String category, String type) {
        return events(category).stream().map(GameEvent::data)
                .filter(data -> data.path("type").asText().equals(type)).toList();
    }

    private static List<String> types(List<GameEvent> events) {
        return events.stream().map(event -> event.data().path("type").asText()).toList();
    }

    /** The texts a member was told, oldest first, without the time in front. */
    private List<String> told(Game game, GameMember member) throws Exception {
        String generation = notifications.initialize(game.session()).generation();
        return notifications.list(game.session(), generation, null, 100, member).items().stream()
                .map(item -> item.message().replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d] ", "")).toList();
    }

    private void assertToldInGerman(Game game, GameMember member, String... texts) throws Exception {
        String generation = notifications.initialize(game.session()).generation();
        assertEquals(List.of(texts), notifications.list(game.session(), generation, null, 100, member).items()
                .stream().map(item -> item.messageDe().replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d] ", "")).toList());
    }

    private void assertTold(Game game, GameMember member, String... texts) throws Exception {
        assertEquals(List.of(texts), told(game, member));
    }

    private GameStatus.PlayerView player(GameMember member) throws Exception {
        return (GameStatus.PlayerView) status.status(member.userId()).status();
    }

    private List<GameStatus.OwnLive> live(GameMember member) throws Exception {
        return player(member).live();
    }

    private List<GameStatus.LiveShare> shares(Game game) throws Exception {
        return ((GameStatus.HunterView) status.status(game.hunter().userId()).status()).liveShares();
    }

    /** Whose game status was invalidated. */
    private Set<Long> statusTargets() {
        Set<Long> result = new java.util.TreeSet<>();
        publisher.topic(GamePublisher.STATUS).forEach(item -> result.addAll(item.members()));
        return result;
    }

    private String refused(Executable call) throws Exception {
        long violations = number("SELECT COUNT(*) FROM tc_game_transport_violations WHERE state = 'waiting'");
        long uploads = number("SELECT COUNT(*) FROM tc_game_live_uploads");
        String code = assertThrows(GameTransport.Refused.class, call).errors().getFirst().code();
        assertEquals(violations, number("SELECT COUNT(*) FROM tc_game_transport_violations"
                + " WHERE state = 'waiting'"));
        assertEquals(uploads, number("SELECT COUNT(*) FROM tc_game_live_uploads"));
        return code;
    }

    private static final String TEN = "Public transport: 10 of 9 stations. A live ping to Tschugger started."
            + " It ends when you leave.";
    private static final String ENDED = "The live ping to Tschugger has ended.";
    private static final String PING = "Live ping from Anna: Penalty: public transport.";
    private static final String PING_ENDED = "The penalty live ping from Anna has ended.";

    // Live moments (rules 1 to 3) ---------------------------------------------------------------------------

    @Test
    void rule2AnAutomaticPenaltyStartsWithTheTapThatExceedsTheLimit() throws Exception {
        Game game = game();
        long revision = memberRevision(game.anna().id());
        long ride = enter(game.anna(), PT, 9);
        assertEquals(List.of(), violations(game));
        publisher.clear();
        stations(game.anna(), ride, 10);

        GameTransport.Violation violation = violation(game);
        assertViolation(violation, ride, "game", 10, 9, "stations", AUTOMATIC, PENALIZED);
        assertEquals(clock.instant(), violation.occurredAt());
        assertNull(violation.decidedBy());
        assertNull(violation.clearedAt());
        GameState.LiveUpload upload = penalty(game);
        assertEquals(violation.liveUploadId(), upload.id());
        assertTrue(upload.active());
        assertEquals(List.of("hunters"), upload.audiences());
        assertEquals(5, upload.intervalSeconds());
        assertNull(upload.deadline());
        assertEquals("Penalty: public transport", upload.reason());
        assertEquals(clock.instant(), upload.startedAt());
        assertEquals(violation, transport.overview(game.session()).violations().getFirst());

        // The events of the tap, in one batch: the change, the excess, the live ping.
        assertEquals(List.of("changed", "exceeded", "started"), types(publisher.events));
        assertEquals(1, publisher.eventBatches.size());
        JsonNode exceeded = events(GameEvent.TRANSPORT, "exceeded").getFirst();
        assertEquals(game.anna().id(), exceeded.path("memberId").asLong());
        assertEquals("Anna", exceeded.path("memberLabel").asText());
        assertEquals(PT, exceeded.path("entryType").asText());
        assertEquals(upload.id(), exceeded.path("violation").path("liveUploadId").asLong());
        assertEquals(10, exceeded.path("violation").path("used").asInt());
        assertEquals("game", exceeded.path("violation").path("scope").asText());
        assertEquals(clock.instant().toString(), exceeded.path("violation").path("occurredAt").asText());
        assertEquals(ride, exceeded.path("entry").path("id").asLong());
        assertEquals(entry(game, ride).overFrom().toString(), exceeded.path("entry").path("overFrom").asText());
        JsonNode started = events(GameEvent.LIVE, GameLiveEvents.STARTED).getFirst();
        assertEquals("penalty", started.path("purpose").asText());
        assertEquals(PT, started.path("penaltyType").asText());
        assertEquals("Penalty: public transport", started.path("reason").asText());
        assertEquals(List.of("hunters"), GameVectors.strings(started.get("audiences")));

        // The status of everyone who sees it changed; the hunters' and spectators' too, other participants' not.
        assertEquals(Set.of(game.anna().id(), game.hunter().id(), game.spectator().id()), statusTargets());

        // The person sees and is told it at once, the hunters with the first position, within a second.
        assertEquals(List.of(new GameStatus.OwnLive("penalty", List.of("hunters"), null, "Penalty: public transport",
                PT, "stations", "game")), live(game.anna()));
        assertTold(game, game.anna(), TEN);
        assertTold(game, game.hunter());
        assertEquals(0, received(game, game.anna()));
        seconds(1);
        assertEquals(1, received(game, game.anna()));
        assertTold(game, game.hunter(), PING);
        assertTold(game, game.spectator(), PING);
        assertEquals(List.of(new GameStatus.LiveShare(game.anna().id(), "Player 1", null, "penalty",
                "Penalty: public transport", null, PT)), shares(game));
        var spectator = (GameStatus.SpectatorView) status.status(game.spectator().userId()).status();
        assertEquals(List.of(new GameStatus.LiveShare(game.anna().id(), "Anna", null, "penalty",
                "Penalty: public transport", List.of("hunters"), PT)), spectator.liveShares());
        // It follows its interval; nobody is told twice.
        seconds(5);
        assertEquals(2, received(game, game.anna()));
        assertTold(game, game.hunter(), PING);
        // Other participants see and hear nothing, and hunters learn no numbers.
        for (GameMember other : List.of(game.ben(), game.carl())) {
            assertTold(game, other);
            JsonNode view = mapper.valueToTree(status.status(other.userId()));
            assertFalse(view.toString().toLowerCase().contains("penalty"), view.toString());
        }
        String hunter = mapper.valueToTree(status.status(game.hunter().userId())).toString();
        assertFalse(hunter.contains("stations") || hunter.contains("penaltyScope"), hunter);
        // The state revision that hunter requests carry says nothing about it.
        assertEquals(revision, memberRevision(game.anna().id()));
        assertEquals(Set.of(), publisher.topic(GamePublisher.TRANSPORT).stream()
                .flatMap(item -> item.members().stream()).filter(id -> id != game.anna().id()
                        && id != game.spectator().id()).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void rule2EnteringAboveTheLimitStartsThePenaltyAndTheSameTapAgainDoesNothing() throws Exception {
        Game game = game();
        String key = key();
        var tap = new GameTransportService.Enter(PT, 12, null, null, key, null, null, null);
        long ride = transport.enter(game.anna(), tap).entryId();
        assertViolation(violation(game), ride, "game", 12, 9, "enter", AUTOMATIC, PENALIZED);
        assertNull(violation(game).changeDetail().get("before").textValue());
        assertTrue(violation(game).changeDetail().get("before").isNull());
        publisher.clear();
        transport.enter(game.anna(), tap);
        assertEquals(1, violations(game).size());
        assertEquals(1, penalties(game).size());
        assertEquals(List.of(), publisher.events);
        assertEquals(List.of(), publisher.pushes);
        seconds(2);
        assertEquals(1, violations(game).size());
    }

    @Test
    void rule1AnOpenEntryWithAnUnclearedViolationGetsNoSecondOne() throws Exception {
        Game game = game(PT, "limit", "stations");
        long ride = enter(game.anna(), PT, 10);
        stations(game.anna(), ride, 11);
        stations(game.anna(), ride, 14);
        assertEquals(1, violations(game).size());
        assertEquals(10, violation(game).used());
        leave(game.anna(), ride);
        // A visit above both of its limits has one violation and one live ping: 20 minutes were used before.
        add(game, game.ben(), BUILDING, ago(59), ago(49), null);
        add(game, game.ben(), BUILDING, ago(45), ago(35), null);
        long visit = enter(game.ben(), BUILDING, null, ago(9.9), null);
        seconds(10);
        List<GameTransport.Violation> violations = violations(game);
        assertEquals(2, violations.size());
        assertViolation(violations.getLast(), visit, "game", 1800, 1800, "time", AUTOMATIC, PENALIZED);
        down(Duration.ofMinutes(6));
        seconds(2);
        assertEquals(2, violations(game).size());
        assertEquals(1, running(game).size());
    }

    @Test
    void rule3WithTheSettingOperatorTheViolationWaitsForADecision() throws Exception {
        Game game = game();
        leave(game.anna(), enter(game.anna(), TAXI, null, ago(5), null));
        publisher.clear();
        long ride = enter(game.anna(), TAXI, null);
        GameTransport.Violation violation = violation(game);
        assertViolation(violation, ride, "game", 2, 1, "enter", "operator", WAITING);
        assertNull(violation.liveUploadId());
        assertEquals(List.of("entered", "exceeded"), types(publisher.events));
        seconds(3);
        assertEquals(List.of(), penalties(game));
        assertEquals(0, received(game, game.anna()));
        assertTold(game, game.anna());
        assertEquals(List.of(), live(game.anna()));
        // Someone inside whose time is up waits as well.
        settings(game, BUILDING, "on_exceeded", "operator");
        long visit = enter(game.ben(), BUILDING, null, ago(14.99), null);
        seconds(1);
        assertViolation(violations(game).getLast(), visit, "visit", 901, 900, "time", "operator", WAITING);
        assertEquals(List.of(), penalties(game));
    }

    // The check every second --------------------------------------------------------------------------------

    @Test
    void theTimeOfAnOpenVisitIsUpAtTheLimitAndThePenaltyStartsWithinTheSecond() throws Exception {
        Game game = game();
        Instant entered = clock.instant().minusSeconds(15 * 60).plusMillis(2500);
        long visit = enter(game.anna(), BUILDING, null, entered, null);
        publisher.clear();
        seconds(2);
        assertEquals(List.of(), violations(game));
        seconds(1);
        GameTransport.Violation violation = violation(game);
        assertViolation(violation, visit, "visit", 901, 900, "time", AUTOMATIC, PENALIZED);
        // The limit was exceeded between two checks; the live ping starts and ticks with the check that finds it.
        assertEquals(entered.plusSeconds(15 * 60), violation.occurredAt());
        assertNull(violation.changeDetail());
        assertEquals(clock.instant(), penalty(game).startedAt());
        assertEquals(1, received(game, game.anna()));
        JsonNode exceeded = events(GameEvent.TRANSPORT, "exceeded").getFirst();
        assertEquals("time", exceeded.path("violation").path("cause").asText());
        assertEquals(visit, exceeded.path("entry").path("id").asLong());
        assertEquals(entered.plusSeconds(15 * 60).toString(), exceeded.path("entry").path("overFrom").asText());
        // The visit began with its full time, so the first check warned in the seconds that were left.
        assertTold(game, game.anna(), "Building: 1 minute left.", "Building: 16 of 15 min per visit. A live ping to"
                + " Tschugger started. It ends when you leave.");
        assertTold(game, game.hunter(), "Live ping from Anna: Penalty: building.");
        assertEquals("visit", live(game.anna()).getFirst().penaltyScope());
        seconds(3);
        assertEquals(1, violations(game).size());
        assertEquals(1, penalties(game).size());
    }

    @Test
    void aLimitExceededWhileTheServerWasDownIsFoundWithTheFirstCheck() throws Exception {
        Game game = game();
        Instant entered = ago(10);
        enter(game.anna(), BUILDING, null, entered, null);
        // Ben leaves before the server is back: his saved tap says when, and an operator decides.
        long left = enter(game.ben(), BUILDING, null, ago(10), null);
        scheduler.shutdown();
        clock.advance(Duration.ofMinutes(8));
        transport.leave(game.ben(), left, new GameTransportService.Leave(null, ago(1).toString(), null));
        startServer();
        seconds(1);
        List<GameTransport.Violation> violations = violations(game);
        assertEquals(2, violations.size());
        GameTransport.Violation ben = violations.getFirst();
        assertViolation(ben, left, "visit", 1020, 900, "time", "operator", WAITING);
        GameTransport.Violation anna = violations.getLast();
        assertEquals(entered.plusSeconds(900), anna.occurredAt());
        assertEquals(PENALIZED, anna.state());
        assertEquals(clock.instant(), penalty(game).startedAt());
        assertEquals(1, received(game, game.anna()));
        assertEquals(0, received(game, game.ben()));
    }

    @Test
    void aSavedTapThatArrivesAfterItsTimeWasUpStartsThePenaltyAtOnce() throws Exception {
        Game game = game();
        long visit = enter(game.anna(), BUILDING, null, ago(16), null);
        assertViolation(violation(game), visit, "visit", 960, 900, "time", AUTOMATIC, PENALIZED);
        assertEquals(ago(1), violation(game).occurredAt());
        assertEquals(clock.instant(), penalty(game).startedAt());
        // Nothing left of the limit per game: exceeded by entering.
        add(game, game.ben(), BUILDING, ago(59), ago(29), null);
        long second = enter(game.ben(), BUILDING, null, ago(2), null);
        assertViolation(violations(game).getLast(), second, "game", 1920, 1800, "enter", AUTOMATIC, PENALIZED);
        assertEquals(clock.instant(), violations(game).getLast().occurredAt());
    }

    @Test
    void aRestartOfTheServerNeitherLosesNorRepeatsAPenalty() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        assertEquals(1, received(game, game.anna()));
        down(Duration.ofSeconds(30));
        seconds(1);
        assertEquals(2, received(game, game.anna()));
        assertTold(game, game.anna(), TEN);
        assertTold(game, game.hunter(), PING);
        // Someone who left while the server was up again gets no penalty.
        leave(game.anna(), ride);
        down(Duration.ofSeconds(30));
        seconds(2);
        assertEquals(List.of(), running(game));
        assertEquals(1, penalties(game).size());
        assertTold(game, game.anna(), TEN, ENDED);
        assertTold(game, game.hunter(), PING, PING_ENDED);
    }

    @Test
    void twoThingsAtTheSameMomentMakeOneViolationAndOneLivePing() throws Exception {
        Game game = game();
        // Leaving in the second in which the time is up, before and after the check of that second.
        Instant entered = ago(15).plusSeconds(1);
        long first = enter(game.anna(), BUILDING, null, entered, null);
        long second = enter(game.ben(), BUILDING, null, entered, null);
        clock.advance(Duration.ofSeconds(1));
        leave(game.anna(), first);
        seconds(0);
        leave(game.ben(), second);
        seconds(2);
        // Exactly the allowed minutes are within the limit for someone who left.
        assertEquals(List.of(), violations(game).stream().filter(item -> item.memberId() == game.anna().id()).toList());
        assertEquals(1, penalties(game).size());
        assertEquals(GameTransportPenalties.LEFT, penalty(game).endReason());
        assertEquals(1, violations(game).size());

        // The check of the runner and a tap at the same time, on two threads.
        for (int i = 0; i < 3; i++) {
            Game other = game();
            long visit = enter(other.anna(), BUILDING, null, ago(14.9), null);
            clock.advance(Duration.ofSeconds(10));
            GameTransportRunner runner = new GameTransportRunner(transactions, publisher);
            assertEquals(List.of(visit), runner.due(other.session(), clock.instant()));
            CyclicBarrier barrier = new CyclicBarrier(2);
            boolean leaves = i > 0;
            Callable<Object> check = () -> {
                barrier.await();
                runner.run(other.session(), visit);
                return null;
            };
            Callable<Object> tap = () -> {
                barrier.await();
                if (leaves) {
                    leave(other.anna(), visit);
                } else {
                    runner.run(other.session(), visit);
                }
                return null;
            };
            try (var executor = Executors.newFixedThreadPool(2)) {
                for (Future<Object> future : executor.invokeAll(List.of(check, tap))) {
                    future.get();
                }
            }
            seconds(2);
            assertEquals(1, violations(other).size());
            assertEquals(leaves ? 0 : 1, running(other).size());
            assertTrue(penalties(other).size() <= 1);
            assertEquals("time", violation(other).cause());
        }
    }

    // Afterwards (rules 4 to 6) -----------------------------------------------------------------------------

    @Test
    void rule4AChangeAfterwardsAsksOnlyWhenItMadeTheExcessOrMadeItLarger() throws Exception {
        Game game = game();
        // Stations given with Leave, and corrected after it.
        long ride = enter(game.anna(), PT, 8);
        transport.leave(game.anna(), ride, new GameTransportService.Leave(10, null, null));
        assertViolation(violation(game), ride, "game", 10, 9, "leave", "operator", WAITING);
        long rideOfBen = enter(game.ben(), PT, 8);
        leave(game.ben(), rideOfBen);
        stations(game.ben(), rideOfBen, 11);
        assertViolation(violations(game).getLast(), rideOfBen, "game", 11, 9, "correction", "operator", WAITING);
        // A saved tap of a finished ride.
        long late = transport.enter(game.carl(), new GameTransportService.Enter(PT, 12, time(ago(20)), time(ago(10)),
                key(), null, null, null)).entryId();
        assertViolation(violations(game).getLast(), late, "game", 12, 9, "late", "operator", WAITING);
        assertEquals(List.of(), penalties(game));

        // Ignored: a change that leaves the used and the allowed amount alone, or lowers what was used, does not ask.
        for (GameTransport.Violation item : violations(game)) {
            transport.ignore(game.session(), item.id(), OPERATOR);
        }
        GameTransport.EntryView view = entry(game, late);
        edit(game, late, view.enteredAt().minusSeconds(60), view.leftAt(), 12, OPERATOR);
        edit(game, late, view.enteredAt(), view.leftAt(), 11, OPERATOR);
        settings(game, PT, "supporter_amount", 10);
        assertEquals(3, violations(game).size());
        // More stations, or less allowed, does.
        edit(game, late, view.enteredAt(), view.leftAt(), 13, OPERATOR);
        assertViolation(violations(game).getLast(), late, "game", 13, 10, "operator", "operator", WAITING);
        transport.ignore(game.session(), violations(game).getLast().id(), OPERATOR);
        settings(game, PT, "supporter_amount", 8);
        assertEquals(5, violations(game).size());
        assertViolation(violations(game).getLast(), late, "game", 13, 8, "settings", "operator", WAITING);
        assertEquals(json("{\"allowedBefore\": 10, \"allowedAfter\": 8, \"by\": null}"),
                violations(game).getLast().changeDetail());
        // Deleting and lowering below the limit never ask.
        delete(game, late);
        assertEquals(5, violations(game).size());
    }

    @Test
    void anEntryAboveTheLimitThatAnOperatorReopensAsksAgain() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        leave(game.anna(), ride);
        assertEquals(List.of(), running(game));
        assertEquals(1, violations(game).size());
        // The amounts are the same as before.
        GameTransport.EntryView view = entry(game, ride);
        edit(game, ride, view.enteredAt(), null, 10, OPERATOR);
        assertEquals(2, violations(game).size());
        assertViolation(violations(game).getLast(), ride, "game", 10, 9, "operator", "operator", WAITING);
        assertEquals(List.of(), running(game));
        // More stations belong to the same decision.
        stations(game.anna(), ride, 14);
        assertEquals(2, violations(game).size());
        assertEquals(14, violations(game).getLast().used());
        penalize(game, violations(game).getLast(), null);
        assertEquals(1, running(game).size());

        // Reopening a visit within its limit does not ask about an earlier one that was too long.
        settings(game, BUILDING, "supporter_amount", 60, BUILDING, "supporter_visit_amount", 5);
        long tooLong = add(game, game.carl(), BUILDING, ago(20), ago(10), null);
        assertViolation(violations(game).getLast(), tooLong, "visit", 600, 300, "operator", "operator", WAITING);
        long visit = add(game, game.carl(), BUILDING, ago(3), ago(1), null);
        int asked = violations(game).size();
        edit(game, visit, ago(3), null, null, OPERATOR);
        assertEquals(asked, violations(game).size());
    }

    @Test
    void rule5OnlyOneViolationPerPersonAndTypeWaitsAndFurtherChangesUpdateIt() throws Exception {
        Game game = game();
        Instant from = ago(20);
        Instant to = ago(10);
        long ride = add(game, game.anna(), PT, from, to, 6);
        clock.advance(Duration.ofSeconds(5));
        publisher.clear();
        edit(game, ride, from, to, 10, OPERATOR);
        GameTransport.Violation first = violation(game);
        assertViolation(first, ride, "game", 10, 9, "operator", "operator", WAITING);
        assertEquals(6, first.changeDetail().path("before").path("stations").asInt());
        assertEquals(10, first.changeDetail().path("after").path("stations").asInt());
        assertEquals(PT, first.changeDetail().path("after").path("type").asText());
        assertEquals(from.toString(), first.changeDetail().path("after").path("enteredAt").asText());
        assertEquals(OPERATOR, first.changeDetail().path("by").asText());
        // More of the same entry: new numbers, the whole correction, no second event.
        clock.advance(Duration.ofSeconds(5));
        edit(game, ride, from, to, 12, "Otto");
        GameTransport.Violation second = violation(game);
        assertEquals(first.id(), second.id());
        assertEquals(first.occurredAt(), second.occurredAt());
        assertViolation(second, ride, "game", 12, 9, "operator", "operator", WAITING);
        assertEquals(6, second.changeDetail().path("before").path("stations").asInt());
        assertEquals(12, second.changeDetail().path("after").path("stations").asInt());
        assertEquals("Otto", second.changeDetail().path("by").asText());
        assertEquals(1, events(GameEvent.TRANSPORT, "exceeded").size());
        // Fewer stations, still above the limit, and more allowed.
        edit(game, ride, from, to, 11, OPERATOR);
        grant(game, game.anna(), PT, 1);
        assertViolation(violation(game), ride, "game", 11, 10, "operator", "operator", WAITING);
        // Another entry: the same violation, now about that one, with an event of its own.
        long next = add(game, game.anna(), PT, ago(8), ago(5), 2);
        assertEquals(first.id(), violation(game).id());
        assertViolation(violation(game), next, "game", 13, 10, "operator", "operator", WAITING);
        assertTrue(violation(game).changeDetail().path("before").isNull());
        JsonNode event = events(GameEvent.TRANSPORT, "exceeded").getLast();
        assertEquals(next, event.path("entry").path("id").asLong());
        assertEquals(entry(game, next).overFrom().toString(), event.path("entry").path("overFrom").asText());
        // Another type is another decision.
        add(game, game.anna(), TAXI, ago(4), ago(3), null);
        add(game, game.anna(), TAXI, ago(2), ago(1), null);
        assertEquals(List.of(PT, TAXI), violations(game).stream().map(GameTransport.Violation::type).toList());
    }

    @Test
    void rule6TheViolationBelongsToTheOpenEntrySoTheCheckStartsNoPenaltyOnTop() throws Exception {
        Game game = game();
        // Anna rides with 5 stations; an operator corrects an earlier ride to 6.
        long earlier = add(game, game.anna(), PT, ago(30), ago(20), 3);
        long open = enter(game.anna(), PT, 5);
        publisher.clear();
        edit(game, earlier, ago(30), ago(20), 6, OPERATOR);
        assertViolation(violation(game), open, "game", 11, 9, "operator", "operator", WAITING);
        assertEquals(6, violation(game).changeDetail().path("after").path("stations").asInt());
        JsonNode event = events(GameEvent.TRANSPORT, "exceeded").getFirst();
        assertEquals(open, event.path("entry").path("id").asLong());
        assertEquals(entry(game, open).overFrom().toString(), event.path("entry").path("overFrom").asText());
        // The same with minutes: the check every second finds the limit exceeded and starts nothing.
        long visit = enter(game.ben(), BUILDING, null, ago(5), null);
        add(game, game.ben(), BUILDING, ago(40), ago(30), null);
        assertEquals(1, violations(game).size());
        add(game, game.ben(), BUILDING, ago(56), ago(41), null);
        seconds(3);
        assertEquals(2, violations(game).size());
        assertViolation(violations(game).getLast(), visit, "game", 1800, 1800, "operator", "operator", WAITING);
        assertEquals(List.of(), penalties(game));
        // An earlier visit that became too long by itself is that visit's: the open one can still exceed its own.
        Game other = game(BUILDING, "player_amount", null);
        long before = add(other, other.anna(), BUILDING, ago(40), ago(30), null);
        long now = enter(other.anna(), BUILDING, null, ago(14.95), null);
        edit(other, before, ago(50), ago(30), null, OPERATOR);
        assertViolation(violation(other), before, "visit", 1200, 900, "operator", "operator", WAITING);
        seconds(4);
        assertEquals(2, violations(other).size());
        assertViolation(violations(other).getLast(), now, "visit", 900, 900, "time", AUTOMATIC, PENALIZED);
    }

    // Within the limit again (rules 7 and 8) ----------------------------------------------------------------

    @Test
    void rule7JokersCorrectionsAndSettingsClearTheViolations() throws Exception {
        Game game = game();
        Instant from = ago(20);
        Instant to = ago(10);
        long ride = add(game, game.anna(), PT, from, to, 11);
        publisher.clear();
        grant(game, game.anna(), PT, 1);
        assertNull(violation(game).clearedAt());
        grant(game, game.anna(), PT, 1);
        GameTransport.Violation cleared = violation(game);
        assertEquals(clock.instant(), cleared.clearedAt());
        assertEquals(GameTransport.WITHDRAWN, cleared.state());
        assertEquals(11, cleared.used());
        JsonNode within = events(GameEvent.TRANSPORT, "withinLimit").getFirst();
        assertEquals("joker", within.path("cause").asText());
        assertEquals(cleared.id(), within.path("violation").path("id").asLong());
        assertEquals(ride, within.path("entry").path("id").asLong());
        assertTrue(within.path("entry").path("overFrom").isNull());
        assertEquals("Olga", within.path("by").asText("Olga"));
        // A correction; the violation that was decided keeps its state.
        edit(game, ride, from, to, 12, OPERATOR);
        transport.ignore(game.session(), violations(game).getLast().id(), OPERATOR);
        edit(game, ride, from, to, 11, OPERATOR);
        assertEquals(GameTransport.IGNORED, violations(game).getLast().state());
        assertEquals(clock.instant(), violations(game).getLast().clearedAt());
        assertEquals("operator", events(GameEvent.TRANSPORT, "withinLimit").getLast().path("cause")
                .asText());
        // Fewer stations given for the ride that Change line ends.
        long wrong = enter(game.ben(), PT, 10);
        seconds(1);
        leave(game.ben(), enter(game.ben(), PT, 2, null, new GameTransportService.LeaveFirst(wrong, 5)));
        assertEquals("leave", events(GameEvent.TRANSPORT, "withinLimit").getLast().path("cause").asText());
        assertEquals(wrong, events(GameEvent.TRANSPORT, "withinLimit").getLast().path("entry").path("id").asLong());
        assertEquals("left", penalty(game).endReason());
        // The settings: a higher limit, and the type switched off.
        edit(game, ride, from, to, 15, OPERATOR);
        settings(game, PT, "player_amount", 13);
        assertEquals("settings", events(GameEvent.TRANSPORT, "withinLimit").getLast().path("cause")
                .asText());
        edit(game, ride, from, to, 16, OPERATOR);
        settings(game, PT, "active", false);
        // Deleting the entry: the event has none any more.
        settings(game);
        delete(game, ride);
        assertEquals(List.of(), violations(game).stream().filter(GameTransport.Violation::uncleared).toList());
        assertEquals(6, violations(game).size());
        List<JsonNode> all = events(GameEvent.TRANSPORT, "withinLimit");
        assertEquals(6, all.size());
        assertTrue(all.getLast().path("entry").isNull() || all.getLast().path("entry").isMissingNode(),
                all.getLast().toString());
        assertEquals(PT, all.getLast().path("entryType").asText());
    }

    @Test
    void rule8APenaltyRunsOnWithinTheLimitAndServesTheNextViolation() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        grant(game, game.anna(), PT, 3);
        assertEquals(clock.instant(), violation(game).clearedAt());
        assertEquals(PENALIZED, violation(game).state());
        assertEquals(1, running(game).size());
        assertEquals(1, live(game.anna()).size());
        seconds(5);
        assertEquals(2, received(game, game.anna()));
        publisher.clear();
        stations(game.anna(), ride, 13);
        List<GameTransport.Violation> violations = violations(game);
        assertEquals(2, violations.size());
        assertViolation(violations.getLast(), ride, "game", 13, 12, "stations", AUTOMATIC, PENALIZED);
        assertEquals(penalty(game).id(), violations.getLast().liveUploadId());
        assertEquals(violations.getFirst().liveUploadId(), violations.getLast().liveUploadId());
        assertEquals(List.of("changed", "exceeded"), types(publisher.events));
        assertEquals(List.of(), publisher.pushes);
        assertTold(game, game.anna(), TEN, "You have 3 more stations. 10 of 12 used.");
        // The same after an operator's penalty with a duration, for a correction.
        settings(game, PT, "on_exceeded", "operator");
        long other = add(game, game.ben(), PT, ago(20), ago(10), 10);
        penalize(game, violations(game).getLast(), 600);
        edit(game, other, ago(20), ago(10), 9, OPERATOR);
        edit(game, other, ago(20), ago(10), 11, OPERATOR);
        GameTransport.Violation last = violations(game).getLast();
        assertViolation(last, other, "game", 11, 9, "operator", "operator", PENALIZED);
        assertEquals(running(game).getLast().id(), last.liveUploadId());
        assertEquals(2, running(game).size());
        // Not cleared before: a new decision of its own.
        long third = add(game, game.ben(), PT, ago(8), ago(5), 1);
        assertViolation(violations(game).getLast(), third, "game", 12, 9, "operator", "operator", WAITING);
    }

    // The end of an automatic penalty (rules 9 to 12) -------------------------------------------------------

    @Test
    void rule9ThePenaltyEndsWhenThePersonLeaves() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        publisher.clear();
        leave(game.anna(), ride);
        assertEquals("left", penalty(game).endReason());
        assertEquals(clock.instant(), penalty(game).endedAt());
        assertEquals(List.of("left", "ended"), types(publisher.events));
        assertEquals(Set.of(game.anna().id(), game.hunter().id(), game.spectator().id()), statusTargets());
        JsonNode ended = events(GameEvent.LIVE, GameLiveEvents.ENDED).getFirst();
        assertEquals("left", ended.path("endReason").asText());
        assertEquals("Penalty: public transport", ended.path("reason").asText());
        assertEquals("penalty", ended.path("purpose").asText());
        assertEquals(PT, ended.path("penaltyType").asText());
        assertNull(violation(game).clearedAt());
        assertEquals(List.of(), live(game.anna()));
        assertEquals(List.of(), shares(game));
        long received = received(game, game.anna());
        seconds(6);
        assertEquals(received, received(game, game.anna()));
        assertTold(game, game.anna(), TEN, ENDED);
        assertTold(game, game.hunter(), PING, PING_ENDED);
        assertTold(game, game.spectator(), PING, PING_ENDED);
        assertEquals(List.of("transportPenaltyStarted:user", "transportPenaltyEnded:user"),
                strings("SELECT CONCAT(type, ':', audience) FROM tc_game_notifications WHERE gamesessionid = ?"
                        + " AND recipientmemberid = ? ORDER BY id", game.session(), game.anna().id()));
        assertEquals(List.of("livePingReceived:liveHunter", "livePingEnded:liveHunter"),
                strings("SELECT CONCAT(type, ':', audience) FROM tc_game_notifications WHERE gamesessionid = ?"
                        + " AND recipientmemberid = ? ORDER BY id", game.session(), game.hunter().id()));
        assertEquals(List.of("livePingReceived:liveSpectator", "livePingEnded:liveSpectator"),
                strings("SELECT CONCAT(type, ':', audience) FROM tc_game_notifications WHERE gamesessionid = ?"
                        + " AND recipientmemberid = ? ORDER BY id", game.session(), game.spectator().id()));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_notifications WHERE gamesessionid = ?"
                + " AND sourcememberid <> ?", game.session(), game.anna().id()));
    }

    @Test
    void rule9ThePenaltyEndsWithEveryOtherEndOfTheEntryAndWithTheOperatorsStop() throws Exception {
        Game game = game();
        // Deleted.
        delete(game, enter(game.anna(), PT, 10));
        assertEquals("deleted", penalties(game).getLast().endReason());
        assertNull(violations(game).getLast().entryId());
        // Finished by an operator, or by entering something else.
        long ride = enter(game.anna(), PT, 10);
        edit(game, ride, clock.instant().minusSeconds(60), clock.instant(), 10, OPERATOR);
        assertEquals("left", penalties(game).getLast().endReason());
        ride = enter(game.anna(), PT, 1);
        seconds(1);
        long taxi = enter(game.anna(), TAXI, null, null, new GameTransportService.LeaveFirst(ride, 2));
        assertEquals(3, penalties(game).size());
        assertEquals("left", penalties(game).getLast().endReason());
        seconds(1);
        leave(game.anna(), taxi);
        // Changing the open entry otherwise leaves it running.
        ride = enter(game.anna(), PT, 1);
        edit(game, ride, clock.instant(), null, 3, OPERATOR);
        assertEquals(1, running(game).size());
        // The operator's stop, as the Tool sends it.
        long upload = running(game).getFirst().id();
        tool(game, new GameOperation.LiveUploadEnded(upload, "stopped"));
        assertEquals("stopped", penalties(game).getLast().endReason());
        assertEquals(PENALIZED, violations(game).getLast().state());
        assertNull(violations(game).getLast().clearedAt());
        // A Tool can neither start a penalty nor change its timer.
        assertStatus(400, () -> tool(game, new GameOperation.LiveUploadStarted(GameState.PENALTY, game.anna().id(),
                null, true, false, false, 5, null, "Penalty: taxi", null, null, null, null, null)));
    }

    @Test
    void rule10AfterTheOperatorsStopItDoesNotStartAgainForThisExcess() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 10);
        long visit = enter(game.ben(), BUILDING, null, ago(16), null);
        seconds(1);
        assertEquals(2, running(game).size());
        for (GameState.LiveUpload upload : running(game)) {
            tool(game, new GameOperation.LiveUploadEnded(upload.id(), "stopped"));
        }
        stations(game.anna(), ride, 12);
        down(Duration.ofSeconds(5));
        seconds(2);
        assertEquals(List.of(), running(game));
        assertEquals(2, violations(game).size());
        // Also not after a stop and start of the game.
        stop(game);
        startGame(game.session());
        seconds(2);
        assertEquals(List.of(), running(game));
        // Within the limit and above it again: a new penalty.
        stations(game.anna(), ride, 9);
        stations(game.anna(), ride, 10);
        assertEquals(1, running(game).size());
        assertEquals(3, violations(game).size());
        assertEquals(running(game).getFirst().id(), violations(game).getLast().liveUploadId());
        assertNull(violations(game).stream().filter(item -> Objects.equals(item.entryId(), visit)).findFirst()
                .orElseThrow().clearedAt());
        // Stopped, but the next ride is above the limit from its start: that is a new excess.
        tool(game, new GameOperation.LiveUploadEnded(running(game).getFirst().id(), "stopped"));
        seconds(1);
        long next = enter(game.anna(), PT, 1, null, new GameTransportService.LeaveFirst(ride, null));
        assertEquals(1, running(game).size());
        assertEquals(next, violations(game).getLast().entryId());
        assertEquals(PENALIZED, violations(game).getLast().state());
    }

    @Test
    void rule11AfterAGameStopThePenaltyStartsAgainWhileTheEntryIsOpen() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 10);
        long left = enter(game.ben(), PT, 10);
        long within = enter(game.carl(), PT, 10);
        seconds(1);
        stop(game);
        assertEquals(List.of("gameStopped", "gameStopped", "gameStopped"), penalties(game).stream()
                .map(GameState.LiveUpload::endReason).toList());
        assertEquals(List.of(), live(game.anna()));
        assertTold(game, game.anna(), TEN, ENDED);
        assertTold(game, game.hunter(), PING, "Live ping from Ben: Penalty: public transport.",
                "Live ping from Carl: Penalty: public transport.", PING_ENDED,
                "The penalty live ping from Ben has ended.", "The penalty live ping from Carl has ended.");
        seconds(3);
        assertEquals(List.of(), running(game));
        // Meanwhile Ben left and Carl got a joker.
        leave(game.ben(), left);
        grant(game, game.carl(), PT, 1);
        publisher.clear();
        startGame(game.session());
        seconds(1);
        assertEquals(List.of(game.anna().id()), running(game).stream().map(GameState.LiveUpload::memberId).toList());
        GameTransport.Violation violation = violations(game).stream()
                .filter(item -> Objects.equals(item.entryId(), ride)).findFirst().orElseThrow();
        assertEquals(running(game).getFirst().id(), violation.liveUploadId());
        assertEquals(3, violations(game).size());
        assertEquals(List.of(), events(GameEvent.TRANSPORT, "exceeded"));
        assertEquals(List.of("started", "sample"), types(events(GameEvent.LIVE)));
        assertEquals(PT, events(GameEvent.LIVE, "started").getFirst().path("penaltyType").asText());
        assertEquals(2, received(game, game.anna()));
        assertTold(game, game.anna(), TEN, ENDED, TEN);
        assertNotNull(entry(game, within).overFrom() == null ? "within" : null);
        seconds(3);
        assertEquals(1, running(game).size());
        assertTold(game, game.anna(), TEN, ENDED, TEN);
    }

    @Test
    void rule11AlsoWhenAnOperatorsPenaltyServedTheAutomaticExcess() throws Exception {
        Game game = game();
        long old = enter(game.anna(), PT, 4);
        seconds(5);
        leave(game.anna(), old);
        long ride = enter(game.anna(), PT, 4);
        GameTransport.EntryView view = entry(game, old);
        edit(game, old, view.enteredAt(), view.leftAt(), 6, OPERATOR);
        assertViolation(violation(game), ride, "game", 10, 9, "operator", "operator", WAITING);
        penalize(game, violation(game), null);
        grant(game, game.anna(), PT, 3);
        stations(game.anna(), ride, 7);
        assertViolation(violations(game).getLast(), ride, "game", 13, 12, "stations", AUTOMATIC, PENALIZED);
        assertEquals(1, running(game).size());
        stop(game);
        assertEquals(List.of(), running(game));
        startGame(game.session());
        seconds(1);
        assertEquals(1, running(game).size());
        assertEquals(running(game).getFirst().id(), violations(game).getLast().liveUploadId());
    }

    @Test
    void whileTheGameIsStoppedNoPenaltyStartsAndTheFirstCheckAfterTheStartDoesIt() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 9);
        long gone = enter(game.ben(), PT, 9);
        long visit = enter(game.carl(), BUILDING, null);
        settings(game, BUILDING, "supporter_amount", 5);
        stop(game);
        clock.advance(Duration.ofSeconds(10));
        stations(game.anna(), ride, 10);
        stations(game.ben(), gone, 10);
        List<GameTransport.Violation> violations = violations(game);
        assertEquals(2, violations.size());
        assertViolation(violations.getFirst(), ride, "game", 10, 9, "stations", AUTOMATIC, PENALIZED);
        assertNull(violations.getFirst().liveUploadId());
        assertEquals(List.of(), penalties(game));
        assertTold(game, game.anna());
        // Ben leaves before the game runs again: a penalty for a finished ride never starts.
        leave(game.ben(), gone);
        startServer();
        seconds(3);
        assertEquals(List.of(), penalties(game));
        startGame(game.session());
        seconds(1);
        assertEquals(penalty(game).id(), violations(game).getFirst().liveUploadId());
        assertEquals(game.anna().id(), penalty(game).memberId());
        assertTold(game, game.anna(), TEN);
        assertTold(game, game.ben());
        assertNull(violations(game).getLast().liveUploadId());
        // The stopped time does not count for Carl's visit.
        assertNull(entry(game, visit).overFrom());
    }

    @Test
    void rule12ChangeLineTakesTheRunningPenaltyAlong() throws Exception {
        Game game = game();
        long first = enter(game.anna(), PT, 10);
        seconds(1);
        publisher.clear();
        long second = enter(game.anna(), PT, 1, null, new GameTransportService.LeaveFirst(first, null));
        List<GameTransport.Violation> violations = violations(game);
        assertEquals(2, violations.size());
        assertViolation(violations.getLast(), second, "game", 11, 9, "enter", AUTOMATIC, PENALIZED);
        assertEquals(penalty(game).id(), violations.getLast().liveUploadId());
        assertTrue(penalty(game).active());
        assertEquals(List.of(), events(GameEvent.LIVE));
        assertEquals(1, events(GameEvent.TRANSPORT, "exceeded").size());
        assertEquals(List.of(), publisher.pushes);
        assertTold(game, game.anna(), TEN);
        // The person's status names the new violation; one more line, then leaving ends it.
        assertEquals(1, live(game.anna()).size());
        seconds(1);
        long third = enter(game.anna(), PT, 2, null, new GameTransportService.LeaveFirst(second, 3));
        assertEquals(penalty(game).id(), violations(game).getLast().liveUploadId());
        leave(game.anna(), third);
        assertEquals("left", penalty(game).endReason());
        assertTold(game, game.anna(), TEN, ENDED);
        assertTold(game, game.hunter(), PING, PING_ENDED);
        // The excess is at a new line that would be within the limit alone, but the last one was not penalized: ends.
        Game other = game();
        long before = enter(other.anna(), PT, 10);
        grant(other, other.anna(), PT, 5);
        seconds(1);
        enter(other.anna(), PT, 1, null, new GameTransportService.LeaveFirst(before, null));
        assertEquals("left", penalty(other).endReason());
        assertEquals(1, violations(other).size());
        // A penalty an operator started was for the ride that ends; they decide about the next one again.
        Game decided = game(PT, "on_exceeded", "operator");
        long ride = enter(decided.anna(), PT, 10);
        penalize(decided, violation(decided), null);
        seconds(1);
        long next = enter(decided.anna(), PT, 1, null, new GameTransportService.LeaveFirst(ride, null));
        assertEquals("left", penalty(decided).endReason());
        assertViolation(violations(decided).getLast(), next, "game", 11, 9, "enter", "operator", WAITING);
    }

    @Test
    void enteringSomethingElseAboveItsLimitStartsThatPenaltyWithoutAnEndInBetween() throws Exception {
        Game game = game();
        add(game, game.anna(), BUILDING, ago(50), ago(20), null);
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        enter(game.anna(), BUILDING, null, null, new GameTransportService.LeaveFirst(ride, null));
        assertEquals(List.of("left", "null"), penalties(game).stream()
                .map(item -> String.valueOf(item.endReason())).toList());
        seconds(1);
        assertTold(game, game.anna(), TEN, "Building: 31 of 30 min. A live ping to Tschugger started. It ends when"
                + " you leave.");
        assertTold(game, game.hunter(), PING, "Live ping from Anna: Penalty: building.");
        assertEquals(List.of(BUILDING), live(game.anna()).stream().map(GameStatus.OwnLive::penaltyType).toList());
    }

    // Operators (rules 13 and 14) ---------------------------------------------------------------------------

    @Test
    void rule13AnOperatorStartsAPenaltyOnlyFromAWaitingViolationOfARunningGame() throws Exception {
        Game game = game();
        leave(game.anna(), enter(game.anna(), TAXI, null, ago(9), null));
        long ride = enter(game.anna(), TAXI, null);
        GameTransport.Violation violation = violation(game);
        assertStatus(404, () -> transport.penalize(game.session(), 987654, new GameTransportService.Penalty(5, 60),
                OPERATOR));
        assertStatus(404, () -> transport.ignore(game.session(), 987654, OPERATOR));
        for (var input : new GameTransportService.Penalty[] {null, new GameTransportService.Penalty(null, 60),
                new GameTransportService.Penalty(0, 60), new GameTransportService.Penalty(3601, 60),
                new GameTransportService.Penalty(5, 0), new GameTransportService.Penalty(5, 86_401)}) {
            assertStatus(400, () -> transport.penalize(game.session(), violation.id(), input, OPERATOR));
        }
        stop(game);
        assertEquals("gameStopped", refused(() -> penalize(game, violation, 60)));
        startGame(game.session());

        // Without a duration it runs until the person leaves.
        publisher.clear();
        penalize(game, violation, null);
        GameTransport.Violation decided = violation(game);
        assertViolation(decided, ride, "game", 2, 1, "enter", "operator", PENALIZED);
        assertEquals(OPERATOR, decided.decidedBy());
        assertEquals(clock.instant(), decided.decidedAt());
        assertEquals(penalty(game).id(), decided.liveUploadId());
        assertNull(penalty(game).deadline());
        assertEquals(List.of("decided", "started"), types(publisher.events));
        JsonNode event = events(GameEvent.TRANSPORT, "decided").getFirst();
        assertEquals(OPERATOR, event.path("by").asText());
        assertEquals(PENALIZED, event.path("violation").path("state").asText());
        assertEquals(ride, event.path("entry").path("id").asLong());
        assertTold(game, game.anna(), "Taxi: 2 of 1 ride. A live ping to Tschugger started. It ends when you leave.");
        assertEquals("decided", refused(() -> penalize(game, violation, 60)));
        assertEquals("decided", refused(() -> transport.ignore(game.session(), violation.id(), OPERATOR)));
        seconds(1);
        leave(game.anna(), ride);
        assertEquals("left", penalty(game).endReason());

        // With a duration it ends at its deadline, also for a finished ride; without one, a finished ride refuses.
        long late = add(game, game.ben(), PT, ago(20), ago(10), 10);
        GameTransport.Violation of = violations(game).getLast();
        List<GameTransport.Refusal> refusals = assertThrows(GameTransport.Refused.class,
                () -> penalize(game, of, null)).errors();
        assertEquals("changed", refusals.getFirst().code());
        assertEquals(late, refusals.getFirst().entry().id());
        penalize(game, of, 3);
        Instant until = clock.instant().plusSeconds(3);
        assertEquals(until, running(game).getFirst().deadline());
        assertTold(game, game.ben(), "Public transport: 10 of 9 stations. A live ping to Tschugger started. It ends at "
                + "14:00.");
        assertEquals(until.toString(), live(game.ben()).getFirst().endsAt());
        assertEquals(until.toString(), shares(game).getFirst().endsAt());
        seconds(4);
        assertEquals("deadline", penalties(game).getLast().endReason());
        assertEquals(2, told(game, game.ben()).size());

        // Ignored: nothing happens.
        long third = add(game, game.carl(), PT, ago(20), ago(10), 10);
        publisher.clear();
        transport.ignore(game.session(), violations(game).getLast().id(), OPERATOR);
        assertEquals(GameTransport.IGNORED, violations(game).getLast().state());
        assertEquals(third, violations(game).getLast().entryId());
        assertEquals(List.of("decided"), types(publisher.events));
        assertEquals("ignored", publisher.events.getFirst().data().path("violation").path("state").asText());
        assertEquals(2, penalties(game).size());
        assertTold(game, game.carl());
    }

    @Test
    void rule14ACatchWithdrawsTheOpenDecisionsAndClosesTheOpenEntry() throws Exception {
        Game game = game();
        add(game, game.anna(), TAXI, ago(30), ago(25), null);
        add(game, game.anna(), TAXI, ago(20), ago(15), null);
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        GameTransport.Violation waiting = violations(game).getFirst();
        assertEquals(WAITING, waiting.state());
        publisher.clear();
        state.apply(game.session(), List.of(new GameOperation.Catch(game.anna().id(), null)));
        assertEquals(List.of(GameTransport.WITHDRAWN, PENALIZED), violations(game).stream()
                .map(GameTransport.Violation::state).toList());
        assertNull(violations(game).getFirst().clearedAt());
        assertEquals(clock.instant(), entry(game, ride).leftAt());
        assertEquals(GameLiveEvents.CAUGHT, penalty(game).endReason());
        assertEquals(1, events(GameEvent.TRANSPORT, "left").size());
        assertEquals(1, publisher.topic(GamePublisher.TRANSPORT).size());
        assertEquals("decided", refused(() -> penalize(game, waiting, 60)));
        assertTold(game, game.anna(), TEN, ENDED);
        assertTold(game, game.hunter(), PING, PING_ENDED);
        // Corrections after the catch ask nobody.
        edit(game, ride, ago(5), ago(1), 20, OPERATOR);
        settings(game, PT, "player_amount", 3);
        assertEquals(2, violations(game).size());
        seconds(2);
        assertEquals(1, penalties(game).size());
        // A person caught while a decision waited cannot be penalized by a second operator either.
        long other = add(game, game.ben(), PT, ago(9), ago(5), 10);
        GameTransport.Violation late = violations(game).getLast();
        assertEquals(other, late.entryId());
        execute("INSERT INTO tc_game_catches (gamesessionid, memberid, activememberid, caughtat, actor)"
                + " VALUES (?, ?, ?, ?, 'x')", game.session(), game.ben().id(), game.ben().id(), clock.instant());
        assertEquals("caught", refused(() -> penalize(game, late, 60)));
    }

    @Test
    void rule14ARetiredMemberLeavesNothingOpen() throws Exception {
        Game game = game();
        add(game, game.anna(), TAXI, ago(30), ago(25), null);
        add(game, game.anna(), TAXI, ago(20), ago(15), null);
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        publisher.clear();
        members.retire(game.session(), game.anna().id());
        assertEquals(List.of(GameTransport.WITHDRAWN, PENALIZED), violations(game).stream()
                .map(GameTransport.Violation::state).toList());
        assertEquals(clock.instant(), entry(game, ride).leftAt());
        assertEquals(GameLiveEvents.RETIRED, penalty(game).endReason());
        assertTrue(types(publisher.events).contains("left"), types(publisher.events).toString());
        assertTold(game, game.hunter(), PING, PING_ENDED);
        seconds(2);
        assertEquals(List.of(), running(game));
        // An operator still corrects the entry; nobody has to decide.
        edit(game, ride, ago(5), ago(1), 20, OPERATOR);
        assertEquals(2, violations(game).size());
    }

    // Several live pings ------------------------------------------------------------------------------------

    @Test
    void onlyTheEndOfTheLastPenaltyIsAnnounced() throws Exception {
        Game game = game();
        add(game, game.anna(), TAXI, ago(30), ago(25), null);
        add(game, game.anna(), TAXI, ago(20), ago(15), null);
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        penalize(game, violations(game).getFirst(), 8);
        seconds(1);
        assertEquals(2, running(game).size());
        assertEquals(List.of(PT, TAXI), live(game.anna()).stream().map(GameStatus.OwnLive::penaltyType).sorted()
                .toList());
        assertEquals(2, shares(game).size());
        assertEquals(List.of("rides", "stations"), live(game.anna()).stream().map(GameStatus.OwnLive::penaltyUnit)
                .sorted().toList());
        assertTold(game, game.hunter(), PING, "Live ping from Anna: Penalty: taxi.");
        leave(game.anna(), ride);
        assertEquals(1, running(game).size());
        assertEquals(1, shares(game).size());
        assertEquals(2, told(game, game.hunter()).size());
        assertEquals(2, told(game, game.anna()).size());
        long received = received(game, game.anna());
        seconds(8);
        assertEquals("deadline", penalties(game).getLast().endReason());
        assertTrue(received(game, game.anna()) > received);
        assertEquals(PING_ENDED, told(game, game.hunter()).getLast());
        assertEquals(3, told(game, game.hunter()).size());
        assertEquals(ENDED, told(game, game.anna()).getLast());
        assertEquals(3, told(game, game.anna()).size());
    }

    @Test
    void penaltiesThatEndTogetherAreAnnouncedOnce() throws Exception {
        Game game = game();
        add(game, game.anna(), TAXI, ago(30), ago(25), null);
        add(game, game.anna(), TAXI, ago(20), ago(15), null);
        enter(game.anna(), PT, 10);
        penalize(game, violations(game).getFirst(), 600);
        seconds(1);
        stop(game);
        assertEquals(2, penalties(game).size());
        assertEquals(List.of(), running(game));
        assertEquals(1, told(game, game.anna()).stream().filter(ENDED::equals).count());
        assertEquals(1, told(game, game.hunter()).stream().filter(PING_ENDED::equals).count());
        assertEquals(1, told(game, game.spectator()).stream().filter(PING_ENDED::equals).count());
        // Only the automatic one starts again with the game.
        startGame(game.session());
        seconds(1);
        assertEquals(List.of("Penalty: public transport"), running(game).stream()
                .map(GameState.LiveUpload::reason).toList());
    }

    @Test
    void aManualLivePingAndAPenaltyLeaveEachOtherAlone() throws Exception {
        Game game = game();
        tool(game, manual(game.anna(), clock.instant().plusSeconds(600)));
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        assertEquals(List.of("manual", "penalty"), live(game.anna()).stream().map(GameStatus.OwnLive::source)
                .toList());
        assertEquals(List.of("manual", "penalty"), shares(game).stream().map(GameStatus.LiveShare::source).sorted()
                .toList());
        leave(game.anna(), ride);
        assertEquals(List.of("manual"), live(game.anna()).stream().map(GameStatus.OwnLive::source).toList());
        assertTold(game, game.anna(), TEN, ENDED + " Another live ping to Tschugger still runs.");
        assertTold(game, game.hunter(), PING, PING_ENDED);
        // Stopping the manual one leaves the next penalty running.
        enter(game.anna(), PT, 1);
        long manual = transactions.read(transaction -> GameStateRepository.activeUploads(transaction, game.session()))
                .stream().filter(item -> GameState.MANUAL.equals(item.purpose())).findFirst().orElseThrow().id();
        tool(game, new GameOperation.LiveUploadEnded(manual, "stopped"));
        assertEquals(1, running(game).size());
        assertEquals(List.of("penalty"), live(game.anna()).stream().map(GameStatus.OwnLive::source).toList());
        // A penalty is not the person's live tracking: the geofence automation starts its own beside it. It is no
        // speedhunt ping either.
        tool(game, new GameOperation.LiveUploadStarted(GameState.GEOFENCE_AUTO, game.anna().id(), null, true, false,
                false, 5, null, "Too far out", null, null, null, null, null));
        seconds(1);
        assertEquals(List.of("geofence", "penalty"), shares(game).stream().map(GameStatus.LiveShare::source).sorted()
                .toList());
        assertEquals(List.of(), state.runs(game.session()));
        var hunter = (GameStatus.HunterView) status.status(game.hunter().userId()).status();
        assertFalse(hunter.participants().getFirst().speedhunt().live());
        onBreak(game.session(), game.anna(), clock.instant().plusSeconds(60));
        assertEquals(List.of("penalty"), shares(game).stream().map(GameStatus.LiveShare::source).toList());
    }

    // Settings during a penalty -----------------------------------------------------------------------------

    @Test
    void aRunningPenaltyKeepsItsIntervalWhateverTheSettingsSay() throws Exception {
        Game game = game();
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        settings(game, PT, "penalty_interval_seconds", 60, PT, "on_exceeded", "operator");
        seconds(5);
        assertEquals(2, received(game, game.anna()));
        assertEquals(1, running(game).size());
        assertNull(violation(game).clearedAt());
        // Switched off: the limit is gone, the penalty runs until the person leaves.
        settings(game, PT, "active", false);
        assertEquals(clock.instant(), violation(game).clearedAt());
        seconds(5);
        assertEquals(3, received(game, game.anna()));
        assertEquals(List.of(new GameStatus.OwnLive("penalty", List.of("hunters"), null, "Penalty: public transport",
                PT, "stations", "game")), live(game.anna()));
        leave(game.anna(), ride);
        assertEquals("left", penalty(game).endReason());
        // A setting that lowers the limit of someone inside asks an operator, also with automatic penalties.
        settings(game);
        long visit = enter(game.ben(), BUILDING, null, ago(10), null);
        settings(game, BUILDING, "player_visit_amount", 5);
        seconds(2);
        assertViolation(violations(game).getLast(), visit, "visit", 600, 300, "settings", "operator", WAITING);
        assertEquals(json("{\"allowedBefore\": 900, \"allowedAfter\": 300, \"by\": null}"),
                violations(game).getLast().changeDetail());
        assertEquals(1, penalties(game).size());
    }

    // Breaks ------------------------------------------------------------------------------------------------

    @Test
    void aBreakDoesNotHideAPersonFromTheirPenalty() throws Exception {
        Game game = game();
        tool(game, manual(game.anna(), null));
        long ride = enter(game.anna(), PT, 10);
        onBreak(game.session(), game.anna(), clock.instant().plusSeconds(600));
        seconds(1);
        // The manual live ping is withheld, the penalty is not.
        assertEquals(1, received(game, game.anna()));
        assertEquals(List.of("penalty"), live(game.anna()).stream().map(GameStatus.OwnLive::source).toList());
        assertEquals(List.of("penalty"), shares(game).stream().map(GameStatus.LiveShare::source).toList());
        var manual = transactions.read(transaction -> GameStateRepository.activeUploads(transaction, game.session()))
                .stream().filter(item -> GameState.MANUAL.equals(item.purpose())).findFirst().orElseThrow();
        assertEquals(GamePingEngine.BREAK, manual.lastReason());
        // Someone who exceeds the limit during a break is told that it does not help; minutes count too.
        onBreak(game.session(), game.ben(), clock.instant().plusSeconds(600));
        enter(game.ben(), BUILDING, null, ago(15), null);
        seconds(1);
        assertTold(game, game.ben(), "Building: 16 of 15 min per visit. A live ping to Tschugger started. It ends"
                + " when you leave. Your break does not hide you from it.");
        assertEquals(1, received(game, game.ben()));
        leave(game.anna(), ride);
        assertTold(game, game.anna(), TEN, ENDED);
    }

    @Test
    void withBreakProtectsAPenaltyPausesForTheHuntersDuringABreak() throws Exception {
        Game game = game(PT, "break_protects", true);
        long ride = enter(game.anna(), PT, 10);
        seconds(1);
        assertEquals(1, received(game, game.anna()));
        onBreak(game.session(), game.anna(), clock.instant().plusSeconds(8));
        String protectedHash = status.status(game.anna().userId()).hash();
        assertEquals(List.of(), live(game.anna()));
        assertEquals(List.of(), shares(game));
        seconds(6);
        assertEquals(1, received(game, game.anna()));
        assertTrue(penalty(game).active());
        assertEquals(GamePingEngine.BREAK, penalty(game).lastReason());
        // The setting counts at once: hunters are told that the live ping is there again.
        settings(game, PT, "break_protects", false);
        assertNotEquals(protectedHash, status.status(game.anna().userId()).hash());
        assertEquals(1, live(game.anna()).size());
        settings(game, PT, "break_protects", true);
        // The break ends: the penalty goes on.
        seconds(6);
        assertEquals(2, received(game, game.anna()));
        assertEquals(1, live(game.anna()).size());
        assertEquals(1, shares(game).size());
        assertTold(game, game.hunter(), PING, PING);
        leave(game.anna(), ride);
        assertTold(game, game.hunter(), PING, PING, PING_ENDED);

        // Exceeded during a protected break: the text says so, the hunters notice nothing before it ends.
        Instant until = clock.instant().plusSeconds(600);
        onBreak(game.session(), game.ben(), until);
        long hidden = enter(game.ben(), PT, 10);
        seconds(2);
        assertEquals(0, received(game, game.ben()));
        assertEquals(3, told(game, game.hunter()).size());
        assertTold(game, game.ben(), TEN + " Your break hides you from it until 14:10.");
        leave(game.ben(), hidden);
        assertEquals(3, told(game, game.hunter()).size());
        assertTold(game, game.ben(), TEN + " Your break hides you from it until 14:10.", ENDED);
    }

    // Positions ---------------------------------------------------------------------------------------------

    @Test
    void aPenaltyTreatsPositionsLikeAManualLivePing() throws Exception {
        Game game = game();
        // A planned fake ping has no effect on it and stays armed.
        long slot = timetable(new GameTimetableService(transactions, mapper, publisher), game.session(),
                List.of(game.anna()), row(clock.instant().plusSeconds(600), game.anna(), "p")).getFirst();
        long cell = number("SELECT id FROM tc_game_timetable_entries WHERE slotid = ? AND memberid = ?", slot,
                game.anna().id());
        long fake = armFake(game.session(), game.anna(), cell, 46.5, 7.5);
        enter(game.anna(), PT, 10);
        seconds(1);
        assertArrayEquals(new double[] {46.0, 7.0}, latest(mirror(game, game.anna(), GameMember.HUNTER)));
        assertNull(latest(mirror(game, game.anna(), GameMember.PLAYER)));
        assertEquals("reserved", reservationStatus(fake));

        // A tracker without any position: the penalty runs and waits; hunters are told with the first position.
        execute("UPDATE tc_devices SET positionid = NULL WHERE id = ?", game.ben().trackerId());
        tool(game, manual(game.ben(), null));
        enter(game.ben(), PT, 10);
        seconds(1);
        List<GameState.LiveUpload> uploads = transactions.read(transaction ->
                GameStateRepository.activeUploads(transaction, game.session())).stream()
                .filter(item -> item.memberId() == game.ben().id()).toList();
        assertEquals(2, uploads.size());
        for (GameState.LiveUpload upload : uploads) {
            assertEquals(List.of("failed", "noPosition"), List.of(upload.lastStatus(), upload.lastReason()));
        }
        assertEquals(1, told(game, game.hunter()).size());
        assertEquals(2, live(game.ben()).size());
        assertTrue(events(GameEvent.LIVE, GameLiveEvents.WAITING).stream()
                .anyMatch(item -> "penalty".equals(item.path("purpose").asText())));
        trackerPosition(game.ben().trackerId(), 47.0, 8.0, clock.instant());
        seconds(5);
        assertEquals(2, received(game, game.ben()));
        assertEquals("Live ping from Ben: Penalty: public transport.", told(game, game.hunter()).getLast());
        // A silent tracker: the last known position counts.
        down(Duration.ofHours(1));
        seconds(1);
        assertEquals(4, received(game, game.ben()));
        assertArrayEquals(new double[] {47.0, 8.0}, latest(mirror(game, game.ben(), GameMember.HUNTER)));
        // Without a mirror to the hunters both keep trying.
        execute("UPDATE tc_game_mirrors SET state = 'retiring' WHERE deviceid = ?",
                mirror(game, game.ben(), GameMember.HUNTER));
        seconds(5);
        for (GameState.LiveUpload upload : transactions.read(transaction ->
                GameStateRepository.activeUploads(transaction, game.session()))) {
            if (upload.memberId() == game.ben().id()) {
                assertEquals(GamePingEngine.NO_MIRROR, upload.lastReason());
            }
        }
    }

    // Previews ----------------------------------------------------------------------------------------------

    @Test
    void aPreviewSaysWhetherAnOperatorWillHaveToDecide() throws Exception {
        Game game = game();
        long ride = add(game, game.anna(), PT, ago(20), ago(10), 8);
        assertFalse(asks(game, ride, 9));
        assertTrue(asks(game, ride, 10));
        assertEquals(List.of(), violations(game));
        edit(game, ride, ago(20), ago(10), 10, OPERATOR);
        // One waits already: more of it, or another entry, still is a decision; less is none.
        assertTrue(asks(game, ride, 11));
        assertFalse(asks(game, ride, 10));
        assertFalse(asks(game, ride, 9));
        // A running penalty that is within its limit again would serve the new excess.
        penalize(game, violation(game), 600);
        assertTrue(asks(game, ride, 11));
        edit(game, ride, ago(20), ago(10), 9, OPERATOR);
        assertFalse(asks(game, ride, 11));
        // Nobody decides about a person who is out of the game.
        state.apply(game.session(), List.of(new GameOperation.Catch(game.anna().id(), null)));
        assertFalse(asks(game, ride, 11));
    }

    private boolean asks(Game game, long id, int stations) throws Exception {
        GameTransport.EntryView entry = entry(game, id);
        return transport.preview(game.session(), new GameTransportService.PreviewInput(id, entry.memberId(),
                entry.type(), time(entry.enteredAt()), time(entry.leftAt()), stations, null), OPERATOR).asks();
    }

    // Notices -----------------------------------------------------------------------------------------------

    @Test
    void aNoticeIsAnAlertWithAPushThatIsSentOnceAlsoAcrossARestart() throws Exception {
        Game game = game();
        List<String> sent = new ArrayList<>();
        enter(game.anna(), PT, 10);
        assertEquals(1, publisher.pushes.size());
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_push_outbox WHERE id = ? AND deliveryrowid IS NULL"
                + " AND status = 'queued' AND userid = ? AND notificator = 'traccar'",
                publisher.pushes.getFirst(), game.anna().userId()));
        assertEquals("Live tracking", text("SELECT subject FROM tc_game_push_outbox WHERE id = ?",
                publisher.pushes.getFirst()));
        String alert = text("SELECT alertid FROM tc_game_push_outbox WHERE id = ?", publisher.pushes.getFirst());
        String generation = notifications.initialize(game.session()).generation();
        var item = notifications.list(game.session(), generation, null, 10, game.anna()).items().getFirst();
        assertEquals(alert, item.id());
        // The time in the text is the session's: 13:00 UTC is 14:00 there.
        assertEquals("[14:00:00] " + TEN, item.message());
        assertEquals("Europe/Zurich", item.timeZone());
        assertEquals(Set.of(game.anna().id()), publisher.topic(GamePublisher.NOTIFICATIONS).getFirst().members());

        // The server restarts before the attempt: the push is sent then, once.
        GamePushOutbox.Sender sender = (userId, notificator, subject, message, shownOn) -> {
            sent.add(userId + ":" + message.english() + ":" + String.join(",", shownOn));
            return shownOn.size();
        };
        GamePushOutbox outbox = new GamePushOutbox(transactions, sender, () -> publisher, Duration.ZERO);
        assertEquals(0, outbox.markInterrupted());
        // The phone whose app shows the alert is left out, as with the Tool's alerts.
        outbox.shown(game.anna().userId(), alert, "token");
        outbox.sendQueued();
        assertEquals(List.of(game.anna().userId() + ":[14:00:00] " + TEN + ":token"), sent.stream()
                .filter(line -> line.startsWith(game.anna().userId() + ":")).toList());
        assertEquals("sent", text("SELECT status FROM tc_game_push_outbox WHERE id = ?",
                publisher.pushes.getFirst()));
        GamePushOutbox restarted = new GamePushOutbox(transactions, sender, () -> publisher, Duration.ZERO);
        assertEquals(0, restarted.markInterrupted());
        assertEquals(0, restarted.sendQueued());
        // Hunters and spectators get theirs with the first position; members without an account get none.
        members.unbindAccount(game.session(), game.spectator().id());
        publisher.clear();
        seconds(1);
        assertEquals(1, publisher.pushes.size());
        assertEquals(Set.of(game.hunter().id()), publisher.topic(GamePublisher.NOTIFICATIONS).getFirst().members());
    }

    @Test
    void aNameThatTwoPeopleShareIsShownWithItsGroup() throws Exception {
        Game game = game();
        GameMember twin = named(game.session(), GameMember.SUPPORTER, "anna");
        resources.addMirror(game.session(), device(), twin.id(), GameMember.HUNTER, null);
        trackerPosition(twin.trackerId(), 46.0, 7.0, clock.instant());
        enter(game.anna(), PT, 10);
        enter(twin, PT, 10);
        seconds(1);
        assertTold(game, game.hunter(), "Live ping from Anna (Player 1): Penalty: public transport.",
                "Live ping from anna (Supporter 2): Penalty: public transport.");
        assertToldInGerman(game, game.hunter(), "Live-Ping von Anna (Spieler 1): Strafe: ÖV.",
                "Live-Ping von anna (Unterstützer 2): Strafe: ÖV.");
        assertToldInGerman(game, game.anna(), "ÖV: 10 von 9 Stationen. Ein Live-Ping an die Tschugger hat begonnen."
                + " Er endet, sobald du aussteigst.");
    }

    @Test
    void newLimitJokersAreToldToTheirHolder() throws Exception {
        Game game = game();
        leave(game.anna(), enter(game.anna(), BUILDING, null, ago(4.5), null));
        grant(game, game.anna(), BUILDING, 15);
        long ride = enter(game.anna(), PT, 4);
        leave(game.anna(), ride);
        grant(game, game.anna(), PT, 3);
        grant(game, game.anna(), PT, 1);
        grant(game, game.anna(), PT, -2);
        grant(game, game.anna(), TAXI, 1);
        assertTold(game, game.anna(), "You have 15 more minutes in buildings. 4 of 45 used.",
                "You have 3 more stations. 4 of 12 used.",
                "You have 1 more station. 4 of 13 used.", "You have 1 more taxi ride. 0 of 2 used.");
        assertToldInGerman(game, game.anna(), "Du hast 15 weitere Minuten in Gebäuden. 4 von 45 verbraucht.",
                "Du hast 3 weitere Stationen. 4 von 12 verbraucht.",
                "Du hast 1 weitere Station. 4 von 13 verbraucht.",
                "Du hast 1 weitere Taxi-Fahrt. 0 von 2 verbraucht.");
        assertEquals(List.of("transportJokerGranted"), strings("SELECT DISTINCT type FROM tc_game_notifications"
                + " WHERE gamesessionid = ?", game.session()));
        assertEquals("Transport and buildings", text("SELECT DISTINCT subject FROM tc_game_push_outbox"
                + " WHERE gamesessionid = ?", game.session()));
        assertTold(game, game.hunter());
        assertTold(game, game.spectator());
    }

    @Test
    void withoutATimeZoneOfTheSessionTheTextsUseUtc() throws Exception {
        Game game = game();
        for (String zone : List.of("", "Mars/Olympus", "SystemV/EST5")) {
            execute("UPDATE tc_game_session_settings SET settings = ? WHERE gamesessionid = ?", "{\"local_tz\": \""
                    + zone + "\", \"game_settings\": {\"transport\": " + rules() + "}}", game.session());
            grant(game, game.ben(), TAXI, 1);
        }
        assertEquals(List.of("[13:00:00] You have 1 more taxi ride. 0 of 2 used. UTC"), strings("SELECT CONCAT(message,"
                + " ' ', timezone) FROM tc_game_notifications WHERE gamesessionid = ? ORDER BY id LIMIT 1",
                game.session()));
        assertEquals(3, told(game, game.ben()).size());
    }

    // Clean-up ----------------------------------------------------------------------------------------------

    @Test
    void aResetAndADeletionOfTheSessionRemoveEverything() throws Exception {
        Game game = game();
        enter(game.anna(), PT, 10);
        seconds(1);
        stop(game);
        new GameResetService(transactions, new GameProximityService(transactions, publisher), publisher)
                .reset(game.session(), key(), admin);
        assertEquals(List.of(), violations(game));
        assertEquals(List.of(), penalties(game));
        startGame(game.session());
        enter(game.anna(), PT, 10);
        seconds(1);
        assertEquals(1, running(game).size());
        stop(game);
        sessions.delete(game.session());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_transport_violations WHERE gamesessionid = ?",
                game.session()));
    }

}
