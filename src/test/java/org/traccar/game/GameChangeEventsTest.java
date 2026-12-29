package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The execution events of requests, jokers, speedhunts, relays, catches, control, timetable edits, settings, members
 * and pushes (log-redesign-plan.md, 4.6 and 4.9): every change has its event once, however it happens, with exactly
 * the documented fields; a change that is rolled back has none.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class GameChangeEventsTest extends GameTestBase {

    private static final String A = "00000000-0000-0000-0000-00000000000a";
    private static final String B = "00000000-0000-0000-0000-00000000000b";
    private static final String OPERATOR = "Operator on Laptop";

    private static final Set<String> PERSON = Set.of("memberId", "displayName");
    private static final Set<String> REQUEST = fields(PERSON, "requestId", "requestType", "requesterMemberId",
            "requesterName", "approvalRequired");
    private static final Set<String> REQUEST_OPTIONAL = Set.of("trackerId", "reason", "detail", "startsAt",
            "durationSeconds", "scheduledAt", "entryId", "pingNumber");
    private static final Set<String> JOKER_OPTIONAL = Set.of("memberId", "trackerId", "displayName", "pool",
            "durationSeconds", "requestId", "use", "actor", "reason");
    private static final Set<String> TRACKER = Set.of("trackerId");

    /** The fields of section 4.9 besides {@code type}: those every event has, and those it has when known. */
    private static final Map<String, List<Set<String>>> FIELDS = Map.ofEntries(
            Map.entry("request:submitted", List.of(REQUEST, REQUEST_OPTIONAL)),
            Map.entry("request:approved", List.of(REQUEST, REQUEST_OPTIONAL)),
            Map.entry("request:rejected", List.of(REQUEST, REQUEST_OPTIONAL)),
            Map.entry("request:cancelled", List.of(REQUEST, REQUEST_OPTIONAL)),
            Map.entry("request:expired", List.of(REQUEST, REQUEST_OPTIONAL)),
            Map.entry("request:failed", List.of(REQUEST, REQUEST_OPTIONAL)),
            Map.entry("joker:granted", List.of(Set.of("joker", "quantity", "actor"), Set.of("memberId", "trackerId",
                    "displayName", "pool", "durationSeconds", "reason"))),
            Map.entry("joker:revoked", List.of(Set.of("joker", "quantity", "actor"), Set.of("memberId", "trackerId",
                    "displayName", "pool", "durationSeconds", "reason"))),
            Map.entry("joker:planned", List.of(fields(PERSON, "joker", "reservationId", "overAllocated", "use"),
                    Set.of("trackerId", "durationSeconds", "requestId", "startsAt", "scheduledAt", "entryId",
                            "pingNumber", "runId", "actor"))),
            Map.entry("joker:returned", List.of(Set.of("joker", "reservationId", "overAllocated"), JOKER_OPTIONAL)),
            Map.entry("joker:used", List.of(Set.of("joker", "reservationId", "overAllocated"), JOKER_OPTIONAL)),
            Map.entry("speedhunt:started", List.of(fields(PERSON, "runId", "overAllocated"),
                    Set.of("trackerId", "actor", "requestId", "limit"))),
            Map.entry("speedhunt:ping", List.of(fields(PERSON, "runId", "pingNumber", "source"),
                    Set.of("trackerId", "limit", "requestId"))),
            Map.entry("speedhunt:ended", List.of(fields(PERSON, "runId", "outcome", "pings"),
                    Set.of("trackerId", "reason"))),
            Map.entry("relay:sent", List.of(fields(PERSON, "hunters", "jokerUsed", "overAllocated"),
                    Set.of("trackerId", "requestId", "reservationId"))),
            Map.entry("relay:groupSent", List.of(fields(PERSON, "recipients", "audience", "hunters", "jokerUsed",
                    "overAllocated"), Set.of("trackerId", "requestId", "reservationId"))),
            Map.entry("catch:added", List.of(fields(PERSON, "catchId"), Set.of("trackerId", "actor"))),
            Map.entry("catch:removed", List.of(fields(PERSON, "catchId"), Set.of("trackerId", "actor"))),
            Map.entry("control:acquired", List.of(Set.of("epoch", "user", "computer"), Set.of())),
            Map.entry("control:takenOver", List.of(Set.of("epoch", "user", "computer", "previousUser",
                    "previousComputer"), Set.of())),
            Map.entry("control:released", List.of(Set.of("epoch", "user", "computer"), Set.of())),
            Map.entry("control:expired", List.of(Set.of("epoch", "user", "computer"), Set.of("restart"))),
            Map.entry("timetable:edited", List.of(Set.of("revision", "counts", "changes"), Set.of())),
            Map.entry("settings:changed", List.of(Set.of("count", "changes"), Set.of())),
            Map.entry("member:added", List.of(PERSON, TRACKER)),
            Map.entry("member:renamed", List.of(fields(PERSON, "before"), TRACKER)),
            Map.entry("member:tracker", List.of(PERSON, Set.of("trackerId", "before", "after"))),
            Map.entry("member:account", List.of(fields(PERSON, "bound"), TRACKER)),
            Map.entry("member:retired", List.of(PERSON, TRACKER)),
            Map.entry("push:failed", List.of(PERSON, Set.of("trackerId", "subject", "text", "reason"))),
            Map.entry("push:uncertain", List.of(PERSON, Set.of("trackerId", "subject", "text", "reason"))));

    private static Set<String> fields(Set<String> base, String... more) {
        Set<String> result = new TreeSet<>(base);
        result.addAll(List.of(more));
        return result;
    }

    private GameControllerService controller;
    private GameExecutionService execution;
    private GameResetService resets;
    private GameRequestService requests;
    private GameJokerService jokers;
    private GameTimetableService timetables;
    private GameEffectsService effects;
    private GameLogService logs;
    private GamePushOutbox outbox;
    private String pushError;
    private int alice;
    private int bob;

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher), new GameAccessRule(transactions));
    }

    @Override
    protected void createServices() throws Exception {
        sessions = new GameSessionService(transactions, mapper, publisher);
        requests = new GameRequestService(transactions, mapper, publisher);
        controller = new GameControllerService(transactions, 30, 5, requests, publisher);
        execution = new GameExecutionService(transactions, controller, publisher);
        resets = new GameResetService(transactions, new GameProximityService(transactions, publisher), publisher);
        jokers = new GameJokerService(transactions, publisher);
        timetables = new GameTimetableService(transactions, mapper, publisher);
        effects = effectsService();
        logs = new GameLogService(transactions, publisher);
        outbox = new GamePushOutbox(transactions, (userId, notificator, subject, message, shownOn) -> {
            if (pushError != null) {
                throw new IllegalStateException(pushError);
            }
            return 0;
        }, () -> publisher);
        alice = (int) insert("INSERT INTO tc_users (name, email) VALUES (?, ?)", "Alice",
                "alice-" + UUID.randomUUID() + "@example.test");
        // An account without a name is labelled by its e-mail address elsewhere; events never show that.
        bob = (int) insert("INSERT INTO tc_users (name, email) VALUES (?, ?)", "",
                "bob-" + UUID.randomUUID() + "@example.test");
    }

    @BeforeEach
    void reset() throws Exception {
        clock.set(T0);
        execute("UPDATE tc_game_controller SET state = 'free', userid = NULL, instanceid = NULL WHERE id = 1");
        execute("UPDATE tc_game_session_state SET state = 'stopped', runningkey = NULL WHERE runningkey = 1");
        settlePushes();
        pushError = null;
        publisher.clear();
    }

    // Reading events ----------------------------------------------------------------------------------------

    private static String name(GameEvent event) {
        return event.category() + ":" + event.data().path("type").asText();
    }

    private static List<String> names(List<GameEvent> events) {
        return events.stream().map(GameChangeEventsTest::name).toList();
    }

    /** The events published since the last call, each checked against its documented fields. */
    private List<GameEvent> take() {
        List<GameEvent> events = List.copyOf(publisher.events);
        publisher.clear();
        for (GameEvent event : events) {
            List<Set<String>> fields = FIELDS.get(name(event));
            assertFalse(event.message().isBlank());
            assertFalse(event.message().contains("null"), event.message());
            assertFalse(event.message().contains("@example.test"), event.message());
            assertFalse(event.data().toString().contains("@example.test"), event.data().toString());
            assertTrue(event.data().toString().getBytes(StandardCharsets.UTF_8).length <= GameEvent.MAX_DATA);
            assertFalse(event.data().toString().contains(":null"), event.data().toString());
            if (fields == null) {
                continue;
            }
            Set<String> present = new TreeSet<>();
            event.data().fieldNames().forEachRemaining(present::add);
            assertTrue(present.remove("type"));
            Set<String> missing = new HashSet<>(fields.get(0));
            missing.removeAll(present);
            present.removeAll(fields.get(0));
            present.removeAll(fields.get(1));
            assertTrue(missing.isEmpty() && present.isEmpty(), name(event) + " misses " + missing + ", has " + present);
        }
        return events;
    }

    /** The published events of new kinds (those with documented fields above) by name. */
    private List<String> takeNames() {
        return names(take()).stream().filter(FIELDS::containsKey).toList();
    }

    private GameEvent only(String name) {
        List<GameEvent> events = take().stream().filter(event -> name(event).equals(name)).toList();
        assertEquals(1, events.size(), name + " in " + names(events));
        return events.getFirst();
    }

    private static void assertPerson(GameMember member, JsonNode data) {
        assertEquals(member.id(), data.path("memberId").asLong());
        assertEquals(member.displayName(), data.path("displayName").asText());
        assertEquals(member.trackerId(), data.has("trackerId") ? (Long) data.get("trackerId").asLong() : null);
    }

    // A game ------------------------------------------------------------------------------------------------

    private record Game(long session, long epoch, GameMember anna, GameMember ben, GameMember hunter) {
    }

    private static final String SETTINGS = "{\"break_duration_minutes\": 10, \"hunter_proximity_radius_m\": 150,"
            + " \"pings_per_speedhunt\": 3, \"allow_consecutive_speedhunts\": true}";

    private Game game() throws Exception {
        return game(SETTINGS);
    }

    /** A running game with two players and a hunter; the published events of its setup are dropped. */
    private Game game(String settings) throws Exception {
        long session = session(settings);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        for (GameMember member : List.of(anna, ben)) {
            resources.addMirror(session, device(), member.id(), "hunter", null);
        }
        trackerPosition(anna.trackerId(), 47.1, 8.5, T0);
        trackerPosition(ben.trackerId(), 47.2, 8.6, T0);
        trackerPosition(hunter.trackerId(), 47.3, 8.7, T0);
        long epoch = controller.acquire(alice, A, "Laptop").lease().epoch();
        execution.change(session, GameExecutionService.RUNNING, alice, epoch);
        publisher.clear();
        return new Game(session, epoch, anna, ben, hunter);
    }

    private void grant(Game game, GameMember member, String type, int quantity) throws Exception {
        jokers.change(game.session(), new GameJokerService.Change(member == null ? null : member.id(), type,
                quantity, null, null), OPERATOR);
        publisher.clear();
    }

    private GameRequest submit(GameMember member, String type, GameMember target, String parameters)
            throws Exception {
        return requests.submit(member, new GameRequestService.Submission(type, target == null ? null : target.id(),
                target == null ? null : memberRevision(target.id()), parameters == null ? null : json(parameters)));
    }

    private GameEffectsService.Outcome deliver(Game game, List<GameOperation> operations,
                                               List<GamePingEngine.Intent> pings,
                                               List<GameRequestService.Completion> completions,
                                               List<GameJokerService.Use> uses) throws Exception {
        return effects.apply(game.session(), game.epoch(), new GameEffectsService.Delivery(
                "delivery-" + UUID.randomUUID(), operations, pings, null, null, null, completions, uses));
    }

    private GameEffectsService.Outcome apply(Game game, GameOperation... operations) throws Exception {
        return deliver(game, List.of(operations), null, null, null);
    }

    private static List<GameRequestService.Completion> outcome(long id, String status, String message) {
        return List.of(new GameRequestService.Completion(id, status, message, "The detail"));
    }

    private void succeed(Game game, long id) throws Exception {
        requests.claim(game.session(), id, game.epoch());
        deliver(game, List.of(), null, outcome(id, GameRequest.SUCCEEDED, "Done"), null);
    }

    private static GameOperation.PingDelivered ping(GameMember target, int number, String source, Long request) {
        return new GameOperation.PingDelivered(target.id(), number, GameState.STATIC, source, request, null,
                "Operator", true);
    }

    private void stop(Game game) throws Exception {
        execution.change(game.session(), GameExecutionService.STOPPED, alice, game.epoch());
    }

    private static String plannedPing(int number) {
        return "{\"pingNumber\": " + number + ", \"latitude\": 47.0, \"longitude\": 8.0}";
    }

    // Requests ----------------------------------------------------------------------------------------------

    @Test
    void aRequestHasAnEventForEveryStepButItsSuccess() throws Exception {
        Game game = game();
        grant(game, game.anna(), GameJokerRepository.HUNTER_POSITIONS, 5);
        GameRequest request = submit(game.anna(), GameRequest.HUNTER_POSITIONS, null, null);
        GameEvent submitted = only("request:submitted");
        assertPerson(game.anna(), submitted.data());
        assertEquals(request.id(), submitted.data().get("requestId").asLong());
        assertEquals(GameRequest.HUNTER_POSITIONS, submitted.data().get("requestType").asText());
        assertEquals(game.anna().id(), submitted.data().get("requesterMemberId").asLong());
        assertEquals(game.anna().displayName(), submitted.data().get("requesterName").asText());
        assertTrue(submitted.data().get("approvalRequired").asBoolean());

        requests.decide(game.session(), request.id(), "approve", GameText.of("Fine", null), "Checked");
        GameEvent approved = only("request:approved");
        assertPerson(game.anna(), approved.data());
        assertEquals("Fine", approved.data().get("reason").asText());
        assertEquals("Checked", approved.data().get("detail").asText());
        succeed(game, request.id());
        // The success itself has no event; the joker's use has.
        assertEquals(List.of("joker:used"), takeNames());

        long rejected = submit(game.anna(), GameRequest.HUNTER_POSITIONS, null, null).id();
        publisher.clear();
        requests.decide(game.session(), rejected, "reject", GameText.of("Not now", null), null);
        assertEquals("Not now", only("request:rejected").data().get("reason").asText());
        assertStatus(409, () -> requests.decide(game.session(), rejected, "reject", null, null));
        assertTrue(take().isEmpty());

        long failed = submit(game.anna(), GameRequest.HUNTER_POSITIONS, null, null).id();
        publisher.clear();
        deliver(game, List.of(), null, outcome(failed, GameRequest.FAILED, "No hunter"), null);
        assertEquals(List.of("request:failed"), takeNames());
        // The same outcome again changes nothing.
        deliver(game, List.of(), null, outcome(failed, GameRequest.FAILED, "No hunter"), null);
        assertTrue(takeNames().isEmpty());

        long cancelled = submit(game.anna(), GameRequest.HUNTER_POSITIONS, null, null).id();
        publisher.clear();
        requests.cancel(game.anna(), cancelled);
        assertPerson(game.anna(), only("request:cancelled").data());
    }

    @Test
    void aHuntersRequestNamesItsTargetAndWhoAsked() throws Exception {
        Game game = game();
        grant(game, null, GameJokerRepository.SPEEDHUNT, 1);
        GameRequest request = submit(game.hunter(), GameRequest.STATIC_PING, game.ben(), null);
        GameEvent event = only("request:submitted");
        assertPerson(game.ben(), event.data());
        assertEquals(game.hunter().id(), event.data().get("requesterMemberId").asLong());
        assertEquals(game.hunter().displayName(), event.data().get("requesterName").asText());
        // Another tracker of the one who asked closes it.
        members.bindTracker(game.session(), game.hunter().id(), device());
        List<GameEvent> events = take();
        assertEquals(List.of("member:tracker", "request:expired"), names(events));
        assertEquals(request.id(), events.getLast().data().get("requestId").asLong());
    }

    @Test
    void openRequestsEndWithAStopACatchAndARetirementEachWithItsOwnEvent() throws Exception {
        Game game = game();
        for (GameMember member : List.of(game.anna(), game.ben())) {
            grant(game, member, GameJokerRepository.HUNTER_POSITIONS, 3);
        }
        grant(game, null, GameJokerRepository.SPEEDHUNT, 3);
        submit(game.anna(), GameRequest.HUNTER_POSITIONS, null, null);
        publisher.clear();
        apply(game, new GameOperation.Catch(game.anna().id(), OPERATOR));
        List<GameEvent> events = take();
        assertEquals(List.of("catch:added", "request:cancelled"), names(events));
        assertPerson(game.anna(), events.getLast().data());

        long claimed = submit(game.hunter(), GameRequest.STATIC_PING, game.ben(), null).id();
        requests.claim(game.session(), claimed, game.epoch());
        submit(game.ben(), GameRequest.HUNTER_POSITIONS, null, null);
        publisher.clear();
        stop(game);
        events = take();
        assertEquals(List.of("request:failed", "request:cancelled", "game:gameStopped"), names(events));
        assertEquals(claimed, events.getFirst().data().get("requestId").asLong());
        assertEquals(GameExecutionService.STOPPED_MESSAGE, events.get(1).data().get("reason").asText());

        execution.change(game.session(), GameExecutionService.RUNNING, alice, game.epoch());
        submit(game.ben(), GameRequest.HUNTER_POSITIONS, null, null);
        submit(game.hunter(), GameRequest.STATIC_PING, game.ben(), null);
        publisher.clear();
        members.retire(game.session(), game.ben().id());
        assertEquals(List.of("member:retired", "request:expired", "request:expired"), takeNames());
    }

    // Jokers ------------------------------------------------------------------------------------------------

    @Test
    void grantsAndRevocationsNameTheHolderTheJokerAndTheActor() throws Exception {
        Game game = game();
        jokers.change(game.session(), new GameJokerService.Change(game.anna().id(), GameJokerRepository.BREAK, 2,
                null, "A gift"), OPERATOR);
        JsonNode granted = only("joker:granted").data();
        assertPerson(game.anna(), granted);
        assertEquals(GameJokerRepository.BREAK, granted.get("joker").asText());
        assertEquals(600, granted.get("durationSeconds").asInt());
        assertEquals(2, granted.get("quantity").asInt());
        assertEquals(OPERATOR, granted.get("actor").asText());
        assertEquals("A gift", granted.get("reason").asText());
        jokers.change(game.session(), new GameJokerService.Change(null, GameJokerRepository.SPEEDHUNT, 3, null,
                null), OPERATOR);
        JsonNode pool = only("joker:granted").data();
        assertTrue(pool.get("pool").asBoolean());
        assertFalse(pool.has("memberId") || pool.has("displayName") || pool.has("durationSeconds"));
        jokers.change(game.session(), new GameJokerService.Change(null, GameJokerRepository.SPEEDHUNT, -1, null,
                null), OPERATOR);
        assertEquals(1, only("joker:revoked").data().get("quantity").asInt());
        // Refused: more than there are.
        assertStatus(409, () -> jokers.change(game.session(), new GameJokerService.Change(null,
                GameJokerRepository.SPEEDHUNT, -5, null, null), OPERATOR));
        assertTrue(take().isEmpty());
    }

    @Test
    void aPlannedBreakIsPlannedByItsRequestOrTheOperatorAndReturnedByItsOwner() throws Exception {
        Game game = game();
        grant(game, game.anna(), GameJokerRepository.BREAK, 1);
        Instant start = T0.plusSeconds(3600);
        GameRequest request = submit(game.anna(), GameRequest.BREAK, null, "{\"startsAt\": \"" + start + "\"}");
        JsonNode submitted = only("request:submitted").data();
        assertEquals(start.toString(), submitted.get("startsAt").asText());
        assertEquals(600, submitted.get("durationSeconds").asInt());
        succeed(game, request.id());
        JsonNode planned = only("joker:planned").data();
        assertPerson(game.anna(), planned);
        assertEquals("break", planned.get("use").asText());
        assertEquals(start.toString(), planned.get("startsAt").asText());
        assertEquals(600, planned.get("durationSeconds").asInt());
        assertEquals(request.id(), planned.get("requestId").asLong());
        assertFalse(planned.get("overAllocated").asBoolean());
        long reservation = planned.get("reservationId").asLong();
        jokers.cancel(game.anna(), reservation);
        JsonNode returned = only("joker:returned").data();
        assertPerson(game.anna(), returned);
        assertEquals(reservation, returned.get("reservationId").asLong());
        assertEquals("break", returned.get("use").asText());
        assertEquals(game.anna().displayName(), returned.get("actor").asText());

        jokers.planBreak(game.session(), game.ben().id(), start.toString(), 1200, true, OPERATOR);
        planned = only("joker:planned").data();
        assertPerson(game.ben(), planned);
        assertTrue(planned.get("overAllocated").asBoolean());
        assertEquals(OPERATOR, planned.get("actor").asText());
        assertFalse(planned.has("requestId"));
        // A catch returns the planned joker.
        apply(game, new GameOperation.Catch(game.ben().id(), OPERATOR));
        assertEquals(List.of("catch:added", "joker:returned"), takeNames());
        // A planned break that starts has its own break event, not a second one of the joker.
        jokers.planBreak(game.session(), game.anna().id(), start.toString(), null, true, OPERATOR);
        publisher.clear();
        clock.set(start);
        breakTick(game.session());
        assertEquals(List.of("break:started"), names(take()));
    }

    @Test
    void anImmediateBreakUsesItsJoker() throws Exception {
        Game game = game();
        grant(game, game.anna(), GameJokerRepository.BREAK, 1);
        GameRequest request = submit(game.anna(), GameRequest.BREAK, null, null);
        requests.claim(game.session(), request.id(), game.epoch());
        publisher.clear();
        deliver(game, List.of(new GameOperation.BreakStarted(request.id())), null,
                outcome(request.id(), GameRequest.SUCCEEDED, "Started"), null);
        JsonNode used = only("joker:used").data();
        assertPerson(game.anna(), used);
        assertEquals("break", used.get("use").asText());
        assertEquals(request.id(), used.get("requestId").asLong());
    }

    @Test
    void timetableFakesArePlannedAndReturnedHoweverTheirPingGoes() throws Exception {
        Game game = game();
        grant(game, game.anna(), GameJokerRepository.FAKE_PING, 9);
        List<Long> slots = timetable(timetables, game.session(), List.of(game.anna(), game.ben()),
                row(T0.plusSeconds(600), game.anna(), "p"), row(T0.plusSeconds(700), game.anna(), "p"),
                row(T0.plusSeconds(800), game.anna(), "p"));
        publisher.clear();
        List<Long> reservations = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            long entry = entry(timetables, game.session(), slots.get(i), game.anna().id()).id();
            long request = submit(game.anna(), GameRequest.FAKE_PING, null, "{\"entryId\": " + entry
                    + ", \"latitude\": 47.1, \"longitude\": 8.5}").id();
            JsonNode submitted = only("request:submitted").data();
            assertEquals(entry, submitted.get("entryId").asLong());
            assertEquals(T0.plusSeconds(600 + 100 * i).toString(), submitted.get("scheduledAt").asText());
            succeed(game, request);
            JsonNode planned = only("joker:planned").data();
            assertEquals("timetable", planned.get("use").asText());
            assertEquals(entry, planned.get("entryId").asLong());
            assertEquals(T0.plusSeconds(600 + 100 * i).toString(), planned.get("scheduledAt").asText());
            // An event never shows where a fake ping goes.
            assertFalse(submitted.has("latitude") || planned.has("latitude"));
            reservations.add(planned.get("reservationId").asLong());
        }
        // The row is deleted, the cell no longer reaches the hunters, the owner cancels, the member is retired.
        change(game, new GameTimetableService.Change(GameTimetableService.REMOVE_SLOT, null, slots.get(0), null, null,
                null, null, null, null));
        List<GameEvent> events = take();
        assertEquals(List.of("joker:returned", "timetable:edited"), names(events));
        assertEquals(reservations.get(0), (Long) events.getFirst().data().get("reservationId").asLong());
        assertEquals("timetable", events.getFirst().data().get("use").asText());
        change(game, new GameTimetableService.Change(GameTimetableService.SET_CELL, null, slots.get(1), null, null,
                game.anna().id(), "b", null, null));
        assertEquals(List.of("joker:returned", "timetable:edited"), takeNames());
        members.retire(game.session(), game.anna().id());
        events = take();
        assertEquals(List.of("member:retired", "joker:returned"), names(events).stream()
                .filter(FIELDS::containsKey).toList());
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_session_logs WHERE gamesessionid = ?"
                + " AND category = 'joker' AND data LIKE ?", game.session(),
                "%\"returned\"%\"reservationId\":" + reservations.get(2) + ",%"));
    }

    private void change(Game game, GameTimetableService.Change... changes) throws Exception {
        timetables.changes(game.session(), new GameTimetableService.ChangeSet("change-" + UUID.randomUUID(),
                timetables.get(game.session()).revision(), List.of(changes)));
    }

    @Test
    void aHunterPositionsJokerIsReportedByItsRelayOrByItself() throws Exception {
        Game game = game();
        grant(game, game.anna(), GameJokerRepository.HUNTER_POSITIONS, 5);
        long hunterMirror = resources.addMirror(game.session(), device(), game.hunter().id(), null,
                game.anna().id()).deviceId();
        publisher.clear();
        // A relay fulfils a request.
        long request = submit(game.anna(), GameRequest.HUNTER_POSITIONS, null, null).id();
        requests.claim(game.session(), request, game.epoch());
        publisher.clear();
        deliver(game, List.of(), List.of(relay(game.anna(), outcome(request, GameRequest.SUCCEEDED, "Done"), null)),
                null, null);
        assertNotNull(latest(hunterMirror));
        JsonNode sent = only("relay:sent").data();
        assertPerson(game.anna(), sent);
        assertEquals(1, sent.get("hunters").asInt());
        assertEquals(request, sent.get("requestId").asLong());
        assertTrue(sent.get("jokerUsed").asBoolean());
        assertTrue(sent.get("reservationId").asLong() > 0);
        // An operator's relay uses one directly, beyond the allocation, or none.
        grant(game, game.anna(), GameJokerRepository.HUNTER_POSITIONS, -4);
        deliver(game, List.of(), List.of(relay(game.anna(), null, List.of(new GameJokerService.Use(game.anna().id(),
                GameJokerRepository.HUNTER_POSITIONS, true, "Manual relay")))), null, null);
        assertEquals(List.of("relay:sent"), names(take()));
        deliver(game, List.of(), List.of(relay(game.anna(), null, List.of(new GameJokerService.Use(game.anna().id(),
                GameJokerRepository.HUNTER_POSITIONS, true, "Manual relay")))), null, null);
        assertTrue(only("relay:sent").data().get("overAllocated").asBoolean());
        deliver(game, List.of(), List.of(relay(game.anna(), null, null)), null, null);
        sent = only("relay:sent").data();
        assertFalse(sent.get("jokerUsed").asBoolean() || sent.has("reservationId") || sent.has("requestId"));
        // Without a relay, the use has its own event.
        deliver(game, List.of(), null, null, List.of(new GameJokerService.Use(game.anna().id(),
                GameJokerRepository.HUNTER_POSITIONS, true, "By phone")));
        JsonNode used = only("joker:used").data();
        assertPerson(game.anna(), used);
        assertEquals(GameJokerRepository.HUNTER_POSITIONS, used.get("joker").asText());
        assertTrue(used.get("overAllocated").asBoolean());
        assertFalse(used.has("use"));
    }

    private static GamePingEngine.Intent relay(GameMember recipient, List<GameRequestService.Completion> completions,
                                               List<GameJokerService.Use> uses) {
        return new GamePingEngine.Intent(GamePingEngine.RELAY, null, recipient.id(), null, null, null, null,
                new GamePingEngine.Effects(null, completions, uses), null);
    }

    @Test
    void aGroupHunterPingHasOneEventForEveryoneItReached() throws Exception {
        Game game = game();
        for (GameMember member : List.of(game.anna(), game.ben())) {
            resources.addMirror(game.session(), device(), game.hunter().id(), null, member.id());
        }
        publisher.clear();
        jokers.change(game.session(), new GameJokerService.Change(game.anna().id(),
                GameJokerRepository.GROUP_HUNTER_PING, 1, null, null), OPERATOR);
        GameEvent granted = only("joker:granted");
        assertEquals(GameJokerRepository.GROUP_HUNTER_PING, granted.data().get("joker").asText());
        assertTrue(granted.message().contains("one group hunter ping joker"), granted.message());
        long request = submit(game.anna(), GameRequest.GROUP_HUNTER_PING, null, null).id();
        assertTrue(only("request:submitted").message().contains("a group hunter ping"));
        requests.claim(game.session(), request, game.epoch());
        publisher.clear();
        var completion = new GameRequestService.Completion(request, GameRequest.SUCCEEDED, "Sent", null);
        deliver(game, List.of(), List.of(new GamePingEngine.Intent(GamePingEngine.GROUP_RELAY, null,
                game.anna().id(), null, null, null, null,
                new GamePingEngine.Effects(null, List.of(completion), null), null)), null, null);
        List<GameEvent> events = take();
        // One event for the whole group; no other event reports the joker or the request.
        assertEquals(List.of("relay:groupSent"), names(events));
        GameEvent event = events.getFirst();
        assertPerson(game.anna(), event.data());
        JsonNode data = event.data();
        assertEquals("ownGroup", data.get("audience").asText());
        assertEquals("[" + game.anna().id() + "," + game.ben().id() + "]", data.get("recipients").toString());
        assertEquals("The group hunter ping of " + game.anna().displayName() + " sent the positions of 1 hunter to 2"
                + " people, with a joker.", event.message());
        assertEquals(request, data.get("requestId").asLong());
        assertTrue(data.get("jokerUsed").asBoolean() && !data.get("overAllocated").asBoolean());
        assertEquals(1, data.get("hunters").asInt());
    }

    // Speedhunts --------------------------------------------------------------------------------------------

    @Test
    void aSpeedhuntStartsSendsItsPingsAndEnds() throws Exception {
        Game game = game();
        grant(game, null, GameJokerRepository.SPEEDHUNT, 1);
        apply(game, ping(game.anna(), 1, GameState.REAL, null));
        List<GameEvent> events = take();
        assertEquals(List.of("speedhunt:started", "speedhunt:ping"), names(events));
        JsonNode started = events.getFirst().data();
        assertPerson(game.anna(), started);
        long run = started.get("runId").asLong();
        assertEquals("The speedhunt on " + game.anna().displayName() + " started (by Operator).",
                events.getFirst().message());
        assertEquals("Speedhunt ping 1 of 3 of " + game.anna().displayName() + " sent.", events.getLast().message());
        assertEquals("Operator", started.get("actor").asText());
        assertEquals(3, started.get("limit").asInt());
        assertFalse(started.get("overAllocated").asBoolean());
        JsonNode first = events.getLast().data();
        assertPerson(game.anna(), first);
        assertEquals(run, first.get("runId").asLong());
        assertEquals(1, first.get("pingNumber").asInt());
        assertEquals(3, first.get("limit").asInt());
        assertEquals("real", first.get("source").asText());

        apply(game, ping(game.anna(), 2, GameState.OPERATOR_FAKE, null));
        assertEquals("operatorFake", only("speedhunt:ping").data().get("source").asText());
        // A refused ping leaves no event, not even the first operation of its delivery.
        assertStatus(409, () -> apply(game, new GameOperation.Catch(game.ben().id(), OPERATOR),
                ping(game.anna(), 7, GameState.REAL, null)));
        assertTrue(take().isEmpty());
        apply(game, new GameOperation.RunEnded(game.anna().id(), GameState.TERMINATED, "Enough"));
        JsonNode ended = only("speedhunt:ended").data();
        assertPerson(game.anna(), ended);
        assertEquals(run, ended.get("runId").asLong());
        assertEquals(GameState.TERMINATED, ended.get("outcome").asText());
        assertEquals("Enough", ended.get("reason").asText());
        assertEquals(2, ended.get("pings").asInt());

        // Another one, beyond the allocation, that reaches its limit.
        apply(game, ping(game.ben(), 1, GameState.REAL, null));
        assertTrue(take().getFirst().data().get("overAllocated").asBoolean());
        apply(game, ping(game.ben(), 2, GameState.REAL, null));
        publisher.clear();
        apply(game, ping(game.ben(), 3, GameState.REAL, null),
                new GameOperation.RunEnded(game.ben().id(), GameState.COMPLETED, null));
        events = take();
        assertEquals(List.of("speedhunt:ping", "speedhunt:ended"), names(events));
        assertEquals(GameState.COMPLETED, events.getLast().data().get("outcome").asText());
        assertEquals(3, events.getLast().data().get("pings").asInt());
    }

    @Test
    void aSpeedhuntEndsWithTheRetirementOfItsTarget() throws Exception {
        Game game = game();
        apply(game, ping(game.anna(), 1, GameState.REAL, null));
        publisher.clear();
        members.retire(game.session(), game.anna().id());
        List<GameEvent> events = take();
        assertEquals(List.of("member:retired", "speedhunt:ended"), names(events));
        assertEquals(1, events.getLast().data().get("pings").asInt());
        assertPerson(game.anna(), events.getFirst().data());
    }

    @Test
    void aSpeedhuntRequestIsNamedByTheRunAndItsPoolJokerReturnsWhenNothingWasSent() throws Exception {
        Game game = game();
        grant(game, null, GameJokerRepository.SPEEDHUNT, 1);
        long request = submit(game.hunter(), GameRequest.STATIC_PING, game.anna(), null).id();
        requests.claim(game.session(), request, game.epoch());
        publisher.clear();
        deliver(game, List.of(ping(game.anna(), 1, GameState.REAL, request)), null,
                outcome(request, GameRequest.SUCCEEDED, "Sent"), null);
        List<GameEvent> events = take();
        assertEquals(List.of("speedhunt:started", "speedhunt:ping"), names(events));
        for (GameEvent event : events) {
            assertEquals(request, event.data().get("requestId").asLong());
        }
        apply(game, new GameOperation.RunEnded(game.anna().id(), GameState.TERMINATED, null));
        grant(game, null, GameJokerRepository.SPEEDHUNT, 1);
        long second = submit(game.hunter(), GameRequest.STATIC_PING, game.ben(), null).id();
        succeed(game, second);
        publisher.clear();
        apply(game, new GameOperation.PingFailed(game.ben().id(), "Nobody was reached"));
        JsonNode returned = only("joker:returned").data();
        assertTrue(returned.get("pool").asBoolean());
        assertEquals("speedhunt", returned.get("use").asText());
        assertEquals("Nobody was reached", returned.get("reason").asText());
    }

    @Test
    void aSpeedhuntFakeIsUsedOrReturnedExactlyOnce() throws Exception {
        Game game = game();
        grant(game, null, GameJokerRepository.SPEEDHUNT, 3);
        for (GameMember member : List.of(game.anna(), game.ben())) {
            grant(game, member, GameJokerRepository.FAKE_PING, 5);
        }
        // Anna plans her fake for ping 1, Ben his for ping 2 of the next speedhunt, which is on Anna.
        succeed(game, submit(game.anna(), GameRequest.FAKE_PING, null, plannedPing(1)).id());
        JsonNode planned = take().stream().filter(event -> name(event).equals("joker:planned")).findFirst()
                .orElseThrow().data();
        assertEquals("speedhunt", planned.get("use").asText());
        assertEquals(1, planned.get("pingNumber").asInt());
        assertFalse(planned.has("runId"));
        succeed(game, submit(game.ben(), GameRequest.FAKE_PING, null, plannedPing(2)).id());
        publisher.clear();
        apply(game, ping(game.anna(), 1, GameState.REAL, null));
        List<GameEvent> events = take();
        // Anna's own fake is reported by the ping that applies it, Ben's by its own event.
        assertEquals(List.of("speedhunt:started", "joker:used", "speedhunt:ping"), names(events));
        assertPerson(game.ben(), events.get(1).data());
        assertEquals("speedhunt", events.get(1).data().get("use").asText());
        long run = events.getFirst().data().get("runId").asLong();
        assertEquals("jokerFake", events.get(2).data().get("source").asText());

        // A fake planned on a ping of the running speedhunt that it does not reach returns.
        String token = transactions.read(transaction -> GameRequestService.runningWindows(transaction,
                game.session())).getFirst().runToken();
        succeed(game, submit(game.anna(), GameRequest.FAKE_PING, null, "{\"pingNumber\": 3, \"latitude\": 47.0,"
                + " \"longitude\": 8.0, \"runToken\": \"" + token + "\"}").id());
        planned = take().stream().filter(event -> name(event).equals("joker:planned")).findFirst().orElseThrow()
                .data();
        assertEquals(run, planned.get("runId").asLong());
        assertEquals(3, planned.get("pingNumber").asInt());
        apply(game, new GameOperation.RunEnded(game.anna().id(), GameState.TERMINATED, "Enough"));
        events = take();
        assertEquals(List.of("speedhunt:ended", "joker:returned"), names(events));
        assertPerson(game.anna(), events.getLast().data());
    }

    @Test
    void aLivePingHasOnlyItsLiveEvent() throws Exception {
        Game game = game();
        grant(game, null, GameJokerRepository.SPEEDHUNT, 1);
        grant(game, game.anna(), GameJokerRepository.FAKE_PING, 1);
        succeed(game, submit(game.anna(), GameRequest.FAKE_PING, null, plannedPing(1)).id());
        execution(new GameLiveUploadRunner(transactions, publisher, engine())).schedule(null);
        try {
            apply(game, new GameOperation.LiveUploadStarted(GameState.SPEEDHUNT_PING, game.anna().id(), null, true,
                    false, false, 10, T0.plusSeconds(60).toString(), null, null, null, true, null, null));
            publisher.clear();
            scheduler.runPending();
            scheduler.advance(Duration.ofSeconds(2));
            List<GameEvent> events = take();
            // The sample reports the ping and the fake it applied.
            assertEquals(List.of("speedhunt:started"), names(events).stream().filter(FIELDS::containsKey).toList());
            JsonNode sample = events.stream().filter(event -> name(event).equals("live:sample")).findFirst()
                    .orElseThrow().data();
            assertTrue(sample.path("ping").path("jokerFake").asBoolean(), sample.toString());
        } finally {
            scheduler.shutdown();
        }
    }

    // Catches -----------------------------------------------------------------------------------------------

    @Test
    void aCatchAndItsRemovalHaveOneEventEach() throws Exception {
        Game game = game();
        long id = apply(game, new GameOperation.Catch(game.anna().id(), OPERATOR)).operations().getFirst().id();
        JsonNode added = only("catch:added").data();
        assertPerson(game.anna(), added);
        assertEquals(id, added.get("catchId").asLong());
        assertEquals(OPERATOR, added.get("actor").asText());
        assertStatus(409, () -> apply(game, new GameOperation.Catch(game.anna().id(), OPERATOR)));
        assertTrue(take().isEmpty());
        apply(game, new GameOperation.Release(game.anna().id()));
        JsonNode removed = only("catch:removed").data();
        assertPerson(game.anna(), removed);
        assertEquals(id, removed.get("catchId").asLong());
    }

    // Control -----------------------------------------------------------------------------------------------

    @Test
    void controlChangesOfARunningGameAreInItsLog() throws Exception {
        Game game = game();
        // The same Tool again: nothing changed.
        controller.acquire(alice, A, "Laptop", game.epoch());
        assertTrue(take().isEmpty());
        long epoch = controller.takeover(bob, B, "Desk").lease().epoch();
        JsonNode taken = only("control:takenOver").data();
        assertEquals(epoch, taken.get("epoch").asLong());
        assertEquals("administrator", taken.get("user").asText());
        assertEquals("Desk", taken.get("computer").asText());
        assertEquals("Alice", taken.get("previousUser").asText());
        assertEquals("Laptop", taken.get("previousComputer").asText());
        controller.release(bob, epoch);
        assertEquals(epoch, only("control:released").data().get("epoch").asLong());
        controller.release(bob, epoch);
        assertTrue(take().isEmpty());

        epoch = controller.acquire(alice, A, "Laptop").lease().epoch();
        JsonNode acquired = only("control:acquired").data();
        assertEquals("Alice", acquired.get("user").asText());
        assertEquals("Laptop", acquired.get("computer").asText());
        clock.advance(Duration.ofSeconds(31));
        assertTrue(controller.recordExpiry());
        assertEquals(epoch, only("control:expired").data().get("epoch").asLong());
        assertFalse(controller.recordExpiry());
        assertTrue(take().isEmpty());

        // An expiry that nobody recorded yet comes before the acquisition that finds it.
        controller.acquire(alice, A, "Laptop");
        clock.advance(Duration.ofSeconds(31));
        publisher.clear();
        controller.acquire(bob, B, "Desk");
        assertEquals(List.of("control:expired", "control:acquired"), names(take()));
        // A restart of the server ends the lease.
        assertTrue(controller.endAfterRestart());
        GameEvent restarted = only("control:expired");
        assertTrue(restarted.message().contains("the server restarted"), restarted.message());
        assertTrue(restarted.data().get("restart").asBoolean());
        assertEquals(game.session(), restarted.gameSessionId());
        assertFalse(controller.endAfterRestart());
        assertTrue(take().isEmpty());
    }

    @Test
    void gameEventsNameAnAccountWithoutANameAsAdministrator() throws Exception {
        long session = session(SETTINGS);
        long epoch = controller.acquire(bob, B, "Desk").lease().epoch();
        execution.change(session, GameExecutionService.RUNNING, bob, epoch);
        assertEquals("administrator on Desk", only("game:gameStarted").data().get("changedBy").asText());
        timetables.setExecution(session, true, bob);
        assertEquals("administrator", only("timetable:execution").data().get("changedBy").asText());
        execution.testEvent(session, "Drill", bob);
        assertEquals("administrator", only("game:test").data().get("sentBy").asText());
        execution.change(session, GameExecutionService.STOPPED, bob, epoch);
        GameEvent stopped = only("game:gameStopped");
        assertEquals("Game stopped by administrator on Desk", stopped.message());
        resets.reset(session, UUID.randomUUID().toString(), bob);
        assertEquals("administrator on Desk", only("game:gameReset").data().get("changedBy").asText());
    }

    @Test
    void controlChangesWithoutARunningGameHaveNoEvent() throws Exception {
        Game game = game();
        stop(game);
        publisher.clear();
        long epoch = controller.takeover(bob, B, "Desk").lease().epoch();
        controller.release(bob, epoch);
        controller.acquire(alice, A, "Laptop");
        clock.advance(Duration.ofSeconds(31));
        controller.recordExpiry();
        assertTrue(take().isEmpty());
    }

    @Test
    @Timeout(60)
    void aControlChangeDuringARunningDeliveryDoesNotBlock() throws Exception {
        Game game = game();
        for (int i = 0; i < 5; i++) {
            long epoch = game.epoch() + i;
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch released = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                // Like a delivery or a runner: it holds the session and then reads and locks the lease row.
                var delivery = executor.submit(() -> transactions.write(transaction -> {
                    transaction.lockSession(game.session());
                    locked.countDown();
                    released.await(500, TimeUnit.MILLISECONDS);
                    GameControllerService.row(transaction, true);
                    return GameLogService.event(transaction, publisher, game.session(), GameEvent.GAME, "Delivery",
                            JsonNodeFactory.instance.objectNode().put("type", "test"));
                }));
                assertTrue(locked.await(10, TimeUnit.SECONDS));
                boolean even = i % 2 == 0;
                var takeover = executor.submit(() -> controller.takeover(even ? bob : alice, even ? B : A,
                        even ? "Desk" : "Laptop"));
                assertNotNull(delivery.get(20, TimeUnit.SECONDS));
                assertEquals(epoch + 1, takeover.get(20, TimeUnit.SECONDS).lease().epoch());
                released.countDown();
            }
            assertEquals(List.of("game:test", "control:takenOver"), names(take()));
        }
    }

    // Timetable ---------------------------------------------------------------------------------------------

    @Test
    void aTimetableEditCountsAndListsWhatItChanged() throws Exception {
        Game game = game();
        List<Long> slots = timetable(timetables, game.session(), List.of(game.anna(), game.ben()),
                row(T0.plusSeconds(600), game.anna(), "p", game.ben(), "p"),
                row(T0.plusSeconds(700), game.anna(), "p"), row(T0.plusSeconds(800), game.anna(), "p"));
        JsonNode added = only("timetable:edited").data();
        assertEquals("{\"added\":3,\"moved\":0,\"removed\":0,\"cells\":0}", added.get("counts").toString());
        assertEquals("{\"change\":\"added\",\"scheduledAt\":\"" + T0.plusSeconds(600) + "\"}",
                added.get("changes").get(0).toString());
        assertEquals(timetables.get(game.session()).revision(), added.get("revision").asLong());

        change(game, new GameTimetableService.Change(GameTimetableService.MOVE_SLOT, null, slots.get(1),
                        T0.plusSeconds(750).toString(), null, null, null, null, null),
                new GameTimetableService.Change(GameTimetableService.REMOVE_SLOT, null, slots.get(2), null, null, null,
                        null, null, null),
                new GameTimetableService.Change(GameTimetableService.SET_CELL, null, slots.get(0), null, null,
                        game.anna().id(), "2H", null, null),
                new GameTimetableService.Change(GameTimetableService.CLEAR_CELL, null, slots.get(0), null, null,
                        game.ben().id(), null, null, null));
        JsonNode edited = only("timetable:edited").data();
        assertEquals("{\"added\":0,\"moved\":1,\"removed\":1,\"cells\":2}", edited.get("counts").toString());
        assertEquals("{\"change\":\"moved\",\"from\":\"" + T0.plusSeconds(700) + "\",\"to\":\""
                + T0.plusSeconds(750) + "\"}", edited.get("changes").get(0).toString());
        assertEquals("{\"change\":\"removed\",\"scheduledAt\":\"" + T0.plusSeconds(800) + "\"}",
                edited.get("changes").get(1).toString());
        JsonNode cell = edited.get("changes").get(2);
        assertEquals("cell", cell.get("change").asText());
        assertPerson(game.anna(), cell);
        assertEquals(T0.plusSeconds(600).toString(), cell.get("scheduledAt").asText());
        assertEquals("p", cell.get("before").asText());
        assertEquals("2H", cell.get("after").asText());
        assertFalse(edited.get("changes").get(3).has("after"));

        // More than 20 changes: the totals count them all. A refused changeset has no event.
        Row[] many = new Row[30];
        for (int i = 0; i < many.length; i++) {
            many[i] = row(T0.plusSeconds(2000 + i * 100L), game.anna(), "p");
        }
        timetable(timetables, game.session(), List.of(game.anna()), many);
        JsonNode large = only("timetable:edited").data();
        assertEquals(30, large.get("counts").get("added").asInt());
        assertEquals(20, large.get("changes").size());
        assertThrows(GameTimetableService.Rejected.class, () -> change(game, new GameTimetableService.Change(
                GameTimetableService.SET_CELL, null, slots.get(0), null, null, game.anna().id(), "nonsense?", null,
                null)));
        assertTrue(take().isEmpty());
    }

    // Settings and members ----------------------------------------------------------------------------------

    private void settings(long session, String document) throws Exception {
        sessions.updateSettings(session, sessions.get(session).settings().revision(), 1, json(document));
    }

    @Test
    void changedSettingsAreListedByPathWithoutSecrets() throws Exception {
        Game game = game();
        String base = "\"break_duration_minutes\": 10, \"hunter_proximity_radius_m\": 150";
        settings(game.session(), "{\"game_settings\": {" + base + ", \"pings_per_speedhunt\": 4.0},"
                + " \"other\": {\"title\": \"" + "x".repeat(300) + "\", \"list\": [1, 2], \"api_token\": \"abc123\","
                + " \"contact\": \"someone@example.test\"}}");
        JsonNode data = only("settings:changed").data();
        assertEquals("[{\"key\":\"game_settings.allow_consecutive_speedhunts\",\"before\":true},"
                + "{\"key\":\"game_settings.pings_per_speedhunt\",\"before\":3,\"after\":4.0},"
                + "{\"key\":\"other.api_token\",\"after\":\"(hidden)\"},"
                + "{\"key\":\"other.contact\",\"after\":\"(e-mail address)\"},"
                + "{\"key\":\"other.list\",\"after\":\"[1,2]\"},"
                + "{\"key\":\"other.title\",\"after\":\"" + "x".repeat(99) + "\u2026\"}]",
                data.get("changes").toString());
        assertEquals(6, data.get("count").asInt());
        // Saving the same values again has no event; neither has a refused save.
        settings(game.session(), sessions.get(game.session()).settings().settings().toString());
        assertStatus(409, () -> sessions.updateSettings(game.session(), 99, 1, json("{}")));
        assertTrue(take().isEmpty());
        // Many long values stay within the size of an event; the count says how many changed.
        ObjectNode many = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i < 60; i++) {
            many.put("setting_" + i, "\uD83D\uDE80".repeat(200));
        }
        settings(game.session(), "{\"game_settings\": {" + base + "}, \"many\": " + many + "}");
        data = only("settings:changed").data();
        assertEquals(65, data.get("count").asInt());
        assertTrue(data.get("changes").size() > 1 && data.get("changes").size() <= 20);
    }

    @Test
    void memberChangesOfAStartedGameHaveEventsWithoutAccountData() throws Exception {
        Game game = game();
        GameMember dora = plan(game.session(), "player", "Dora");
        JsonNode added = only("member:added").data();
        assertPerson(dora, added);
        GameMember renamed = members.rename(game.session(), dora.id(), "Dora B");
        JsonNode data = only("member:renamed").data();
        assertPerson(renamed, data);
        assertEquals("Dora", data.get("before").asText());
        members.rename(game.session(), dora.id(), "Dora B");
        assertTrue(take().isEmpty());

        long tracker = device();
        members.bindTracker(game.session(), dora.id(), tracker);
        data = only("member:tracker").data();
        assertEquals(tracker, data.get("after").asLong());
        assertFalse(data.has("before"));
        members.unbindTracker(game.session(), dora.id());
        data = only("member:tracker").data();
        assertEquals(tracker, data.get("before").asLong());
        assertFalse(data.has("after"));

        int account = user();
        members.bindAccount(game.session(), dora.id(), account);
        data = only("member:account").data();
        assertTrue(data.get("bound").asBoolean());
        assertFalse(data.has("userId") || data.has("user"));
        members.unbindAccount(game.session(), dora.id());
        assertFalse(only("member:account").data().get("bound").asBoolean());
        members.retire(game.session(), dora.id());
        assertEquals("Dora B", only("member:retired").data().get("displayName").asText());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_session_logs WHERE gamesessionid = ?"
                + " AND (data LIKE ? OR message LIKE ?)", game.session(), "%user-%", "%user-%"));
    }

    @Test
    void theSetupBeforeTheFirstStartAndAfterAResetHasNoEvent() throws Exception {
        long session = session(SETTINGS);
        setup(session);
        assertTrue(take().isEmpty());
        long epoch = controller.acquire(alice, A, "Laptop").lease().epoch();
        execution.change(session, GameExecutionService.RUNNING, alice, epoch);
        publisher.clear();
        setup(session);
        List<String> expected = List.of("member:added", "member:account", "member:tracker", "member:renamed",
                "timetable:edited", "settings:changed", "member:retired");
        assertEquals(expected, takeNames());
        // Stopped, but started before: still a change of the game.
        execution.change(session, GameExecutionService.STOPPED, alice, epoch);
        publisher.clear();
        setup(session);
        assertEquals(expected, takeNames());

        // A reset has only its own event, however much it deletes, and what follows is a setup again.
        execution.change(session, GameExecutionService.RUNNING, alice, epoch);
        Game game = new Game(session, epoch, bound(session, "player"), bound(session, "player"),
                bound(session, "hunter"));
        grant(game, game.anna(), GameJokerRepository.BREAK, 1);
        jokers.planBreak(session, game.anna().id(), T0.plusSeconds(7200).toString(), null, false, OPERATOR);
        apply(game, ping(game.anna(), 1, GameState.REAL, null), new GameOperation.Catch(game.ben().id(), OPERATOR));
        execution.change(session, GameExecutionService.STOPPED, alice, epoch);
        publisher.clear();
        resets.reset(session, UUID.randomUUID().toString(), alice);
        assertEquals(List.of("game:gameReset"), names(take()));
        setup(session);
        assertTrue(take().isEmpty());
        // Jokers are always in the log: they are the allocation of the next game.
        jokers.change(session, new GameJokerService.Change(game.anna().id(), GameJokerRepository.BREAK, 1, null,
                null), OPERATOR);
        assertEquals(List.of("joker:granted"), takeNames());
    }

    private void setup(long session) throws Exception {
        GameMember member = bound(session, "player");
        members.rename(session, member.id(), "Name " + UUID.randomUUID());
        timetable(timetables, session, List.of(member), row(clock.instant().plusSeconds(3600), member, "p"));
        ObjectNode settings = (ObjectNode) sessions.get(session).settings().settings().deepCopy();
        settings.put("note", UUID.randomUUID().toString());
        settings(session, settings.toString());
        members.retire(session, member.id());
        execute("DELETE FROM tc_game_timetable_entries WHERE gamesessionid = ?", session);
        execute("DELETE FROM tc_game_timetable_slots WHERE gamesessionid = ?", session);
    }

    // Pushes ------------------------------------------------------------------------------------------------

    private long push(Game game, GameMember member, String subject, String message) throws Exception {
        return effects.apply(game.session(), game.epoch(), new GameEffectsService.Delivery(
                "delivery-" + UUID.randomUUID(), List.of(), null, null,
                List.of(new GameEffectsService.PushInput(member.id(), subject, message, null, null, null, null)), null, null,
                null)).pushes().getFirst().id();
    }

    @Test
    void aFailedPushHasAnEventAndASentOneNone() throws Exception {
        Game game = game();
        push(game, game.anna(), "Break", "Your break started");
        assertEquals(1, outbox.sendQueued());
        assertTrue(take().isEmpty());
        String token = "dA7" + "x".repeat(150);
        pushError = "Token " + token + " of someone@example.test is not registered";
        push(game, game.anna(), "Break", "m".repeat(500));
        assertEquals(1, outbox.sendQueued());
        GameEvent failed = only("push:failed");
        assertPerson(game.anna(), failed.data());
        assertEquals("Break", failed.data().get("subject").asText());
        assertEquals(200, failed.data().get("text").asText().length());
        assertTrue(failed.data().get("reason").asText().contains("is not registered"));
        assertFalse((failed.data() + failed.message()).contains(token));
        assertEquals(0, outbox.sendQueued());
        assertTrue(take().isEmpty());

        // Attempts a restart interrupted are uncertain, each with its event in its own session.
        long first = push(game, game.anna(), null, "One");
        long second = push(game, game.ben(), null, "Two");
        execute("UPDATE tc_game_push_outbox SET status = 'attempting' WHERE id IN (?, ?)", first, second);
        assertEquals(2, outbox.markInterrupted());
        List<GameEvent> events = take();
        assertEquals(List.of("push:uncertain", "push:uncertain"), names(events));
        assertPerson(game.anna(), events.getFirst().data());
        assertPerson(game.ben(), events.getLast().data());
        assertEquals(0, outbox.markInterrupted());
        assertTrue(take().isEmpty());
    }

    // Size and rollback -------------------------------------------------------------------------------------

    @Test
    void theLongestNamesAndTextsNeverMakeAChangeFail() throws Exception {
        Game game = game();
        String rocket = "\uD83D\uDE80";
        String longest = rocket.repeat(64);
        GameMember anna = members.rename(game.session(), game.anna().id(), longest);
        members.rename(game.session(), game.ben().id(), rocket.repeat(63) + "\"\\");
        take();
        grant(game, anna, GameJokerRepository.HUNTER_POSITIONS, 5);
        jokers.change(game.session(), new GameJokerService.Change(anna.id(), GameJokerRepository.BREAK, 1, null,
                rocket.repeat(200)), rocket.repeat(100));
        assertPerson(anna, only("joker:granted").data());
        long request = submit(anna, GameRequest.HUNTER_POSITIONS, null, null).id();
        requests.decide(game.session(), request, "reject", GameText.of(rocket.repeat(250), null), rocket.repeat(250));
        List<GameEvent> events = take();
        assertEquals(List.of("request:submitted", "request:rejected"), names(events));
        assertPerson(anna, events.getLast().data());
        // 40 cells of participants with the longest names: fewer are listed, all are counted.
        List<GameMember> crowd = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            crowd.add(plan(game.session(), "player", rocket.repeat(63) + String.format("%02d", i)));
        }
        Object[] cells = new Object[crowd.size() * 2];
        for (int i = 0; i < crowd.size(); i++) {
            cells[2 * i] = crowd.get(i);
            cells[2 * i + 1] = "p";
        }
        long slot = timetable(timetables, game.session(), crowd, row(T0.plusSeconds(900), cells)).getFirst();
        take();
        change(game, crowd.stream().map(member -> new GameTimetableService.Change(GameTimetableService.SET_CELL, null,
                slot, null, null, member.id(), "2H", null, null)).toArray(GameTimetableService.Change[]::new));
        JsonNode edited = only("timetable:edited").data();
        assertEquals(40, edited.get("counts").get("cells").asInt());
        assertTrue(edited.get("changes").size() >= 5, "listed " + edited.get("changes").size());
        apply(game, new GameOperation.Catch(anna.id(), rocket.repeat(64)));
        only("catch:added");
    }

    @Test
    void aRolledBackChangeHasNoEvent() throws Exception {
        Game game = game();
        grant(game, game.anna(), GameJokerRepository.HUNTER_POSITIONS, 1);
        long request = submit(game.anna(), GameRequest.HUNTER_POSITIONS, null, null).id();
        requests.claim(game.session(), request, game.epoch());
        publisher.clear();
        long before = number("SELECT COUNT(*) FROM tc_game_session_logs WHERE gamesessionid = ?", game.session());
        assertThrows(Exception.class, () -> deliver(game, List.of(new GameOperation.Catch(game.ben().id(), OPERATOR),
                ping(game.anna(), 1, GameState.REAL, null), new GameOperation.Release(game.hunter().id())), null,
                outcome(request, GameRequest.SUCCEEDED, "Done"), null));
        assertTrue(take().isEmpty());
        assertEquals(before, number("SELECT COUNT(*) FROM tc_game_session_logs WHERE gamesessionid = ?",
                game.session()));
        // A successful change is in the log exactly as it was pushed.
        apply(game, new GameOperation.Catch(game.ben().id(), OPERATOR));
        GameEvent event = only("catch:added");
        var stored = logs.list(game.session(), Long.toString(event.id() - 1), 0, null, true).items();
        assertEquals(1, stored.size());
        assertEquals(event.data().toString(), stored.getFirst().data().toString());
        assertEquals(event.message(), stored.getFirst().message());
        assertEquals(GameLogService.SERVER, stored.getFirst().source());
    }

}
