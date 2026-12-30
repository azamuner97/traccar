package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.traccar.api.BaseObjectResource;
import org.traccar.api.BaseResource;
import org.traccar.api.resource.GeofenceResource;
import org.traccar.api.security.PermissionsService;
import org.traccar.api.security.ServiceAccountUser;
import org.traccar.broadcast.BroadcastService;
import org.traccar.config.Config;
import org.traccar.helper.LogAction;
import org.traccar.model.Device;
import org.traccar.model.Geofence;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.DatabaseStorage;
import org.traccar.storage.Storage;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Playing fields: what each change of a field, by its time or by hand, does to its state, to the geofence, to the
 * links of the members' accounts and trackers, to the messages they get and to the log. Runs on H2
 * ({@link GamePlayingFieldsH2Test}) and MySQL ({@link GamePlayingFieldsMySqlTest}).
 */
public abstract class GamePlayingFieldsTest extends GameTestBase {

    private static final long EPOCH = 41;
    private static final String ALEX = "Alex";
    private static final List<String> NONE = List.of();
    private static final List<String> PLAYERS = List.of("player");
    private static final List<String> SUPPORTERS = List.of("supporter");
    private static final List<String> HUNTERS = List.of("hunter");
    private static final List<String> HUNTED = List.of("player", "supporter");

    private static final String REMOVED = "Your playing field was removed. You have none at the moment.";
    private static final String MOVED = "Your playing field has changed. See the map, and go there if you are outside"
            + " it.";

    private GamePlayingFieldService service;
    private GameNotificationService notifications;
    private GameStatusService statuses;
    private GameExecutionService execution;
    private GameSessionService publishedSessions;
    private int admin;
    private final Map<Long, Integer> read = new HashMap<>();

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlayingFieldLinks(publisher));
    }

    @Override
    protected void createServices() throws Exception {
        service = new GamePlayingFieldService(transactions, publisher);
        notifications = new GameNotificationService(transactions, publisher);
        statuses = new GameStatusService(transactions);
        execution = new GameExecutionService(transactions,
                new GameControllerService(transactions, 30, 5, null, publisher), publisher);
        publishedSessions = new GameSessionService(transactions, mapper, publisher);
        admin = user();
    }

    @AfterEach
    void reset() throws Exception {
        scheduler.shutdown();
        execute("UPDATE tc_game_session_state SET state = 'stopped', runningkey = NULL WHERE runningkey = 1");
        execute("DELETE FROM tc_game_playing_fields");
        execute("DELETE FROM tc_geofences");
        clock.set(T0);
        publisher.clear();
        read.clear();
    }

    // Fixture -----------------------------------------------------------------------------------------------

    private enum Running { YES, STOPPED, NEVER_STARTED }

    private record Game(long session, GameMember anna, GameMember ben, GameMember carl, GameMember hugo,
                        GameMember sam) {
        List<GameMember> members() {
            return List.of(anna, ben, carl, hugo, sam);
        }
    }

    /**
     * Anna and Ben (players, "Anarchist:in"), Carl (supporter, "Unterstützer:in"), Hugo (hunter, "Tschugger") and
     * the spectator Sam, in Zurich, where it is 14:00 now.
     */
    private Game game(Running running) throws Exception {
        long session = opened(sessions.create("session-" + UUID.randomUUID(), 5, 1,
                json("{\"local_tz\": \"Europe/Zurich\", \"game_settings\": {}}")).id());
        for (var group : Map.of("player", "Anarchist:in", "supporter", "Unterstützer:in", "hunter", "Tschugger")
                .entrySet()) {
            resources.addGroup(session, insert("INSERT INTO tc_groups (name) VALUES (?)", group.getValue()),
                    group.getKey(), null);
        }
        if (running != Running.NEVER_STARTED) {
            long epoch = controller(session);
            execution.change(session, GameExecutionService.RUNNING, admin, epoch);
            if (running == Running.STOPPED) {
                execution.change(session, GameExecutionService.STOPPED, admin, epoch);
            }
        }
        clock.set(T0.plus(Duration.ofHours(1)));
        Game game = new Game(session, member(session, "player", "Anna"), member(session, "player", "Ben"),
                member(session, "supporter", "Carl"), member(session, "hunter", "Hugo"),
                member(session, "spectator", "Sam"));
        startServer();
        publisher.clear();
        return game;
    }

    private Game game() throws Exception {
        return game(Running.YES);
    }

    private long controller(long session) throws Exception {
        execute("DELETE FROM tc_game_controller WHERE id = 1");
        execute("INSERT INTO tc_game_controller (id, epoch, state, userid, acquiredat, renewedat, expiresat)"
                + " VALUES (1, ?, 'active', ?, ?, ?, ?)", EPOCH, admin, T0, T0, T0.plus(Duration.ofDays(30)));
        return EPOCH;
    }

    private GameMember member(long session, String role, String name) throws Exception {
        GameMember member = members.bindAccount(session, plan(session, role, name).id(), user());
        return GameMember.SPECTATOR.equals(role) ? member : members.bindTracker(session, member.id(), device());
    }

    /** Starts the game execution as the server does; a second call is a restart of the server. */
    private void startServer() {
        scheduler.shutdown();
        execution().schedule(null);
    }

    /** Time in which nothing is due before its last seconds; only those are checked second by second. */
    private void minutes(long minutes) {
        scheduler.shutdown();
        clock.advance(Duration.ofMinutes(minutes).minusSeconds(3));
        startServer();
        seconds(3);
    }

    private void seconds(long seconds) {
        scheduler.advance(Duration.ofSeconds(seconds));
    }

    /** Time that passes while the server is down; it starts again at the end and checks a second later. */
    private void down(long minutes) {
        scheduler.shutdown();
        clock.advance(Duration.ofMinutes(minutes));
        startServer();
        seconds(1);
    }

    private Instant in(long minutes) {
        return clock.instant().plus(Duration.ofMinutes(minutes));
    }

    private static String time(Instant value) {
        return value == null ? null : value.toString();
    }

    /** A drawn geofence that the drawing administrator can see, as after a drawing in the web app. */
    private long drawn(String name, double latitude) throws SQLException {
        long id = polygon(name, latitude);
        execute("INSERT INTO tc_user_geofence (userid, geofenceid) VALUES (?, ?)", admin, id);
        return id;
    }

    /** Takes a new geofence into the session of the game. */
    private long field(Game game, String name, List<String> applies, List<String> sees, Instant showAt,
                       Instant activeAt) throws Exception {
        long id = drawn(name, 47);
        put(game, id, applies, sees, showAt, activeAt);
        return id;
    }

    /** A field that is shown or active already, with nothing left to read about it. */
    private long field(Game game, String name, List<String> applies, List<String> sees, String state)
            throws Exception {
        long id = field(game, name, applies, sees, null, null);
        change(game, id, state);
        told(game);
        publisher.clear();
        return id;
    }

    private long revision(Game game, long geofence) throws Exception {
        return service.get(game.session()).fields().stream().filter(field -> field.geofenceId() == geofence)
                .map(GamePlayingField::revision).findFirst().orElse(0L);
    }

    private void put(Game game, long geofence, List<String> applies, List<String> sees, Instant showAt,
                     Instant activeAt) throws Exception {
        put(game, geofence, applies, sees, showAt, activeAt, null, null);
    }

    private void put(Game game, long geofence, List<String> applies, List<String> sees, Instant showAt,
                     Instant activeAt, String name, String area) throws Exception {
        service.update(game.session(), geofence, new GamePlayingFieldService.Input(revision(game, geofence), applies,
                sees, time(showAt), time(activeAt), name, area, null), ALEX);
    }

    private void change(Game game, long geofence, String state) throws Exception {
        service.changeState(game.session(), geofence, new GamePlayingFieldService.StateInput(
                revision(game, geofence), state), ALEX);
    }

    private GamePlayingField stored(Game game, long geofence) throws Exception {
        return service.get(game.session()).fields().stream().filter(field -> field.geofenceId() == geofence)
                .findFirst().orElseThrow();
    }

    // What a change leaves ----------------------------------------------------------------------------------

    /** The state, and that the geofence tells the map the same. */
    private void assertState(Game game, long geofence, String state, Instant shownAt, Instant activatedAt)
            throws Exception {
        GamePlayingField field = stored(game, geofence);
        assertEquals(state, field.state());
        assertEquals(shownAt, field.shownAt());
        assertEquals(activatedAt, field.activatedAt());
        assertEquals(activatedAt == null, field.appliesSince() == null);
        Map<String, Object> expected = new HashMap<>();
        if (state.equals("hidden")) {
            expected.put("hide", true);
        } else {
            expected.put("traccarToolFieldState", state);
            if (field.activeAt() != null) {
                expected.put("traccarToolFieldFrom", field.activeAt().toString());
            }
            if (!field.applies().isEmpty()) {
                expected.put("traccarToolFieldRoles", String.join(",", field.applies()));
            }
        }
        assertEquals(mapper.valueToTree(expected), attributes(geofence));
    }

    private JsonNode attributes(long geofence) throws Exception {
        return json(text("SELECT attributes FROM tc_geofences WHERE id = ?", geofence));
    }

    /** The members with an account that sees the geofence; the drawing administrator must always see it. */
    private String viewers(Game game, long geofence) throws Exception {
        List<String> ids = strings("SELECT userid FROM tc_user_geofence WHERE geofenceid = ?", geofence);
        assertTrue(ids.contains(Integer.toString(admin)));
        String names = names(game, ids, true);
        assertEquals(ids.size() - 1, names.isEmpty() ? 0 : names.split(" ").length);
        return names;
    }

    /** The members whose tracker the server checks against the geofence. */
    private String inside(Game game, long geofence) throws Exception {
        List<String> ids = strings("SELECT deviceid FROM tc_device_geofence WHERE geofenceid = ?", geofence);
        String names = names(game, ids, false);
        assertEquals(ids.size(), names.isEmpty() ? 0 : names.split(" ").length);
        return names;
    }

    private String names(Game game, List<String> ids, boolean accounts) throws Exception {
        return members.list(game.session()).stream()
                .filter(member -> ids.contains(String.valueOf(accounts ? member.userId() : member.trackerId())))
                .map(GameMember::displayName).sorted().collect(Collectors.joining(" "));
    }

    private void assertLinks(Game game, long geofence, String viewers, String inside) throws Exception {
        assertEquals(viewers, viewers(game, geofence));
        assertEquals(inside, inside(game, geofence));
    }

    private List<GameNotificationService.Entry> alerts(Game game, GameMember member) throws Exception {
        String generation = notifications.initialize(game.session()).generation();
        return notifications.list(game.session(), generation, null, 100, member).items();
    }

    private static String plain(String message) {
        return message.replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d] ", "");
    }

    /** What each member was told since the last call, without those who heard nothing; each alert has its push. */
    private Map<String, List<String>> told(Game game, boolean german) throws Exception {
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (GameMember member : members.list(game.session())) {
            List<GameNotificationService.Entry> alerts = alerts(game, member);
            assertEquals(alerts.size(), number("SELECT COUNT(*) FROM tc_game_push_outbox WHERE recipientmemberid = ?",
                    member.id()));
            List<String> news = new ArrayList<>();
            for (var alert : alerts.subList(read.getOrDefault(member.id(), 0), alerts.size())) {
                assertEquals("playingFieldChanged", alert.type());
                assertEquals("user", alert.audience());
                news.add(plain(german ? alert.messageDe() : alert.message()));
            }
            read.put(member.id(), alerts.size());
            if (!news.isEmpty()) {
                result.put(member.displayName(), news);
            }
        }
        return result;
    }

    private Map<String, List<String>> told(Game game) throws Exception {
        return told(game, false);
    }

    private static Map<String, List<String>> each(String names, String text) {
        return Stream.of(names.split(" ")).collect(Collectors.toMap(name -> name, name -> List.of(text)));
    }

    @SafeVarargs
    private static Map<String, List<String>> all(Map<String, List<String>>... parts) {
        Map<String, List<String>> result = new HashMap<>();
        for (var part : parts) {
            result.putAll(part);
        }
        return result;
    }

    /** The log events of fields since the last call. */
    private List<JsonNode> events() {
        List<JsonNode> result = publisher.events.stream().filter(event -> event.category().equals(GameEvent.FIELD))
                .map(GameEvent::data).toList();
        publisher.events.clear();
        return result;
    }

    private JsonNode event() {
        List<JsonNode> events = events();
        assertEquals(1, events.size(), events.toString());
        return events.getFirst();
    }

    private static List<String> texts(JsonNode array) {
        List<String> result = new ArrayList<>();
        array.forEach(item -> result.add(item.asText()));
        return result;
    }

    private static void assertEvent(JsonNode event, String type, long geofence, List<String> applies,
                                    Instant shownAt, Instant activatedAt) {
        assertEquals(type, event.path("type").asText());
        assertEquals(geofence, event.path("geofenceId").asLong());
        assertEquals(applies, texts(event.path("applies")));
        assertEquals(shownAt == null ? "" : shownAt.toString(), event.path("shownAt").asText(""));
        assertEquals(activatedAt == null ? "" : activatedAt.toString(), event.path("activatedAt").asText(""));
    }

    private GameStatus.NextField next(GameMember member) throws Exception {
        return switch (statuses.status(member.userId()).status()) {
            case GameStatus.PlayerView view -> view.nextField();
            case GameStatus.HunterView view -> view.nextField();
            case GameStatus.SpectatorView view -> null;
        };
    }

    // By time -----------------------------------------------------------------------------------------------

    @Test
    void aFieldIsShownAnnouncedAndActivatedAtItsTimes() throws Exception {
        Game game = game();
        Instant shown = in(10);
        Instant active = in(60);
        long zone = field(game, "Zone 2", HUNTED, HUNTERS, shown, active);
        assertState(game, zone, "hidden", null, null);
        assertLinks(game, zone, "", "");
        assertNull(next(game.anna()));
        JsonNode planned = event();
        assertEvent(planned, "edited", zone, HUNTED, null, null);
        assertEquals(List.of("groups", "times"), texts(planned.path("changes")));
        assertEquals(ALEX, planned.path("actor").asText());
        seconds(599);
        assertState(game, zone, "hidden", null, null);
        assertEquals(Map.of(), told(game));
        publisher.clear();

        seconds(1);
        assertState(game, zone, "shown", shown, null);
        assertNull(stored(game, zone).showAt());
        assertLinks(game, zone, "Anna Ben Carl Hugo Sam", "");
        assertEquals(all(each("Anna Ben Carl", "New playing field “Zone 2” from 15:00. It is dashed on the map."),
                each("Hugo", "New playing field “Zone 2” for Anarchist:in and Unterstützer:in from 15:00."
                        + " It does not apply to you.")), told(game));
        JsonNode event = event();
        assertEvent(event, "shown", zone, HUNTED, shown, null);
        assertEquals(HUNTERS, texts(event.path("sees")));
        assertEquals(active.toString(), event.path("activeAt").asText());
        assertTrue(event.path("planned").asBoolean());
        assertTrue(event.path("actor").isMissingNode());
        assertEquals(List.of(game.anna().id(), game.ben().id(), game.carl().id()),
                mapper.convertValue(event.path("memberIds"), mapper.getTypeFactory().constructCollectionType(
                        List.class, Long.class)));
        assertEquals(List.of(GamePublisher.PLAYING_FIELDS), publisher.operatorTopics);
        assertEquals(new GameStatus.NextField("Zone 2", active.toString()), next(game.anna()));
        assertEquals(next(game.anna()), next(game.carl()));
        assertNull(next(game.hugo()));
        assertEquals(Set.of(game.anna().id(), game.ben().id(), game.carl().id()),
                publisher.topic(GamePublisher.STATUS).getFirst().members());

        long revision = revision(game, zone);
        minutes(35);
        assertEquals(each("Anna Ben Carl", "The playing field “Zone 2” applies in 15 minutes, from 15:00."
                + " Go there in time."), told(game));
        assertEquals(revision, revision(game, zone));
        assertEquals(List.of(), events());
        assertLinks(game, zone, "Anna Ben Carl Hugo Sam", "");

        minutes(15);
        assertState(game, zone, "active", shown, active);
        assertLinks(game, zone, "Anna Ben Carl Hugo Sam", "Anna Ben Carl");
        assertEquals(each("Anna Ben Carl", "The playing field “Zone 2” applies now. Go there if you are outside it."),
                told(game));
        event = event();
        assertEvent(event, "active", zone, HUNTED, shown, active);
        assertTrue(event.path("planned").asBoolean());
        assertNull(next(game.anna()));

        publisher.clear();
        minutes(30);
        assertEquals(Map.of(), told(game));
        assertEquals(List.of(), publisher.operatorTopics);
    }

    @Test
    void theGermanTextsNameTheGroupsAndTheTimes() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", HUNTED, HUNTERS, null, in(60));
        change(game, zone, "shown");
        assertEquals(all(each("Anna Ben Carl", "Neues Spielfeld «Zone 2» ab 15:00. Auf der Karte ist es"
                        + " gestrichelt."), each("Hugo", "Neues Spielfeld «Zone 2» für die Anarchist:in und"
                        + " Unterstützer:in ab 15:00. Für dich gilt es nicht.")), told(game, true));
        put(game, zone, HUNTED, HUNTERS, null, Instant.parse("2026-01-16T17:00:00Z"));
        assertEquals(each("Anna Ben Carl Hugo", "Das angekündigte Spielfeld «Zone 2» hat sich geändert. Es gilt ab"
                + " 16.1., 18:00."), told(game, true));
        put(game, zone, HUNTED, HUNTERS, null, Instant.parse("2026-01-16T16:00:00Z"));
        assertEquals(each("Anna Ben Carl Hugo", "The announced playing field “Zone 2” has changed. It applies from"
                + " 16 Jan, 17:00."), told(game));
        put(game, zone, HUNTED, HUNTERS, null, in(30));
        told(game);
        minutes(15);
        assertEquals(each("Anna Ben Carl", "Das Spielfeld «Zone 2» gilt in 15 Minuten, ab 14:30. Geh rechtzeitig"
                + " hin."), told(game, true));
        change(game, zone, "active");
        assertEquals(each("Anna Ben Carl", "Das Spielfeld «Zone 2» gilt jetzt. Geh hin, wenn du ausserhalb bist."),
                told(game, true));
        put(game, zone, HUNTED, HUNTERS, null, null, null, square(48));
        assertEquals(each("Anna Ben Carl", "Dein Spielfeld hat sich geändert. Schau auf die Karte und geh hin, wenn"
                + " du ausserhalb bist."), told(game, true));
        change(game, zone, "hidden");
        assertEquals(each("Anna Ben Carl", "Dein Spielfeld wurde entfernt. Im Moment hast du keines."),
                told(game, true));
        change(game, zone, "shown");
        assertEquals(all(each("Anna Ben Carl", "Neues Spielfeld «Zone 2» auf der Karte. Es gilt noch nicht."),
                each("Hugo", "Neues Spielfeld «Zone 2» für die Anarchist:in und Unterstützer:in. Für dich gilt es"
                        + " nicht.")), told(game, true));
        change(game, zone, "hidden");
        assertEquals(each("Anna Ben Carl Hugo", "Das angekündigte Spielfeld «Zone 2» wurde zurückgezogen."),
                told(game, true));
    }

    @Test
    void aStoppedGameChangesItsFieldsAndTellsNobody() throws Exception {
        for (Running running : List.of(Running.STOPPED, Running.NEVER_STARTED)) {
            Game game = game(running);
            Instant shown = in(10);
            Instant active = in(60);
            long zone = field(game, "Zone " + running, PLAYERS, HUNTERS, shown, active);
            long manual = field(game, "By hand " + running, SUPPORTERS, NONE, null, null);
            minutes(10);
            assertState(game, zone, "shown", shown, null);
            assertLinks(game, zone, "Anna Ben Hugo Sam", "");
            minutes(50);
            assertState(game, zone, "active", shown, active);
            assertLinks(game, zone, "Anna Ben Hugo Sam", "Anna Ben");
            change(game, manual, "active");
            assertLinks(game, manual, "Carl Sam", "Carl");
            change(game, manual, "hidden");
            assertLinks(game, manual, "", "");
            assertEquals(Map.of(), told(game));
            assertEquals(running == Running.STOPPED
                            ? List.of("edited", "edited", "shown", "active", "active", "hidden") : List.of(),
                    events().stream().map(event -> event.path("type").asText()).toList());
        }
    }

    @Test
    void nothingIsReplayedAfterAnOutage() throws Exception {
        Game game = game();
        Instant start = in(60);
        long shown = field(game, "Shown", PLAYERS, NONE, in(10), in(600));
        long both = field(game, "Both", HUNTERS, NONE, in(10), start);
        events();
        down(120);

        Instant now = clock.instant();
        assertState(game, shown, "shown", now, null);
        assertState(game, both, "active", now, now);
        assertEquals(all(each("Anna Ben", "New playing field “Shown” from 16 Jan, 00:00. It is dashed on the map."),
                each("Hugo", "The playing field “Both” applies now. Go there if you are outside it.")), told(game));
        assertEquals(Set.of("shown", "active"), events().stream().map(event -> event.path("type").asText())
                .collect(Collectors.toSet()));
    }

    /** Both activations of a group passed: only the later one happens, and the field from before ends once. */
    @Test
    void ofTwoActivationsInAnOutageTheLaterOneStays() throws Exception {
        Game game = game();
        long old = field(game, "Old", PLAYERS, NONE, "active");
        Instant since = stored(game, old).activatedAt();
        long first = field(game, "First", PLAYERS, NONE, null, in(10));
        long second = field(game, "Second", PLAYERS, NONE, null, in(20));
        events();
        down(60);

        assertState(game, old, "hidden", null, null);
        assertState(game, first, "hidden", null, null);
        assertState(game, second, "active", clock.instant(), clock.instant());
        assertNull(stored(game, first).activeAt());
        assertLinks(game, first, "", "");
        assertLinks(game, second, "Anna Ben Sam", "Anna Ben");
        assertEquals(each("Anna Ben", "The playing field “Second” applies now. Go there if you are outside it."),
                told(game));
        List<JsonNode> events = events();
        JsonNode active = events.stream().filter(event -> event.path("type").asText().equals("active")).findFirst()
                .orElseThrow();
        assertEvent(active, "active", second, PLAYERS, clock.instant(), clock.instant());
        assertEquals(1, active.path("replaced").size());
        assertEquals(old, active.path("replaced").get(0).path("geofenceId").asLong());
        assertEquals(since.toString(), active.path("replaced").get(0).path("activatedAt").asText());
        assertEquals(1, events.stream().filter(event -> event.path("type").asText().equals("active")).count());
    }

    // By hand -----------------------------------------------------------------------------------------------

    @Test
    void aGroupThatALaterFieldTookInAnOutageHearsOfThatFieldOnly() throws Exception {
        Game game = game();
        long first = field(game, "First", List.of("player", "hunter"), NONE, null, in(10));
        change(game, first, GamePlayingField.SHOWN);
        field(game, "Second", PLAYERS, NONE, null, in(20));
        told(game);

        down(60);
        assertEquals(all(each("Anna Ben", "The playing field “Second” applies now. Go there if you are"
                        + " outside it."),
                each("Hugo", "The playing field “First” applies now. Go there if you are outside it.")), told(game));
    }

    @Test
    void anOperatorShowsActivatesAndHidesAField() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, NONE, in(100), in(200));
        events();
        Instant shown = clock.instant();
        change(game, zone, "shown");
        assertState(game, zone, "shown", shown, null);
        assertNull(stored(game, zone).showAt());
        assertEquals(in(200), stored(game, zone).activeAt());
        assertLinks(game, zone, "Anna Ben Sam", "");
        assertEquals(Set.of("Anna", "Ben"), told(game).keySet());
        JsonNode event = event();
        assertEvent(event, "shown", zone, PLAYERS, shown, null);
        assertEquals(ALEX, event.path("actor").asText());
        assertTrue(event.path("planned").isMissingNode());

        minutes(5);
        Instant active = clock.instant();
        change(game, zone, "active");
        assertState(game, zone, "active", shown, active);
        assertNull(stored(game, zone).activeAt());
        assertLinks(game, zone, "Anna Ben Sam", "Anna Ben");
        assertEquals(Set.of("Anna", "Ben"), told(game).keySet());
        assertEvent(event(), "active", zone, PLAYERS, shown, active);

        minutes(5);
        change(game, zone, "hidden");
        assertState(game, zone, "hidden", null, null);
        assertEquals(PLAYERS, stored(game, zone).applies());
        assertLinks(game, zone, "", "");
        assertEquals(each("Anna Ben", REMOVED), told(game));
        // The event names the use that ended, so a reader can close its bar.
        assertEvent(event(), "hidden", zone, PLAYERS, shown, active);

        // Without having been shown before.
        change(game, zone, "active");
        assertState(game, zone, "active", clock.instant(), clock.instant());
        assertEquals(Set.of("Anna", "Ben"), told(game).keySet());
    }

    @Test
    void theStateItHasChangesNothingButHidingClearsTheTimes() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, NONE, in(100), in(200));
        change(game, zone, "hidden");
        assertFalse(stored(game, zone).timed());
        minutes(300);
        assertState(game, zone, "hidden", null, null);
        assertEquals(Map.of(), told(game));

        for (String state : List.of("hidden", "shown", "active")) {
            change(game, zone, state);
            GamePlayingField before = stored(game, zone);
            long session = revision(game.session());
            told(game);
            publisher.clear();
            minutes(1);
            change(game, zone, state);
            assertEquals(before, stored(game, zone));
            assertEquals(session, revision(game.session()));
            assertEquals(Map.of(), told(game));
            assertEquals(List.of(), publisher.operatorTopics);
            assertEquals(List.of(), publisher.geofences);
        }
    }

    @Test
    void membersHearWhatTheirAnnouncementAndTheirFieldBecome() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, HUNTERS, null, in(60));
        change(game, zone, "shown");
        told(game);
        events();

        put(game, zone, PLAYERS, HUNTERS, null, in(120));
        assertEquals(each("Anna Ben Hugo", "The announced playing field “Zone 2” has changed. It applies from"
                + " 16:00."), told(game));
        JsonNode event = event();
        assertEvent(event, "edited", zone, PLAYERS, clock.instant(), null);
        assertEquals(List.of("times"), texts(event.path("changes")));
        put(game, zone, PLAYERS, HUNTERS, null, null);
        assertEquals(each("Anna Ben Hugo", "The announced playing field “Zone 2” has changed. It does not apply"
                + " yet."), told(game));
        put(game, zone, PLAYERS, HUNTERS, null, null, null, square(48));
        assertEquals(Set.of("Anna", "Ben", "Hugo"), told(game).keySet());
        // A new name changes nothing for anybody.
        put(game, zone, PLAYERS, HUNTERS, null, null, "Zone 3", null);
        assertEquals(Map.of(), told(game));
        assertEquals("Zone 3", text("SELECT name FROM tc_geofences WHERE id = ?", zone));
        assertEquals(List.of(List.of("times"), List.of("boundary"), List.of("name")),
                events().stream().map(item -> texts(item.path("changes"))).toList());

        put(game, zone, HUNTED, NONE, null, null);
        assertEquals(all(each("Carl", "New playing field “Zone 3” on the map. It does not apply yet."),
                each("Hugo", "The announced playing field “Zone 3” was withdrawn.")), told(game));
        assertLinks(game, zone, "Anna Ben Carl Sam", "");

        change(game, zone, "active");
        told(game);
        put(game, zone, PLAYERS, SUPPORTERS, null, null, null, square(49));
        assertEquals(all(each("Anna Ben", MOVED), each("Carl", REMOVED)), told(game));
        assertLinks(game, zone, "Anna Ben Carl Sam", "Anna Ben");
        assertEquals(square(49), text("SELECT area FROM tc_geofences WHERE id = ?", zone));
        put(game, zone, PLAYERS, HUNTERS, null, null);
        assertEquals(each("Hugo", "New playing field “Zone 3” for Anarchist:in. It does not apply to you."),
                told(game));
        assertLinks(game, zone, "Anna Ben Hugo Sam", "Anna Ben");
    }

    // Replacement -------------------------------------------------------------------------------------------

    @Test
    void anActivationTakesItsGroupsFromTheFieldBefore() throws Exception {
        Game game = game();
        long old = field(game, "Zone 1", HUNTED, HUNTERS, "active");
        Instant since = stored(game, old).activatedAt();
        minutes(10);

        long players = field(game, "Zone 2", PLAYERS, NONE, null, in(5));
        events();
        minutes(5);
        assertState(game, old, "active", since, since);
        assertEquals(SUPPORTERS, stored(game, old).applies());
        assertEquals(HUNTERS, stored(game, old).sees());
        assertLinks(game, old, "Carl Hugo Sam", "Carl");
        assertLinks(game, players, "Anna Ben Sam", "Anna Ben");
        assertEquals(each("Anna Ben", "The playing field “Zone 2” applies now. Go there if you are outside it."),
                told(game));
        JsonNode event = event();
        assertEvent(event, "active", players, PLAYERS, clock.instant(), clock.instant());
        assertEquals(json("[{\"fieldId\": " + stored(game, old).id() + ", \"geofenceId\": " + old
                + ", \"name\": \"Zone 1\", \"state\": \"active\", \"applies\": [\"supporter\"], \"sees\":"
                + " [\"hunter\"], \"shownAt\": \"" + since + "\", \"activatedAt\": \"" + since + "\"}]"),
                json(event.path("replaced").toString()));

        minutes(5);
        long rest = field(game, "Zone 3", SUPPORTERS, NONE, null, null);
        events();
        change(game, rest, "active");
        assertState(game, old, "hidden", null, null);
        // It keeps its choice, so it can be used again.
        assertEquals(SUPPORTERS, stored(game, old).applies());
        assertLinks(game, old, "", "");
        assertEquals(each("Carl", "The playing field “Zone 3” applies now. Go there if you are outside it."),
                told(game));
        event = event();
        assertEquals("hidden", event.path("replaced").get(0).path("state").asText());
        assertEquals(List.of(), texts(event.path("replaced").get(0).path("applies")));
        assertEquals(since.toString(), event.path("replaced").get(0).path("shownAt").asText());
        assertEquals(ALEX, event.path("actor").asText());
    }

    @Test
    void anActiveFieldThatGetsAnotherGroupReplacesThatGroupsField() throws Exception {
        Game game = game();
        long players = field(game, "Players", PLAYERS, NONE, "active");
        long hunters = field(game, "Hunters", HUNTERS, NONE, "active");
        put(game, players, List.of("player", "hunter"), NONE, null, null);
        assertState(game, hunters, "hidden", null, null);
        assertEquals(HUNTERS, stored(game, hunters).applies());
        assertLinks(game, players, "Anna Ben Hugo Sam", "Anna Ben Hugo");
        assertEquals(each("Hugo", "The playing field “Players” applies now. Go there if you are outside it."),
                told(game));
        JsonNode event = event();
        assertEquals("edited", event.path("type").asText());
        assertEquals(hunters, event.path("replaced").get(0).path("geofenceId").asLong());
    }

    @Test
    void twoGroupsSwapTheirFieldsInTheSameSecond() throws Exception {
        Game game = game();
        long north = field(game, "North", PLAYERS, NONE, "active");
        long south = field(game, "South", HUNTERS, NONE, "active");
        long newNorth = field(game, "New north", HUNTERS, NONE, null, in(10));
        long newSouth = field(game, "New south", PLAYERS, NONE, null, in(10));
        publisher.clear();
        minutes(10);

        assertState(game, north, "hidden", null, null);
        assertState(game, south, "hidden", null, null);
        assertLinks(game, newNorth, "Hugo Sam", "Hugo");
        assertLinks(game, newSouth, "Anna Ben Sam", "Anna Ben");
        assertEquals(all(each("Anna Ben", "The playing field “New south” applies now. Go there if you are outside"
                + " it."), each("Hugo", "The playing field “New north” applies now. Go there if you are outside it.")),
                told(game));
        // One transaction: nobody is without a field in between.
        assertEquals(1, publisher.geofences.size());
        assertEquals(1, publisher.eventBatches.stream().filter(batch -> !batch.isEmpty()).count());
        assertEquals(2, events().size());
    }

    // Reminder ----------------------------------------------------------------------------------------------

    @Test
    void whoLearnsOfAFieldLessThanAQuarterOfAnHourBeforeGetsNoReminder() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, in(14));
        change(game, zone, "shown");
        told(game);
        minutes(13);
        assertEquals(Map.of(), told(game));
        assertNull(stored(game, zone).remindedAt());
    }

    @Test
    void aMovedActivationIsRemindedOfAgain() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, HUNTERS, null, in(30));
        change(game, zone, "shown");
        told(game);
        seconds(15 * 60 - 1);
        assertEquals(Map.of(), told(game));
        seconds(1);
        assertEquals(Set.of("Anna", "Ben"), told(game).keySet());
        minutes(5);
        put(game, zone, PLAYERS, HUNTERS, null, in(60));
        told(game);
        minutes(44);
        assertEquals(Map.of(), told(game));
        minutes(1);
        assertEquals(each("Anna Ben", "The playing field “Zone 2” applies in 15 minutes, from 15:20. Go there in"
                + " time."), told(game));
    }

    @Test
    void theMessageAboutANearerTimeIsTheReminder() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, in(60));
        change(game, zone, GamePlayingField.SHOWN);
        minutes(30);
        told(game);

        put(game, zone, PLAYERS, NONE, null, in(10));
        seconds(2);
        assertEquals(each("Anna Ben", "The announced playing field “Zone 2” has changed. It applies from 14:40."),
                told(game));
    }

    @Test
    void aNearerTimeWhileTheGameIsStoppedLeavesTheReminderForTheStart() throws Exception {
        Game game = game(Running.STOPPED);
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, in(60));
        change(game, zone, GamePlayingField.SHOWN);
        minutes(30);
        put(game, zone, PLAYERS, NONE, null, in(10));
        assertNull(stored(game, zone).remindedAt());
    }

    @Test
    void aGameStartedShortlyBeforeAnActivationRemindsThen() throws Exception {
        Game game = game(Running.NEVER_STARTED);
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, in(60));
        change(game, zone, "shown");
        minutes(50);
        assertEquals(Map.of(), told(game));
        execution.change(game.session(), GameExecutionService.RUNNING, admin, controller(game.session()));
        seconds(1);
        assertEquals(each("Anna Ben", "The playing field “Zone 2” applies in 10 minutes, from 15:00. Go there in"
                + " time."), told(game));
    }

    // Who is told, and who sees what ------------------------------------------------------------------------

    @Test
    void caughtMembersAndSpectatorsHearNothingAndABreakDoesNotMatter() throws Exception {
        Game game = game();
        caught(game.session(), game.ben());
        onBreak(game.session(), game.carl(), in(300));
        long zone = field(game, "Zone 2", HUNTED, NONE, null, in(60));
        change(game, zone, "shown");
        assertEquals(Set.of("Anna", "Carl"), told(game).keySet());
        minutes(45);
        assertEquals(Set.of("Anna", "Carl"), told(game).keySet());
        minutes(15);
        assertEquals(Set.of("Anna", "Carl"), told(game).keySet());
        // They still see it, and the server still checks their trackers.
        assertLinks(game, zone, "Anna Ben Carl Sam", "Anna Ben Carl");
        change(game, zone, "hidden");
        assertEquals(Set.of("Anna", "Carl"), told(game).keySet());
    }

    private static void inject(Object object, Class<?> type, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    private GeofenceResource geofences(long userId) throws Exception {
        GeofenceResource resource = new GeofenceResource() {
            @Override
            protected long getUserId() {
                return userId;
            }
        };
        Storage storage = new DatabaseStorage(new Config(), source, mapper);
        inject(resource, BaseResource.class, "storage", storage);
        inject(resource, BaseResource.class, "permissionsService", new PermissionsService(storage));
        inject(resource, GeofenceResource.class, "playingFields", service);
        inject(resource, BaseObjectResource.class, "cacheManager", mock(CacheManager.class));
        inject(resource, BaseObjectResource.class, "connectionManager", mock(ConnectionManager.class));
        inject(resource, BaseObjectResource.class, "actionLogger", mock(LogAction.class));
        return resource;
    }

    /** What the account's web app and phone get from Traccar, with and without {@code all}. */
    private Set<String> listed(GameMember member) throws Exception {
        Set<String> result = new TreeSet<>();
        for (boolean all : new boolean[] {false, true}) {
            try (var list = geofences(member.userId()).get(all, 0, 0, 0, false, 0, 0, null)) {
                list.map(Geofence::getName).forEach(result::add);
            }
        }
        return result;
    }

    @Test
    void nobodyLearnsOfAFieldThatIsNotForThem() throws Exception {
        Game game = game();
        long hidden = field(game, "Hidden", List.of("player", "supporter", "hunter"), NONE, in(60), in(120));
        long shown = field(game, "Shown", PLAYERS, SUPPORTERS, null, in(60));
        change(game, shown, "shown");
        for (GameMember member : game.members()) {
            boolean sees = !member.equals(game.hugo());
            assertEquals(sees ? Set.of("Shown") : Set.of(), listed(member), member.displayName());
            assertThrows(SecurityException.class, () -> geofences(member.userId()).exportKml(List.of(hidden)));
            if (sees) {
                assertEquals(200, geofences(member.userId()).exportKml(List.of(shown)).getStatus());
            } else {
                assertThrows(SecurityException.class, () -> geofences(member.userId()).exportKml(List.of(shown)));
            }
        }
        assertEquals(Set.of("Anna", "Ben", "Carl"), told(game).keySet());
        assertEquals("Shown", next(game.ben()).name());
        assertNull(next(game.carl()));
        assertNull(next(game.hugo()));
        minutes(60);
        assertTrue(told(game).get("Hugo").stream().noneMatch(text -> text.contains("Shown")));
        assertEquals(Set.of("Hidden"), listed(game.hugo()));
    }

    @Test
    void theEarliestShownFieldOfTheRoleIsNext() throws Exception {
        Game game = game();
        long later = field(game, "Later", PLAYERS, NONE, null, in(120));
        long earlier = field(game, "Earlier", PLAYERS, NONE, null, in(60));
        field(game, "Hidden", PLAYERS, NONE, null, in(30));
        long untimed = field(game, "Untimed", PLAYERS, NONE, null, null);
        change(game, untimed, "shown");
        assertNull(next(game.anna()));
        change(game, later, "shown");
        assertEquals("Later", next(game.anna()).name());
        change(game, earlier, "shown");
        assertEquals("Earlier", next(game.anna()).name());
        String hash = statuses.status(game.anna().userId()).hash();
        minutes(1);
        assertEquals(hash, statuses.status(game.anna().userId()).hash());
        change(game, earlier, "hidden");
        assertNotEquals(hash, statuses.status(game.anna().userId()).hash());
    }

    // Members and links -------------------------------------------------------------------------------------

    @Test
    void linksFollowTheAccountsAndTrackersOfTheMembers() throws Exception {
        Game game = game();
        long shown = field(game, "Shown", PLAYERS, NONE, "shown");
        long active = field(game, "Active", PLAYERS, NONE, "active");
        long hidden = field(game, "Hidden", PLAYERS, NONE, in(60), null);

        GameMember dora = member(game.session(), "player", "Dora");
        assertLinks(game, shown, "Anna Ben Dora Sam", "");
        assertLinks(game, active, "Anna Ben Dora Sam", "Anna Ben Dora");
        assertLinks(game, hidden, "", "");
        assertEquals(Set.of(new GamePublisher.GeofenceLink(User.class, dora.userId(), shown, true),
                new GamePublisher.GeofenceLink(User.class, dora.userId(), active, true),
                new GamePublisher.GeofenceLink(Device.class, dora.trackerId(), active, true)),
                publisher.geofences.stream().flatMap(item -> item.links().stream()).collect(Collectors.toSet()));

        long account = game.anna().userId();
        long tracker = game.anna().trackerId();
        members.bindAccount(game.session(), game.anna().id(), user());
        members.bindTracker(game.session(), game.anna().id(), device());
        assertLinks(game, shown, "Anna Ben Dora Sam", "");
        assertLinks(game, active, "Anna Ben Dora Sam", "Anna Ben Dora");
        assertEquals(0, number("SELECT COUNT(*) FROM tc_user_geofence WHERE userid = ?", account));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_device_geofence WHERE deviceid = ?", tracker));

        members.unbindTracker(game.session(), game.anna().id());
        members.unbindAccount(game.session(), game.anna().id());
        GameMember ben = game.ben();
        members.retire(game.session(), ben.id());
        assertLinks(game, shown, "Dora Sam", "");
        assertLinks(game, active, "Dora Sam", "Dora");
        assertEquals(0, number("SELECT COUNT(*) FROM tc_user_geofence WHERE userid = ?", ben.userId()));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_device_geofence WHERE deviceid = ?", ben.trackerId()));
        // A retired member gets neither a link nor a message from a later change.
        change(game, shown, "active");
        assertLinks(game, shown, "Dora Sam", "Dora");
        assertLinks(game, active, "", "");
        assertEquals(Set.of("Dora"), told(game).keySet());
    }

    @Test
    void linksOfOthersStay() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, null);
        int tracker = device();
        execute("INSERT INTO tc_device_geofence (deviceid, geofenceid) VALUES (?, ?)", tracker, zone);
        // A member that got a link outside the game loses it: hidden means hidden.
        execute("INSERT INTO tc_user_geofence (userid, geofenceid) VALUES (?, ?)", game.hugo().userId(), zone);
        for (String state : List.of("shown", "active", "hidden")) {
            change(game, zone, state);
            assertEquals(1, number("SELECT COUNT(*) FROM tc_user_geofence WHERE userid = ? AND geofenceid = ?",
                    admin, zone));
            assertEquals(1, number("SELECT COUNT(*) FROM tc_device_geofence WHERE deviceid = ? AND geofenceid = ?",
                    tracker, zone));
            assertEquals(0, number("SELECT COUNT(*) FROM tc_user_geofence WHERE userid = ? AND geofenceid = ?",
                    game.hugo().userId(), zone));
        }
        // Links that are right already are not written or announced again.
        change(game, zone, "shown");
        publisher.clear();
        put(game, zone, PLAYERS, NONE, null, null, "Other name", null);
        assertEquals(List.of(new GamePublisher.Geofences(Set.of(zone), Set.of(), List.of())), publisher.geofences);
    }

    @Test
    void anEditInTraccarChangesTheGeofenceButNotWhatTheMapReadsOfTheField() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, HUNTERS, "active");
        // A map opened while the field was hidden stores what it knew.
        Geofence edited = new Geofence();
        edited.setId(zone);
        edited.setName("Zone 2");
        edited.setArea(square(48));
        edited.set("hide", true);
        edited.set("color", "#FF0000");
        publisher.clear();
        geofences(ServiceAccountUser.ID).update(zone, edited);
        assertEquals(mapper.readTree("{\"color\":\"#FF0000\",\"traccarToolFieldState\":\"active\","
                + "\"traccarToolFieldRoles\":\"player\"}"), attributes(zone));
        assertEquals(square(48), stored(game, zone).area());
        assertEquals(List.of(new GamePublisher.Geofences(Set.of(zone), Set.of(), List.of())), publisher.geofences);

        publisher.clear();
        service.edited(zone);
        service.edited(drawn("Unused", 46));
        assertEquals(List.of(), publisher.geofences);
    }

    /** No location from before that time says whether somebody is inside. */
    @Test
    void anActiveFieldSaysSinceWhenItsBoundaryAndGroupsApply() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, HUNTERS, "active");
        Instant activated = stored(game, zone).activatedAt();
        assertEquals(activated, stored(game, zone).appliesSince());

        clock.advance(Duration.ofMinutes(1));
        put(game, zone, PLAYERS, NONE, null, null, "Other name", null);
        assertEquals(activated, stored(game, zone).appliesSince());
        put(game, zone, PLAYERS, NONE, null, null, "Other name", square(48));
        assertEquals(clock.instant(), stored(game, zone).appliesSince());
        clock.advance(Duration.ofMinutes(1));
        put(game, zone, List.of("player", "supporter"), NONE, null, null);
        Instant changed = clock.instant();
        assertEquals(changed, stored(game, zone).appliesSince());

        // Another field takes a group: nothing changes for the rest.
        clock.advance(Duration.ofMinutes(1));
        field(game, "Zone 3", List.of("supporter"), NONE, "active");
        assertEquals(PLAYERS, stored(game, zone).applies());
        assertEquals(changed, stored(game, zone).appliesSince());

        // Members' accounts are read-only: their edit in Traccar is refused and changes nothing.
        execute("UPDATE tc_users SET readonly = ? WHERE id = ?", true, game.anna().userId());
        Geofence edited = new Geofence();
        edited.setId(zone);
        edited.setName("Other name");
        edited.setArea(square(49));
        assertThrows(SecurityException.class, () -> geofences(game.anna().userId()).update(zone, edited));
        assertEquals(changed, stored(game, zone).appliesSince());
        geofences(ServiceAccountUser.ID).update(zone, edited);
        assertEquals(clock.instant(), stored(game, zone).appliesSince());
        assertEquals(activated, stored(game, zone).activatedAt());

        // The time is stored first: with the new boundary nobody reads the old time.
        clock.advance(Duration.ofMinutes(1));
        service.editing(zone);
        assertEquals(square(49), stored(game, zone).area());
        assertEquals(clock.instant(), stored(game, zone).appliesSince());
        change(game, zone, "hidden");
        service.editing(zone);
        assertNull(stored(game, zone).appliesSince());
    }

    @Test
    void positionProcessingKnowsAFieldWithoutARestart() throws Exception {
        Storage storage = new DatabaseStorage(new Config(), source, mapper);
        CacheManager cache = new CacheManager(new Config(), storage, mock(BroadcastService.class));
        GamePublisher server = new GameServerPublisher(transactions, cache, mock(ConnectionManager.class),
                mock(GamePushOutbox.class));
        var fields = new GamePlayingFieldService(transactions, server);
        var binding = new GameMemberService(transactions, Set.of(new GamePlayingFieldLinks(server)), server);
        Game game = game();
        long tracker = game.anna().trackerId();
        cache.addDevice(tracker, this);
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, null);

        fields.changeState(game.session(), zone, new GamePlayingFieldService.StateInput(1L, "shown"), ALEX);
        assertEquals(List.of(), evaluated(cache, tracker));
        fields.changeState(game.session(), zone, new GamePlayingFieldService.StateInput(2L, "active"), ALEX);
        assertEquals(List.of(square(47)), evaluated(cache, tracker));
        fields.update(game.session(), zone, new GamePlayingFieldService.Input(3L, PLAYERS, NONE, null, null, null,
                square(48), null), ALEX);
        assertEquals(List.of(square(48)), evaluated(cache, tracker));

        long replacement = device();
        cache.addDevice(replacement, this);
        binding.bindTracker(game.session(), game.anna().id(), replacement);
        assertEquals(List.of(), evaluated(cache, tracker));
        assertEquals(List.of(square(48)), evaluated(cache, replacement));

        fields.changeState(game.session(), zone, new GamePlayingFieldService.StateInput(4L, "hidden"), ALEX);
        assertEquals(List.of(), evaluated(cache, replacement));
        fields.changeState(game.session(), zone, new GamePlayingFieldService.StateInput(5L, "active"), ALEX);
        assertEquals(List.of(square(48)), evaluated(cache, replacement));
        fields.delete(game.session(), zone, 6, ALEX);
        assertEquals(List.of(), evaluated(cache, replacement));
    }

    private static List<String> evaluated(CacheManager cache, long tracker) {
        return cache.getDeviceObjects(tracker, Geofence.class).stream().map(Geofence::getArea).toList();
    }

    // Deleted in Traccar, and failures ----------------------------------------------------------------------

    @Test
    void aFieldWhoseGeofenceWasDeletedInTraccarIsCleanedUp() throws Exception {
        Game game = game();
        long shown = field(game, "Shown", HUNTERS, NONE, null, in(60));
        change(game, shown, "shown");
        long active = field(game, "Active", PLAYERS, NONE, "active");
        Instant since = clock.instant();
        long hidden = field(game, "Hidden", SUPPORTERS, NONE, in(60), null);
        told(game);
        assertNotNull(next(game.hugo()));
        publisher.clear();
        minutes(5);

        for (long geofence : List.of(shown, active, hidden)) {
            execute("DELETE FROM tc_geofences WHERE id = ?", geofence);
        }
        seconds(1);
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_playing_fields WHERE gamesessionid = ?",
                game.session()));
        assertEquals(all(each("Hugo", "The announced playing field “Shown” was withdrawn."),
                each("Anna Ben", REMOVED)), told(game));
        assertNull(next(game.hugo()));
        assertEquals(Set.of(game.hugo().id()), publisher.topic(GamePublisher.STATUS).getFirst().members());
        List<JsonNode> events = events();
        assertEquals(List.of("Shown", "Active", "Hidden"),
                events.stream().map(event -> event.path("name").asText()).toList());
        for (JsonNode event : events) {
            assertEquals("deleted", event.path("type").asText());
            assertTrue(event.path("planned").isMissingNode());
            assertTrue(event.path("actor").isMissingNode());
        }
        assertEquals(since.toString(), events.get(1).path("activatedAt").asText());
        assertEquals(List.of(GamePublisher.PLAYING_FIELDS), publisher.operatorTopics);
        publisher.clear();
        seconds(5);
        assertEquals(List.of(), publisher.operatorTopics);
    }

    @Test
    void aFailingSessionStopsNeitherTheOthersNorTheOtherWork() throws Exception {
        Game broken = game(Running.NEVER_STARTED);
        long unreadable = field(broken, "Broken", PLAYERS, NONE, in(10), null);
        execute("UPDATE tc_geofences SET attributes = 'no JSON' WHERE id = ?", unreadable);
        Game game = game();
        List<Long> ticks = new ArrayList<>();
        scheduler.shutdown();
        execution(new GameExecutionRunner<Object>() {
            @Override
            public List<Object> due(long sessionId, Instant now) {
                ticks.add(sessionId);
                return List.of();
            }

            @Override
            public void run(long sessionId, Object work) {
            }
        }).schedule(null);
        long zone = field(game, "Zone 2", PLAYERS, NONE, in(10), null);
        seconds(600);
        assertEquals("shown", stored(game, zone).state());
        assertEquals("hidden", stored(broken, unreadable).state());
        assertLinks(broken, unreadable, "", "");
        assertEquals(600, ticks.size());

        execute("UPDATE tc_geofences SET attributes = '{\"color\": \"red\"}' WHERE id = ?", unreadable);
        seconds(1);
        assertEquals(json("{\"color\": \"red\", \"traccarToolFieldState\": \"shown\", \"traccarToolFieldRoles\":"
                + " \"player\"}"), attributes(unreadable));
    }

    // Start, session, revisions -----------------------------------------------------------------------------

    @Test
    void theFirstStartOfAGameLogsTheFieldsItBeginsWith() throws Exception {
        Game game = game(Running.NEVER_STARTED);
        long active = field(game, "Active", HUNTED, NONE, "active");
        long shown = field(game, "Shown", HUNTERS, NONE, null, in(600));
        change(game, shown, "shown");
        Instant since = clock.instant();
        field(game, "Hidden", HUNTERS, NONE, in(500), null);
        minutes(30);
        assertEquals(List.of(), events());

        long epoch = controller(game.session());
        execution.change(game.session(), GameExecutionService.RUNNING, admin, epoch);
        List<JsonNode> events = events();
        assertEquals(2, events.size());
        assertEvent(events.get(0), "active", active, HUNTED, since, since);
        assertEvent(events.get(1), "shown", shown, HUNTERS, since, null);
        assertTrue(events.stream().allMatch(event -> event.path("atStart").asBoolean()));

        execution.change(game.session(), GameExecutionService.STOPPED, admin, epoch);
        execution.change(game.session(), GameExecutionService.RUNNING, admin, epoch);
        assertEquals(List.of(), events());
    }

    @Test
    void deletingASessionFreesItsGeofences() throws Exception {
        Game game = game(Running.NEVER_STARTED);
        long active = field(game, "Active", PLAYERS, HUNTERS, "active");
        long shown = field(game, "Shown", SUPPORTERS, NONE, "shown");
        execute("UPDATE tc_geofences SET attributes = ? WHERE id = ?",
                "{\"color\":\"red\",\"traccarToolFieldState\":\"active\"}", active);
        Game other = game(Running.NEVER_STARTED);
        assertStatus(409, () -> put(other, active, PLAYERS, NONE, null, null));
        assertEquals(List.of(), service.get(other.session()).available());

        publishedSessions.delete(game.session());

        assertEquals(json("{\"color\": \"red\", \"hide\": true}"), attributes(active));
        assertEquals(json("{\"hide\": true}"), attributes(shown));
        assertEquals(List.of(Integer.toString(admin), Integer.toString(admin)),
                strings("SELECT userid FROM tc_user_geofence WHERE geofenceid IN (?, ?)", active, shown));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_device_geofence WHERE geofenceid IN (?, ?)", active, shown));
        assertEquals(1, publisher.geofences.size());
        assertEquals(Set.of(active, shown), publisher.geofences.getFirst().updated());
        assertEquals(List.of(active, shown), service.get(other.session()).available().stream()
                .map(GamePlayingFieldService.Available::geofenceId).toList());
        put(other, active, PLAYERS, NONE, null, null);
        assertEquals(1, revision(other, active));
    }

    @Test
    void anOutdatedRevisionIsRefusedAndChangesNothing() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, in(60));
        change(game, zone, "shown");
        told(game);
        GamePlayingField before = stored(game, zone);
        long session = revision(game.session());
        String attributes = text("SELECT attributes FROM tc_geofences WHERE id = ?", zone);
        publisher.clear();
        for (long revision : new long[] {0, 1, 3}) {
            assertStatus(409, () -> service.update(game.session(), zone, new GamePlayingFieldService.Input(revision,
                    HUNTED, NONE, null, time(in(90)), "Other", square(48), null), ALEX));
            assertStatus(409, () -> service.changeState(game.session(), zone,
                    new GamePlayingFieldService.StateInput(revision, "active"), ALEX));
            assertStatus(409, () -> service.changeState(game.session(), zone,
                    new GamePlayingFieldService.StateInput(revision, "hidden"), ALEX));
            assertStatus(409, () -> service.delete(game.session(), zone, revision, ALEX));
        }
        assertEquals(before, stored(game, zone));
        assertEquals(session, revision(game.session()));
        assertEquals(attributes, text("SELECT attributes FROM tc_geofences WHERE id = ?", zone));
        assertLinks(game, zone, "Anna Ben Sam", "");
        assertEquals(Map.of(), told(game));
        assertEquals(List.of(), publisher.operatorTopics);
        assertEquals(List.of(), events());

        // The request that made the field what it is can be repeated.
        assertEquals(before, service.changeState(game.session(), zone,
                new GamePlayingFieldService.StateInput(1L, "shown"), ALEX).fields().getFirst());
        var input = new GamePlayingFieldService.Input(2L, HUNTED, NONE, null, before.activeAt().toString(), null,
                null, null);
        var first = service.update(game.session(), zone, input, ALEX);
        assertEquals(3, first.fields().getFirst().revision());
        told(game);
        assertEquals(first, service.update(game.session(), zone, input, ALEX));
        assertEquals(Map.of(), told(game));
    }

    @Test
    void aChangeByTimeMakesTheRevisionOutdated() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, in(10));
        long revision = revision(game, zone);
        minutes(10);
        assertEquals("active", stored(game, zone).state());
        assertStatus(409, () -> service.changeState(game.session(), zone,
                new GamePlayingFieldService.StateInput(revision, "hidden"), ALEX));
        assertEquals("active", stored(game, zone).state());
    }

    // Refusals ----------------------------------------------------------------------------------------------

    @Test
    void whatCannotWorkIsRefused() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", NONE, NONE, null, null);
        assertEquals("hidden", stored(game, zone).state());
        assertStatus(409, () -> change(game, zone, "shown"));
        assertStatus(409, () -> change(game, zone, "active"));
        assertStatus(400, () -> change(game, zone, "visible"));
        assertStatus(404, () -> change(game, -1, "shown"));
        assertStatus(404, () -> put(game, -1, PLAYERS, NONE, null, null));
        assertStatus(404, () -> service.get(-1));

        assertStatus(400, () -> put(game, zone, List.of("spectator"), NONE, null, null));
        assertStatus(400, () -> put(game, zone, PLAYERS, HUNTED, null, null));
        assertStatus(400, () -> put(game, zone, NONE, NONE, in(5), null));
        assertStatus(400, () -> put(game, zone, NONE, HUNTERS, null, in(5)));
        assertStatus(400, () -> put(game, zone, PLAYERS, NONE, in(6), in(5)));
        assertStatus(400, () -> put(game, zone, PLAYERS, NONE, in(-1), null));
        assertStatus(400, () -> put(game, zone, PLAYERS, NONE, null, clock.instant()));
        assertStatus(400, () -> put(game, zone, PLAYERS, NONE, null, null, " ", null));
        assertStatus(400, () -> put(game, zone, PLAYERS, NONE, null, null, null, "CIRCLE (47 8, 100)"));
        assertStatus(400, () -> put(game, zone, PLAYERS, NONE, null, null, null, "POLYGON ((1 1, 2 2, 1 1))"));
        assertStatus(400, () -> put(game, zone, PLAYERS, NONE, null, null, null,
                "POLYGON ((" + "47.123456 8.123456, ".repeat(300) + "48 8, 48 9, 47.123456 8.123456))"));
        assertEquals(1, revision(game, zone));

        // Names count as the same whatever their case, also those of geofences nobody uses.
        long unused = drawn("Lake", 46);
        assertStatus(409, () -> put(game, zone, PLAYERS, NONE, null, null, "LAKE", null));
        put(game, zone, PLAYERS, NONE, null, null, "zone 2", null);
        execute("UPDATE tc_geofences SET name = 'ZONE 2' WHERE id = ?", unused);
        assertStatus(409, () -> put(game, unused, PLAYERS, NONE, null, null));

        put(game, zone, HUNTED, NONE, null, in(30));
        long same = field(game, "Same time", HUNTERS, NONE, null, in(30));
        assertStatus(409, () -> put(game, same, PLAYERS, NONE, null, in(30)));
        // A time that has not changed may be about to pass, but a field that is shown has no time to show it.
        change(game, zone, "shown");
        assertStatus(409, () -> put(game, zone, PLAYERS, NONE, in(5), in(30)));
        assertStatus(409, () -> put(game, zone, NONE, NONE, null, null));
        put(game, zone, NONE, HUNTERS, null, null);
        put(game, zone, PLAYERS, NONE, null, null);
        change(game, zone, "active");
        assertStatus(409, () -> change(game, zone, "shown"));
        assertStatus(409, () -> put(game, zone, PLAYERS, NONE, null, in(5)));
        assertStatus(409, () -> put(game, zone, NONE, HUNTERS, null, null));
        assertState(game, zone, "active", clock.instant(), clock.instant());
    }

    @Test
    void aFieldWhoseBoundaryBecameNoPolygonIsNotSwitchedByHand() throws Exception {
        Game game = game();
        long zone = field(game, "Zone 2", PLAYERS, NONE, null, null);
        execute("UPDATE tc_geofences SET area = 'CIRCLE (47 8, 100)' WHERE id = ?", zone);
        for (String state : List.of(GamePlayingField.SHOWN, GamePlayingField.ACTIVE)) {
            assertThrows(WebApplicationException.class, () -> change(game, zone, state));
        }
        assertState(game, zone, GamePlayingField.HIDDEN, null, null);
    }

    @Test
    void aGeofenceIsNotTakenAndDeletedAtOnce() throws Exception {
        Game game = game(Running.NEVER_STARTED);
        Game other = game(Running.NEVER_STARTED);
        for (int round = 0; round < 30; round++) {
            long zone = drawn("Contested " + round, 47);
            var gate = new CyclicBarrier(2);
            var taken = attempt(gate, () -> put(game, zone, PLAYERS, NONE, null, null));
            var deleted = attempt(gate, () -> service.delete(other.session(), zone, 0, "Alex"));
            assertFalse(taken.get(30, TimeUnit.SECONDS) && deleted.get(30, TimeUnit.SECONDS), "round " + round);
        }
    }

    @Test
    void twoSessionsTakeDifferentGeofencesAtOnce() throws Exception {
        Game game = game(Running.NEVER_STARTED);
        Game other = game(Running.NEVER_STARTED);
        for (int round = 0; round < 30; round++) {
            long zone = drawn("Mine " + round, 47);
            long theirs = drawn("Theirs " + round, 48);
            var gate = new CyclicBarrier(2);
            var first = attempt(gate, () -> put(game, zone, PLAYERS, NONE, null, null));
            var second = attempt(gate, () -> put(other, theirs, PLAYERS, NONE, null, null));
            assertTrue(first.get(30, TimeUnit.SECONDS) && second.get(30, TimeUnit.SECONDS), "round " + round);
        }
    }

    @Test
    void onlyOneOfTwoSessionsGetsAGeofence() throws Exception {
        Game game = game(Running.NEVER_STARTED);
        Game other = game(Running.NEVER_STARTED);
        for (int round = 0; round < 30; round++) {
            long zone = drawn("Contested " + round, 47);
            var gate = new CyclicBarrier(2);
            var first = attempt(gate, () -> put(game, zone, PLAYERS, NONE, null, null));
            var second = attempt(gate, () -> put(other, zone, PLAYERS, NONE, null, null));
            assertTrue(first.get(30, TimeUnit.SECONDS) ^ second.get(30, TimeUnit.SECONDS), "round " + round);
        }
    }

    private interface Attempt {
        void run() throws Exception;
    }

    private static CompletableFuture<Boolean> attempt(CyclicBarrier gate, Attempt attempt) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                gate.await(30, TimeUnit.SECONDS);
                attempt.run();
                return true;
            } catch (Exception refused) {
                return false;
            }
        });
    }

    @Test
    void aBoundaryCanComeFromAFileWithOnePolygon() throws Exception {
        Game game = game();
        long zone = drawn("Zone 2", 47);
        String one = GeofenceKml.write(List.of(new GeofenceKml.Polygon("Other name", square(48))));
        String two = GeofenceKml.write(List.of(new GeofenceKml.Polygon("A", square(48)),
                new GeofenceKml.Polygon("B", square(49))));
        assertStatus(400, () -> service.update(game.session(), zone, new GamePlayingFieldService.Input(0L, PLAYERS,
                NONE, null, null, null, null, two), ALEX));
        assertStatus(400, () -> service.update(game.session(), zone, new GamePlayingFieldService.Input(0L, PLAYERS,
                NONE, null, null, null, square(48), one), ALEX));
        var fields = service.update(game.session(), zone, new GamePlayingFieldService.Input(0L, PLAYERS, NONE, null,
                null, null, null, one), ALEX).fields();
        assertEquals("Zone 2", fields.getFirst().name());
        assertEquals(GeofenceKml.read(one, null).getFirst().area(), fields.getFirst().area());
    }

    @Test
    void onlySimplePolygonsThatNoSessionUsesAreAvailable() throws Exception {
        Game game = game();
        long zone = drawn("zone b", 47);
        long second = drawn("Zone A", 47);
        long circle = insert("INSERT INTO tc_geofences (name, area) VALUES ('Circle', 'CIRCLE (47 8, 100)')");
        insert("INSERT INTO tc_geofences (name, area) VALUES ('Line', 'LINESTRING (47 8, 48 8)')");
        field(game, "Used", PLAYERS, NONE, null, null);
        assertEquals(List.of(second, zone), service.get(game.session()).available().stream()
                .map(GamePlayingFieldService.Available::geofenceId).toList());
        assertStatus(400, () -> put(game, circle, PLAYERS, NONE, null, null));
        assertStatus(404, () -> service.delete(game.session(), circle, 0, ALEX));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_geofences WHERE id = ?", circle));
    }

    @Test
    void deletingAFieldDeletesItsGeofence() throws Exception {
        Game game = game();
        long active = field(game, "Active", PLAYERS, NONE, "active");
        long unused = drawn("Unused", 46);
        assertStatus(409, () -> service.delete(game.session(), active, 0, ALEX));
        service.delete(game.session(), active, revision(game, active), ALEX);
        assertEquals(each("Anna Ben", REMOVED), told(game));
        assertEvent(event(), "deleted", active, PLAYERS, clock.instant(), clock.instant());
        assertEquals(List.of(new GamePublisher.Geofences(Set.of(), Set.of(active), List.of())), publisher.geofences);
        publisher.clear();

        service.delete(game.session(), unused, 0, ALEX);
        assertEquals(List.of(), events());
        assertEquals(List.of(GamePublisher.PLAYING_FIELDS), publisher.operatorTopics);
        assertEquals(0, number("SELECT COUNT(*) FROM tc_geofences WHERE id IN (?, ?)", active, unused));
        assertStatus(404, () -> service.delete(game.session(), unused, 0, ALEX));
    }

}
