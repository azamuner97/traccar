package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.inject.Injector;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.Server;
import org.traccar.model.User;
import org.traccar.notification.NotificationMessage;
import org.traccar.notification.NotificatorManager;
import org.traccar.notificators.Notificator;
import org.traccar.notificators.NotificatorFirebase;
import org.traccar.notificators.NotificatorTraccar;
import org.traccar.notificators.PhoneNotificator;
import org.traccar.storage.Storage;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Step 3d of game data model 2: idempotent effects deliveries with typed operations, ping intents, request outcomes,
 * joker accounting, notifications and the push outbox, published only after commit. A delivery carries no positions:
 * the ping engine writes them from intents ({@link GameOneOffPingTest} covers each one-off action). Runs on H2
 * ({@link GameEffectsH2Test}) and MySQL ({@link GameEffectsMySqlTest}).
 */
public abstract class GameEffectsTest extends GameTestBase {

    private static final long EPOCH = 21;

    private GameEffectsService effects;
    private GameRequestService requests;
    private GameJokerService jokers;
    private GameStateFixture state;
    private GameNotificationService notifications;
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final List<Long> failing = new ArrayList<>();
    private final Set<Long> connected = ConcurrentHashMap.newKeySet();
    private GamePushOutbox outbox;

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher), new GameAccessRule(transactions));
    }

    @Override
    protected void createServices() {
        effects = effectsService();
        requests = new GameRequestService(transactions, mapper, publisher);
        jokers = new GameJokerService(transactions, publisher);
        state = new GameStateFixture(transactions, mapper, publisher);
        notifications = new GameNotificationService(transactions, publisher);
        outbox = outbox(Duration.ofHours(1));
    }

    @AfterEach
    void reset() {
        clock.set(T0);
        sent.clear();
        failing.clear();
        connected.clear();
    }

    // Helpers -----------------------------------------------------------------------------------------------

    /** An outbox whose pushes wait this long for a connected app; every account has the phones "one" and "two". */
    private GamePushOutbox outbox(Duration wait) {
        return new GamePushOutbox(transactions, new GamePushOutbox.Sender() {
            @Override
            public int send(long userId, String notificator, GameText subject, GameText message,
                            Set<String> shownOn) {
                if (failing.contains(userId)) {
                    throw new IllegalStateException("Notificator unavailable");
                }
                List<String> phones = Stream.of("one", "two").filter(phone -> !shownOn.contains(phone)).toList();
                sent.add(userId + ":" + notificator + ":" + message.english() + (shownOn.isEmpty() ? "" : phones));
                return 2 - phones.size();
            }

            @Override
            public boolean connected(long userId) {
                return connected.contains(userId);
            }
        }, () -> publisher, wait);
    }

    /** Queues an alert of a member with its push, and answers the push's row. */
    private long alertPush(Game game, GameMember member, String alertId) throws Exception {
        String generation = notifications.initialize(game.session()).generation();
        var alert = new GameNotificationService.Alert(alertId, "geofenceExit", "user", T0.toString(), "UTC", alertId, null,
                member.id(), member.id());
        return deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null,
                new GameEffectsService.NotificationInput(generation, List.of(alert)),
                List.of(new GameEffectsService.PushInput(member.id(), null, alertId, null, null, null, alertId)), null, null,
                null)).pushes().getFirst().id();
    }

    private String pushStatus(long row) throws Exception {
        return text("SELECT status FROM tc_game_push_outbox WHERE id = ?", row);
    }

    private void awaitSent(long row) throws Exception {
        for (int i = 0; i < 200 && !GamePushOutbox.SENT.equals(pushStatus(row)); i++) {
            Thread.sleep(25);
        }
        assertEquals(GamePushOutbox.SENT, pushStatus(row));
    }

    /** A running session whose players and supporters have mirrors to hunters and players. */
    private record Game(long session, GameMember anna, GameMember ben, GameMember hunter, long annaToHunters,
                        long annaToPlayers, long benToHunters) {
    }

    private Game game() throws Exception {
        long session = session("{\"break_duration_minutes\": 10}");
        lease(session, EPOCH);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "supporter");
        GameMember hunter = bound(session, "hunter");
        long annaToHunters = resources.addMirror(session, device(), anna.id(), "hunter", null).deviceId();
        long annaToPlayers = resources.addMirror(session, device(), anna.id(), "player", null).deviceId();
        long benToHunters = resources.addMirror(session, device(), ben.id(), "hunter", null).deviceId();
        return new Game(session, anna, ben, hunter, annaToHunters, annaToPlayers, benToHunters);
    }

    private static String id() {
        return "delivery-" + UUID.randomUUID();
    }

    private static GameEffectsService.Delivery delivery(String id, GameOperation... operations) {
        return new GameEffectsService.Delivery(id, List.of(operations), null, null, null, null, null, null);
    }

    private static GameEffectsService.Delivery pings(String id, GamePingEngine.Intent... intents) {
        return new GameEffectsService.Delivery(id, List.of(), List.of(intents), null, null, null, null, null);
    }

    private static GamePingEngine.Intent intent(GameMember source, List<String> audiences,
                                                GamePingEngine.Effects delivered,
                                                GamePingEngine.Effects notDelivered) {
        return new GamePingEngine.Intent(GamePingEngine.MANUAL, source.id(), null, audiences, null, null, null,
                delivered, notDelivered);
    }

    /** A speedhunt static ping of the target: {@code pingDelivered} when it reaches someone. */
    private static GamePingEngine.Intent speedhunt(GameMember target, int number) {
        return new GamePingEngine.Intent(GamePingEngine.SPEEDHUNT, target.id(), null, List.of("hunters"), null, null, null,
                new GamePingEngine.Effects(List.of(ping(target, number, GameState.STATIC, null)), null, null),
                new GamePingEngine.Effects(List.of(new GameOperation.PingFailed(target.id(), "nobody")), null,
                        null));
    }

    private long tracker(Game game, GameMember member) throws Exception {
        return members.get(game.session(), member.id()).trackerId();
    }

    private GameEffectsService.Outcome deliver(long session, GameEffectsService.Delivery delivery) throws Exception {
        return effects.apply(session, EPOCH, delivery);
    }

    private static GameOperation.PingDelivered ping(GameMember target, int number, String mode, Long upload) {
        return new GameOperation.PingDelivered(target.id(), number, mode, GameState.REAL, null, upload, "Operator",
                true);
    }

    private double latitude(long positionId) throws Exception {
        return Double.parseDouble(text("SELECT latitude FROM tc_positions WHERE id = ?", positionId));
    }

    private long latestPosition(long device) throws Exception {
        return number("SELECT positionid FROM tc_devices WHERE id = ?", device);
    }

    private String attributes(long positionId) throws Exception {
        return text("SELECT attributes FROM tc_positions WHERE id = ?", positionId);
    }

    // Idempotency -------------------------------------------------------------------------------------------

    @Test
    void aDeliveryCommitsOnceAndARepeatedIdReturnsItsOutcome() throws Exception {
        Game game = game();
        jokers.change(game.session(), new GameJokerService.Change(null, GameJokerRepository.SPEEDHUNT, 1, null, null),
                "Operator");
        publisher.clear();
        trackerPosition(tracker(game, game.anna()), 47.1, 8.5, T0.minusSeconds(3));
        publisher.clear();
        String id = id();
        var delivery = new GameEffectsService.Delivery(id, List.of(),
                List.of(speedhunt(game.anna(), 1)), null, null,
                List.of(entry("speedhunt", T0.toString(), "Speedhunt started")), null, null);
        long before = revision(game.session());
        var outcome = deliver(game.session(), delivery);
        assertFalse(outcome.replayed());
        assertEquals(EPOCH, outcome.epoch());
        assertEquals(before + 1, outcome.sessionRevision());
        var written = outcome.pings().getFirst().positions();
        assertEquals(1, written.size());
        assertTrue(written.getFirst().latest());
        assertEquals(written.getFirst().positionId(), latestPosition(game.annaToHunters()));
        assertEquals(47.1, latitude(latestPosition(game.annaToHunters())));
        assertTrue(latestPosition(game.annaToPlayers()) <= 0);
        assertEquals(1, outcome.pings().getFirst().operations().getFirst().number());
        assertEquals(List.of(game.annaToHunters()), publisher.devices);
        assertEquals(1, publisher.positions.size());
        assertEquals(1, publisher.topic(GamePublisher.STATUS).size());
        assertNull(publisher.topic(GamePublisher.STATUS).getFirst().members());
        assertEquals(1, publisher.topic(GamePublisher.SPEEDHUNT_HISTORY).size());

        publisher.clear();
        var replayed = deliver(game.session(), delivery);
        assertTrue(replayed.replayed());
        assertEquals(outcome.pings(), replayed.pings());
        assertEquals(outcome.operations(), replayed.operations());
        assertTrue(publisher.invalidations.isEmpty() && publisher.positions.isEmpty());
        assertEquals(1, state.runs(game.session()).getFirst().pings().size());
        assertEquals(1, jokers.pool(game.session()).inventories().getFirst().used());
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_session_logs WHERE gamesessionid = ?"
                + " AND source = 'tool'", game.session()));
        assertEquals(before + 1, revision(game.session()));

        assertStatus(409, () -> deliver(game.session(), pings(id, speedhunt(game.anna(), 1))));
        long other = session();
        assertStatus(409, () -> deliver(other, delivery));
        assertStatus(400, () -> deliver(game.session(), delivery("short")));
        assertStatus(404, () -> deliver(-1, delivery(id())));
    }

    @Test
    void aFailedDeliveryAppliesNothingAndItsRetryUsesNoJokerTwice() throws Exception {
        Game game = game();
        jokers.change(game.session(), new GameJokerService.Change(game.anna().id(),
                GameJokerRepository.HUNTER_POSITIONS, 1, null, null), "Operator");
        trackerPosition(tracker(game, game.anna()), 47.1, 8.5, T0.minusSeconds(3));
        publisher.clear();
        String id = id();
        var use = List.of(new GameJokerService.Use(game.anna().id(), GameJokerRepository.HUNTER_POSITIONS, false,
                "Manual relay"));
        // The second intent names a member of no session: the whole delivery is refused, also its first ping.
        var broken = new GameEffectsService.Delivery(id, List.of(), List.of(intent(game.anna(), List.of("hunters"),
                null, null), new GamePingEngine.Intent(GamePingEngine.MANUAL, -5L, null, List.of("hunters"), null,
                        null, null, null, null)), null, null, null, null, use);
        assertStatus(400, () -> deliver(game.session(), broken));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", game.annaToHunters()));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_deliveries WHERE deliveryid = ?", id));
        assertTrue(publisher.invalidations.isEmpty() && publisher.positions.isEmpty());

        var fixed = new GameEffectsService.Delivery(id, List.of(), List.of(intent(game.anna(), List.of("hunters"),
                null, null)), null, null, null, null, use);
        var outcome = deliver(game.session(), fixed);
        assertFalse(outcome.jokers().getFirst().overAllocated());
        deliver(game.session(), fixed);
        var inventory = jokers.own(game.anna()).inventories().stream()
                .filter(item -> item.type().equals(GameJokerRepository.HUNTER_POSITIONS)).findFirst().orElseThrow();
        assertEquals(1, inventory.used());
        assertEquals(1, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", game.annaToHunters()));
        assertEquals(Set.of(game.anna().id()), publisher.topic(GamePublisher.JOKERS).getFirst().members());
        // Without an available joker, a use needs the operator's confirmation and counts beyond the allocation.
        assertStatus(409, () -> deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null,
                null, null, null, null, use)));
        var over = deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null, null, null,
                null, null, List.of(new GameJokerService.Use(game.anna().id(), GameJokerRepository.HUNTER_POSITIONS,
                        true, null))));
        assertTrue(over.jokers().getFirst().overAllocated());
        assertStatus(400, () -> deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null,
                null, null, null, null, List.of(new GameJokerService.Use(game.anna().id(),
                        GameJokerRepository.BREAK, true, null)))));
        assertEquals(List.of(), reconcile(game.session()));
    }

    // No raw positions --------------------------------------------------------------------------------------

    @Test
    void aDeliveryCarriesNoPositionsOnlyIntentsWriteMirrors() throws Exception {
        Game game = game();
        // The raw positions list left the API (phase 4): the JSON is refused, whatever it names.
        for (String body : List.of("{\"deliveryId\": \"" + id() + "\", \"positions\": []}",
                "{\"deliveryId\": \"" + id() + "\", \"positions\": [{\"deviceId\": " + game.annaToHunters()
                        + ", \"latitude\": 47.1, \"longitude\": 8.5}]}")) {
            assertThrows(Exception.class, () -> mapper.readValue(body, GameEffectsService.Delivery.class));
        }
        assertEquals(0, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", game.annaToHunters()));

        // An intent resolves its mirrors on the server: only this session's active ones, by their route.
        trackerPosition(tracker(game, game.ben()), 47.3, 8.5, T0.minusSeconds(3));
        var sent = deliver(game.session(), pings(id(), intent(game.ben(), List.of("hunters"), null, null)));
        assertEquals(List.of(game.benToHunters()), sent.pings().getFirst().positions().stream()
                .map(GamePositions.Written::deviceId).toList());
        var mirror = resources.mirrors(game.session()).stream()
                .filter(item -> item.deviceId() == game.benToHunters()).findFirst().orElseThrow();
        resources.retire(GameResource.Kind.MIRROR, game.session(), mirror.id());
        var retired = deliver(game.session(), pings(id(), intent(game.ben(), List.of("hunters"), null, null)));
        assertEquals(GamePingEngine.FAILED, retired.pings().getFirst().status());
        assertEquals(GamePingEngine.NO_MIRROR, retired.pings().getFirst().reason());
        assertEquals(1, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", game.benToHunters()));
        // A member of another session is no source of this one.
        Game other = game();
        startGame(game.session());
        assertStatus(400, () -> deliver(game.session(), pings(id(), intent(other.anna(), List.of("hunters"), null,
                null))));
        // Pings within one second all become latest in order.
        for (int i = 0; i < 3; i++) {
            clock.set(T0.plusMillis(100 + i * 300));
            trackerPosition(tracker(game, game.anna()), 47.3 + i / 10.0, 8.5, clock.instant());
            var outcome = deliver(game.session(), pings(id(), intent(game.anna(), List.of("hunters"), null, null)));
            var written = outcome.pings().getFirst().positions().getFirst();
            assertTrue(written.latest());
            assertEquals(written.positionId(), latestPosition(game.annaToHunters()));
            assertEquals(47.3 + i / 10.0, latitude(written.positionId()));
        }
        assertTrue(attributes(latestPosition(game.annaToHunters())).contains("\"activity\":\"still\""));
    }

    // Fakes -------------------------------------------------------------------------------------------------

    @Test
    void pingIntentsAreDecidedInTheDeliveryWithOneOutcomeEach() throws Exception {
        Game game = game();
        long tracker = members.get(game.session(), game.anna().id()).trackerId();
        trackerPosition(tracker, 46.95, 7.44, T0.minusSeconds(5));
        jokers.change(game.session(), new GameJokerService.Change(null, GameJokerRepository.SPEEDHUNT, 1, null, null),
                "Operator");
        publisher.clear();
        // A speedhunt ping whose operations depend on the outcome: delivered → pingDelivered, else pingFailed.
        var delivered = new GamePingEngine.Effects(List.of(ping(game.anna(), 1, GameState.STATIC, null)), null,
                null);
        var notDelivered = new GamePingEngine.Effects(List.of(new GameOperation.PingFailed(game.anna().id(),
                "no position")), null, null);
        String id = id();
        var delivery = pings(id, new GamePingEngine.Intent(GamePingEngine.SPEEDHUNT,
                game.anna().id(), null, List.of("hunters"), null, null, null, delivered, notDelivered),
                intent(game.ben(), List.of("hunters"), null, null));
        var outcome = deliver(game.session(), delivery);
        assertEquals(2, outcome.pings().size());
        var anna = outcome.pings().getFirst();
        assertEquals(GamePingEngine.SENT, anna.status());
        assertEquals(List.of("hunters"), anna.delivered());
        assertEquals("pingDelivered", anna.operations().getFirst().operation());
        assertEquals(46.95, latitude(latestPosition(game.annaToHunters())));
        assertTrue(latestPosition(game.annaToPlayers()) <= 0);
        // Ben has no position yet: nothing is written for him.
        var ben = outcome.pings().get(1);
        assertEquals(GamePingEngine.FAILED, ben.status());
        assertEquals(GamePingEngine.NO_POSITION, ben.reason());
        assertTrue(latestPosition(game.benToHunters()) <= 0);
        assertEquals(List.of(game.annaToHunters()), publisher.devices);
        assertFalse(publisher.devices.contains(game.benToHunters()));
        // A replay answers the recorded outcomes and writes nothing.
        long positions = number("SELECT COUNT(*) FROM tc_positions");
        var replay = deliver(game.session(), delivery);
        assertTrue(replay.replayed());
        assertEquals(outcome.pings(), replay.pings());
        assertEquals(positions, number("SELECT COUNT(*) FROM tc_positions"));
        assertEquals(outcome.pings(), effects.lookup(game.session(), id).pings());

        // A caught source sends nothing; its onNotDelivered applies in the same transaction.
        deliver(game.session(), delivery(id(), new GameOperation.RunEnded(game.anna().id(),
                GameState.TERMINATED, null)));
        deliver(game.session(), delivery(id(), new GameOperation.Catch(game.anna().id(), "Hunter")));
        var caught = deliver(game.session(), pings(id(), intent(game.anna(), List.of("hunters"),
                null, new GamePingEngine.Effects(List.of(new GameOperation.PingFailed(game.anna().id(), "caught")),
                        null, null))));
        assertEquals(GamePingEngine.SKIPPED, caught.pings().getFirst().status());
        assertEquals(GamePingEngine.CAUGHT, caught.pings().getFirst().reason());
        assertEquals("pingFailed", caught.pings().getFirst().operations().getFirst().operation());

        // Intents of a delivery never wait, and are checked before any transaction.
        assertStatus(400, () -> deliver(game.session(), pings(id(), new GamePingEngine.Intent(
                GamePingEngine.MANUAL, game.ben().id(), null, List.of("hunters"), null,
                new GamePingEngine.Freshness(T0.toString(), 10), null, null, null))));
        assertStatus(400, () -> deliver(game.session(), pings(id(), new GamePingEngine.Intent(
                GamePingEngine.MANUAL, game.ben().id(), null, List.of("hunters"),
                new GamePingEngine.Fake(46.0, 7.0, List.of("hunters")), null, null, null, null))));
        assertStatus(400, () -> deliver(game.session(), pings(id(), new GamePingEngine.Intent(
                "teleport", game.ben().id(), null, List.of("hunters"), null, null, null, null, null))));
        assertStatus(400, () -> deliver(game.session(), pings(id(), intent(game.ben(), List.of(), null,
                null))));
        assertEquals(List.of(), reconcile(game.session()));
    }

    @Test
    void theRemovedFakeOperationsAreRejected() {
        for (String body : List.of("{\"deliveryId\": \"" + id() + "\", \"operations\": [{\"type\": \"fakeUsed\","
                + " \"reservationId\": 1}]}", "{\"deliveryId\": \"" + id() + "\", \"operations\": [{\"type\":"
                + " \"fakeReleased\", \"reservationId\": 1}]}")) {
            assertThrows(Exception.class, () -> mapper.readValue(body, GameEffectsService.Delivery.class));
        }
    }

    @Test
    void liveSpeedhuntPingsAndSamplesAreTheServersOwn() throws Exception {
        Game game = game();
        jokers.change(game.session(), new GameJokerService.Change(null, GameJokerRepository.SPEEDHUNT, 1, null, null),
                "Operator");
        long upload = deliver(game.session(), delivery(id(), new GameOperation.LiveUploadStarted(
                GameState.SPEEDHUNT_PING, game.anna().id(), null, true, false, false, 10, null, null, null, null,
                null, null, null))).operations().getFirst().id();
        // The live ping's first sample, and every later one, is the server's tick (GameLiveUploadRunnerTest).
        assertStatus(400, () -> deliver(game.session(), delivery(id(),
                ping(game.anna(), 1, GameState.LIVE, upload))));
        assertStatus(400, () -> deliver(game.session(), delivery(id(),
                new GameOperation.LiveUploadSample(upload, null, null))));
        assertStatus(400, () -> deliver(game.session(), pings(id(), intent(game.anna(), List.of("hunters"),
                new GamePingEngine.Effects(List.of(new GameOperation.LiveUploadSample(upload, null, null)), null,
                        null), null))));
        assertStatus(400, () -> deliver(game.session(), pings(id(), intent(game.anna(), List.of("hunters"),
                new GamePingEngine.Effects(List.of(ping(game.anna(), 1, GameState.LIVE, upload)), null, null),
                null))));
        // The JSON API does not know the operation at all.
        assertThrows(Exception.class, () -> mapper.readValue("{\"type\": \"liveUploadSample\", \"liveUploadId\": "
                + upload + "}", GameOperation.class));
    }

    // Live tracking per target ------------------------------------------------------------------------------

    private static GameOperation.LiveUploadStarted stream(String purpose, GameMember source, boolean hunters,
                                                          boolean players, boolean supporters, Instant deadline,
                                                          String reason) {
        return new GameOperation.LiveUploadStarted(purpose, source.id(), null, hunters, players, supporters, 10,
                deadline == null ? null : deadline.toString(), reason, null, null, null, null, null);
    }

    private static GameOperation.LiveUploadChanged changed(long upload, Instant deadline, String reason) {
        return new GameOperation.LiveUploadChanged(upload, deadline == null ? null : deadline.toString(), reason);
    }

    private long started(Game game, GameOperation... operations) throws Exception {
        return deliver(game.session(), delivery(id(), operations)).operations().getFirst().id();
    }

    private GameState.LiveUpload upload(Game game, long id) throws Exception {
        return state.liveUploads(game.session()).stream().filter(item -> item.id() == id).findFirst().orElseThrow();
    }

    private List<Long> active(Game game) throws Exception {
        return state.snapshot(game.session()).liveUploads().stream().map(GameState.LiveUpload::id).toList();
    }

    private static String message(org.junit.jupiter.api.function.Executable executable) {
        return assertThrows(WebApplicationException.class, executable).getMessage();
    }

    @Test
    void liveTrackingNamesOneAudienceAndRunsOneStreamPerTarget() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        jokers.change(game.session(), new GameJokerService.Change(null, GameJokerRepository.SPEEDHUNT, 1, null, null),
                "Operator");
        // A manual or geofence upload names exactly one audience.
        for (String purpose : List.of(GameState.MANUAL, GameState.GEOFENCE_AUTO)) {
            for (boolean[] audiences : new boolean[][] {{true, true, false}, {false, true, true},
                    {true, true, true}, {false, false, false}}) {
                assertStatus(400, () -> deliver(game.session(), delivery(id(), stream(purpose, anna, audiences[0],
                        audiences[1], audiences[2], null, null))));
            }
        }
        assertEquals("Live tracking names exactly one audience", message(() -> deliver(game.session(),
                delivery(id(), stream(GameState.MANUAL, anna, true, false, true, null, null)))));
        // Live Pings reach several audiences and hunter relays none, as before.
        long livePing = started(game, new GameOperation.LiveUploadStarted(GameState.SPEEDHUNT_PING, anna.id(), null,
                true, false, false, 10, null, null, null, null, null, null, null));
        long relay = started(game, new GameOperation.LiveUploadStarted(GameState.HUNTER_RELAY, null, anna.id(),
                false, false, false, 10, null, null, null, null, null, null, null));

        // Streams to different audiences coexist, also beside the Live Ping; one start of several targets is one
        // delivery.
        var both = deliver(game.session(), delivery(id(), stream(GameState.MANUAL, anna, true, false, false, null,
                null), stream(GameState.MANUAL, anna, false, true, false, null, null)));
        long hunters = both.operations().get(0).id();
        long players = both.operations().get(1).id();
        long supporters = started(game, stream(GameState.GEOFENCE_AUTO, anna, false, false, true, null, null));
        // A second stream to the same audience is refused, whatever its purpose; another member's is not.
        assertEquals("Player 1 already has live tracking to hunters", message(() -> deliver(game.session(),
                delivery(id(), stream(GameState.GEOFENCE_AUTO, anna, true, false, false, null, null)))));
        assertStatus(409, () -> deliver(game.session(), delivery(id(), stream(GameState.MANUAL, anna, false, true,
                false, null, null))));
        assertStatus(409, () -> deliver(game.session(), delivery(id(), stream(GameState.MANUAL, anna, false, false,
                true, null, null))));
        long benHunters = started(game, stream(GameState.MANUAL, game.ben(), true, false, false, null, null));
        // Live Pings and relays keep one per purpose and member.
        assertStatus(409, () -> deliver(game.session(), delivery(id(), new GameOperation.LiveUploadStarted(
                GameState.SPEEDHUNT_PING, anna.id(), null, true, false, false, 10, null, null, null, null, true,
                null, null))));
        assertStatus(409, () -> deliver(game.session(), delivery(id(), new GameOperation.LiveUploadStarted(
                GameState.HUNTER_RELAY, null, anna.id(), false, false, false, 10, null, null, null, null, null, null,
                null))));
        assertEquals(List.of(livePing, relay, hunters, players, supporters, benHunters), active(game));

        // A delivery whose second start conflicts records neither.
        deliver(game.session(), delivery(id(), new GameOperation.LiveUploadEnded(players, "stopped")));
        String refused = id();
        assertStatus(409, () -> deliver(game.session(), delivery(refused, stream(GameState.MANUAL, anna, false, true,
                false, null, null), stream(GameState.MANUAL, anna, true, false, false, null, null))));
        assertEquals(List.of(livePing, relay, hunters, supporters, benHunters), active(game));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_deliveries WHERE deliveryid = ?", refused));
        // So does one whose second start names the target of its first.
        assertStatus(409, () -> deliver(game.session(), delivery(id(), stream(GameState.MANUAL, anna, false, true,
                false, null, null), stream(GameState.GEOFENCE_AUTO, anna, false, true, false, null, null))));
        assertEquals(List.of(livePing, relay, hunters, supporters, benHunters), active(game));
        assertEquals(List.of(), reconcile(game.session()));
    }

    @Test
    void aManualStreamsTimerAndReasonChangeInPlace() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameStatusService status = new GameStatusService(transactions);
        Instant until = T0.plus(Duration.ofMinutes(30));
        long hunters = started(game, stream(GameState.MANUAL, anna, true, false, false, until, "Left the zone"));
        long players = started(game, stream(GameState.MANUAL, anna, false, true, false, null, null));
        String hash = status.status(anna.userId()).hash();
        long revision = memberRevision(anna.id());
        publisher.clear();

        // A later timer and another reason replace both values in place; the JSON names the operation.
        Instant later = until.plus(Duration.ofMinutes(15));
        GameOperation operation = mapper.readValue("{\"type\": \"liveUploadChanged\", \"liveUploadId\": " + hunters
                + ", \"deadline\": \"" + later + "\", \"reason\": \"Used public transport\"}", GameOperation.class);
        assertEquals(changed(hunters, later, "Used public transport"), operation);
        var outcome = deliver(game.session(), delivery(id(), operation));
        assertEquals(new GameOperations.Result(0, "liveUploadChanged", hunters, null, null, null, GameState.ACTIVE),
                outcome.operations().getFirst());
        GameState.LiveUpload upload = upload(game, hunters);
        assertEquals(GameState.ACTIVE, upload.state());
        assertEquals(later, upload.deadline());
        assertEquals("Used public transport", upload.reason());
        assertEquals(1, publisher.events.size());
        GameEvent event = publisher.events.getFirst();
        assertEquals(GameEvent.LIVE, event.category());
        JsonNode data = event.data();
        assertEquals(GameLiveEvents.CHANGED, data.get("type").asText());
        assertEquals(hunters, data.get("liveUploadId").asLong());
        assertEquals(GameState.MANUAL, data.get("purpose").asText());
        assertEquals(anna.id(), data.get("memberId").asLong());
        assertEquals(anna.displayName(), data.get("displayName").asText());
        assertEquals(List.of("hunters"), GameVectors.strings(data.get("audiences")));
        assertEquals(later.toString(), data.get("deadline").asText());
        assertEquals(until.toString(), data.get("previousDeadline").asText());
        assertEquals("Used public transport", data.get("reason").asText());
        assertEquals("Live ping of " + anna.displayName() + " to 2H now runs until " + later + " (was " + until
                + "); reason: Used public transport.", event.message());
        // Hunters see it: the member revision advances, every member is told and the status changes.
        assertEquals(revision + 1, memberRevision(anna.id()));
        assertNull(publisher.topic(GamePublisher.STATUS).getFirst().members());
        assertNotEquals(hash, status.status(anna.userId()).hash());

        // No timer and a blank reason: it runs until stopped, without a reason.
        publisher.clear();
        deliver(game.session(), delivery(id(), changed(hunters, null, "  ")));
        upload = upload(game, hunters);
        assertNull(upload.deadline());
        assertNull(upload.reason());
        data = publisher.events.getFirst().data();
        assertFalse(data.has("deadline"));
        assertFalse(data.has("reason"));
        assertEquals(later.toString(), data.get("previousDeadline").asText());
        assertEquals("Live ping of " + anna.displayName() + " to 2H now runs without a timer (was until " + later
                + "); reason removed.", publisher.events.getFirst().message());

        // The players stream: only its source, the players and the spectators are told; hunters see no revision.
        publisher.clear();
        revision = memberRevision(anna.id());
        deliver(game.session(), delivery(id(), changed(players, until, null)));
        assertEquals(until, upload(game, players).deadline());
        assertEquals(revision, memberRevision(anna.id()));
        assertEquals(Set.of(anna.id()), publisher.topic(GamePublisher.STATUS).getFirst().members());
        assertFalse(publisher.events.getFirst().data().has("previousDeadline"));
        assertEquals("Live ping of " + anna.displayName() + " to 2P now runs until " + until
                + " (was without a timer).", publisher.events.getFirst().message());

        // Refusals: another purpose and an unknown upload (400), a deadline that has passed (409, as for a start),
        // an ended upload and a stopped game (409).
        long geofence = started(game, stream(GameState.GEOFENCE_AUTO, anna, false, false, true, null, null));
        assertStatus(400, () -> deliver(game.session(), delivery(id(), changed(geofence, later, null))));
        assertStatus(400, () -> deliver(game.session(), delivery(id(), changed(987654321L, later, null))));
        assertStatus(409, () -> deliver(game.session(), delivery(id(), changed(players, T0, null))));
        deliver(game.session(), delivery(id(), new GameOperation.LiveUploadEnded(players, "stopped")));
        assertEquals("Live upload " + players + " has ended", message(() -> deliver(game.session(),
                delivery(id(), changed(players, later, null)))));
        stopGame(game.session());
        assertEquals(GameExecutionService.NOT_RUNNING, message(() -> deliver(game.session(), delivery(id(),
                changed(hunters, later, null)))));
        assertEquals(until, upload(game, players).deadline());
        assertNull(upload(game, hunters).deadline());
    }

    @Test
    void liveFakeOffsetsStayInsideTheMapAtThePolesAndTheDateLine() {
        for (var point : List.of(new double[] {90, 180}, new double[] {-90, -180}, new double[] {0, 180},
                new double[] {47, 8})) {
            for (int i = 0; i < 100; i++) {
                double[] coordinate = GamePositions.fakeCoordinate(point[0], point[1], true);
                assertTrue(Math.abs(coordinate[0]) <= 90);
                assertTrue(Math.abs(coordinate[1]) <= 180);
            }
        }
        assertArrayEquals(new double[] {47, 8}, GamePositions.fakeCoordinate(47, 8, false));
    }

    // Requests, notifications and pushes --------------------------------------------------------------------

    @Test
    void requestOutcomesNotificationsAndPushesCommitWithTheDelivery() throws Exception {
        Game game = game();
        GameMember unbound = plan(game.session(), "player");
        jokers.change(game.session(), new GameJokerService.Change(game.ben().id(), GameJokerRepository.BREAK, 1,
                null, null), "Operator");
        settlePushes();
        String generation = notifications.initialize(game.session()).generation();
        var request = requests.submit(game.ben(), new GameRequestService.Submission(GameRequest.BREAK, null, null,
                null));
        requests.claim(game.session(), request.id(), EPOCH);
        var completion = List.of(new GameRequestService.Completion(request.id(), GameRequest.SUCCEEDED, "Started",
                null));
        // A break that starts now starts with its request's outcome.
        assertStatus(400, () -> deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null,
                null, null, null, completion, null)));
        publisher.clear();
        var alert = new GameNotificationService.Alert("break-" + request.id(), "geofenceExit", "user",
                T0.toString(), "UTC", "Your break started", null, game.ben().id(), game.ben().id());
        String id = id();
        var delivery = new GameEffectsService.Delivery(id,
                List.of(new GameOperation.BreakStarted(request.id())), null,
                new GameEffectsService.NotificationInput(generation, List.of(alert)),
                List.of(new GameEffectsService.PushInput(game.ben().id(), "Break", "Your break started", null, null, null,
                                alert.id()),
                        new GameEffectsService.PushInput(game.anna().id(), null, "Hello", null, null, "web", null),
                        new GameEffectsService.PushInput(unbound.id(), null, "Hello", null, null, null, null)),
                null, completion, null);
        var outcome = deliver(game.session(), delivery);
        assertEquals(List.of(new GameEffectsService.RequestOutcome(request.id(), GameRequest.SUCCEEDED)),
                outcome.requests());
        assertEquals(List.of(new GameEffectsService.AlertOutcome(alert.id(), true)), outcome.alerts());
        assertEquals(List.of(GamePushOutbox.QUEUED, GamePushOutbox.QUEUED, GamePushOutbox.REJECTED),
                outcome.pushes().stream().map(GameEffectsService.PushOutcome::status).toList());
        assertEquals(1, state.snapshot(game.session()).breaks().size());
        assertEquals(Set.of(game.ben().id()), publisher.topic(GamePublisher.NOTIFICATIONS).getFirst().members());
        assertEquals(1, publisher.topic(GamePublisher.REQUESTS).size());
        assertEquals(2, publisher.pushes.size());

        // Pushes are sent after commit, once; a repeated delivery queues nothing again.
        failing.add(game.anna().userId());
        assertEquals(2, outbox.sendQueued());
        assertEquals(0, outbox.sendQueued());
        assertEquals(List.of(game.ben().userId() + ":null:Your break started"), sent);
        var replayed = deliver(game.session(), delivery);
        assertEquals(List.of(GamePushOutbox.SENT, GamePushOutbox.FAILED, GamePushOutbox.REJECTED),
                replayed.pushes().stream().map(GameEffectsService.PushOutcome::status).toList());
        assertEquals(2, number("SELECT COUNT(*) FROM tc_game_push_outbox WHERE gamesessionid = ?"
                + " AND deliveryrowid IS NOT NULL", game.session()));

        // A push whose alert was archived before is not queued again.
        var again = deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null,
                new GameEffectsService.NotificationInput(generation, List.of(alert)),
                List.of(new GameEffectsService.PushInput(game.ben().id(), null, "Again", null, null, null, alert.id())), null,
                null, null));
        assertEquals(List.of(new GameEffectsService.AlertOutcome(alert.id(), false)), again.alerts());
        assertEquals(GamePushOutbox.SKIPPED, again.pushes().getFirst().status());

        // An attempt interrupted by a restart is uncertain and never retried.
        var interrupted = deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null, null,
                List.of(new GameEffectsService.PushInput(game.ben().id(), null, "Lost", null, null, null, null)), null, null,
                null));
        long row = interrupted.pushes().getFirst().id();
        execute("UPDATE tc_game_push_outbox SET status = ? WHERE id = ?", GamePushOutbox.ATTEMPTING, row);
        assertEquals(1, outbox.markInterrupted());
        assertEquals(0, outbox.sendQueued());
        assertEquals(GamePushOutbox.UNCERTAIN, text("SELECT status FROM tc_game_push_outbox WHERE id = ?", row));
        assertStatus(400, () -> deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null,
                null, List.of(new GameEffectsService.PushInput(game.ben().id(), null, " ", null, null, null, null)), null, null,
                null)));
        assertStatus(409, () -> deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null,
                new GameEffectsService.NotificationInput(UUID.randomUUID().toString(), List.of(alert)), null, null,
                null, null)));
        assertEquals(List.of(), reconcile(game.session()));
    }

    @Test
    void aPushLeavesOutThePhoneWhoseAppShowsItsAlert() throws Exception {
        settlePushes();
        Game game = game();
        long anna = game.anna().userId();
        long ben = game.ben().userId();
        long first = alertPush(game, game.anna(), "shown-1");
        long second = alertPush(game, game.ben(), "shown-1b");
        // Only the account's own report of this very alert counts, and only for the phone that sent it.
        outbox.shown(ben, "shown-1", "one");
        outbox.shown(anna, "shown-1", "one");
        outbox.shown(ben, "another", "one");
        assertEquals(2, outbox.sendQueued());
        assertEquals(List.of(anna + ":null:shown-1[two]", ben + ":null:shown-1b"), sent);
        assertEquals("Not pushed to 1 phone(s) whose open app already showed the alert",
                text("SELECT detail FROM tc_game_push_outbox WHERE id = ?", first));
        assertNull(text("SELECT detail FROM tc_game_push_outbox WHERE id = ?", second));
        assertEquals(GamePushOutbox.SENT, pushStatus(first));
    }

    /** What the server's sender posts for an account with these phones: "tokens left out: title - text". */
    private List<String> posted(User user, Server server, Set<String> shownOn, GamePushLanguages languages)
            throws Exception {
        List<String> posted = posted(user, server, shownOn, languages, NotificatorTraccar.class, "traccar", null);
        assertEquals(posted, posted(user, server, shownOn, languages, NotificatorFirebase.class, "firebase", null));
        return posted;
    }

    /** As above, by the notificator {@code used}: the configured one if the push names none. */
    private <T extends Notificator & PhoneNotificator> List<String> posted(
            User user, Server server, Set<String> shownOn, GamePushLanguages languages, Class<T> type, String used,
            String named) throws Exception {
        Storage storage = mock(Storage.class);
        when(storage.getObject(eq(User.class), any())).thenReturn(user);
        when(storage.getObject(eq(Server.class), any())).thenReturn(server);
        List<String> posted = new ArrayList<>();
        T phones = mock(type);
        when(phones.sendExcept(any(), any(), any())).thenAnswer(call -> {
            NotificationMessage message = call.getArgument(1);
            Set<String> left = call.getArgument(2);
            posted.add(GamePushLanguages.tokens(user).stream().filter(token -> !left.contains(token)).toList() + " "
                    + message.subject() + " - " + message.digest());
            return CompletableFuture.completedFuture(left.size());
        });
        NotificatorManager notificators = mock(NotificatorManager.class);
        when(notificators.getNotificator(used)).thenReturn(phones);
        int skipped = GamePushOutbox.traccarSender(storage, notificators, null, languages,
                named == null ? used : "unused").send(user.getId(), named, new GameText("Jokers", "Joker"), new GameText("Hello", "Hallo"), shownOn);
        assertEquals(shownOn.size(), skipped);
        return posted;
    }

    @Test
    void eachPhoneGetsItsPushInTheLanguageItsAppShows() throws Exception {
        GamePushLanguages languages = new GamePushLanguages(transactions);
        User user = new User();
        user.setId(user());
        user.set("notificationTokens", "one,two,three");
        Server server = new Server();
        // Nobody reported a language yet.
        assertEquals(List.of("[one, two, three] Jokers - Hello"), posted(user, server, Set.of(), languages));
        assertTrue(languages.report(user, "two", "de"));
        assertTrue(languages.report(user, "three", "fr"));
        assertEquals(List.of("[one, three] Jokers - Hello", "[two] Joker - Hallo"),
                posted(user, server, Set.of(), languages));
        // The phone that shows the alert is left out in its language, too.
        assertEquals(List.of("[one, three] Jokers - Hello"), posted(user, server, Set.of("two"), languages));
        // The app was switched to another language, and an unknown phone is refused.
        assertTrue(languages.report(user, "two", "en"));
        assertTrue(languages.report(user, "one", "de_CH"));
        assertFalse(languages.report(user, "four", "de"));
        assertEquals(List.of("[two, three] Jokers - Hello", "[one] Joker - Hallo"),
                posted(user, server, Set.of(), languages));
        // As in the app, a language stored with the account or else the server holds on all phones.
        server.set("language", "de");
        assertEquals(List.of("[one, two, three] Joker - Hallo"), posted(user, server, Set.of(), languages));
        user.set("language", "it");
        assertEquals(List.of("[one, two, three] Jokers - Hello"), posted(user, server, Set.of(), languages));
        // A phone that signed out leaves no row behind.
        user.set("notificationTokens", "three");
        assertTrue(languages.report(user, "three", "de"));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_push_languages WHERE userid = ?", user.getId()));
        execute("DELETE FROM tc_users WHERE id = ?", user.getId());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_push_languages WHERE userid = ?", user.getId()));
    }

    @Test
    void aPushGoesThroughTheNotificatorItNamesOrTheConfiguredOne() throws Exception {
        assertEquals("traccar", new Config().getString(Keys.GAME_NOTIFICATOR));
        GamePushLanguages languages = new GamePushLanguages(transactions);
        User user = new User();
        user.setId(user());
        user.set("notificationTokens", "one");
        assertEquals(List.of("[one] Jokers - Hello"), posted(user, new Server(), Set.of(), languages,
                NotificatorFirebase.class, "firebase", null));
        assertEquals(List.of("[one] Jokers - Hello"), posted(user, new Server(), Set.of(), languages,
                NotificatorTraccar.class, "traccar", "traccar"));
    }

    @Test
    void aMissingNotificatorFailsThePushesButNotTheOutbox() throws Exception {
        settlePushes();
        Game game = game();
        Storage storage = mock(Storage.class);
        when(storage.getObject(eq(User.class), any())).thenReturn(new User());
        Config config = new Config();
        // The notificator is not in the list; and it is, but cannot be created with its settings.
        for (String types : List.of("web,traccar", "web,firebase")) {
            config.setString(Keys.NOTIFICATOR_TYPES, types);
            Injector injector = mock(Injector.class);
            when(injector.getInstance(NotificatorFirebase.class)).thenThrow(new IllegalStateException("No key"));
            GamePushOutbox broken = new GamePushOutbox(transactions, GamePushOutbox.traccarSender(storage,
                    new NotificatorManager(injector, config), null, new GamePushLanguages(transactions),
                    "firebase"), () -> publisher, Duration.ZERO);
            List<Long> rows = List.of(alertPush(game, game.anna(), "missing-a" + types.length()),
                    alertPush(game, game.ben(), "missing-b" + types.length()));
            assertEquals(2, broken.sendQueued());
            for (long row : rows) {
                assertEquals(GamePushOutbox.FAILED, pushStatus(row));
                assertEquals("The notificator firebase is not available; check notificator.types and its settings",
                        text("SELECT detail FROM tc_game_push_outbox WHERE id = ?", row));
            }
        }
    }

    @Test
    void anAlertAndItsPushKeepBothLanguages() throws Exception {
        settlePushes();
        Game game = game();
        String generation = notifications.initialize(game.session()).generation();
        var alert = new GameNotificationService.Alert("both", "gpsSilent", "user", T0.toString(), "UTC", "Hello",
                "Hallo", game.anna().id(), game.anna().id());
        var both = new GameEffectsService.PushInput(game.anna().id(), "GPS reminder", "Hello", "GPS-Erinnerung",
                "Hallo", null, "both");
        var english = new GameEffectsService.PushInput(game.ben().id(), null, "Hi", null, null, null, null);
        var pushes = deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null,
                new GameEffectsService.NotificationInput(generation, List.of(alert)), List.of(both, english), null,
                null, null)).pushes();
        assertEquals("Hallo", notifications.list(game.session(), generation, null, 0, game.anna()).items()
                .getFirst().messageDe());
        List<String> texts = new ArrayList<>();
        new GamePushOutbox(transactions, (userId, notificator, subject, message, shownOn) -> {
            texts.add(subject.english() + "|" + subject.german() + "|" + message.english() + "|" + message.german());
            return 0;
        }, () -> publisher, Duration.ZERO).sendQueued();
        // Without a German text, German phones get the English one.
        assertEquals(List.of("GPS reminder|GPS-Erinnerung|Hello|Hallo", "||Hi|Hi"), texts);
        assertEquals(GamePushOutbox.SENT, pushStatus(pushes.getFirst().id()));
        // The same alert with another German text is a different one.
        assertStatus(409, () -> notifications.create(game.session(), generation, new GameNotificationService.Alert(
                "both", "gpsSilent", "user", T0.toString(), "UTC", "Hello", "Salü", game.anna().id(),
                game.anna().id())));
        assertStatus(400, () -> notifications.create(game.session(), generation, new GameNotificationService.Alert(
                "blank", "gpsSilent", "user", T0.toString(), "UTC", "Hello", " ", game.anna().id(),
                game.anna().id())));
    }

    @Test
    void onlyAnAlertsPushToAConnectedAccountWaits() throws Exception {
        Game game = game();
        connected.add(game.anna().userId().longValue());
        long waiting = alertPush(game, game.anna(), "wait-1");
        long plain = deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null, null,
                List.of(new GameEffectsService.PushInput(game.anna().id(), null, "No alert", null, null, null,
                        null)), null, null, null)).pushes().getFirst().id();
        long offline = alertPush(game, game.ben(), "wait-2");
        outbox.dispatch(List.of(waiting, plain, offline));
        awaitSent(offline);
        awaitSent(plain);
        assertEquals(GamePushOutbox.QUEUED, pushStatus(waiting));

        // The report arrives while the push waits; without one, the push goes to every phone after the wait.
        GamePushOutbox shortly = outbox(Duration.ofMillis(300));
        long unreported = alertPush(game, game.anna(), "wait-3");
        shortly.dispatch(List.of(waiting, unreported));
        shortly.shown(game.anna().userId(), "wait-1", "one");
        shortly.shown(game.anna().userId(), "wait-1", "two");
        awaitSent(waiting);
        awaitSent(unreported);
        assertEquals(List.of(game.anna().userId() + ":null:wait-1[]",
                game.anna().userId() + ":null:wait-3"), sent.subList(2, sent.size()));
    }

    /** Queues a push without an alert, and answers its row. */
    private long plainPush(Game game, GameMember member, String message) throws Exception {
        return deliver(game.session(), new GameEffectsService.Delivery(id(), List.of(), null, null,
                List.of(new GameEffectsService.PushInput(member.id(), null, message, null, null, null, null)), null, null,
                null)).pushes().getFirst().id();
    }

    @Test
    void severalAccountsGetTheirPushesAtTheSameTime() throws Exception {
        Game game = game();
        // Each push ends only once the other account's is under way too.
        CountDownLatch together = new CountDownLatch(2);
        GamePushOutbox parallel = new GamePushOutbox(transactions,
                (userId, notificator, subject, message, shownOn) -> {
                    together.countDown();
                    if (!together.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("The other account had to wait");
                    }
                    return 0;
                }, () -> publisher, Duration.ZERO);
        long anna = plainPush(game, game.anna(), "Both");
        long ben = plainPush(game, game.ben(), "Both");
        parallel.dispatch(List.of(anna, ben));
        awaitSent(anna);
        awaitSent(ben);
    }

    @Test
    void anAccountsPushesGoOutOneAfterTheOther() throws Exception {
        Game game = game();
        AtomicInteger underWay = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        GamePushOutbox ordered = new GamePushOutbox(transactions,
                (userId, notificator, subject, message, shownOn) -> {
                    most.accumulateAndGet(underWay.incrementAndGet(), Math::max);
                    // The first takes longest, so that a later one would overtake it.
                    Thread.sleep(message.english().equals("0") ? 200 : 5);
                    sent.add(message.english());
                    underWay.decrementAndGet();
                    if (message.english().equals("1")) {
                        throw new AssertionError("Broke off");
                    }
                    return 0;
                }, () -> publisher, Duration.ZERO);
        List<Long> rows = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            rows.add(plainPush(game, game.anna(), String.valueOf(i)));
        }
        ordered.dispatch(rows.subList(0, 3));
        ordered.dispatch(rows.subList(3, 6));
        awaitSent(rows.getLast());
        // One that broke off does not hold up those after it.
        assertEquals(List.of("0", "1", "2", "3", "4", "5"), sent);
        assertEquals(1, most.get());
        assertEquals(1, ordered.markInterrupted());
    }

    @Test
    void pushesLeftQueuedByARestartAreSentInOrder() throws Exception {
        Game game = game();
        long first = plainPush(game, game.anna(), "First");
        long second = plainPush(game, game.anna(), "Second");
        long other = plainPush(game, game.ben(), "Other");
        outbox.dispatchQueued();
        awaitSent(first);
        awaitSent(second);
        awaitSent(other);
        String anna = game.anna().userId() + ":";
        assertEquals(List.of(anna + "null:First", anna + "null:Second"),
                sent.stream().filter(line -> line.startsWith(anna)).toList());
    }

    @Test
    void catchesInDeliveriesEndRequestsAndAnnounceOnlyToOwners() throws Exception {
        Game game = game();
        jokers.change(game.session(), new GameJokerService.Change(game.anna().id(),
                GameJokerRepository.HUNTER_POSITIONS, 1, null, null), "Operator");
        requests.submit(game.anna(), new GameRequestService.Submission(GameRequest.HUNTER_POSITIONS, null, null,
                null));
        publisher.clear();
        deliver(game.session(), delivery(id(), new GameOperation.Catch(game.anna().id(), "Hunter")));
        assertEquals(1, publisher.topic(GamePublisher.STATUS).size());
        assertEquals(1, publisher.topic(GamePublisher.REQUESTS).size());
        assertEquals(Set.of(game.anna().id()), publisher.topic(GamePublisher.JOKERS).getFirst().members());
        assertEquals(1, jokers.own(game.anna()).inventories().stream()
                .filter(item -> item.type().equals(GameJokerRepository.HUNTER_POSITIONS)).findFirst().orElseThrow()
                .available());
        WebApplicationException error = assertThrows(WebApplicationException.class, () -> deliver(game.session(),
                delivery(id(), new GameOperation.Catch(game.anna().id(), null))));
        assertEquals(409, error.getResponse().getStatus());
    }

}
