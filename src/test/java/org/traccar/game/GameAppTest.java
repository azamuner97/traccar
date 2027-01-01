package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.api.security.ServiceAccountUser;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.ObjectOperation;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** The own phone app: its configuration, the phone that sends for a member, the ready check and simulation keys. */
abstract class GameAppTest extends GameCastTestBase {

    private static final String URL = "https://positions.example.com";

    private final CacheManager cache = mock(CacheManager.class);
    private final ConnectionManager connections = mock(ConnectionManager.class);
    private GameAppService app;
    private GamePushPhones phones;
    private GameTrackerKeys keys;

    @Override
    protected void createServices() throws Exception {
        super.createServices();
        Config config = new Config();
        config.setString(Keys.GAME_POSITION_URL, URL);
        app = new GameAppService(transactions, publisher, config);
        keys = new GameTrackerKeys(source);
        phones = new GamePushPhones(transactions, cache, connections);
    }

    @BeforeEach
    void quiet() {
        publisher.clear();
        reset(cache, connections);
    }

    private static GameApp.Phone phone(String id, String... failed) {
        Map<String, Boolean> checks = new HashMap<>();
        GameApp.REQUIRED.forEach(check -> checks.put(check, true));
        GameApp.HINTS.forEach(check -> checks.put(check, true));
        for (String check : failed) {
            checks.put(check, false);
        }
        return new GameApp.Phone(id, "Phone of " + id, "android", "1.0", checks, null);
    }

    /** A report with these checks and nothing wrong otherwise. */
    private static GameApp.Phone phone(Map<String, Boolean> other, Integer batteryLevel) {
        Map<String, Boolean> checks = new HashMap<>();
        GameApp.REQUIRED.forEach(check -> checks.put(check, true));
        checks.putAll(other);
        return new GameApp.Phone("a", null, "ios", null, checks, batteryLevel);
    }

    private JsonNode refused(int status, org.junit.jupiter.api.function.Executable call) {
        var response = assertThrows(WebApplicationException.class, call).getResponse();
        assertEquals(status, response.getStatus());
        return response.getEntity() == null ? null : mapper.valueToTree(response.getEntity());
    }

    private GameApp.Ready ready(Cast cast, String name) throws Exception {
        return app.list(cast.session).stream().filter(item -> item.memberId() == cast.members.get(name)).findFirst()
                .orElseThrow();
    }

    /** The latest position of somebody's tracker, uploaded now. */
    private void position(Cast cast, String name, Instant fixTime) throws Exception {
        long device = cast.devices.get(name);
        Timestamp time = Timestamp.from(fixTime);
        long id = insert("INSERT INTO tc_positions (deviceid, servertime, devicetime, fixtime, valid, latitude,"
                + " longitude, altitude, speed, course) VALUES (?, ?, ?, ?, TRUE, 1, 1, 0, 0, 0)", device, time, time,
                time);
        execute("UPDATE tc_devices SET positionid = ?, lastupdate = ? WHERE id = ?", id,
                Timestamp.from(clock.instant()), device);
    }

    @Test
    void theConfigurationFollowsThePhaseAndSaysNothingOfAPreparedSession() throws Exception {
        Cast cast = cast();
        GameApp.Config stranger = app.config(user(), null);
        assertEquals(new GameApp.Config(stranger.revision(), "none", null, null, Map.of(), false, URL, false, false),
                stranger);
        assertEquals(stranger, app.config(cast.account("Anna"), null));

        phases.open(cast.session, operator);
        GameApp.Config anna = app.config(cast.account("Anna"), null);
        assertEquals("open", anna.phase());
        assertEquals(cast.session, anna.session().id());
        assertEquals(new GameApp.Member(cast.members.get("Anna"), "player", 1, "Anna"), anna.member());
        assertEquals(Set.of("player", "supporter", "hunter"), anna.groups().keySet());
        assertTrue(anna.sends());
        assertFalse(anna.phoneReady());
        assertEquals(anna, app.config(cast.account("Anna"), null));
        assertFalse(app.config(cast.account("Sam"), null).sends());

        app.ready(cast.account("Anna"), phone("a"));
        assertTrue(app.config(cast.account("Anna"), null).phoneReady());
        assertNotEquals(anna.revision(), app.config(cast.account("Anna"), null).revision());

        phases.close(cast.session, operator);
        GameApp.Config closed = app.config(cast.account("Anna"), null);
        assertEquals("closed", closed.phase());
        assertEquals(cast.session, closed.session().id());
        assertNull(closed.member());
        assertFalse(closed.sends() || closed.phoneReady());
    }

    @Test
    void anAppWithoutAnOpenSessionIsRefusedLikeTheGameStatus() throws Exception {
        Cast cast = cast();
        GameStatusService status = new GameStatusService(transactions);
        long anna = cast.account("Anna");
        for (String code : List.of("noGame", "closed")) {
            JsonNode expected = refused(403, () -> status.status(anna));
            assertEquals(code, expected.get("code").asText());
            assertEquals(expected, refused(403, () -> app.ready(anna, phone("a"))));
            assertEquals(expected, refused(403, () -> app.status(anna, phone("a"))));
            phases.open(cast.session, operator);
            phases.close(cast.session, operator);
        }
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_app_status WHERE gamesessionid = ?", cast.session));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_tracker_keys WHERE gamesessionid = ?", cast.session));
    }

    @Test
    void theNewestPhoneSendsAndEveryStartGivesANewKey() throws Exception {
        Cast cast = openCast();
        long anna = cast.account("Anna");
        GameApp.Key first = app.ready(anna, phone("a"));
        assertEquals(URL, first.positionUrl());
        assertEquals(List.of("game-ready"), publisher.operatorTopics);
        assertEquals(List.of(Set.of(anna)), publisher.accounts);
        assertEquals(List.of("game-status"), publisher.accountTopics);
        clock.advance(Duration.ofSeconds(10));
        GameApp.Key again = app.ready(anna, phone("a"));
        clock.advance(Duration.ofSeconds(10));
        GameApp.Key other = app.ready(anna, phone("b"));
        assertEquals(T0.plusSeconds(10), keys.find(first.key()).orElseThrow().validUntil());
        assertEquals(T0.plusSeconds(20), keys.find(again.key()).orElseThrow().validUntil());
        assertNull(keys.find(other.key()).orElseThrow().validUntil());
        assertEquals("Phone of b", ready(cast, "Anna").phoneName());

        // The replaced phone cannot report for the member any more.
        clock.advance(Duration.ofSeconds(40));
        publisher.clear();
        app.status(anna, phone("a", "push"));
        assertEquals("Phone of b", ready(cast, "Anna").phoneName());
        assertTrue(publisher.operatorTopics.isEmpty());
    }

    @Test
    void aReportCountsEvery30SecondsAndIsAnnouncedWhenSomethingChanged() throws Exception {
        Cast cast = openCast();
        long anna = cast.account("Anna");
        app.status(anna, phone("a", "push"));
        assertEquals("never", ready(cast, "Anna").state());
        assertEquals(List.of("push"), ready(cast, "Anna").missing());
        app.ready(anna, phone("a"));
        publisher.clear();
        clock.advance(Duration.ofMillis(29_999));
        app.status(anna, phone("a", "push"));
        assertEquals("ready", ready(cast, "Anna").state());
        assertTrue(publisher.operatorTopics.isEmpty());
        clock.advance(Duration.ofMillis(1));
        app.status(anna, phone("a", "push"));
        assertEquals("incomplete", ready(cast, "Anna").state());
        assertEquals(List.of("game-ready"), publisher.operatorTopics);
        assertTrue(publisher.accounts.isEmpty());
        clock.advance(Duration.ofSeconds(30));
        app.status(anna, phone("a", "push"));
        assertEquals(T0.plusSeconds(60), ready(cast, "Anna").lastContactAt());
        assertEquals(T0, ready(cast, "Anna").readyAt());
        assertEquals(1, publisher.operatorTopics.size());
        assertStatus(400, () -> app.status(anna, new GameApp.Phone("a", null, null, null, null, null)));
        assertStatus(400, () -> app.ready(anna, new GameApp.Phone(" ", null, null, null, Map.of(), null)));
    }

    @Test
    void theReadyListDerivesEveryState() throws Exception {
        Cast cast = openCast();
        setup.person(cast.session, cast.members.get("Ben"), null);
        setup.retire(cast.session, cast.members.get("Cleo"));
        app.ready(cast.account("Anna"), phone("a", "activity"));
        app.ready(cast.account("Hugo"), phone("h", "battery", "locationAlways"));
        app.ready(cast.account("Hera"), phone("e"));
        assertNull(app.ready(cast.account("Sam"), phone("s", "locationAlways", "push")).key());
        assertEquals(EVERYBODY.size() - 1, app.list(cast.session).size());
        assertEquals("placeholder", ready(cast, "Ben").state());
        assertEquals("never", ready(cast, "Carl").state());
        assertNull(ready(cast, "Carl").checks());

        // A minute is the default of "Turns red after"; until then a phone that was just made ready is not lost.
        clock.advance(Duration.ofSeconds(60));
        assertEquals("ready", ready(cast, "Hera").state());
        clock.advance(Duration.ofSeconds(1));
        position(cast, "Anna", T0.plusSeconds(1));
        position(cast, "Hugo", T0.plusSeconds(30));
        assertEquals("ready", ready(cast, "Anna").state());
        assertEquals(List.of(), ready(cast, "Anna").missing());
        assertEquals(false, ready(cast, "Anna").checks().get("activity"));
        assertEquals(T0.plusSeconds(1), ready(cast, "Anna").lastFixAt());
        assertEquals("incomplete", ready(cast, "Hugo").state());
        assertEquals(List.of("locationAlways", "battery"), ready(cast, "Hugo").missing());
        assertEquals("lost", ready(cast, "Hera").state());
        assertEquals("incomplete", ready(cast, "Sam").state());
        assertEquals(List.of("push"), ready(cast, "Sam").missing());

        clock.advance(Duration.ofSeconds(1));
        assertEquals("lost", ready(cast, "Anna").state());
        execute("UPDATE tc_game_session_settings SET settings ="
                + " '{\"monitoring_settings\": {\"location_stale_minutes\": 5}}' WHERE gamesessionid = ?",
                cast.session);
        assertEquals("ready", ready(cast, "Anna").state());

        // Nobody has to send in a closed session, and somebody else has another phone.
        clock.advance(Duration.ofHours(1));
        assertEquals("lost", ready(cast, "Hera").state());
        phases.close(cast.session, operator);
        assertEquals("ready", ready(cast, "Hera").state());
        setup.account(cast.session, cast.members.get("Hera"), user());
        assertEquals("never", ready(cast, "Hera").state());
        assertStatus(404, () -> app.list(-1));
    }

    @Test
    void hintsAndTheBatteryKeepNobodyFromBeingReady() throws Exception {
        Cast cast = openCast();
        long anna = cast.account("Anna");
        Map<String, Boolean> checks = new HashMap<>(Map.of("wifiOff", false, "dataSaverOff", false, "activity",
                false));
        checks.put("backgroundRefresh", null);
        checks.put("push", null);
        app.ready(anna, phone(checks, 49));
        app.ready(cast.account("Sam"), phone(Map.of("wifiOff", false, "powerSavingOff", false), 1));
        GameApp.Ready ready = ready(cast, "Anna");
        assertEquals("ready", ready.state());
        assertEquals(List.of("activity", "wifiOff", "dataSaverOff", "batteryLow"), ready.hints());
        assertEquals(49, ready.batteryLevel());
        assertNull(ready.checks().get("push"));
        assertEquals("ready", ready(cast, "Sam").state());
        assertEquals(List.of(), ready(cast, "Sam").hints());

        execute("INSERT INTO tc_game_session_state (gamesessionid, state, runningkey, changedat)"
                + " VALUES (?, 'running', 1, ?)", cast.session, T0);
        assertFalse(ready(cast, "Anna").hints().contains("batteryLow"));
        clock.advance(Duration.ofSeconds(30));
        app.status(anna, phone(Map.of("powerSavingOff", false, "backgroundRefresh", false), 24));
        assertEquals("incomplete", ready(cast, "Anna").state());
        assertEquals(List.of("backgroundRefresh", "powerSavingOff"), ready(cast, "Anna").missing());
        assertEquals(List.of("batteryLow"), ready(cast, "Anna").hints());
        clock.advance(Duration.ofSeconds(30));
        app.status(anna, phone(Map.of(), 25));
        assertEquals(List.of(), ready(cast, "Anna").hints());
        execute("DELETE FROM tc_game_session_state WHERE gamesessionid = ?", cast.session);
        assertEquals(List.of("batteryLow"), ready(cast, "Anna").hints());
        app.ready(anna, phone(Map.of(), 50));
        assertEquals(List.of(), ready(cast, "Anna").hints());

        for (int level : List.of(-1, 101)) {
            assertStatus(400, () -> app.ready(anna, new GameApp.Phone("a", null, null, null, Map.of(), level)));
        }
        assertStatus(400, () -> app.ready(anna, new GameApp.Phone("a", null, null, null, Map.of("x", true), null)));
    }

    @Test
    void aRequiredCheckThatIsLeftOutHasFailed() throws Exception {
        Cast cast = openCast();
        app.ready(cast.account("Anna"), new GameApp.Phone("a", null, null, null, Map.of("push", true), null));
        GameApp.Ready ready = ready(cast, "Anna");
        assertEquals("incomplete", ready.state());
        assertEquals(List.of("locationAlways", "locationPrecise", "notifications", "battery", "backgroundRefresh",
                "powerSavingOff"), ready.missing());
        assertEquals(List.of(), ready.hints());
        assertNull(ready.checks().get("wifiOff"));
    }

    @Test
    void aPhoneLearnsWhetherItIsTheOneThatIsReady() throws Exception {
        Cast cast = openCast();
        long anna = cast.account("Anna");
        long sam = cast.account("Sam");
        app.status(anna, phone("a"));
        app.status(sam, phone("s"));
        for (long account : List.of(anna, sam)) {
            assertFalse(app.config(account, "a").phoneReady() || app.config(account, "s").phoneReady());
            assertFalse(app.config(account, null).phoneReady());
            assertFalse(app.config(account, "a").otherDeviceReady() || app.config(account, "s").otherDeviceReady());
        }
        app.ready(anna, phone("a"));
        assertReady(anna, "a", true, false);
        app.ready(anna, phone("b"));
        assertReady(anna, "a", false, true);
        assertReady(anna, "b", true, false);
        assertReady(anna, null, true, false);
        app.ready(sam, phone("s"));
        assertReady(sam, "s", true, false);
        assertReady(sam, null, true, false);
        assertReady(sam, "other", false, true);

        clock.advance(Duration.ofMinutes(10));
        app.simulate(cast.session, List.of(cast.members.get("Anna")));
        assertReady(anna, "b", false, true);
        assertReady(anna, null, false, true);
    }

    @Test
    void aPhoneIsNoLongerReadyOnceThePersonSignsOutOnIt() throws Exception {
        Cast cast = openCast();
        long anna = cast.account("Anna");
        long sam = cast.account("Sam");
        GameApp.Key key = app.ready(anna, phone("a"));
        app.ready(sam, phone("s"));
        clock.advance(Duration.ofSeconds(5));
        publisher.clear();
        app.signedOut(anna, "b");
        app.signedOut(sam, "b");
        app.signedOut(user(), "a");
        assertStatus(400, () -> app.signedOut(anna, " "));
        assertReady(anna, "a", true, false);
        assertReady(sam, "s", true, false);
        assertTrue(publisher.operatorTopics.isEmpty());

        app.signedOut(anna, "a");
        app.signedOut(sam, "s");
        assertReady(anna, "b", false, false);
        assertReady(sam, "b", false, false);
        assertEquals("lost", ready(cast, "Anna").state());
        assertEquals("never", ready(cast, "Sam").state());
        assertEquals(clock.instant(), keys.find(key.key()).orElseThrow().validUntil());
        assertEquals(List.of("game-ready", "game-ready"), publisher.operatorTopics);
        assertEquals(List.of(Set.of(anna), Set.of(sam)), publisher.accounts);
        app.signedOut(anna, "a");
        assertEquals(2, publisher.accounts.size());

        clock.advance(Duration.ofMinutes(10));
        app.ready(anna, phone("a"));
        clock.advance(Duration.ofMinutes(10));
        String simulated = app.simulate(cast.session, List.of(cast.members.get("Anna"))).getFirst().key();
        app.signedOut(anna, "a");
        assertNull(keys.find(simulated).orElseThrow().validUntil());
    }

    private void assertReady(long account, String phoneId, boolean phoneReady, boolean otherDeviceReady)
            throws Exception {
        GameApp.Config config = app.config(account, phoneId);
        assertEquals(List.of(phoneReady, otherDeviceReady), List.of(config.phoneReady(), config.otherDeviceReady()));
    }

    @Test
    void theSimulationTakesOnlyMembersWhosePhoneIsQuiet() throws Exception {
        Cast cast = openCast();
        long anna = cast.members.get("Anna");
        long hugo = cast.members.get("Hugo");
        GameApp.Key phone = app.ready(cast.account("Anna"), phone("a"));
        JsonNode refusal = refused(409, () -> app.simulate(cast.session, List.of(hugo, anna)));
        assertEquals("phoneSending", refusal.get("code").asText());
        assertEquals("[{\"memberId\":" + anna + ",\"displayName\":\"Anna\"}]", refusal.get("members").toString());
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_tracker_keys WHERE gamesessionid = ?", cast.session));

        // A phone in a dead zone that sends old positions is sending, too.
        clock.advance(Duration.ofMinutes(9));
        position(cast, "Anna", T0);
        clock.advance(Duration.ofMillis(599_000));
        refused(409, () -> app.simulate(cast.session, List.of(anna)));
        clock.advance(Duration.ofSeconds(1));
        publisher.clear();
        List<GameApp.SimulationKey> simulated = app.simulate(cast.session, List.of(hugo, anna, anna));
        assertEquals(Set.of(anna, hugo), Set.copyOf(simulated.stream().map(GameApp.SimulationKey::memberId).toList()));
        assertEquals(2, simulated.size());
        assertEquals(List.of(Set.of(cast.account("Anna"))), publisher.accounts);
        assertEquals(List.of("game-ready"), publisher.operatorTopics);
        assertEquals(clock.instant(), keys.find(phone.key()).orElseThrow().validUntil());
        assertFalse(app.config(cast.account("Anna"), null).phoneReady());
        assertTrue(ready(cast, "Anna").simulated());
        assertEquals("lost", ready(cast, "Anna").state());

        // The uploads of the simulation itself do not count as the phone's.
        position(cast, "Anna", clock.instant());
        String key = app.simulate(cast.session, List.of(anna)).getFirst().key();
        clock.advance(Duration.ofSeconds(5));
        app.ready(cast.account("Anna"), phone("a"));
        assertEquals(clock.instant(), keys.find(key).orElseThrow().validUntil());
        assertFalse(ready(cast, "Anna").simulated());
        assertEquals("ready", ready(cast, "Anna").state());
    }

    @Test
    void theSimulationNeedsActiveMembersWithATrackerInAnOpenSession() throws Exception {
        Cast cast = openCast();
        long ben = cast.members.get("Ben");
        assertStatus(409, () -> app.simulate(cast.session, List.of(cast.members.get("Sam"))));
        assertStatus(404, () -> app.simulate(cast.session, List.of(-1L)));
        assertStatus(400, () -> app.simulate(cast.session, List.of()));
        setup.person(cast.session, ben, null);
        assertEquals(1, app.simulate(cast.session, List.of(ben)).size());
        setup.retire(cast.session, ben);
        assertStatus(409, () -> app.simulate(cast.session, List.of(ben)));
        phases.close(cast.session, operator);
        assertStatus(409, () -> app.simulate(cast.session, List.of(cast.members.get("Anna"))));
    }

    // Where the pushes go -----------------------------------------------------------------------------------

    private void attributes(long user, String json) throws Exception {
        execute("UPDATE tc_users SET attributes = ? WHERE id = ?", json, user);
    }

    private JsonNode attributes(long user) throws Exception {
        return mapper.readTree(text("SELECT attributes FROM tc_users WHERE id = ?", user));
    }

    private String tokens(long user) throws Exception {
        return attributes(user).path("notificationTokens").asText();
    }

    private List<String> languages(long user) throws Exception {
        return transactions.read(transaction -> transaction.list(
                "SELECT language FROM tc_game_push_languages WHERE userid = ? ORDER BY language",
                rows -> rows.getString(1), user));
    }

    private static GameApp.Push push(String token, String language) {
        return new GameApp.Push(token, language);
    }

    @Test
    void aPhoneIsRegisteredNextToTheOthersAndNothingElseOfTheUserChanges() throws Exception {
        // Without a game, as the page can, too.
        long user = user();
        phones.register(user, push("first:1_a-b", "de"));
        assertEquals(mapper.readTree("{\"notificationTokens\": \"first:1_a-b\"}"), attributes(user));
        verify(cache).invalidateObject(true, User.class, user, ObjectOperation.UPDATE);
        verify(connections).invalidateObject(true, User.class, user, ObjectOperation.UPDATE);

        String other = "\"speedUnit\": \"kmh\", \"deep\": {\"a\": [1, 2.5, null, true]}, \"big\": 12345678901234,"
                + " \"text\": \"Zürich, \\\"x\\\"\"";
        attributes(user, "{" + other + ", \"notificationTokens\": \"page,first:1_a-b\"}");
        String before = text("SELECT CONCAT(name, '|', email, '|', COALESCE(hashedpassword, '-'), '|', disabled)"
                + " FROM tc_users WHERE id = ?", user);
        phones.register(user, push("second", "en"));
        assertEquals(mapper.readTree("{" + other + ", \"notificationTokens\": \"page,first:1_a-b,second\"}"),
                attributes(user));
        assertEquals(before, text("SELECT CONCAT(name, '|', email, '|', COALESCE(hashedpassword, '-'), '|',"
                + " disabled) FROM tc_users WHERE id = ?", user));
        assertEquals(List.of("de", "en"), languages(user));
        long bystander = user();
        assertNull(text("SELECT attributes FROM tc_users WHERE id = ?", bystander));
    }

    @Test
    void aPhoneThatIsRegisteredAlreadyOnlyChangesItsLanguage() throws Exception {
        long user = user();
        attributes(user, "{\"notificationTokens\": \"one,two\"}");
        phones.register(user, push("one", "de"));
        phones.register(user, push("one", "de"));
        phones.register(user, push("one", "fr"));
        assertEquals("one,two", tokens(user));
        assertEquals(List.of("fr"), languages(user));
        verifyNoInteractions(cache, connections);

        // A phone that the account no longer has takes its language with it.
        attributes(user, "{\"notificationTokens\": null}");
        phones.register(user, push("three", "de"));
        assertEquals("three", tokens(user));
        assertEquals(List.of("de"), languages(user));
    }

    @Test
    void whatCannotBeAPhoneIsRefused() throws Exception {
        long user = user();
        for (GameApp.Push wrong : List.of(push(null, "de"), push("", "de"), push("one,two", "de"), push("o ne", "de"),
                push("one\n", "de"), push("zürich", "de"), push("x".repeat(1025), "de"), push("one", null),
                push("one", "d"), push("one", "de,en"))) {
            assertStatus(400, () -> phones.register(user, wrong));
        }
        assertStatus(403, () -> phones.register(ServiceAccountUser.ID, push("one", "de")));
        assertNull(text("SELECT attributes FROM tc_users WHERE id = ?", user));
        assertEquals(List.of(), languages(user));
        verifyNoInteractions(cache, connections);
    }

    @Test
    void anAccountWithoutRoomKeepsThePhonesItHas() throws Exception {
        long user = user();
        for (String token : List.of("a", "b", "c")) {
            phones.register(user, push(token.repeat(1024), "de"));
        }
        String before = text("SELECT attributes FROM tc_users WHERE id = ?", user);
        assertStatus(409, () -> phones.register(user, push("d".repeat(1024), "de")));
        assertEquals(before, text("SELECT attributes FROM tc_users WHERE id = ?", user));
        assertEquals(3, languages(user).size());
        // Up to the last character that the column holds.
        int room = 4000 - before.length() - 1;
        assertStatus(409, () -> phones.register(user, push("e".repeat(room + 1), "de")));
        phones.register(user, push("e".repeat(room), "de"));
        assertEquals(4000, text("SELECT attributes FROM tc_users WHERE id = ?", user).length());
        assertTrue(tokens(user).endsWith(",e" + "e".repeat(room - 1)));
    }

    @Test
    void onlyADeadPhoneIsTakenOut() throws Exception {
        long user = user();
        String other = "\"deep\": {\"a\": [1, 2.5, null]}, \"text\": \"Zürich\"";
        attributes(user, "{" + other + ", \"notificationTokens\": \"one,two three,four\"}");
        phones.remove(user, List.of("two", "four", "unknown"));
        assertEquals(mapper.readTree("{" + other + ", \"notificationTokens\": \"one,three\"}"), attributes(user));
        verify(cache).invalidateObject(true, User.class, user, ObjectOperation.UPDATE);
        verify(connections).invalidateObject(true, User.class, user, ObjectOperation.UPDATE);
        reset(cache, connections);
        phones.remove(user, List.of("two"));
        verifyNoInteractions(cache, connections);
        phones.remove(user, List.of("one", "three"));
        assertEquals(mapper.readTree("{" + other + "}"), attributes(user));
    }

    @Test
    void aPushGoesOnWhereADeadPhoneCannotBeTakenOut() throws Exception {
        long user = user();
        phones.remove(user, List.of("one"));
        assertNull(text("SELECT attributes FROM tc_users WHERE id = ?", user));
        attributes(user, "not readable");
        phones.remove(user, List.of("one"));
        assertEquals("not readable", text("SELECT attributes FROM tc_users WHERE id = ?", user));
        execute("DELETE FROM tc_users WHERE id = ?", user);
        phones.remove(user, List.of("one"));
        verifyNoInteractions(cache, connections);
    }

    /** Does {@code step} while {@code other} has changed the user and not committed yet. */
    private void during(GameTransactions.Work<?> other, Callable<?> step) throws Exception {
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = threads.submit(() -> transactions.write(transaction -> {
                other.run(transaction);
                changed.countDown();
                return finish.await(20, TimeUnit.SECONDS);
            }));
            assertTrue(changed.await(20, TimeUnit.SECONDS));
            Future<?> second = threads.submit(step);
            assertThrows(TimeoutException.class, () -> second.get(500, TimeUnit.MILLISECONDS));
            finish.countDown();
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        } finally {
            finish.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    void whoeverChangesTheUserAtTheSameTimeLosesNothing() throws Exception {
        long user = user();
        // Another phone of the account.
        during(transaction -> {
            phones.register(transaction, user, push("one", "en"));
            return null;
        }, () -> {
            phones.register(user, push("two", "de"));
            return null;
        });
        assertEquals("one,two", tokens(user));
        assertEquals(List.of("de", "en"), languages(user));
        // A page that writes the whole user.
        during(transaction -> transaction.update("UPDATE tc_users SET attributes = ? WHERE id = ?",
                "{\"map\": \"osm\", \"notificationTokens\": \"one,two,page\"}", user), () -> {
            phones.register(user, push("three", "de"));
            return null;
        });
        assertEquals("osm", attributes(user).get("map").asText());
        assertEquals("one,two,page,three", tokens(user));
        // A phone gets another token while a push fails on its old one.
        during(transaction -> {
            phones.register(transaction, user, push("four", "de"));
            return null;
        }, () -> {
            phones.remove(user, List.of("one"));
            return null;
        });
        assertEquals("two,page,three,four", tokens(user));
    }

}
