package org.traccar.game;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.MainModule;
import org.traccar.broadcast.BroadcastService;
import org.traccar.config.Config;
import org.traccar.database.DeviceLookupService;
import org.traccar.database.NotificationManager;
import org.traccar.handler.GameResetHandler;
import org.traccar.handler.OutdatedHandler;
import org.traccar.handler.PostProcessHandler;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.DatabaseStorage;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Request;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * What a reset does to the positions and events of a session's trackers and copies. Positions are stored as the server
 * does it for a phone: the row first, then the check against the reset, and then the last location, the cache and the
 * clients.
 */
abstract class GameResetTest extends GameCastTestBase {

    /** One slice of two rows in each call. */
    private static final GameDeviceHistory.Limits SMALL = new GameDeviceHistory.Limits(2, Duration.ZERO);

    private Storage storage;
    private CacheManager cache;
    private ConnectionManager connections;
    private GameResetHandler check;
    private PostProcessHandler processing;
    private GameResetService resets;
    private Cast cast;
    private long foreign;

    @BeforeEach
    void start() throws Exception {
        Config config = new Config();
        storage = new DatabaseStorage(config, source, MainModule.provideObjectMapper());
        cache = new CacheManager(config, storage, mock(BroadcastService.class));
        connections = new ConnectionManager(config, cache, storage, mock(NotificationManager.class),
                mock(BroadcastService.class), mock(DeviceLookupService.class),
                new GameMirrorDevices(source, MainModule.provideObjectMapper()));
        check = new GameResetHandler(new GameTrackerKeys(source), storage);
        processing = new PostProcessHandler(cache, storage, connections);
        resets = resets(publisher);
        cast = openCast();
        foreign = device();
    }

    // Helpers -----------------------------------------------------------------------------------------------

    private GameResetService resets(GamePublisher target) {
        return new GameResetService(transactions, new GameProximityService(transactions, target), target);
    }

    private GameServerPublisher server() {
        return new GameServerPublisher(transactions, cache, connections, mock(GamePushOutbox.class));
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static Position position(long device, Instant time) {
        Position position = new Position("osmand");
        position.setDeviceId(device);
        position.setServerTime(Date.from(time));
        position.setTime(Date.from(time));
        position.setValid(true);
        position.setLatitude(47);
        position.setLongitude(8);
        return position;
    }

    private Position store(long device, Instant time) throws Exception {
        Position position = position(device, time);
        position.setId(storage.addObject(position, new Request(new Columns.Exclude("id"))));
        return position;
    }

    private void process(Position position) {
        check.onPosition(position, overtaken -> {
            if (!overtaken) {
                publish(position);
            }
        });
    }

    /** The rest of the work on a position that no reset has overtaken when it is checked. */
    private void publish(Position position) {
        processing.onPosition(position, filtered -> { });
    }

    private Position send(long device, Instant time) throws Exception {
        Position position = store(device, time);
        process(position);
        return position;
    }

    private void track(long device, int positions) throws Exception {
        for (int index = 0; index < positions; index++) {
            send(device, clock.instant().minusSeconds(100 - index));
        }
        event(device);
    }

    private long event(long device) throws Exception {
        Event event = new Event("test", device);
        event.setEventTime(Date.from(clock.instant()));
        return storage.addObject(event, new Request(new Columns.Exclude("id")));
    }

    private long tracker(String name) {
        return cast.devices.get(name);
    }

    private List<Long> positions(long device) throws Exception {
        return strings("SELECT id FROM tc_positions WHERE deviceid = ? ORDER BY id", device).stream()
                .map(Long::parseLong).toList();
    }

    private long last(long device) throws Exception {
        return number("SELECT positionid FROM tc_devices WHERE id = ?", device);
    }

    private long events(long device) throws Exception {
        return number("SELECT COUNT(*) FROM tc_events WHERE deviceid = ?", device);
    }

    private long resetEvents() throws Exception {
        return number("SELECT COUNT(*) FROM tc_game_session_logs WHERE gamesessionid = ? AND data LIKE ?",
                cast.session, "%\"gameReset\"%");
    }

    /** Whether the game holds a location of the tracker, the way a ping and the checks read it. */
    private boolean located(long device) throws Exception {
        return transactions.read(transaction -> GamePositions.latest(transaction, device)).isPresent();
    }

    private void run(String state) throws Exception {
        execute("DELETE FROM tc_game_session_state WHERE gamesessionid = ?", cast.session);
        if (GameExecutionService.RUNNING.equals(state)) {
            execute("INSERT INTO tc_game_session_state (gamesessionid, state, changedat, runningkey)"
                    + " VALUES (?, 'running', ?, 1)", cast.session, clock.instant());
        }
    }

    private GameResetService.Result repeat(String resetId, GameDeviceHistory.Limits limits) throws Exception {
        for (int calls = 0; calls < 200; calls++) {
            GameResetService.Result result = resets.reset(cast.session, resetId, operator, limits);
            if (result.remainingDevices() == 0) {
                return result;
            }
            assertNull(result.notifications());
        }
        throw new AssertionError("The reset never ends");
    }

    // The history -------------------------------------------------------------------------------------------

    @Test
    void theTracksOfTheOldGameGoStepByStepAndWhatArrivesMeanwhileStays() throws Exception {
        long anna = tracker("Anna");
        long ben = tracker("Ben");
        long copy = tracker("Anna>hunter");
        track(anna, 5);
        track(ben, 3);
        track(copy, 4);
        track(foreign, 2);
        execute("UPDATE tc_devices SET motionstreak = TRUE, motionstate = TRUE, motionpositionid = ?, motiontime = ?,"
                + " motiondistance = 700 WHERE id = ?", last(anna), T0, anna);
        setup.retire(cast.session, cast.members.get("Ben"));
        publisher.clear();
        String reset = id();

        // The first call deletes the records and takes the last location from everybody, but only two rows.
        var first = resets.reset(cast.session, reset, operator, SMALL);
        assertEquals(new GameResetService.Result(3, null), first);
        assertEquals(reset, notifications());
        var notice = publisher.deletedPositions.getFirst();
        assertEquals(Set.copyOf(cast.devices.values()), notice.devices());
        for (String name : EVERYBODY) {
            assertEquals(!name.equals("Ben"), notice.accounts().contains(cast.account(name)), name);
        }
        for (long device : cast.devices.values()) {
            assertEquals(-1, last(device));
            assertFalse(located(device));
        }
        assertEquals(1, number("SELECT COUNT(*) FROM tc_devices WHERE id = ? AND motionstreak = FALSE"
                + " AND motionstate = FALSE AND motionpositionid IS NULL AND motiontime IS NULL"
                + " AND motiondistance = 0", anna));
        assertEquals(12, positions(anna).size() + positions(ben).size() + positions(copy).size() + 2);
        assertTrue(last(foreign) > 0);

        // Anna sends between two calls, and the ping engine writes to her copy. Then the server restarts.
        long arrived = send(anna, T0.plusSeconds(1)).getId();
        long pinged = send(copy, T0.plusSeconds(1)).getId();
        long told = event(anna);
        resets = resets(publisher);
        int left = 3;
        int calls = 1;
        GameResetService.Result result = first;
        for (; result.remainingDevices() > 0; calls++) {
            result = resets.reset(cast.session, reset, operator, SMALL);
            assertTrue(result.remainingDevices() <= left);
            left = result.remainingDevices();
        }
        assertEquals(3 + 2 + 3, calls, "Five, three and four positions in slices of two, the last one with the events");
        assertEquals(reset, result.notifications().generation());

        assertEquals(List.of(arrived), positions(anna));
        assertEquals(arrived, last(anna));
        assertEquals(List.of(pinged), positions(copy));
        assertEquals(pinged, last(copy));
        assertEquals(List.of(), positions(ben));
        assertEquals(List.of(Long.toString(told)), strings("SELECT id FROM tc_events WHERE deviceid = ?", anna));
        assertEquals(0, events(ben) + events(copy));
        assertEquals(2, positions(foreign).size());
        assertEquals(1, events(foreign));

        long revision = revision(cast.session);
        assertEquals(result, resets.reset(cast.session, reset, operator));
        assertEquals(1, resetEvents());
        assertEquals(revision, revision(cast.session));
        assertEquals(List.of(arrived), positions(anna));
    }

    private String notifications() throws Exception {
        return text("SELECT generation FROM tc_game_notification_state WHERE gamesessionid = ?", cast.session);
    }

    @Test
    void repeatsGoOnWhateverTheSessionDoesAndDeleteNothingOfTheNewGame() throws Exception {
        long anna = tracker("Anna");
        track(anna, 7);
        String reset = id();
        assertEquals(1, resets.reset(cast.session, reset, operator, SMALL).remainingDevices());

        run(GameExecutionService.RUNNING);
        long played = send(anna, T0.plusSeconds(5)).getId();
        assertEquals(1, resets.reset(cast.session, reset, operator, SMALL).remainingDevices());
        assertStatus(409, () -> resets.reset(cast.session, id(), operator, SMALL));
        run(GameExecutionService.STOPPED);
        phases.close(cast.session, operator);
        assertEquals(1, resets.reset(cast.session, reset, operator, SMALL).remainingDevices());
        assertStatus(409, () -> resets.reset(cast.session, id(), operator, SMALL));
        assertEquals(List.of(played), positions(anna).subList(positions(anna).size() - 1, positions(anna).size()));
        repeat(reset, SMALL);
        assertEquals(List.of(played), positions(anna));

        // Much later the same call arrives once more, and nothing of the new game is touched.
        phases.open(cast.session, operator);
        run(GameExecutionService.RUNNING);
        long later = send(anna, T0.plusSeconds(9)).getId();
        assertEquals(0, resets.reset(cast.session, reset, operator).remainingDevices());
        assertEquals(List.of(played, later), positions(anna));
        assertEquals(later, last(anna));
        assertEquals(1, resetEvents());
        run(GameExecutionService.STOPPED);
    }

    @Test
    void aSecondResetTakesOverTheRestOfTheFirst() throws Exception {
        long anna = tracker("Anna");
        long carl = tracker("Carl");
        track(anna, 4);
        track(carl, 4);
        String first = id();
        String second = id();
        assertEquals(2, resets.reset(cast.session, first, operator, SMALL).remainingDevices());
        long between = send(anna, T0.plusSeconds(1)).getId();
        assertEquals(2, resets.reset(cast.session, second, operator, SMALL).remainingDevices());
        assertEquals(-1, last(anna));
        long after = send(anna, T0.plusSeconds(2)).getId();

        // The Tool that made the first reset repeats it: that must not become a third one.
        var result = repeat(first, SMALL);
        assertEquals(second, result.notifications().generation());
        assertFalse(positions(anna).contains(between));
        assertEquals(List.of(after), positions(anna));
        assertEquals(List.of(), positions(carl));
        assertEquals(0, events(anna) + events(carl));
        assertEquals(result, resets.reset(cast.session, second, operator));
        assertEquals(2, resetEvents());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_resets WHERE gamesessionid = ? AND finishedat IS NULL",
                cast.session));
    }

    /** The first reset deletes the newest positions of the server, so the second one finds a lower position ID. */
    @Test
    void aSecondResetTakesTheEventsSinceTheFirstToo() throws Exception {
        long anna = tracker("Anna");
        track(foreign, 1);
        track(anna, 2);
        assertEquals(1, resets.reset(cast.session, id(), operator, SMALL).remainingDevices());
        assertEquals(List.of(), positions(anna));
        assertEquals(1, events(anna));
        event(anna);
        event(anna);
        repeat(id(), SMALL);
        List<String> rows = strings("SELECT positionid FROM tc_game_resets WHERE gamesessionid = ? ORDER BY eventid",
                cast.session);
        assertTrue(Long.parseLong(rows.getFirst()) > Long.parseLong(rows.getLast()), rows.toString());
        assertEquals(0, events(anna));
        assertEquals(1, events(foreign));
    }

    @Test
    void aTrackerOfTwoSessionsIsLeftAlone() throws Exception {
        long shared = tracker("Ben");
        Cast other = cast();
        execute("UPDATE tc_game_session_members SET trackerid = ? WHERE id = ?", shared, other.members.get("Anna"));
        long shown = tracker("Carl>hunter");
        execute("UPDATE tc_game_session_members SET trackerid = ? WHERE id = ?", shown, other.members.get("Ben"));
        for (long device : List.of(shared, shown, tracker("Anna"), other.devices.get("Hugo"))) {
            track(device, 3);
        }
        repeat(id(), SMALL);
        assertEquals(List.of(), positions(tracker("Anna")));
        for (long device : List.of(shared, shown, other.devices.get("Hugo"))) {
            assertEquals(3, positions(device).size());
            assertEquals(positions(device).getLast(), last(device));
            assertEquals(1, events(device));
        }
        // Nor does it lose what arrives later for the game of the other session.
        long late = send(shared, T0.minusSeconds(1)).getId();
        assertEquals(late, positions(shared).getLast());
        assertEquals(late, last(shared));
    }

    @Test
    void aSessionWithoutTracksIsResetInOneCall() throws Exception {
        assertEquals(0, resets.reset(cast.session, id(), operator, SMALL).remainingDevices());
    }

    /** A phone's location that is stored before the reset becomes the last one only after it. */
    @Test
    void aLocationThatIsBeingProcessedDuringTheResetGoesToo() throws Exception {
        long anna = tracker("Anna");
        long hugo = tracker("Hugo");
        Object phone = new Object();
        cache.addDevice(hugo, phone);
        track(anna, 3);
        Position waiting = store(hugo, T0);
        resets = resets(server());
        String reset = id();
        assertEquals(2, resets.reset(cast.session, reset, operator, SMALL).remainingDevices());
        process(waiting);
        assertEquals(waiting.getId(), last(hugo));
        repeat(reset, SMALL);
        assertEquals(-1, last(hugo));
        assertNull(cache.getPosition(hugo));
        cache.removeDevice(hugo, phone);
    }

    /** What waited in the sorting buffer during the reset. */
    @Test
    void aLocationFromBeforeTheResetIsTakenBackWhenItIsStoredLater() throws Exception {
        long anna = tracker("Anna");
        Object phone = new Object();
        cache.addDevice(anna, phone);
        track(anna, 3);
        clock.set(T0.plusMillis(10_700));
        resets = resets(server());
        assertEquals(0, resets.reset(cast.session, id(), operator).remainingDevices());
        var listener = mock(ConnectionManager.UpdateListener.class);
        connections.addListener(cast.account("Anna"), listener);

        send(anna, T0.plusMillis(9_999));
        // An upload without coordinates had a last location when it arrived, and has none any more.
        Position heartbeat = position(anna, T0.plusSeconds(9));
        heartbeat.setOutdated(true);
        new OutdatedHandler(cache).onPosition(heartbeat, filtered -> { });
        assertEquals(OutdatedHandler.GPS_EPOCH, heartbeat.getFixTime().getTime());
        heartbeat.setId(storage.addObject(heartbeat, new Request(new Columns.Exclude("id"))));
        process(heartbeat);
        assertEquals(List.of(), positions(anna));
        assertEquals(-1, last(anna));
        assertNull(cache.getPosition(anna));
        verifyNoInteractions(listener);

        // The second of the reset belongs to the new game, as for the keys.
        Position first = send(anna, T0.plusSeconds(10));
        send(anna, T0.plusSeconds(9));
        assertEquals(List.of(first.getId()), positions(anna));
        assertEquals(first.getId(), last(anna));
        assertEquals(first, cache.getPosition(anna));
        verify(listener).onUpdatePosition(first);
        // Nobody else is asked for a reset.
        long old = send(foreign, T0.minusSeconds(500)).getId();
        assertEquals(old, last(foreign));
        connections.removeListener(cast.account("Anna"), listener);
        cache.removeDevice(anna, phone);
    }

    /** They are checked before the reset is committed, but it does not see them yet. */
    @Test
    void locationsThatAreStoredWhileTheResetRunsGoIfTheyAreFromBefore() throws Exception {
        clock.set(T0.plusMillis(10_700));
        List<Long> phones = List.of(tracker("Anna"), tracker("Hugo"), tracker("Carl"));
        long anna = phones.get(0);
        long hugo = phones.get(1);
        long carl = phones.get(2);
        for (long device : phones) {
            cache.addDevice(device, this);
        }
        track(anna, 3);
        Map<Long, Position> stored = new HashMap<>();
        GameServerPublisher server = server();
        GamePublisher slow = (GamePublisher) java.lang.reflect.Proxy.newProxyInstance(
                GamePublisher.class.getClassLoader(), new Class<?>[] {GamePublisher.class}, (proxy, method, args) -> {
                    if (method.getName().equals("positionsDeleted") && stored.isEmpty()) {
                        stored.put(anna, store(anna, T0.plusSeconds(9)));
                        stored.put(hugo, store(hugo, T0.plusSeconds(9)));
                        stored.put(carl, store(carl, T0.plusSeconds(10)));
                        stored.values().forEach(this::publish);
                        execute("UPDATE tc_devices SET motionstreak = TRUE WHERE id IN (?, ?)", hugo, carl);
                    }
                    return method.invoke(server, args);
                });
        resets = resets(slow);
        String reset = id();
        // Hugo and Carl had nothing when the reset began, so the end of the first call finds Hugo's location.
        assertEquals(1, resets.reset(cast.session, reset, operator).remainingDevices());
        assertEquals(List.of(), positions(anna));
        assertEquals(-1, last(anna));
        assertEquals(0, resets.reset(cast.session, reset, operator).remainingDevices());
        assertEquals(List.of(), positions(hugo));
        assertEquals(-1, last(hugo));
        assertEquals(List.of(stored.get(carl).getId()), positions(carl));
        assertEquals(stored.get(carl).getId(), last(carl));
        assertEquals(List.of(Long.toString(carl)), strings("SELECT id FROM tc_devices WHERE motionstreak = TRUE"
                + " AND id IN (?, ?)", hugo, carl));
        assertNull(cache.getPosition(anna));
        assertNull(cache.getPosition(hugo));
        assertEquals(stored.get(carl), cache.getPosition(carl));
        for (long device : phones) {
            cache.removeDevice(device, this);
        }
    }

    // Who holds the last location ---------------------------------------------------------------------------

    @Test
    void theCacheForgetsTheOldLocationAndKeepsANewerOne() throws Exception {
        long anna = tracker("Anna");
        long carl = tracker("Carl");
        Object phone = new Object();
        cache.addDevice(anna, phone);
        cache.addDevice(carl, phone);
        track(anna, 2);
        track(carl, 2);
        cache.removeDevice(anna, phone);
        cache.addDevice(anna, phone);
        assertTrue(cache.getObject(Device.class, anna).getPositionId() > 0);
        assertNotNull(cache.getPosition(anna));

        // Carl's phone sends after the reset is committed and before the cache hears of it.
        List<Position> newer = new ArrayList<>();
        GameServerPublisher server = server();
        var once = new AtomicBoolean();
        GamePublisher slow = (GamePublisher) java.lang.reflect.Proxy.newProxyInstance(
                GamePublisher.class.getClassLoader(), new Class<?>[] {GamePublisher.class}, (proxy, method, args) -> {
                    if (method.getName().equals("positionsDeleted") && !once.getAndSet(true)) {
                        newer.add(send(carl, T0.plusSeconds(1)));
                    }
                    return method.invoke(server, args);
                });
        assertEquals(0, resets(slow).reset(cast.session, id(), operator).remainingDevices());

        assertNull(cache.getPosition(anna));
        assertEquals(0, cache.getObject(Device.class, anna).getPositionId());
        assertEquals(newer.getFirst(), cache.getPosition(carl));
        assertEquals(newer.getFirst().getId(), last(carl));

        cache.removeDevice(anna, phone);
        cache.removeDevice(carl, phone);
    }

    /** What the connections of these accounts were told: method and resource, but never a device. */
    private Map<String, List<String>> told(Callable<?> call, Map<String, Long> accounts) throws Exception {
        Map<String, ConnectionManager.UpdateListener> listeners = new HashMap<>();
        for (var account : accounts.entrySet()) {
            var listener = mock(ConnectionManager.UpdateListener.class);
            listeners.put(account.getKey(), listener);
            connections.addListener(account.getValue(), listener);
        }
        call.call();
        Map<String, List<String>> result = new HashMap<>();
        for (var account : accounts.entrySet()) {
            var listener = listeners.get(account.getKey());
            connections.removeListener(account.getValue(), listener);
            result.put(account.getKey(), mockingDetails(listener).getInvocations().stream()
                    .map(invocation -> invocation.getMethod().getName() + List.of(invocation.getArguments()))
                    .filter(text -> !text.startsWith("onGameEvents")).toList());
        }
        return result;
    }

    @Test
    void nobodyLearnsFromTheNoticeWhatWasCleared() throws Exception {
        Cast other = openCast();
        long administrator = user();
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", administrator);
        Map<String, Long> accounts = new HashMap<>();
        for (String name : EVERYBODY) {
            accounts.put(name, cast.account(name));
        }
        accounts.put("Elsewhere", other.account("Anna"));
        accounts.put("Administrator", administrator);
        resets = resets(server());
        assertEquals(0, resets.reset(cast.session, id(), operator).remainingDevices());
        clock.advance(Duration.ofHours(1));

        // Only copies of Anna have positions: those that others see, and none that she sees.
        for (String role : List.of("player", "supporter", "hunter")) {
            track(tracker("Anna>" + role), 3);
        }
        track(tracker("Anna"), 3);
        Map<String, List<String>> full = told(() -> repeat(id(), SMALL), accounts);
        Map<String, List<String>> empty = told(() -> repeat(id(), SMALL), accounts);
        assertEquals(empty, full, "The notices do not depend on what was deleted");
        assertEquals(full.get("Ben"), full.get("Anna"));
        assertEquals(full.get("Hera"), full.get("Hugo"));
        for (String name : EVERYBODY) {
            assertEquals(1, Collections.frequency(full.get(name), "onUpdateDeviceAccess[]"), name);
            assertTrue(full.get(name).stream().allMatch(text -> text.equals("onUpdateDeviceAccess[]")
                    || text.startsWith("onUpdateGameAdmin[")), full.toString());
        }
        assertEquals(List.of(), full.get("Elsewhere"));
        assertEquals(1, Collections.frequency(full.get("Administrator"), "onUpdateDeviceAccess[]"));

        // Before a session opens, its people have nothing to load.
        cast = cast();
        track(tracker("Anna"), 3);
        for (String name : EVERYBODY) {
            accounts.put(name, cast.account(name));
        }
        Map<String, List<String>> prepared = told(() -> repeat(id(), SMALL), accounts);
        for (String name : EVERYBODY) {
            assertEquals(List.of(), prepared.get(name), name);
        }
        assertEquals(1, Collections.frequency(prepared.get("Administrator"), "onUpdateDeviceAccess[]"));
    }

    @Test
    void thePhonesAreLostUntilTheySendAgain() throws Exception {
        GameAppService app = new GameAppService(transactions, publisher, new Config());
        Map<String, Boolean> checks = new HashMap<>();
        GameApp.REQUIRED.forEach(check -> checks.put(check, true));
        app.ready(cast.account("Anna"), new GameApp.Phone("phone-1", "Phone", "android", "1", checks, 90));
        clock.advance(Duration.ofHours(1));
        send(tracker("Anna"), clock.instant());
        assertEquals(GameApp.READY, ready(app).state());
        repeat(id(), SMALL);
        assertEquals(GameApp.LOST, ready(app).state());
        assertNull(ready(app).lastFixAt());
        send(tracker("Anna"), clock.instant());
        assertEquals(GameApp.READY, ready(app).state());
    }

    private GameApp.Ready ready(GameAppService app) throws Exception {
        return app.list(cast.session).stream().filter(item -> item.memberId() == cast.members.get("Anna"))
                .findFirst().orElseThrow();
    }

    // At the same time --------------------------------------------------------------------------------------

    @Test
    void resetsAtTheSameTimeLoseNoUpload() throws Exception {
        List<Long> trackers = List.of(tracker("Anna"), foreign, tracker("Carl"), tracker("Hugo"));
        Cast other = openCast();
        List<Long> phones = new ArrayList<>(trackers);
        phones.add(other.devices.get("Anna"));
        for (long device : phones) {
            track(device, 40);
        }
        AtomicBoolean finished = new AtomicBoolean();
        Set<Long> stored = Collections.synchronizedSet(new TreeSet<>());
        try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
            // Phones of both sessions store in batches meanwhile, each of which is lost if it is the victim of a lock.
            // They catch up, so that an older location follows a newer one.
            Future<?> uploads = threads.submit(() -> {
                for (int second = 0; !finished.get(); second += 2) {
                    List<Position> batch = new ArrayList<>();
                    for (Instant time : List.of(T0.plusSeconds(second + 1), T0.plusSeconds(second))) {
                        phones.forEach(device -> batch.add(position(device, time)));
                    }
                    List<Long> ids = storage.addObjects(batch, new Request(new Columns.Exclude("id")));
                    stored.addAll(ids);
                    batch.getFirst().setId(ids.getFirst());
                    process(batch.getFirst());
                }
                return null;
            });
            List<Future<GameResetService.Result>> calls = new ArrayList<>();
            for (int caller = 0; caller < 2; caller++) {
                String reset = id();
                calls.add(threads.submit(() -> repeat(reset, new GameDeviceHistory.Limits(7, Duration.ofMillis(20)))));
            }
            Future<GameResetService.Result> elsewhere = threads.submit(() -> resets.reset(other.session, id(),
                    operator, new GameDeviceHistory.Limits(7, Duration.ofSeconds(20))));
            try {
                for (Future<GameResetService.Result> call : calls) {
                    assertNotNull(call.get().notifications());
                }
                assertEquals(0, elsewhere.get().remainingDevices());
            } finally {
                finished.set(true);
            }
            uploads.get();
        }
        assertEquals(2, resetEvents());
        long until = number("SELECT MAX(positionid) FROM tc_game_resets WHERE gamesessionid = ?", cast.session);
        for (long device : trackers) {
            if (device != foreign) {
                assertEquals(0, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ? AND id <= ?", device,
                        until));
            }
        }
        assertTrue(stored.stream().anyMatch(id -> id > until));
        // Every batch is complete after the last reset of both sessions, and always for the device of nobody.
        long both = Math.max(until, number("SELECT MAX(positionid) FROM tc_game_resets"));
        assertEquals(stored.stream().filter(id -> id > both).count(), number("SELECT COUNT(*) FROM tc_positions"
                + " WHERE id > ? AND deviceid IN (" + String.join(", ", phones.stream().map(String::valueOf)
                .toList()) + ")", both));
        assertEquals(40 + stored.size() / phones.size(), positions(foreign).size());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_resets WHERE finishedat IS NULL"));
    }

    @Test
    void theSameResetSentTwiceAtOnceIsOne() throws Exception {
        track(tracker("Anna"), 30);
        String reset = id();
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            Callable<GameResetService.Result> call = () -> repeat(reset, SMALL);
            for (Future<GameResetService.Result> answer : threads.invokeAll(List.of(call, call))) {
                assertEquals(reset, answer.get().notifications().generation());
            }
        }
        assertEquals(1, resetEvents());
        assertEquals(List.of(), positions(tracker("Anna")));
    }

}
