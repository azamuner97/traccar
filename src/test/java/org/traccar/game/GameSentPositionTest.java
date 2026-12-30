package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ping log and what players and supporters read of it ({@link GameSentPositions},
 * {@link GameSentPositionService}): which pings they see, how streams and places are put together, and that a
 * speedhunt's target cannot be told from anybody else.
 */
public abstract class GameSentPositionTest extends GameTestBase {

    private static final long EPOCH = 61;
    private static final List<String> HUNTERS = List.of("hunters");
    private static final List<String> PLAYERS = List.of("players");
    private static final List<String> SUPPORTERS = List.of("supporters");
    private static final List<String> ALL = List.of("hunters", "players", "supporters");
    private static final String SETTINGS = "{\"pings_per_speedhunt\": 3, \"break_duration_minutes\": 10,"
            + " \"fixed_speedhunt_live_duration_minutes\": 2, \"transport\": {\"publicTransport\": {\"active\": true,"
            + " \"limit\": \"stations\", \"player_amount\": 9, \"supporter_amount\": 9, \"on_exceeded\":"
            + " \"automatic\", \"penalty_interval_seconds\": 5}}}";

    /** Writes times as the resources do. */
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new SimpleModule()
            .addSerializer(Instant.class, ToStringSerializer.instance));

    private GameSentPositionService sent;
    private GameEffectsService effects;
    private GameRequestService requests;
    private GameJokerService jokers;
    private GameTimetableService timetables;
    private GameTransportService transport;
    private GameResetService resets;
    private GameStatusService status;
    private int operator;

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher), new GameAccessRule(transactions));
    }

    @Override
    protected void createServices() throws Exception {
        sent = new GameSentPositionService(transactions);
        effects = effectsService();
        requests = new GameRequestService(transactions, mapper, publisher);
        jokers = new GameJokerService(transactions, publisher);
        timetables = new GameTimetableService(transactions, mapper, publisher);
        transport = new GameTransportService(transactions, publisher);
        resets = new GameResetService(transactions, new GameProximityService(transactions, publisher), publisher);
        status = new GameStatusService(transactions);
        operator = user();
    }

    @AfterEach
    void reset() throws Exception {
        scheduler.shutdown();
        execute("UPDATE tc_game_session_state SET state = 'stopped', runningkey = NULL WHERE runningkey = 1");
        publisher.clear();
    }

    // Fixture -----------------------------------------------------------------------------------------------

    /** Two players, two supporters, two hunters and a spectator, with copies for every group and relay. */
    private record Game(long session, GameMember anna, GameMember ben, GameMember sue, GameMember sam,
                        GameMember hunter, GameMember hunter2, GameMember spectator) {
        List<GameMember> participants() {
            return List.of(anna, ben, sue, sam);
        }
    }

    private Game game() throws Exception {
        long session = session(SETTINGS);
        lease(session, EPOCH);
        Game game = new Game(session, bound(session, GameMember.PLAYER), bound(session, GameMember.PLAYER),
                bound(session, GameMember.SUPPORTER), bound(session, GameMember.SUPPORTER),
                bound(session, GameMember.HUNTER), bound(session, GameMember.HUNTER),
                bound(session, GameMember.SPECTATOR));
        for (GameMember member : game.participants()) {
            for (String role : List.of(GameMember.HUNTER, GameMember.PLAYER, GameMember.SUPPORTER)) {
                resources.addMirror(session, device(), member.id(), role, null);
            }
            for (GameMember hunter : List.of(game.hunter(), game.hunter2())) {
                resources.addMirror(session, device(), hunter.id(), null, member.id());
            }
            trackerPosition(member.trackerId(), 47.0, 8.0, T0.minusSeconds(5));
        }
        for (GameMember hunter : List.of(game.hunter(), game.hunter2())) {
            trackerPosition(hunter.trackerId(), 47.5, 8.5, T0.minusSeconds(7));
        }
        jokers.change(session, new GameJokerService.Change(null, GameJokerRepository.SPEEDHUNT, 5, null, null),
                "Operator");
        publisher.clear();
        return game;
    }

    private static String id() {
        return "delivery-" + UUID.randomUUID();
    }

    private GameEffectsService.Outcome deliver(Game game, List<GameOperation> operations,
                                               GamePingEngine.Intent... intents) throws Exception {
        return effects.apply(game.session(), EPOCH, new GameEffectsService.Delivery(id(), operations,
                intents.length == 0 ? null : List.of(intents), null, null, null, null, null));
    }

    private void send(Game game, GamePingEngine.Intent... intents) throws Exception {
        for (GamePingEngine.Outcome outcome : deliver(game, List.of(), intents).pings()) {
            assertFalse(outcome.delivered().isEmpty(), outcome.toString());
        }
    }

    private static GamePingEngine.Intent ping(String path, GameMember source, List<String> audiences,
                                              GamePingEngine.Fake fake) {
        return new GamePingEngine.Intent(path, source.id(), null, audiences, fake, null, null, null, null);
    }

    private static GamePingEngine.Intent manual(GameMember source, List<String> audiences) {
        return ping(GamePingEngine.MANUAL, source, audiences, null);
    }

    private static GameOperation.PingDelivered delivered(GameMember target, int number, String source) {
        return new GameOperation.PingDelivered(target.id(), number, GameState.STATIC, source, null, null, "Operator",
                true);
    }

    /** The static ping {@code number} on a target, with the operator's coordinate if {@code fake}. */
    private static GamePingEngine.Intent speedhunt(GameMember target, int number, GamePingEngine.Fake fake) {
        return new GamePingEngine.Intent(GamePingEngine.SPEEDHUNT, target.id(), null, fake == null ? HUNTERS : null,
                fake, null, null, new GamePingEngine.Effects(List.of(delivered(target, number,
                        fake == null ? GameState.REAL : GameState.OPERATOR_FAKE)), null, null), null);
    }

    private static GamePingEngine.Intent relay(String path, GameMember recipient) {
        return new GamePingEngine.Intent(path, null, recipient.id(), null, null, null, null, null, null);
    }

    /** A stream of {@code member} to one group, or a live speedhunt ping. */
    private static GameOperation.LiveUploadStarted stream(String purpose, GameMember member, String audience,
                                                          Instant deadline) {
        return new GameOperation.LiveUploadStarted(purpose, member.id(), null, audience.equals("hunters"),
                audience.equals("players"), audience.equals("supporters"), 10,
                deadline == null ? null : deadline.toString(), null, null, null,
                GameState.SPEEDHUNT_PING.equals(purpose) ? Boolean.TRUE : null, null, null);
    }

    private long start(Game game, GameOperation.LiveUploadStarted operation) throws Exception {
        return deliver(game, List.of(operation)).operations().getFirst().id();
    }

    /** Arms a fake of {@code owner} on ping {@code number} of the next speedhunt. */
    private void armSpeedhuntFake(Game game, GameMember owner, int number) throws Exception {
        jokers.change(game.session(), new GameJokerService.Change(owner.id(), GameJokerRepository.FAKE_PING, 1, null,
                null), "Operator");
        var request = requests.submit(owner, new GameRequestService.Submission(GameRequest.FAKE_PING, null, null,
                json("{\"pingNumber\": " + number + ", \"latitude\": 46.5, \"longitude\": 7.0}")));
        requests.claim(game.session(), request.id(), EPOCH);
        effects.apply(game.session(), EPOCH, new GameEffectsService.Delivery(id(), List.of(), null, null, null, null,
                List.of(new GameRequestService.Completion(request.id(), GameRequest.SUCCEEDED, null, null)), null));
    }

    private void startLive() {
        execution(new GameLiveUploadRunner(transactions, publisher, engine())).schedule(null);
    }

    private void seconds(long seconds) {
        scheduler.advance(Duration.ofSeconds(seconds));
    }

    private GameSentPositionService.Sent own(GameMember member) throws Exception {
        return sent.sent(member.userId(), null, null);
    }

    private GameSentPositionService.Sent page(GameMember member, Instant before, int limit) throws Exception {
        return sent.sent(member.userId(), before == null ? null : before.toString(), limit);
    }

    private List<GameSentPositionService.Position> track(GameMember member) throws Exception {
        return sent.positions(member.userId(), T0.minusSeconds(60).toString(), T0.plus(Duration.ofDays(6)).toString())
                .positions();
    }

    private static GameSentPositionService.Entry single(String kind, Instant at, GameSentPositionService.Place... places) {
        return new GameSentPositionService.Entry(kind, false, at, null, List.of(places));
    }

    private static GameSentPositionService.Place place(List<String> audiences, Instant sentAt, Instant fixTime,
                                                       double latitude, double longitude, Boolean fake) {
        return new GameSentPositionService.Place(audiences, sentAt, fixTime, latitude, longitude, fake);
    }

    private long rows(Game game, String path) throws Exception {
        return number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ? AND path = ?",
                game.session(), path);
    }

    /** Whom the topic told so far; nobody but these may know that there is something new. */
    private List<Long> told() {
        return publisher.topic(GamePublisher.SENT).stream().flatMap(item -> item.members().stream()).toList();
    }

    private String refusal(GameMember member) {
        return refusal(member.userId());
    }

    private String refusal(long user) {
        var list = assertThrows(WebApplicationException.class, () -> sent.sent(user, null, null));
        var positions = assertThrows(WebApplicationException.class,
                () -> sent.positions(user, T0.toString(), T0.toString()));
        // The role is refused before anything the caller sent is looked at.
        var invalid = assertThrows(WebApplicationException.class, () -> sent.sent(user, "x", 0));
        assertEquals(403, list.getResponse().getStatus());
        assertEquals(403, positions.getResponse().getStatus());
        assertEquals(list.getMessage(), positions.getMessage());
        assertEquals(list.getMessage(), invalid.getMessage());
        return list.getMessage();
    }

    // What members see ------------------------------------------------------------------------------------------

    @Test
    void everyPathIsLoggedAndOnlyTheAllowedOnesAreShown() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        List<String> shown = List.of(GamePingEngine.TIMETABLE, GamePingEngine.MANUAL, GamePingEngine.LIVE,
                GamePingEngine.GEOFENCE_LIVE);
        List<String> kinds = List.of("silenthunt", "manual", "live", "outside");
        for (int i = 0; i < shown.size(); i++) {
            clock.set(T0.plusSeconds(i));
            send(game, ping(shown.get(i), anna, HUNTERS, null));
            assertEquals(1, rows(game, shown.get(i)));
            assertEquals(kinds.get(i), own(anna).entries().getFirst().kind());
            assertEquals(kinds.get(i), own(anna).latest().getFirst().kind());
            assertEquals(kinds.subList(0, i + 1), track(anna).stream()
                    .map(GameSentPositionService.Position::kind).toList());
        }
        assertEquals(List.of(anna.id(), anna.id(), anna.id(), anna.id()), told());

        JsonNode before = JSON.valueToTree(own(anna));
        JsonNode trackBefore = JSON.valueToTree(track(anna));
        publisher.clear();
        send(game, speedhunt(anna, 1, null));
        send(game, relay(GamePingEngine.RELAY, anna));
        send(game, relay(GamePingEngine.GROUP_RELAY, anna));
        assertEquals(1, rows(game, GamePingEngine.SPEEDHUNT));
        // One row per hunter and recipient; the hunters are neither told nor may they ask.
        assertEquals(2, rows(game, GamePingEngine.RELAY));
        assertEquals(4, rows(game, GamePingEngine.GROUP_RELAY));
        assertEquals(6, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ?"
                + " AND destinationrole IS NULL AND destinationmemberid IS NOT NULL", game.session()));
        // Whatever path a later version adds is hidden until somebody allows it.
        execute("INSERT INTO tc_game_sent_positions (gamesessionid, sourcememberid, destinationrole, path, latitude,"
                + " longitude, fixtime, sentat) VALUES (?, ?, 'hunter', 'unknown', 1, 1, ?, ?)", game.session(),
                anna.id(), clock.instant(), clock.instant());
        assertEquals(before, JSON.valueToTree(own(anna)));
        assertEquals(trackBefore, JSON.valueToTree(track(anna)));
        assertEquals(List.of(), told());
        assertEquals(new TreeSet<>(shown), new TreeSet<>(GamePingEngine.PATHS.stream()
                .filter(GameSentPositions::visible).toList()));
        assertTrue(GameSentPositions.visible(GamePingEngine.PENALTY));
    }

    @Test
    void aPenaltyIsOneEntryUntilItEnds() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        startLive();
        long ride = transport.enter(anna, new GameTransportService.Enter("publicTransport", 12, null, null,
                UUID.randomUUID().toString(), null, null, null)).entryId();
        assertTrue(ride > 0);
        seconds(12);
        Instant last = own(anna).latest().getFirst().sentAt();
        assertTrue(last.isAfter(T0.plusSeconds(5)));
        assertTrue(rows(game, GamePingEngine.PENALTY) >= 2);
        assertEquals(List.of(new GameSentPositionService.Entry("penalty", true, T0, null,
                List.of(place(HUNTERS, last, T0.minusSeconds(5), 47.0, 8.0, null)))), own(anna).entries());
        assertEquals(List.of(), own(game.ben()).entries());
        assertEquals(Set.of(anna.id()), Set.copyOf(told()));

        long upload = number("SELECT id FROM tc_game_live_uploads WHERE gamesessionid = ?", game.session());
        publisher.clear();
        deliver(game, List.of(new GameOperation.LiveUploadEnded(upload, "stopped")));
        assertEquals(List.of(anna.id()), told());
        assertEquals(T0.plusSeconds(12), own(anna).entries().getFirst().endedAt());
    }

    // The target ------------------------------------------------------------------------------------------------

    /** Drops the IDs of rows, and calls the member and the one they are compared with the same for both. */
    private static JsonNode anonymous(JsonNode node, GameMember member, GameMember other) {
        if (node instanceof ObjectNode object) {
            object.remove(List.of("id", "requestId", "reservationId", "requesterNumber"));
            for (String name : names(object)) {
                JsonNode value = object.get(name);
                for (GameMember who : List.of(member, other)) {
                    if (name.toLowerCase(java.util.Locale.ROOT).endsWith("memberid") && value.asLong() == who.id()
                            || value.asText().equals(who.displayName())) {
                        object.put(name, who == member ? "self" : "other");
                    }
                }
            }
        }
        node.forEach(child -> anonymous(child, member, other));
        return node;
    }

    /** Everything a member can read of their own pings, jokers, requests and the game, without who they are. */
    private JsonNode observable(GameMember member, GameMember other) throws Exception {
        ObjectNode result = mapper.createObjectNode();
        result.set("sent", JSON.valueToTree(own(member)));
        result.set("track", JSON.valueToTree(track(member)));
        for (int limit = 1; limit <= 3; limit++) {
            GameSentPositionService.Sent page = page(member, null, limit);
            result.set("page" + limit, JSON.valueToTree(page));
            if (!page.entries().isEmpty()) {
                result.set("next" + limit, JSON.valueToTree(page(member, page.entries().getLast().startedAt(),
                        limit)));
            }
        }
        result.set("jokers", JSON.valueToTree(jokers.own(member)));
        result.set("requests", JSON.valueToTree(requests.list(member, 0)));
        GameStatus.Status value = status.status(member.userId());
        result.set("status", JSON.valueToTree(value.status()));
        // The hash holds nothing but what they read, so it gives nothing else away.
        assertEquals(GameStatusService.hash(value.role(), value.trackerId(), value.running(),
                value.timetableRunning(), value.groups(), value.drawings(), value.status()), value.hash());
        anonymous(result, member, other);
        // The overview lists everybody in the order of their numbers; here the member comes first.
        ArrayNode overview = (ArrayNode) result.at("/status/participantOverview");
        if (!"self".equals(overview.path(0).path("memberId").asText())) {
            overview.insert(0, overview.remove(1));
        }
        overview.forEach(item -> ((ObjectNode) item).remove("number"));
        return result;
    }

    /** The target and a member in the same position otherwise read the same and are told the same. */
    private void assertAlike(Game game) throws Exception {
        assertEquals(observable(game.ben(), game.anna()), observable(game.anna(), game.ben()));
        List<GamePublisher.Invalidation> all = publisher.invalidations;
        assertEquals(topics(all, game.ben()), topics(all, game.anna()));
        publisher.clear();
    }

    /** Sorted: two members' own changes are published one after the other. */
    private static List<String> topics(List<GamePublisher.Invalidation> invalidations, GameMember member) {
        return invalidations.stream().filter(item -> item.members() == null || item.members().contains(member.id()))
                .map(GamePublisher.Invalidation::topic).sorted().toList();
    }

    @Test
    void aTargetReadsExactlyWhatEverybodyElseReads() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameMember ben = game.ben();
        armSpeedhuntFake(game, anna, 2);
        armSpeedhuntFake(game, ben, 2);
        publisher.clear();
        // Without a single visible ping, the hidden one leaves no trace either.
        send(game, speedhunt(anna, 1, null));
        assertEquals(List.of(), own(anna).latest());
        assertEquals(List.of(), own(anna).entries());
        assertFalse(own(anna).more());
        assertEquals(List.of(), told());
        assertAlike(game);

        // Both send the same visible pings; Anna is hit before, between, at the same time and last.
        for (int i = 1; i <= 3; i++) {
            clock.set(T0.plusSeconds(60L * i));
            send(game, manual(anna, i == 2 ? ALL : PLAYERS), manual(ben, i == 2 ? ALL : PLAYERS));
            assertAlike(game);
            if (i < 3) {
                clock.set(T0.plusSeconds(60L * i + (i == 1 ? 0 : 20)));
                // Ping 2 is her own armed fake, ping 3 the operator's coordinate.
                send(game, speedhunt(anna, i + 1, i == 1 ? null
                        : new GamePingEngine.Fake(46.2, 7.2, HUNTERS)));
                assertEquals(List.of(), told());
                assertAlike(game);
            }
        }
        assertEquals(3, rows(game, GamePingEngine.SPEEDHUNT));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ? AND path = ?"
                + " AND fake = 'joker'", game.session(), GamePingEngine.SPEEDHUNT));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ? AND path = ?"
                + " AND fake = 'operator'", game.session(), GamePingEngine.SPEEDHUNT));
        assertEquals(3, own(anna).entries().size());
        // The newest ping to the hunters that she may know is the manual one, not the speedhunt's.
        assertEquals(T0.plusSeconds(120), own(anna).latest().getFirst().sentAt());
    }

    @Test
    void aLiveSpeedhuntPingBesideAnotherLivePingStaysHidden() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameMember ben = game.ben();
        for (GameMember member : List.of(anna, ben)) {
            start(game, stream(GameState.MANUAL, member, "hunters", T0.plusSeconds(200)));
        }
        startLive();
        seconds(1);
        assertAlike(game);
        clock.set(T0.plusSeconds(5));
        long upload = start(game, stream(GameState.SPEEDHUNT_PING, anna, "hunters", T0.plusSeconds(65)));
        assertAlike(game);
        for (int i = 0; i < 9; i++) {
            seconds(10);
            assertAlike(game);
        }
        assertTrue(rows(game, GamePingEngine.SPEEDHUNT) >= 5);
        assertEquals("ended", text("SELECT state FROM tc_game_live_uploads WHERE id = ?", upload));
        seconds(120);
        assertAlike(game);
        assertEquals(1, own(anna).entries().size());
        assertEquals(T0.plusSeconds(200), own(anna).entries().getFirst().endedAt());
    }

    /** Lives of every kind beside a live speedhunt ping of one of two players, up to {@code ending}. */
    private void assertAlikeThrough(Ending ending) throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameMember ben = game.ben();
        armSpeedhuntFake(game, anna, 1);
        armSpeedhuntFake(game, ben, 1);
        for (GameMember member : List.of(anna, ben)) {
            start(game, stream(GameState.GEOFENCE_AUTO, member, "hunters", null));
            start(game, stream(GameState.MANUAL, member, "players", null));
            transport.enter(member, new GameTransportService.Enter("publicTransport", 12, null, null,
                    UUID.randomUUID().toString(), null, null, null));
        }
        publisher.clear();
        startLive();
        seconds(12);
        assertAlike(game);
        long upload = start(game, stream(GameState.SPEEDHUNT_PING, anna, "hunters", null));
        assertAlike(game);
        for (int i = 0; i < 3; i++) {
            seconds(10);
            assertAlike(game);
        }
        assertTrue(rows(game, GamePingEngine.SPEEDHUNT) >= 3);
        assertEquals(Set.of("outside", "live", "penalty"), Set.copyOf(own(anna).entries().stream()
                .map(GameSentPositionService.Entry::kind).toList()));

        ending.apply(game);
        assertEquals("ended", text("SELECT state FROM tc_game_live_uploads WHERE id = ?", upload));
        assertAlike(game);
        seconds(20);
        assertAlike(game);
    }

    private interface Ending {
        void apply(Game game) throws Exception;
    }

    @Test
    void aCatchDoesNotTellTheTarget() throws Exception {
        assertAlikeThrough(game -> deliver(game, List.of(new GameOperation.Catch(game.anna().id(), "Operator"),
                new GameOperation.Catch(game.ben().id(), "Operator"))));
    }

    @Test
    void theEndOfTheSpeedhuntDoesNotTellTheTarget() throws Exception {
        assertAlikeThrough(game -> deliver(game, List.of(new GameOperation.RunEnded(game.anna().id(),
                GameState.COMPLETED, "stopped"))));
    }

    @Test
    void aGameStopDoesNotTellTheTarget() throws Exception {
        assertAlikeThrough(game -> {
            execute("UPDATE tc_game_controller SET state = 'free' WHERE id = 1");
            new GameExecutionService(transactions, new GameControllerService(transactions, 30, 5, requests,
                    publisher), publisher).change(game.session(), GameExecutionService.STOPPED, operator, null);
        });
    }

    @Test
    void aTargetsOwnSpeedhuntFakeReplacesOnlyTheSpeedhuntPing() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameMember ben = game.ben();
        armSpeedhuntFake(game, anna, 1);
        armSpeedhuntFake(game, ben, 1);
        publisher.clear();
        // A delivery cannot hold both pings, so the engine applies them with the same operations.
        transactions.write(transaction -> {
            transaction.lockSession(game.session());
            transaction.lockMemberStates(Set.of(anna.id(), ben.id()));
            GameOperations applied = new GameOperations(transaction, game.session(), "Tool", mapper, publisher);
            for (GamePingEngine.Intent intent : List.of(speedhunt(anna, 1, null), manual(anna, ALL),
                    manual(ben, ALL))) {
                engine().apply(transaction, game.session(), intent, GamePingEngine.Context.NONE, null, applied,
                        new GamePositions.Collector());
            }
            GameOperations.publish(transaction, publisher, game.session(), applied);
            return null;
        });
        assertEquals(List.of(single("manual", T0, place(ALL, T0, T0.minusSeconds(5), 47.0, 8.0, null))),
                own(anna).entries());
        assertAlike(game);
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ?"
                + " AND fake IS NOT NULL", game.session()));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ?"
                + " AND fake = 'joker' AND path = 'speedhunt' AND destinationrole = 'hunter' AND latitude < 46.9",
                game.session()));
    }

    @Test
    void aDeliveryWithASpeedhuntPingHasNoOtherPingOfItsTarget() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameMember ben = game.ben();
        List<GameOperation> counted = List.of(delivered(ben, 1, GameState.REAL));
        for (String path : List.of(GamePingEngine.TIMETABLE, GamePingEngine.MANUAL, GamePingEngine.LIVE,
                GamePingEngine.GEOFENCE_LIVE)) {
            assertStatus(400, () -> deliver(game, counted, ping(path, ben, ALL, null)));
            assertStatus(400, () -> deliver(game, List.of(), speedhunt(ben, 1, null), ping(path, ben, HUNTERS, null)));
            assertStatus(400, () -> deliver(game, List.of(), ping(path, ben, HUNTERS, null), speedhunt(ben, 1, null)));
        }
        GamePingEngine.Intent failed = new GamePingEngine.Intent(GamePingEngine.SPEEDHUNT, ben.id(), null, HUNTERS,
                null, null, null, null, new GamePingEngine.Effects(counted, null, null));
        assertStatus(400, () -> deliver(game, List.of(), failed, manual(ben, ALL)));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ?",
                game.session()));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_speedhunts WHERE gamesessionid = ?", game.session()));

        // Pings of others may go with it, and so may a relay to the target.
        deliver(game, List.of(), speedhunt(ben, 1, null), manual(anna, ALL), relay(GamePingEngine.RELAY, ben));
        deliver(game, List.of(delivered(ben, 2, GameState.REAL)));
        assertEquals(List.of(), own(ben).entries());
        assertEquals(1, own(anna).entries().size());
    }

    // Entries and places ----------------------------------------------------------------------------------------

    @Test
    void groupsShareAPlaceUntilAFakeSeparatesThem() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        send(game, manual(anna, List.of("supporters", "hunters", "players")));
        assertEquals(List.of(single("manual", T0, place(ALL, T0, T0.minusSeconds(5), 47.0, 8.0, null))),
                own(anna).entries());
        assertEquals(List.of(new GameSentPositionService.Position(ALL, "manual", T0, T0.minusSeconds(5), 47.0, 8.0,
                null)), own(anna).latest());
        assertEquals(own(anna).latest(), track(anna));

        // An operator's fake to the hunters: they count as reached at the time of sending.
        Instant second = T0.plusSeconds(60);
        clock.set(second);
        send(game, ping(GamePingEngine.MANUAL, anna, PLAYERS, new GamePingEngine.Fake(46.2, 7.2, HUNTERS)));
        assertEquals(single("manual", second, place(HUNTERS, second, second, 46.2, 7.2, true),
                place(PLAYERS, second, T0.minusSeconds(5), 47.0, 8.0, null)), own(anna).entries().getFirst());
        // The supporters still know the first ping only.
        assertEquals(List.of(HUNTERS, PLAYERS, SUPPORTERS), own(anna).latest().stream()
                .map(GameSentPositionService.Position::audiences).toList());
        assertEquals(List.of(second, second, T0), own(anna).latest().stream()
                .map(GameSentPositionService.Position::sentAt).toList());
        assertEquals(List.of(ALL, HUNTERS, PLAYERS), track(anna).stream()
                .map(GameSentPositionService.Position::audiences).toList());

        // Two pings of one moment stay two entries; everybody gets the same fake in one place.
        Instant third = T0.plusSeconds(120);
        clock.set(third);
        send(game, ping(GamePingEngine.MANUAL, anna, null, new GamePingEngine.Fake(46.3, 7.3, ALL)),
                manual(anna, HUNTERS));
        List<GameSentPositionService.Entry> entries = own(anna).entries();
        assertEquals(4, entries.size());
        assertEquals(Set.of(single("manual", third, place(ALL, third, third, 46.3, 7.3, true)),
                single("manual", third, place(HUNTERS, third, T0.minusSeconds(5), 47.0, 8.0, null))),
                Set.copyOf(entries.subList(0, 2)));

        // The answer names no ID, number or total, and a fake that is none is left out.
        JsonNode answer = JSON.valueToTree(own(anna));
        assertEquals(Set.of("gameSessionId", "memberId", "serverTime", "latest", "entries", "more"),
                names(answer));
        assertEquals(Set.of("kind", "live", "startedAt", "places"), names(answer.path("entries").path(3)));
        assertEquals(Set.of("audiences", "sentAt", "fixTime", "latitude", "longitude"),
                names(answer.path("entries").path(3).path("places").path(0)));
    }

    private static Set<String> names(JsonNode node) {
        Set<String> result = new TreeSet<>();
        node.fieldNames().forEachRemaining(result::add);
        return result;
    }

    @Test
    void aJokerFakeOnTheTimetableReachesOnlyTheHunters() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameMember ben = game.ben();
        Instant at = T0.plusSeconds(60);
        long slot = timetable(timetables, game.session(), List.of(anna, ben), row(at, anna, "p", ben, "p"))
                .getFirst();
        armFake(game.session(), anna, entry(timetables, game.session(), slot, anna.id()).id(), 46.5, 7.0);
        for (GameMember member : List.of(anna, ben)) {
            trackerPosition(member.trackerId(), 47.2, 8.2, at.minusSeconds(3));
        }
        timetables.setExecution(game.session(), true, operator);
        publisher.clear();
        execution(new GameTimetableRunner(transactions, publisher, engine())).schedule(null);
        seconds(62);

        GameSentPositionService.Entry entry = own(anna).entries().getFirst();
        Instant sentAt = entry.startedAt();
        assertEquals(single("silenthunt", sentAt, place(HUNTERS, sentAt, sentAt, 46.5, 7.0, true),
                place(List.of("players", "supporters"), sentAt, at.minusSeconds(3), 47.2, 8.2, null)), entry);
        assertEquals(List.of(place(ALL, own(ben).entries().getFirst().startedAt(), at.minusSeconds(3), 47.2, 8.2,
                null)), own(ben).entries().getFirst().places());
        assertEquals(Set.of(anna.id(), ben.id()), Set.copyOf(told()));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ?"
                + " AND fake = 'joker'", game.session()));
    }

    @Test
    void aGroupThatReceivedNothingIsNotNamed() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        onBreak(game.session(), anna, T0.plusSeconds(600));
        assertTrue(deliver(game, List.of(), manual(anna, HUNTERS)).pings().getFirst().delivered().isEmpty());
        assertEquals(List.of(), own(anna).entries());
        assertEquals(List.of(), told());
        assertEquals(List.of("hunters"), deliver(game, List.of(), manual(anna, ALL)).pings().getFirst().withheld());
        assertEquals(List.of(List.of("players", "supporters")), own(anna).entries().getFirst().places().stream()
                .map(GameSentPositionService.Place::audiences).toList());
        assertEquals(List.of(anna.id()), told());
    }

    @Test
    void streamsStartedTogetherAreOneEntryThatEndsWithTheLastOfThem() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        Instant deadline = T0.plusSeconds(100);
        deliver(game, List.of(stream(GameState.MANUAL, anna, "hunters", deadline),
                stream(GameState.MANUAL, anna, "supporters", null)));
        // Nobody received anything yet: no entry.
        assertEquals(List.of(), own(anna).entries());
        startLive();
        seconds(1);
        Instant tick = own(anna).latest().getFirst().sentAt();
        var running = new GameSentPositionService.Entry("live", true, T0, null,
                List.of(place(List.of("hunters", "supporters"), tick, T0.minusSeconds(5), 47.0, 8.0, null)));
        assertEquals(List.of(running), own(anna).entries());
        assertEquals(1, own(anna).latest().size());
        assertEquals(1, track(anna).size());
        assertEquals(List.of("hunters", "supporters"), track(anna).getFirst().audiences());

        // Another start is another entry, also of the same member; a single ping between them another one.
        clock.set(T0.plusSeconds(15));
        start(game, stream(GameState.MANUAL, anna, "players", null));
        trackerPosition(anna.trackerId(), 47.1, 8.1, T0.plusSeconds(20));
        seconds(10);
        send(game, manual(anna, HUNTERS));
        assertEquals(List.of("manual", "live", "live"), own(anna).entries().stream()
                .map(GameSentPositionService.Entry::kind).toList());
        assertEquals(47.1, own(anna).entries().getLast().places().getFirst().latitude());

        // One stream ends, the other goes on: the entry goes on, and its last places are not the same any more.
        publisher.clear();
        clock.set(T0.plusSeconds(99));
        seconds(3);
        trackerPosition(anna.trackerId(), 47.3, 8.3, T0.plusSeconds(103));
        seconds(12);
        GameSentPositionService.Entry entry = own(anna).entries().getLast();
        assertNull(entry.endedAt());
        assertEquals(List.of(HUNTERS, SUPPORTERS), entry.places().stream()
                .map(GameSentPositionService.Place::audiences).toList());
        assertEquals(List.of(47.1, 47.3), entry.places().stream().map(GameSentPositionService.Place::latitude)
                .toList());
        // Its end is told as well, without a row.
        execute("UPDATE tc_devices SET positionid = NULL WHERE id = ?", anna.trackerId());
        for (GameState.LiveUpload upload : transactions.read(transaction ->
                GameStateRepository.activeUploads(transaction, game.session()))) {
            publisher.clear();
            deliver(game, List.of(new GameOperation.LiveUploadEnded(upload.id(), "stopped")));
            assertEquals(List.of(anna.id()), told());
        }
        assertEquals(clock.instant(), own(anna).entries().getLast().endedAt());
        assertTrue(own(anna).entries().getLast().live());
    }

    /** Logs {@code count} locations of a live ping per group, one second apart. */
    private void fill(Game game, GameMember member, int count) throws Exception {
        String[] roles = {GameMember.HUNTER, GameMember.PLAYER, GameMember.SUPPORTER};
        for (int role = 0; role < roles.length; role++) {
            long upload = start(game, stream(GameState.MANUAL, member, ALL.get(role), null));
            for (int from = 1; from <= count; from += 1000) {
                int size = Math.min(1000, count + 1 - from);
                List<Object> params = new java.util.ArrayList<>();
                for (int second = from; second < from + size; second++) {
                    Instant at = T0.plusSeconds(second);
                    params.addAll(List.of(game.session(), member.id(), roles[role], upload, 47 + second / 100000.0,
                            at, at));
                }
                execute("INSERT INTO tc_game_sent_positions (gamesessionid, sourcememberid, destinationrole, path,"
                        + " liveuploadid, latitude, longitude, fixtime, sentat) VALUES "
                        + String.join(", ", java.util.Collections.nCopies(size,
                                "(?, ?, ?, 'live', ?, ?, 8, ?, ?)")), params.toArray());
            }
        }
    }

    @Test
    void aLongHistoryIsReadFast() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        fill(game, anna, 4000);
        Instant last = T0.plusSeconds(4000);
        clock.set(last);
        GameSentPositionService.Sent answer = assertTimeout(Duration.ofSeconds(5), () -> own(anna));
        assertEquals(List.of(place(ALL, last, last, 47.04, 8.0, null)), answer.entries().getFirst().places());
        assertEquals(1, answer.entries().size());
        assertEquals(List.of(ALL), answer.latest().stream().map(GameSentPositionService.Position::audiences)
                .toList());
    }

    // Pages -----------------------------------------------------------------------------------------------------

    @Test
    void pagesNeverCutBetweenEntriesOfTheSameTime() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        // 0 s: one, 10 s: three (two pings and a live ping), 20 s: one.
        send(game, manual(anna, HUNTERS));
        clock.set(T0.plusSeconds(10));
        send(game, manual(anna, HUNTERS), manual(anna, PLAYERS));
        start(game, stream(GameState.MANUAL, anna, "supporters", null));
        startLive();
        seconds(5);
        clock.set(T0.plusSeconds(20));
        send(game, manual(anna, HUNTERS));
        assertEquals(5, own(anna).entries().size());
        assertFalse(own(anna).more());

        assertPage(page(anna, null, 1), true, 20);
        assertPage(page(anna, null, 2), true, 20, 10, 10, 10);
        assertPage(page(anna, null, 4), true, 20, 10, 10, 10);
        assertPage(page(anna, null, 5), false, 20, 10, 10, 10, 0);
        assertPage(page(anna, T0.plusSeconds(20), 1), true, 10, 10, 10);
        assertPage(page(anna, T0.plusSeconds(10), 1), false, 0);
        assertPage(page(anna, T0, 100), false);
        // The newest pings do not depend on the page.
        assertEquals(own(anna).latest(), page(anna, T0, 1).latest());

        for (int limit : new int[] {0, 101, -1}) {
            assertStatus(400, () -> page(anna, null, limit));
        }
        assertStatus(400, () -> sent.sent(anna.userId(), "yesterday", null));
    }

    private static void assertPage(GameSentPositionService.Sent page, boolean more, long... seconds) {
        assertEquals(Arrays.stream(seconds).mapToObj(T0::plusSeconds).toList(), page.entries().stream()
                .map(GameSentPositionService.Entry::startedAt).toList());
        assertEquals(more, page.more());
    }

    @Test
    void theTrackHoldsEverySentPlaceOfASpan() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        deliver(game, List.of(stream(GameState.MANUAL, anna, "hunters", null),
                stream(GameState.MANUAL, anna, "players", null)));
        startLive();
        seconds(31);
        List<GameSentPositionService.Position> track = track(anna);
        assertEquals(4, track.size());
        assertTrue(track.stream().allMatch(item -> item.audiences().equals(List.of("hunters", "players"))
                && item.kind().equals("live") && item.fake() == null));
        assertEquals(track.stream().map(GameSentPositionService.Position::sentAt).sorted().toList(),
                track.stream().map(GameSentPositionService.Position::sentAt).toList());
        Instant second = track.get(1).sentAt();
        assertEquals(1, sent.positions(anna.userId(), second.toString(), second.toString()).positions().size());

        String from = T0.toString();
        assertStatus(400, () -> sent.positions(anna.userId(), null, from));
        assertStatus(400, () -> sent.positions(anna.userId(), from, null));
        assertStatus(400, () -> sent.positions(anna.userId(), from, T0.minusSeconds(1).toString()));
        assertStatus(400, () -> sent.positions(anna.userId(), from, T0.plus(Duration.ofDays(7)).plusMillis(1)
                .toString()));
        sent.positions(anna.userId(), from, T0.plus(Duration.ofDays(7)).toString());
    }

    // Who may ask, and when it ends -----------------------------------------------------------------------------

    @Test
    void everybodyElseGetsOneRefusalWhateverWasLogged() throws Exception {
        Game game = game();
        List<Long> others = List.of(game.hunter().userId(), game.hunter2().userId(), game.spectator().userId(),
                (long) operator);
        Set<String> messages = new TreeSet<>();
        for (long user : others) {
            messages.add(refusal(user));
        }
        send(game, relay(GamePingEngine.RELAY, game.anna()), manual(game.anna(), ALL));
        assertEquals(List.of(game.anna().id()), told());
        for (long user : others) {
            messages.add(refusal(user));
        }
        assertEquals(Set.of(GameSentPositionService.REFUSED.english()), messages);
        // The recipient of the relay does not see it among their own pings.
        assertEquals(List.of("manual"), own(game.anna()).entries().stream()
                .map(GameSentPositionService.Entry::kind).toList());
        assertEquals(List.of(), own(game.sue()).entries());
    }

    @Test
    void aMemberInANewRoleStartsWithAnEmptyHistory() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        send(game, manual(anna, ALL));
        assertEquals(1, own(anna).entries().size());
        long account = anna.userId();
        members.retire(game.session(), anna.id());
        assertEquals(403, status(() -> sent.sent(account, null, null)));
        GameMember planned = plan(game.session(), GameMember.SUPPORTER);
        GameMember changed = members.bindAccount(game.session(), planned.id(), account);
        assertEquals(List.of(), own(changed).entries());
        assertEquals(List.of(), own(changed).latest());
        assertEquals(List.of(), track(changed));
    }

    @Test
    void theHistoryOutlivesTheGameUntilAResetOrTheSessionIsDeleted() throws Exception {
        Game game = game();
        Game other = game();
        startGame(game.session());
        send(game, manual(game.anna(), ALL), speedhunt(game.ben(), 1, null), relay(GamePingEngine.RELAY, game.sue()));
        start(game, stream(GameState.MANUAL, game.sue(), "hunters", null));
        startLive();
        seconds(1);
        scheduler.shutdown();
        startGame(other.session());
        send(other, manual(other.anna(), ALL));
        stopGame(other.session());
        execute("UPDATE tc_game_controller SET state = 'free' WHERE id = 1");
        assertEquals(1, own(game.anna()).entries().size());
        assertEquals(1, track(game.anna()).size());

        publisher.clear();
        resets.reset(game.session(), UUID.randomUUID().toString(), operator);
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ?",
                game.session()));
        assertEquals(List.of(), own(game.anna()).entries());
        assertEquals(List.of(), own(game.anna()).latest());
        // All participants alike are told, whether or not they had a row, and no hunter.
        assertEquals(new TreeSet<>(game.participants().stream().map(GameMember::id).toList()),
                new TreeSet<>(told()));
        assertEquals(1, own(other.anna()).entries().size());
        sessions.delete(other.session());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ?",
                other.session()));
    }

    // Speedhunt pings go to the hunters only --------------------------------------------------------------------

    private void assertHuntersOnly(org.junit.jupiter.api.function.Executable call) {
        var refused = assertThrows(WebApplicationException.class, call);
        assertEquals(400, refused.getResponse().getStatus());
        assertEquals("A speedhunt ping goes to the hunters only", refused.getMessage());
    }

    @Test
    void aSpeedhuntPingToAnybodyElseIsRefused() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        for (List<String> audiences : List.of(PLAYERS, SUPPORTERS, List.of("hunters", "players"), ALL)) {
            assertHuntersOnly(() -> deliver(game, List.of(), ping(GamePingEngine.SPEEDHUNT, anna, audiences, null)));
            assertHuntersOnly(() -> deliver(game, List.of(), ping(GamePingEngine.SPEEDHUNT, anna, null,
                    new GamePingEngine.Fake(46.2, 7.2, audiences))));
        }
        assertHuntersOnly(() -> deliver(game, List.of(), ping(GamePingEngine.SPEEDHUNT, anna, HUNTERS,
                new GamePingEngine.Fake(46.2, 7.2, PLAYERS))));
        for (boolean[] flags : new boolean[][] {{false, false, false}, {false, true, false}, {true, true, false},
                {true, false, true}, {true, true, true}}) {
            assertHuntersOnly(() -> deliver(game, List.of(new GameOperation.LiveUploadStarted(
                    GameState.SPEEDHUNT_PING, anna.id(), null, flags[0], flags[1], flags[2], 10, null, null, null,
                    null, true, null, null))));
        }
        // Nor may a ping of another path count as one.
        assertStatus(400, () -> deliver(game, List.of(), new GamePingEngine.Intent(GamePingEngine.MANUAL, anna.id(),
                null, ALL, null, null, null, new GamePingEngine.Effects(List.of(delivered(anna, 1, GameState.REAL)),
                        null, null), null)));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_sent_positions WHERE gamesessionid = ?",
                game.session()));
    }

    @Test
    void aLoggedLocationHasOneKindOfReceiver() throws Exception {
        Game game = game();
        String insert = "INSERT INTO tc_game_sent_positions (gamesessionid, sourcememberid, destinationrole,"
                + " destinationmemberid, path, fake, latitude, longitude, fixtime, sentat)"
                + " VALUES (?, ?, ?, ?, 'manual', ?, 47, 8, ?, ?)";
        long anna = game.anna().id();
        long ben = game.ben().id();
        execute(insert, game.session(), anna, "hunter", null, "operator", T0, T0);
        assertThrows(java.sql.SQLException.class, () -> execute(insert, game.session(), anna, null, null, null, T0,
                T0));
        assertThrows(java.sql.SQLException.class, () -> execute(insert, game.session(), anna, "hunter", ben, null, T0,
                T0));
        assertThrows(java.sql.SQLException.class, () -> execute(insert, game.session(), anna, "spectator", null, null,
                T0, T0));
        assertThrows(java.sql.SQLException.class, () -> execute(insert, game.session(), anna, "hunter", null, "other",
                T0, T0));
    }

}
