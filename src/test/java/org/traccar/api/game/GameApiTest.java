package org.traccar.api.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.traccar.api.security.PermissionsService;
import org.traccar.config.Config;
import org.traccar.game.GameAccessRule;
import org.traccar.game.GameApp;
import org.traccar.game.GameAppService;
import org.traccar.game.GameBindingHook;
import org.traccar.game.GameControllerService;
import org.traccar.game.GameDeviceListService;
import org.traccar.game.GameDocumentService;
import org.traccar.game.GameEffectsService;
import org.traccar.game.GameExecutionService;
import org.traccar.game.GameJokerRepository;
import org.traccar.game.GameJokerService;
import org.traccar.game.GameLogService;
import org.traccar.game.GameMember;
import org.traccar.game.GameNotificationService;
import org.traccar.game.GameOperation;
import org.traccar.game.GamePhaseService;
import org.traccar.game.GamePingEngine;
import org.traccar.game.GamePlanInvalidation;
import org.traccar.game.GamePlayingFieldLinks;
import org.traccar.game.GamePlayingFieldService;
import org.traccar.game.GameProximityService;
import org.traccar.game.GamePushLanguages;
import org.traccar.game.GamePushOutbox;
import org.traccar.game.GameRequest;
import org.traccar.game.GameRequestService;
import org.traccar.game.GameResetService;
import org.traccar.game.GameSentPositionService;
import org.traccar.game.GameSessionService;
import org.traccar.game.GameSetup;
import org.traccar.game.GameSetupService;
import org.traccar.game.GameSettings;
import org.traccar.game.GameSnapshotService;
import org.traccar.game.GameState;
import org.traccar.game.GameStatusService;
import org.traccar.game.GameTestBase;
import org.traccar.game.GameTimetableService;
import org.traccar.game.GameTransportService;
import org.traccar.model.Device;
import org.traccar.model.User;
import org.traccar.storage.Storage;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The REST resources of game data model 2 (step 4), called directly on real services over the model-2 schema:
 * operator endpoints, members resolved from their accounts, ISO-8601 times, and the privacy cases through the JSON
 * that members receive, including the proximity publication's phases and monitoring rows (game-session API version
 * 13) and whom their changes are announced to. Runs on H2 ({@link GameApiH2Test}) and MySQL
 * ({@link GameApiMySqlTest}).
 */
public abstract class GameApiTest extends GameTestBase {

    private static final long EPOCH = 31;
    private static final String SETTINGS = "{\"pings_per_speedhunt\": 3, \"break_duration_minutes\": 10,"
            + " \"fixed_speedhunt_live_duration_minutes\": 2, \"hunter_proximity_duration_minutes\": 15,"
            + " \"hunter_proximity_radius_m\": 150}";
    private static final String HEADER = Long.toString(EPOCH);
    /** Fields players and supporters must never receive from any member endpoint. */
    private static final Set<String> PRIVATE_FIELDS = Set.of("revision", "stateRevision", "source", "boundRunId",
            "targetMemberId", "liveShares", "lastSpeedhuntMemberId", "participants", "outcome", "fakePlanId",
            "epoch", "detail");

    private final PermissionsService permissions = mock(PermissionsService.class);
    private final Storage storage = mock(Storage.class);
    private final Set<Long> administrators = new HashSet<>();
    private final List<Object> services = new ArrayList<>();
    private long caller;
    private long operator;
    private int deliveries;

    private GameSessionResource sessionsApi;
    private GameStatusResource statusApi;
    private GameRequestResource requestsApi;
    private GameJokerResource jokersApi;
    private GameTimetableResource timetableApi;
    private GameNotificationResource notificationsApi;
    private GameProximityResource proximityApi;
    private GameTransportResource transportApi;
    private GameAppResource appApi;
    private GameTimetableService timetables;
    private final GamePushOutbox outbox = mock(GamePushOutbox.class);
    private final GamePushLanguages languages = mock(GamePushLanguages.class);

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher), new GameAccessRule(transactions),
                new GamePlayingFieldLinks(publisher));
    }

    @Override
    protected void createServices() throws Exception {
        services.addAll(List.of(permissions, storage, sessions, members, resources,
                new GameStatusService(transactions), new GameSentPositionService(transactions),
                new GameSnapshotService(transactions, mapper),
                new GameRequestService(transactions, mapper, publisher), new GameJokerService(transactions, publisher),
                timetables = new GameTimetableService(transactions, mapper, publisher),
                new GameDocumentService(transactions, mapper, cipher()), new GameLogService(transactions, publisher),
                new GameDeviceListService(transactions, mapper),
                new GameSetupService(transactions, members, publisher),
                new GameAppService(transactions, publisher, new Config()),
                new GamePlayingFieldService(transactions, publisher),
                new GamePhaseService(transactions, mapper, new GameProximityService(transactions, publisher),
                        publisher),
                effectsService(), outbox, languages,
                new GameNotificationService(transactions, publisher), new GameProximityService(transactions, publisher),
                new GameTransportService(transactions, publisher),
                new GameResetService(transactions, new GameProximityService(transactions, publisher), publisher),
                new GameExecutionService(transactions, new GameControllerService(transactions, 30, 5, null,
                        publisher), publisher)));
        sessionsApi = wire(new GameSessionResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        statusApi = wire(new GameStatusResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        appApi = wire(new GameAppResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        requestsApi = wire(new GameRequestResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        jokersApi = wire(new GameJokerResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        timetableApi = wire(new GameTimetableResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        notificationsApi = wire(new GameNotificationResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        transportApi = wire(new GameTransportResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        proximityApi = wire(new GameProximityResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
    }

    /** Sets every injected field of a resource from the service of its type. */
    private <T> T wire(T resource) throws Exception {
        for (Class<?> type = resource.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.isAnnotationPresent(Inject.class)) {
                    Object value = services.stream().filter(field.getType()::isInstance).findFirst()
                            .orElseThrow(() -> new IllegalStateException("No service for " + field));
                    field.setAccessible(true);
                    field.set(resource, value);
                }
            }
        }
        return resource;
    }

    @BeforeEach
    void permissions() throws Exception {
        operator = user();
        administrators.add(operator);
        when(permissions.notAdmin(anyLong())).thenAnswer(call -> !administrators.contains((long) call.getArgument(0)));
        doAnswer(call -> {
            if (!administrators.contains((long) call.getArgument(0))) {
                throw new SecurityException("Administrator access required");
            }
            return null;
        }).when(permissions).checkAdmin(anyLong());
        when(permissions.getUser(anyLong())).thenAnswer(call -> {
            User user = new User();
            user.setName("Operator " + call.getArgument(0));
            return user;
        });
        when(storage.getObjects(eq(Device.class), any())).thenReturn(List.of());
        caller = operator;
    }

    @AfterEach
    void resetClock() {
        clock.set(T0);
    }

    // Helpers -----------------------------------------------------------------------------------------------

    private void as(GameMember member) {
        caller = member.userId();
    }

    private void asOperator() {
        caller = operator;
    }

    private static void assertCode(int expected, Executable call) {
        assertEquals(expected, assertThrows(WebApplicationException.class, call).getResponse().getStatus());
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> result = new HashSet<>();
        if (node.isObject()) {
            for (Iterator<String> names = node.fieldNames(); names.hasNext();) {
                String name = names.next();
                result.add(name);
                result.addAll(fieldNames(node.get(name)));
            }
        } else if (node.isArray()) {
            node.forEach(item -> result.addAll(fieldNames(item)));
        }
        return result;
    }

    private static void assertNoPrivateFields(JsonNode node) {
        Set<String> leaked = fieldNames(node);
        leaked.retainAll(PRIVATE_FIELDS);
        assertEquals(Set.of(), leaked, node.toString());
    }

    /** The status JSON without the caller's own identity. */
    private static JsonNode observable(JsonNode status) {
        ObjectNode copy = status.deepCopy();
        copy.remove(List.of("memberId", "number", "displayName", "trackerId", "hash"));
        return copy;
    }

    private record Game(long session, GameMember anna, GameMember ben, GameMember carl, GameMember hunter,
                        GameMember spectator) {
    }

    private Game game() throws Exception {
        long session = session(SETTINGS);
        lease(session, EPOCH);
        return new Game(session, bound(session, "player"), bound(session, "player"), bound(session, "supporter"),
                bound(session, "hunter"), bound(session, "spectator"));
    }

    private JsonNode deliver(long session, List<GameRequestService.Completion> completions,
                             GameOperation... operations) throws Exception {
        return sessionsApi.applyEffects(session, HEADER, new GameEffectsService.Delivery("api-delivery-"
                + ++deliveries, List.of(operations), null, null, null, null, completions, null));
    }

    private static GameOperation.PingDelivered ping(GameMember target, int number) {
        return new GameOperation.PingDelivered(target.id(), number, GameState.STATIC, GameState.REAL, null, null,
                "Operator", true);
    }

    private JsonNode grant(long session, GameMember member, String type, int quantity) throws Exception {
        return (JsonNode) sessionsApi.changeJokers(session, new GameJokerService.Change(
                member == null ? null : member.id(), type, quantity, null, "test")).getEntity();
    }

    // Operators ---------------------------------------------------------------------------------------------

    @Test
    void operatorsManageSessionsMembersAndResources() throws Exception {
        assertEquals(new GameSessionResource.Capabilities(26), sessionsApi.capabilities());
        assertEquals(26, GameSessionService.API_VERSION);
        String name = "api-" + UUID.randomUUID();
        JsonNode created = sessionsApi.create(new GameSessionResource.CreateRequest(name, 5,
                json("{\"game_settings\": " + SETTINGS + "}")));
        long session = created.get("id").asLong();
        assertEquals(1, created.get("revision").asLong());
        assertEquals(T0.toString(), created.get("createdAt").asText());
        assertEquals(5, created.path("settings").path("schemaVersion").asInt());
        assertEquals(3, created.path("settings").path("settings").path("game_settings")
                .path("pings_per_speedhunt").asInt());
        assertEquals("prepared", created.get("phase").asText());
        assertTrue(created.get("openedAt").isNull() && created.get("closedAt").isNull());
        assertTrue(sessionsApi.list().findValues("name").stream().anyMatch(value -> value.asText().equals(name)));

        clock.advance(Duration.ofMinutes(1));
        assertCode(409, () -> sessionsApi.updateSettings(session,
                new GameSessionResource.DocumentUpdate(0L, 5, json("{}"))));
        assertCode(400, () -> sessionsApi.updateSettings(session,
                new GameSessionResource.DocumentUpdate(null, 5, json("{}"))));
        JsonNode updated = (JsonNode) sessionsApi.updateSettings(session, new GameSessionResource.DocumentUpdate(1L, 6,
                json("{\"game_settings\": {}}"))).getEntity();
        assertEquals(2, updated.path("settings").path("revision").asLong());
        assertEquals(6, updated.path("settings").path("schemaVersion").asInt());

        JsonNode anna = sessionsApi.plan(session, new GameSessionResource.MemberInput("player", null, "Anna"));
        long annaId = anna.get("id").asLong();
        assertEquals(1, anna.get("number").asInt());
        assertEquals(1, anna.get("stateRevision").asLong());
        int annaUser = user();
        int annaTracker = device();
        sessionsApi.bindAccount(session, annaId, new GameSessionResource.AccountInput((long) annaUser));
        JsonNode bound = sessionsApi.bindTracker(session, annaId, new GameSessionResource.TrackerInput(
                (long) annaTracker));
        assertEquals(annaUser, bound.get("userId").asLong());
        assertEquals(annaTracker, bound.get("trackerId").asLong());
        assertEquals("Anna B", sessionsApi.renameMember(session, annaId,
                new GameSessionResource.NameInput("Anna B")).get("displayName").asText());
        JsonNode hunter = sessionsApi.plan(session, new GameSessionResource.MemberInput("hunter", null, "Hugo"));
        assertEquals(2, sessionsApi.members(session).size());
        assertEquals(annaId, sessionsApi.members(session).get(0).get("id").asLong());

        // Resource rows, with their lifecycle.
        long mirrorDevice = device();
        JsonNode mirror = sessionsApi.addMirror(session, new GameSessionResource.MirrorInput(mirrorDevice, annaId,
                "hunter", null));
        long mirrorId = mirror.get("id").asLong();
        sessionsApi.addGroup(session, new GameSessionResource.GroupInput((long) group(), "player", null));
        JsonNode rows = sessionsApi.resources(session);
        assertEquals(1, rows.get("mirrors").size());
        assertEquals(1, rows.get("groups").size());
        assertEquals("retiring", sessionsApi.retireResource(session, "mirrors", mirrorId).get("state").asText());
        assertEquals("active", sessionsApi.reactivateResource(session, "mirrors", mirrorId).get("state").asText());
        long replacement = device();
        assertEquals(replacement, sessionsApi.rebindResource(session, "mirrors", mirrorId,
                new GameSessionResource.RebindInput(replacement)).get("deviceId").asLong());
        sessionsApi.retireResource(session, "mirrors", mirrorId);
        assertEquals(204, sessionsApi.removeResource(session, "mirrors", mirrorId).getStatus());
        assertCode(404, () -> sessionsApi.retireResource(session, "geofences", 1));

        // The setup: a dry run changes nothing, 422 lists the broken rules, incomplete requests answer 400.
        JsonNode setup = sessionsApi.setup(session);
        var place = new GameSetup.Place(null, "player", 90, " ", null);
        var update = new GameSetup.Update(setup.get("revision").asLong(),
                Map.of("player", "Reds", "supporter", "Greens", "hunter", "Blues"), List.of(), List.of(place));
        Response unnamed = sessionsApi.updateSetup(session, false, update);
        assertEquals(422, unnamed.getStatus());
        assertEquals("missingName", ((JsonNode) unnamed.getEntity()).get("errors").get(0).get("code").asText());
        Response rehearsed = sessionsApi.updateSetup(session, true, new GameSetup.Update(update.expectedRevision(),
                update.groups(), List.of(), List.of(new GameSetup.Place(null, "player", 90, "Zoe", null))));
        assertEquals(200, rehearsed.getStatus());
        assertEquals("Reds", ((JsonNode) rehearsed.getEntity()).get("groups").get("player").asText());
        assertEquals(setup, sessionsApi.setup(session));
        assertCode(400, () -> sessionsApi.updateSetup(session, false, null));
        assertCode(400, () -> sessionsApi.updateSetup(session, false,
                new GameSetup.Update(null, update.groups(), List.of(), List.of(place))));

        // Documents, checkpoints, timetable and logs.
        // The device list: revision 0 without one, 422 with every failing row, the stored (trimmed) list.
        JsonNode emptyList = sessionsApi.deviceList(session);
        assertEquals(0, emptyList.get("revision").asLong());
        assertTrue(emptyList.get("updatedAt").isNull());
        assertEquals(0, emptyList.get("document").get("devices").size());
        Response refused = sessionsApi.updateDeviceList(session, new GameSessionResource.DocumentUpdate(0L, null,
                json("{\"devices\": [{\"name\": \"Hugo\", \"deviceIdentifier\": \"h-1\", \"role\": \"hunter\","
                        + " \"roleNumber\": 0}]}")));
        assertEquals(422, refused.getStatus());
        JsonNode refusal = (JsonNode) refused.getEntity();
        assertEquals("The device list was rejected", refusal.get("message").asText());
        assertEquals(List.of("invalidRoleNumber", "noPlayer"), refusal.get("errors").findValuesAsText("code"));
        assertEquals(0, refusal.get("errors").get(0).get("index").asInt());
        assertTrue(refusal.get("errors").get(1).get("index").isNull());
        JsonNode devices = json("{\"devices\": [{\"name\": \" Anna \", \"deviceIdentifier\": \"a-1\","
                + " \"role\": \"player\", \"roleNumber\": 1}]}");
        Response stored = sessionsApi.updateDeviceList(session, new GameSessionResource.DocumentUpdate(0L, null,
                devices));
        assertEquals(200, stored.getStatus());
        assertEquals(1, ((JsonNode) stored.getEntity()).get("revision").asLong());
        assertEquals("Anna", sessionsApi.deviceList(session).get("document").get("devices").get(0).get("name")
                .asText());
        assertEquals(clock.instant().toString(), sessionsApi.deviceList(session).get("updatedAt").asText());
        assertCode(400, () -> sessionsApi.updateDeviceList(session, new GameSessionResource.DocumentUpdate(null,
                null, devices)));
        assertCode(400, () -> sessionsApi.updateDeviceList(session, new GameSessionResource.DocumentUpdate(1L,
                null, json("{\"rows\": []}"))));
        assertCode(409, () -> sessionsApi.updateDeviceList(session, new GameSessionResource.DocumentUpdate(0L,
                null, json("{\"devices\": [{\"name\": \"Ben\", \"deviceIdentifier\": \"b-1\","
                        + " \"role\": \"player\", \"roleNumber\": 2}]}"))));
        assertEquals(1, sessionsApi.updateCredentials(session, new GameSessionResource.DocumentUpdate(0L, 1,
                json("{\"base\": \"secret\"}"))).revision());
        assertEquals("secret", ((JsonNode) sessionsApi.credentials(session).getEntity()).path("document")
                .path("base").asText());
        JsonNode checkpoint = sessionsApi.putCheckpoint(session, "monitoring",
                new GameSessionResource.DocumentUpdate(0L, 1, json("{\"cursor\": 1}")));
        assertEquals(T0.plus(Duration.ofMinutes(1)).toString(), checkpoint.get("updatedAt").asText());
        assertEquals(1, sessionsApi.checkpoints(session).size());
        assertEquals(1, sessionsApi.checkpoint(session, "monitoring").get("revision").asLong());
        assertEquals(204, sessionsApi.deleteCheckpoint(session, "monitoring").getStatus());
        assertEquals(0, sessionsApi.checkpoint(session, "monitoring").get("revision").asLong());
        String at = T0.plus(Duration.ofHours(1)).toString();
        var changeSet = new GameTimetableService.ChangeSet("change-api-1", 0L, List.of(
                new GameTimetableService.Change(GameTimetableService.ADD_PARTICIPANT, null, null, null, null, annaId,
                        null, null, null),
                new GameTimetableService.Change(GameTimetableService.ADD_SLOT, "first", null, at,
                        Map.of(Long.toString(annaId), " 2h "), null, null, null, null)));
        Response changed = sessionsApi.timetableChanges(session, changeSet);
        assertEquals(200, changed.getStatus());
        assertEquals(1, ((JsonNode) changed.getEntity()).get("revision").asLong());
        long slot = ((JsonNode) changed.getEntity()).get("slots").get("first").asLong();
        JsonNode timetable = sessionsApi.timetable(session);
        assertEquals(slot, timetable.get("slots").get(0).get("id").asLong());
        assertEquals("2H", timetable.get("slots").get(0).get("entries").get(0).get("content").asText());
        assertEquals(annaId, timetable.get("participants").get(0).get("memberId").asLong());
        assertEquals("stopped", timetable.get("execution").get("gameState").asText());
        assertFalse(timetable.get("slots").get(0).get("entries").get(0).has("effect"));
        // The operator read adds the effect of a break (or a fake joker) on a cell; the revision stays.
        Instant breakStart = clock.instant();
        long pause = insert("INSERT INTO tc_game_breaks (gamesessionid, memberid, state, startedat, deadline,"
                + " durationseconds, plannedby, activememberid) VALUES (?, ?, 'active', ?, ?, 7200, 'operator', ?)",
                session, annaId,
                breakStart, T0.plus(Duration.ofHours(2)), annaId);
        JsonNode effect = sessionsApi.timetable(session).get("slots").get(0).get("entries").get(0).get("effect");
        assertEquals(json("{\"fakeJoker\": null, \"break\": {\"breakId\": " + pause + ", \"state\": \"active\","
                + " \"from\": \"" + breakStart + "\", \"until\": \"" + T0.plus(Duration.ofHours(2))
                + "\", \"estimated\": false}, \"real\": [], \"fake\": [], \"withheld\": [\"hunters\"],"
                + " \"latitude\": null, \"longitude\": null}").toString(), effect.toString());
        assertEquals(1, sessionsApi.timetable(session).get("revision").asLong());
        execute("DELETE FROM tc_game_breaks WHERE id = ?", pause);
        // A retry answers the recorded result; a rejection lists the failing changes (422).
        assertEquals(1, ((JsonNode) sessionsApi.timetableChanges(session, changeSet).getEntity()).get("revision")
                .asLong());
        Response rejected = sessionsApi.timetableChanges(session, new GameTimetableService.ChangeSet(
                "change-api-2", 1L, List.of(new GameTimetableService.Change(GameTimetableService.SET_CELL, null, slot,
                        null, null, annaId, "2Q", null, null))));
        assertEquals(422, rejected.getStatus());
        assertEquals("invalidInstruction", ((JsonNode) rejected.getEntity()).get("errors").get(0).get("code")
                .asText());
        assertTrue(sessionsApi.timetableExecution(session, new GameSessionResource.TimetableExecution(true))
                .get("enabled").asBoolean());
        assertCode(400, () -> sessionsApi.timetableExecution(session,
                new GameSessionResource.TimetableExecution(null)));
        sessionsApi.appendLogs(session, new GameSessionResource.LogAppend(List.of(
                entry("api:1", "speedhunt", T0.toString(), "Started"))));
        JsonNode logs = sessionsApi.logs(session, null, 0, "speedhunt", false);
        assertEquals("Started", logs.get("items").get(0).get("message").asText());
        assertEquals("tool", logs.get("items").get(0).get("source").asText());
        assertEquals("api:1", logs.get("items").get(0).get("key").asText());
        assertEquals("test.line", logs.get("items").get(0).get("data").get("type").asText());
        assertEquals(T0.toString(), logs.get("items").get(0).get("occurredAt").asText());

        // The snapshot carries the aggregate revision and ISO-8601 times.
        JsonNode snapshot = (JsonNode) sessionsApi.snapshot(session).getEntity();
        assertEquals(sessions.get(session).revision(), snapshot.get("revision").asLong());
        assertEquals(clock.instant().toString(), snapshot.get("readAt").asText());
        assertEquals(2, snapshot.get("members").size());
        assertEquals("no-store", sessionsApi.snapshot(session).getHeaderString("Cache-Control"));

        // Retirement: another role is another member, which takes over the account.
        sessionsApi.retire(session, annaId);
        JsonNode supporter = sessionsApi.plan(session, new GameSessionResource.MemberInput("supporter", null,
                "Anna S"));
        assertEquals(annaUser, sessionsApi.bindAccount(session, supporter.get("id").asLong(),
                new GameSessionResource.AccountInput((long) annaUser)).get("userId").asLong());
        JsonNode retired = sessionsApi.members(session).get(0);
        assertEquals(annaId, retired.get("id").asLong());
        assertEquals("retired", retired.get("state").asText());
        sessionsApi.retire(session, hunter.get("id").asLong());
        assertEquals(204, sessionsApi.delete(session).getStatus());
        assertCode(404, () -> sessionsApi.get(session));
    }

    @Test
    void operatorsManageThePlayingFieldsOfASession() throws Exception {
        long session = session(SETTINGS);
        GameMember anna = bound(session, "player");
        long zone = polygon("Zone " + UUID.randomUUID(), 47);
        long unused = polygon("Unused " + UUID.randomUUID(), 48);
        JsonNode before = sessionsApi.playingFields(session);
        assertEquals(session, before.get("gameSessionId").asLong());
        assertEquals(0, before.get("fields").size());
        assertTrue(before.get("available").findValues("geofenceId").stream().anyMatch(id -> id.asLong() == zone));

        String activeAt = T0.plus(Duration.ofHours(2)).toString();
        JsonNode taken = sessionsApi.updatePlayingField(session, zone, new GamePlayingFieldService.Input(0L,
                List.of("supporter", "player"), List.of("hunter"), null, activeAt, null, null, null));
        JsonNode shown = sessionsApi.changePlayingFieldState(session, zone,
                new GamePlayingFieldService.StateInput(1L, "shown"));
        assertEquals("hidden", taken.path("fields").get(0).get("state").asText());
        JsonNode field = shown.path("fields").get(0);
        assertEquals(json("{\"id\": " + field.get("id") + ", \"gameSessionId\": " + session + ", \"geofenceId\": "
                + zone + ", \"revision\": 2, \"name\": " + field.get("name") + ", \"area\": \"" + square(47)
                + "\", \"applies\": [\"player\", \"supporter\"], \"sees\": [\"hunter\"], \"state\": \"shown\","
                + " \"showAt\": null, \"activeAt\": \"" + activeAt + "\", \"shownAt\": \"" + T0
                + "\", \"activatedAt\": null, \"appliesSince\": null, \"remindedAt\": null}"), json(field.toString()));
        assertFalse(shown.get("available").findValues("geofenceId").stream().anyMatch(id -> id.asLong() == zone));
        assertEquals(shown.get("fields"),
                ((JsonNode) sessionsApi.snapshot(session).getEntity()).get("playingFields"));

        assertCode(400, () -> sessionsApi.updatePlayingField(session, zone, null));
        assertCode(400, () -> sessionsApi.changePlayingFieldState(session, zone,
                new GamePlayingFieldService.StateInput(null, "active")));
        assertEquals(204, sessionsApi.deletePlayingField(session, unused, 0).getStatus());
        assertCode(409, () -> sessionsApi.deletePlayingField(session, zone, 0));

        caller = anna.userId();
        assertEquals(activeAt, statusApi.status().path("status").path("nextField").path("activeAt").asText());
        assertCode(403, () -> sessionsApi.playingFields(session));
        assertCode(403, () -> sessionsApi.updatePlayingField(session, zone,
                new GamePlayingFieldService.Input(2L, null, null, null, null, null, null, null)));
        assertCode(403, () -> sessionsApi.changePlayingFieldState(session, zone,
                new GamePlayingFieldService.StateInput(2L, "hidden")));
        assertCode(403, () -> sessionsApi.deletePlayingField(session, zone, 2));
    }

    @Test
    void anUnfinishedResetAsksForTheSameCallAgain() throws Exception {
        String resetId = UUID.randomUUID().toString();
        GameResetService resets = mock(GameResetService.class);
        when(resets.reset(5, resetId, operator)).thenReturn(new GameResetService.Result(2, null))
                .thenReturn(new GameResetService.Result(0, new GameNotificationService.State(5, resetId, T0, 1)));
        services.addFirst(resets);
        GameSessionResource api = wire(new GameSessionResource() {
            @Override
            protected long getUserId() {
                return caller;
            }
        });
        services.removeFirst();

        Response unfinished = api.reset(5, new GameSessionResource.GameReset(resetId));
        assertEquals(202, unfinished.getStatus());
        assertEquals(new GameSessionResource.Remaining(2), unfinished.getEntity());
        Response finished = api.reset(5, new GameSessionResource.GameReset(resetId));
        assertEquals(200, finished.getStatus());
        assertEquals(resetId, ((JsonNode) finished.getEntity()).get("generation").asText());
        assertCode(400, () -> api.reset(5, new GameSessionResource.GameReset(null)));
    }

    @Test
    void onlyOperatorsUseTheOperatorEndpoints() throws Exception {
        Game game = game();
        as(game.anna());
        long session = game.session();
        List<Executable> calls = List.of(sessionsApi::capabilities, sessionsApi::list,
                () -> sessionsApi.get(session), () -> sessionsApi.snapshot(session),
                () -> sessionsApi.members(session), () -> sessionsApi.jokerOverview(session),
                () -> sessionsApi.listRequests(session, null, 0), () -> sessionsApi.timetable(session),
                () -> sessionsApi.reset(session, new GameSessionResource.GameReset(UUID.randomUUID().toString())),
                () -> sessionsApi.credentials(session), () -> sessionsApi.logs(session, null, 0, null, false),
                () -> grant(session, game.anna(), GameJokerRepository.FAKE_PING, 1),
                () -> deliver(session, List.of(), ping(game.anna(), 1)),
                () -> notificationsApi.initialize(session),
                () -> proximityApi.get(session), () -> proximityApi.reset(session));
        for (Executable call : calls) {
            assertCode(403, call);
        }
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_speedhunts WHERE gamesessionid = ?", session));
    }

    @Test
    void effectsRequestsAndJokersGoThroughTheFencedEndpoints() throws Exception {
        Game game = game();
        long session = game.session();
        JsonNode pool = grant(session, null, GameJokerRepository.SPEEDHUNT, 2);
        assertTrue(pool.get("memberId").isNull());
        assertEquals(2, pool.get("available").asInt());
        grant(session, game.anna(), GameJokerRepository.BREAK, 1);
        JsonNode planned = sessionsApi.planBreak(session, new GameSessionResource.BreakPlan(game.anna().id(),
                T0.plus(Duration.ofHours(1)).toString(), null, false));
        assertEquals("plannedBreak", planned.get("use").asText());
        assertEquals(T0.plus(Duration.ofHours(1)).toString(), planned.path("plannedBreak").path("startsAt").asText());
        assertEquals(600, planned.get("durationSeconds").asInt());
        // The ledger names durations: break entries in seconds, untimed ones as null.
        JsonNode ledger = sessionsApi.jokerLedger(session, 0);
        assertEquals(600, ledger.get(0).get("durationSeconds").asInt());
        assertTrue(ledger.findValues("durationSeconds").stream().anyMatch(JsonNode::isNull));

        // A delivery needs the epoch the fence admitted; without one it is refused before anything happens.
        assertCode(423, () -> sessionsApi.applyEffects(session, null, new GameEffectsService.Delivery(
                "api-unfenced-1", List.of(ping(game.anna(), 1)), null, null, null, null, null, null)));
        JsonNode outcome = deliver(session, List.of(), ping(game.anna(), 1));
        assertEquals(EPOCH, outcome.get("epoch").asLong());
        assertEquals("real", outcome.get("operations").get(0).get("source").asText());

        // A hunter's request is decided, claimed under the epoch and completed in a delivery.
        as(game.hunter());
        long revision = memberRevision(game.carl().id());
        JsonNode request = requestsApi.submit(new GameRequestService.Submission(GameRequest.STATIC_PING,
                game.carl().id(), revision, null));
        long requestId = request.get("id").asLong();
        assertEquals("Supporter 1", request.get("targetLabel").asText());
        asOperator();
        assertEquals(1, sessionsApi.listRequests(session, null, 0).size());
        sessionsApi.decideRequest(session, requestId, new GameSessionResource.RequestDecision("approve", null, null,
                null));
        assertCode(423, () -> sessionsApi.claimRequest(session, requestId, null));
        assertEquals("executing", sessionsApi.claimRequest(session, requestId, HEADER).get("status").asText());
        // The request's ping is an intent: its completion commits with the positions the server writes.
        trackerPosition(game.carl().trackerId(), 47.0, 8.0, T0.minusSeconds(5));
        resources.addMirror(session, device(), game.carl().id(), "hunter", null);
        JsonNode pinged = sessionsApi.applyEffects(session, HEADER, new GameEffectsService.Delivery("api-delivery-"
                + ++deliveries, List.of(), List.of(new GamePingEngine.Intent(GamePingEngine.SPEEDHUNT,
                        game.carl().id(), null, List.of("hunters"), null, null, null,
                        new GamePingEngine.Effects(List.of(ping(game.carl(), 1)), List.of(
                                new GameRequestService.Completion(requestId, GameRequest.SUCCEEDED, null, null)),
                                null),
                        new GamePingEngine.Effects(List.of(new GameOperation.PingFailed(game.carl().id(), null)),
                                List.of(new GameRequestService.Completion(requestId, GameRequest.FAILED, null,
                                        null)), null))), null, null, null, null, null));
        JsonNode pingOutcome = pinged.get("pings").get(0);
        assertEquals("sent", pingOutcome.get("status").asText());
        assertEquals("succeeded", pingOutcome.get("requests").get(0).get("status").asText());
        assertEquals(1, pingOutcome.get("positions").size());
        assertFalse(pinged.has("positions"));
        assertEquals(pingOutcome, sessionsApi.effectsOutcome(session, pinged.get("deliveryId").asText())
                .get("pings").get(0));
        assertEquals(0, sessionsApi.listRequests(session, null, 0).size());
        assertEquals(1, sessionsApi.listRequests(session, "all", 0).size());

        JsonNode overview = sessionsApi.jokerOverview(session);
        assertTrue(overview.get("inventories").size() > 0);
        assertTrue(sessionsApi.jokerLedger(session, 0).size() > 0);
        assertEquals(List.of(), reconcile(session));
        JsonNode snapshot = (JsonNode) sessionsApi.snapshot(session).getEntity();
        assertEquals(2, snapshot.path("state").path("runs").size());
        assertTrue(snapshot.path("state").path("relays").isArray());
        assertEquals("running", snapshot.path("game").path("state").asText());
        assertEquals("running", sessionsApi.state(session).path("state").asText());
    }

    // Members -----------------------------------------------------------------------------------------------

    private static GamePingEngine.Intent speedhunt(GameMember target, int number) {
        return new GamePingEngine.Intent(GamePingEngine.SPEEDHUNT, target.id(), null, List.of("hunters"), null, null,
                null, new GamePingEngine.Effects(List.of(ping(target, number)), null, null), null);
    }

    @Test
    void playersAndSupportersReadTheirOwnPingsWithoutSpeedhuntPings() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 2);
        for (GameMember member : List.of(game.anna(), game.ben(), game.carl())) {
            resources.addMirror(session, device(), member.id(), "hunter", null);
            trackerPosition(member.trackerId(), 47.1, 8.5, T0.minusSeconds(2));
        }
        List<GamePingEngine.Intent> intents = new ArrayList<>();
        for (GameMember member : List.of(game.anna(), game.carl())) {
            intents.add(new GamePingEngine.Intent(GamePingEngine.MANUAL, member.id(), null, List.of("hunters"), null,
                    null, null, null, null));
            intents.add(new GamePingEngine.Intent(GamePingEngine.TIMETABLE, member.id(), null, null,
                    new GamePingEngine.Fake(46.0, 7.0, List.of("hunters")), null, null, null, null));
        }
        for (List<GamePingEngine.Intent> pings : List.of(List.of(speedhunt(game.anna(), 1)), intents)) {
            sessionsApi.applyEffects(session, HEADER, new GameEffectsService.Delivery("own-pings-" + ++deliveries,
                    List.of(), pings, null, null, null, null, null));
        }

        String place = "\"audiences\": [\"hunters\"], \"sentAt\": \"" + T0 + "\", \"fixTime\": ";
        String real = "{" + place + "\"" + T0.minusSeconds(2) + "\", \"latitude\": 47.1, \"longitude\": 8.5}";
        String fake = place + "\"" + T0 + "\", \"latitude\": 46.0, \"longitude\": 7.0, \"fake\": true";
        for (GameMember member : List.of(game.anna(), game.carl())) {
            as(member);
            Response response = statusApi.sent(null, null);
            assertEquals("no-store", response.getHeaderString("Cache-Control"));
            assertEquals(mapper.readTree("{\"gameSessionId\": " + session + ", \"memberId\": " + member.id()
                    + ", \"serverTime\": \"" + T0 + "\", \"latest\": [{\"kind\": \"silenthunt\", " + fake + "}],"
                    + " \"entries\": [{\"kind\": \"manual\", \"live\": false, \"startedAt\": \"" + T0
                    + "\", \"places\": [" + real + "]}, {\"kind\": \"silenthunt\", \"live\": false, \"startedAt\": \""
                    + T0 + "\", \"places\": [{" + fake + "}]}], \"more\": false}"),
                    mapper.readTree(response.getEntity().toString()));
            response = statusApi.sentPositions(T0.toString(), T0.toString());
            assertEquals("no-store", response.getHeaderString("Cache-Control"));
            JsonNode track = (JsonNode) response.getEntity();
            assertEquals(Set.of("positions"), Set.copyOf(names(track)));
            assertEquals(2, track.get("positions").size());
            assertFalse(track.toString().contains("speedhunt"));
        }
        as(game.ben());
        assertEquals(0, ((JsonNode) statusApi.sent(null, null).getEntity()).get("entries").size());
        assertCode(400, () -> statusApi.sent(null, 101));
        assertCode(400, () -> statusApi.sentPositions(null, null));
        Set<String> refusals = new HashSet<>();
        for (long user : List.of(game.hunter().userId(), game.spectator().userId(), operator)) {
            caller = user;
            for (Executable call : List.<Executable>of(() -> statusApi.sent(null, null),
                    () -> statusApi.sentPositions(null, null))) {
                WebApplicationException refused = assertThrows(WebApplicationException.class, call);
                assertEquals(403, refused.getResponse().getStatus());
                refusals.add(refused.getMessage());
            }
        }
        assertEquals(1, refusals.size());
    }

    private static List<String> names(JsonNode node) {
        List<String> result = new ArrayList<>();
        node.fieldNames().forEachRemaining(result::add);
        return result;
    }

    @Test
    void membersGetTheirRoleProjectionAndATargetLooksLikeANonTarget() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 2);
        deliver(session, List.of(), ping(game.anna(), 1));

        as(game.anna());
        JsonNode anna = statusApi.status();
        as(game.ben());
        JsonNode ben = statusApi.status();
        assertEquals(observable(anna), observable(ben));
        assertEquals(game.ben().id(), ben.get("memberId").asLong());
        assertEquals("player", ben.get("role").asText());
        assertTrue(ben.get("running").asBoolean());
        assertEquals(T0.toString(), ben.get("serverTime").asText());
        assertTrue(ben.get("hash").asText().matches("[0-9a-f]{32}"));
        assertTrue(ben.path("status").path("speedhunt").path("active").asBoolean());
        assertFalse(ben.path("status").path("break").path("active").asBoolean());
        assertEquals(3, ben.path("status").path("participantOverview").size());
        assertNoPrivateFields(anna);
        as(game.carl());
        assertNoPrivateFields(statusApi.status());
        assertEquals(observable(anna).get("status"), observable(statusApi.status()).get("status"));

        as(game.hunter());
        JsonNode hunter = statusApi.status();
        JsonNode participant = hunter.path("status").path("participants").get(0);
        assertEquals("Player 1", participant.get("name").asText());
        assertEquals(memberRevision(game.anna().id()), participant.path("speedhunt").path("revision").asLong());
        assertFalse(participant.has("trackerId"));
        assertEquals(game.anna().id(), hunter.path("status").path("lastSpeedhuntMemberId").asLong());
        as(game.spectator());
        JsonNode spectator = statusApi.status();
        assertEquals(game.anna().trackerId(), spectator.path("status").path("participants").get(0)
                .get("trackerId").asLong());
        assertEquals(0, spectator.path("status").path("liveShares").size());

        // Anonymous progress: members of the running session and administrators.
        as(game.anna());
        JsonNode progress = (JsonNode) statusApi.speedhunt().getEntity();
        assertEquals(1, progress.get("pingCount").asInt());
        assertFalse(progress.has("pingHistory"));
        asOperator();
        assertEquals(progress, statusApi.speedhunt().getEntity());
        assertCode(403, statusApi::speedhuntHistory);
        as(game.anna());
        JsonNode history = (JsonNode) statusApi.speedhuntHistory().getEntity();
        as(game.hunter());
        assertEquals(history, statusApi.speedhuntHistory().getEntity());
        assertNoPrivateFields(history);
        assertEquals(T0.toString(), history.path("runs").get(0).path("pings").get(0).path("sentAt").asText());

        // The own tracker is part of the answer.
        assertEquals(game.anna().trackerId(), anna.get("trackerId").asLong());

        // Accounts outside every game get 403 from every member endpoint.
        caller = user();
        for (Executable call : List.<Executable>of(statusApi::status, statusApi::speedhunt,
                () -> statusApi.sent(null, null), () -> statusApi.sentPositions(null, null),
                statusApi::speedhuntHistory, () -> requestsApi.list(0), jokersApi::own, timetableApi::timetable,
                () -> notificationsApi.list(null, null, null, 0), proximityApi::circles, proximityApi::access,
                () -> notificationsApi.shown(new GameNotificationResource.ShownRequest("alert", "phone")))) {
            assertCode(403, call);
        }
    }

    @Test
    void theAppAndItsPhonesHaveTheDocumentedShapes() throws Exception {
        long session = session(SETTINGS);
        GameMember anna = bound(session, "player");
        GameApp.Phone phone = new GameApp.Phone("phone-1", "Pixel", "android", "1.0", Map.of("locationAlways", true,
                "locationPrecise", true, "notifications", true, "push", false, "battery", true, "backgroundRefresh", true,
                "powerSavingOff", true), 80);
        as(anna);
        JsonNode config = (JsonNode) appApi.config(null).getEntity();
        assertEquals("open", config.get("phase").asText());
        assertEquals(session, config.at("/session/id").asLong());
        assertEquals(anna.id(), config.at("/member/id").asLong());
        assertTrue(config.get("sends").asBoolean());
        assertTrue(config.get("positionUrl").isNull());
        assertFalse(config.get("phoneReady").asBoolean());
        Response answer = appApi.ready(phone);
        assertEquals("no-store", answer.getHeaderString("Cache-Control"));
        assertTrue(((JsonNode) answer.getEntity()).get("key").asText().startsWith("mhk_"));
        assertEquals(204, appApi.status(phone).getStatus());
        assertCode(400, () -> appApi.ready(null));
        assertCode(403, () -> sessionsApi.ready(session));
        assertCode(403, () -> sessionsApi.simulationKeys(session,
                new GameSessionResource.SimulationRequest(List.of(anna.id()))));
        asOperator();
        JsonNode ready = ((JsonNode) sessionsApi.ready(session).getEntity()).get(0);
        assertEquals("incomplete", ready.get("state").asText());
        assertEquals("[\"push\"]", ready.get("missing").toString());
        assertEquals(T0.toString(), ready.get("readyAt").asText());
        assertCode(409, () -> sessionsApi.simulationKeys(session,
                new GameSessionResource.SimulationRequest(List.of(anna.id()))));
        clock.advance(Duration.ofMinutes(10));
        JsonNode key = ((JsonNode) sessionsApi.simulationKeys(session,
                new GameSessionResource.SimulationRequest(List.of(anna.id()))).getEntity()).get(0);
        assertEquals(anna.id(), key.get("memberId").asLong());
        caller = user();
        assertEquals("none", ((JsonNode) appApi.config(null).getEntity()).get("phase").asText());
        assertCode(403, () -> appApi.ready(phone));
        assertCode(403, () -> appApi.status(phone));
    }

    @Test
    void openingAndClosingHaveTheApi26Shapes() throws Exception {
        long session = prepared(SETTINGS);
        GameMember anna = bound(session, "player");
        long stranger = user();
        List<Executable> calls = List.of(statusApi::status, statusApi::speedhunt, () -> statusApi.sent(null, null),
                () -> statusApi.sentPositions(null, null), statusApi::speedhuntHistory, () -> requestsApi.list(0),
                jokersApi::own, timetableApi::timetable, transportApi::own,
                () -> notificationsApi.list(null, null, null, 0), proximityApi::circles, proximityApi::access);
        // An account of a prepared session gets the answers of one that is in none.
        for (Executable call : calls) {
            caller = stranger;
            var expected = assertThrows(WebApplicationException.class, call);
            assertEquals(403, expected.getResponse().getStatus());
            as(anna);
            var actual = assertThrows(WebApplicationException.class, call);
            assertEquals(403, actual.getResponse().getStatus());
            assertEquals(expected.getMessage(), actual.getMessage());
            assertEquals(expected.getResponse().getEntity(), actual.getResponse().getEntity());
        }
        assertCode(403, () -> sessionsApi.open(session));
        assertCode(403, () -> sessionsApi.close(session));

        asOperator();
        JsonNode opened = sessionsApi.open(session);
        assertEquals("open", opened.get("phase").asText());
        assertEquals(T0.toString(), opened.get("openedAt").asText());
        assertTrue(opened.get("closedAt").isNull());
        as(anna);
        assertEquals(session, statusApi.status().get("gameSessionId").asLong());
        asOperator();
        clock.advance(Duration.ofMinutes(5));
        JsonNode closed = sessionsApi.close(session);
        assertEquals("closed", closed.get("phase").asText());
        assertEquals(T0.toString(), closed.get("openedAt").asText());
        assertEquals(clock.instant().toString(), closed.get("closedAt").asText());
        as(anna);
        JsonNode over = mapper.valueToTree(assertThrows(WebApplicationException.class, statusApi::status)
                .getResponse().getEntity());
        String name = closed.get("name").asText();
        assertEquals(json("{\"message\": \"" + name + " is over\", \"messageDe\": \"" + name + " ist vorbei\","
                + " \"code\": \"closed\", \"sessionName\": \"" + name + "\", \"closedAt\": \""
                + clock.instant() + "\"}"), over);
    }

    @Test
    void hunterProximityJokersHaveTheApi15Shapes() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, game.anna(), GameJokerRepository.HUNTER_PROXIMITY, 1);

        // Nobody's joker is on: the player's status says so, the spectator's list is empty, the own view is null.
        as(game.anna());
        assertEquals(json("{\"active\": false}"), statusApi.status().path("status").get("hunterProximity"));
        JsonNode own = jokersApi.own();
        assertTrue(own.has("hunterProximity"));
        assertTrue(own.get("hunterProximity").isNull());
        JsonNode inventory = own.get("inventories").get(4);
        assertEquals(GameJokerRepository.HUNTER_PROXIMITY, inventory.get("type").asText());
        assertEquals(900, inventory.get("durationSeconds").asInt());

        // A request carried out with hunterProximityStarted. Reservations name the duration of timed types and
        // null for untimed ones: the property is always present.
        JsonNode request = requestsApi.submit(new GameRequestService.Submission(GameRequest.HUNTER_PROXIMITY, null,
                null, null));
        assertEquals(900, request.path("parameters").path("durationSeconds").asInt());
        asOperator();
        grant(session, game.anna(), GameJokerRepository.HUNTER_POSITIONS, 1);
        as(game.anna());
        requestsApi.submit(new GameRequestService.Submission(GameRequest.HUNTER_POSITIONS, null, null, null));
        asOperator();
        Map<String, JsonNode> reservations = new java.util.HashMap<>();
        sessionsApi.jokerOverview(session).get("reservations").forEach(item -> reservations.put(
                item.get("type").asText(), item));
        assertEquals(900, reservations.get(GameJokerRepository.HUNTER_PROXIMITY).get("durationSeconds").asInt());
        JsonNode untimed = reservations.get(GameJokerRepository.HUNTER_POSITIONS);
        assertTrue(untimed.has("durationSeconds"));
        assertTrue(untimed.get("durationSeconds").isNull());
        long requestId = request.get("id").asLong();
        sessionsApi.claimRequest(session, requestId, HEADER);
        JsonNode outcome = deliver(session, List.of(new GameRequestService.Completion(requestId,
                GameRequest.SUCCEEDED, null, null)), new GameOperation.HunterProximityStarted(requestId));
        JsonNode result = outcome.get("operations").get(0);
        assertEquals(Set.of("index", "operation", "id", "status"), fieldNames(result));
        assertEquals("hunterProximityStarted", result.get("operation").asText());
        assertEquals("active", result.get("status").asText());
        long id = result.get("id").asLong();

        JsonNode joker = sessionsApi.jokerOverview(session).get("hunterProximity").get(0);
        assertEquals(Set.of("id", "memberId", "state", "startedAt", "deadline", "durationSeconds", "endedAt",
                "endReason", "requestId", "reservationId", "overAllocated"), fieldNames(joker));
        assertEquals(id, joker.get("id").asLong());
        assertEquals(game.anna().id(), joker.get("memberId").asLong());
        assertEquals("active", joker.get("state").asText());
        assertEquals(T0.toString(), joker.get("startedAt").asText());
        assertEquals(T0.plusSeconds(900).toString(), joker.get("deadline").asText());
        assertEquals(900, joker.get("durationSeconds").asInt());
        assertTrue(joker.get("endedAt").isNull());
        assertTrue(joker.get("endReason").isNull());
        assertEquals(requestId, joker.get("requestId").asLong());
        assertTrue(joker.get("reservationId").isIntegralNumber());
        assertFalse(joker.get("overAllocated").asBoolean());

        as(game.anna());
        JsonNode mine = jokersApi.own().get("hunterProximity");
        assertEquals(id, mine.get("id").asLong());
        assertFalse(mine.has("requestId"));
        assertFalse(mine.has("reservationId"));
        JsonNode status = statusApi.status().path("status").get("hunterProximity");
        assertEquals(json("{\"active\": true, \"startedAt\": \"" + T0 + "\", \"endsAt\": \""
                + T0.plusSeconds(900) + "\", \"radiusMeters\": 150, \"watching\": true}"), status);
        as(game.spectator());
        assertEquals(json("[{\"memberId\": " + game.anna().id() + ", \"startedAt\": \"" + T0
                + "\", \"endsAt\": \"" + T0.plusSeconds(900) + "\", \"radiusMeters\": 150,"
                + " \"watching\": true}]").toString(), statusApi.status().path("status").get("hunterProximity")
                .toString());
        as(game.hunter());
        assertFalse(statusApi.status().toString().contains("hunterProximity"));
        assertFalse(jokersApi.own().has("hunterProximity"));
        assertEquals(0, requestsApi.list(0).size());
        as(game.ben());
        assertEquals(json("{\"active\": false}"), statusApi.status().path("status").get("hunterProximity"));

        // The Tool publishes the hunters inside with the holder's monitoring row (§15.2); a row may say only that.
        asOperator();
        String lease = T0.plusSeconds(120).toString();
        String since = T0.minusSeconds(30).toString();
        for (var invalid : List.of(hunters(game.anna(), lease, -1, null), hunters(game.anna(), lease, 1001, since),
                hunters(game.anna(), lease, 1, null), hunters(game.anna(), lease, 0, since),
                hunters(game.anna(), lease, null, since), hunters(game.anna(), lease, 1, "2026-01-15T12:59:00+01:00"))) {
            assertCode(400, () -> publish(session, 0, List.of(), List.of(invalid)));
        }
        for (var invalid : List.of(
                new GameProximityService.MemberInput(game.anna().id(), null, null, null, null, lease, 0, null, null),
                new GameProximityService.MemberInput(game.anna().id(), null, null, GameProximityService.STALE, null,
                        lease, null, null, false))) {
            assertCode(400, () -> publish(session, 0, List.of(), List.of(invalid)));
        }
        JsonNode stored = publish(session, 0, List.of(), List.of(hunters(game.anna(), lease, 2, since)));
        JsonNode storedRow = stored.get("members").get(0);
        assertEquals(2, storedRow.get("huntersInside").asInt());
        assertEquals(since, storedRow.get("huntersInsideSince").asText());
        assertFalse(storedRow.get("huntersOutdated").asBoolean(true));
        as(game.anna());
        JsonNode inside = statusApi.status().path("status");
        assertEquals(json("{\"active\": true, \"startedAt\": \"" + T0 + "\", \"endsAt\": \""
                + T0.plusSeconds(900) + "\", \"radiusMeters\": 150, \"watching\": true, \"huntersInside\": 2,"
                + " \"huntersInsideSince\": \"" + since + "\"}"), inside.get("hunterProximity"));
        assertFalse(inside.has("monitoring"), "a row that only counts hunters is no monitoring state");
        as(game.spectator());
        JsonNode watched = statusApi.status().path("status");
        assertEquals(json("[{\"memberId\": " + game.anna().id() + ", \"startedAt\": \"" + T0
                + "\", \"endsAt\": \"" + T0.plusSeconds(900) + "\", \"radiusMeters\": 150, \"watching\": true,"
                + " \"huntersInside\": 2, \"huntersInsideSince\": \"" + since + "\"}]").toString(),
                watched.get("hunterProximity").toString());
        assertEquals(0, watched.get("monitoring").size());
        as(game.hunter());
        assertFalse(statusApi.status().toString().contains("hunters"));
        // Old locations of the holder and a hunter: still watched, with the warning for holder and spectators.
        asOperator();
        JsonNode old = publish(session, 1, List.of(), List.of(new GameProximityService.MemberInput(game.anna().id(),
                null, null, GameProximityService.STALE, since, lease, 0, null, true)));
        assertTrue(old.get("members").get(0).get("huntersOutdated").asBoolean());
        as(game.anna());
        assertEquals(json("{\"active\": true, \"startedAt\": \"" + T0 + "\", \"endsAt\": \""
                + T0.plusSeconds(900) + "\", \"radiusMeters\": 150, \"watching\": true, \"huntersInside\": 0,"
                + " \"outdated\": \"both\"}"), statusApi.status().path("status").get("hunterProximity"));
        as(game.spectator());
        assertEquals("both", statusApi.status().path("status").get("hunterProximity").get(0).get("outdated").asText());
        as(game.hunter());
        assertFalse(statusApi.status().toString().contains("outdated"));
        asOperator();
        publish(session, 2, List.of(), List.of(hunters(game.anna(), lease, 0, null)));
        as(game.anna());
        assertEquals(json("{\"active\": true, \"startedAt\": \"" + T0 + "\", \"endsAt\": \""
                + T0.plusSeconds(900) + "\", \"radiusMeters\": 150, \"watching\": true, \"huntersInside\": 0}"),
                statusApi.status().path("status").get("hunterProximity"));
        // The purge runs across sessions: leave nothing behind for the other cases.
        asOperator();
        proximityApi.reset(session);

        // The operator's start and stop.
        asOperator();
        assertCode(409, () -> sessionsApi.startHunterProximity(session,
                new GameSessionResource.HunterProximityStart(game.anna().id(), null, true)));
        assertCode(400, () -> sessionsApi.startHunterProximity(session,
                new GameSessionResource.HunterProximityStart(null, null, true)));
        JsonNode started = sessionsApi.startHunterProximity(session,
                new GameSessionResource.HunterProximityStart(game.ben().id(), 600, true));
        assertEquals("active", started.get("state").asText());
        assertEquals(600, started.get("durationSeconds").asInt());
        assertTrue(started.get("requestId").isNull());
        assertTrue(started.get("overAllocated").asBoolean());
        clock.advance(Duration.ofSeconds(30));
        JsonNode stopped = sessionsApi.stopHunterProximity(session, started.get("id").asLong());
        assertEquals("ended", stopped.get("state").asText());
        assertEquals("stopped", stopped.get("endReason").asText());
        assertEquals(T0.plusSeconds(30).toString(), stopped.get("endedAt").asText());
        assertCode(409, () -> sessionsApi.stopHunterProximity(session, started.get("id").asLong()));
        assertEquals(2, sessionsApi.jokerOverview(session).get("hunterProximity").size());
        assertEquals(List.of(), reconcile(session));
    }

    @Test
    void operatorsStopBreaksAndChangeLengthsWithTheApi16Shapes() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, game.anna(), GameJokerRepository.BREAK, 2);
        asOperator();

        // A planned break: its length changes from its planned start, its joker keeps its duration.
        JsonNode plan = sessionsApi.planBreak(session, new GameSessionResource.BreakPlan(game.anna().id(),
                T0.plusSeconds(3600).toString(), null, false));
        long planned = plan.get("plannedBreak").get("breakId").asLong();
        assertEquals(600, plan.get("plannedBreak").get("durationSeconds").asInt());
        JsonNode changed = sessionsApi.changeBreakDuration(session, planned,
                new GameSessionResource.DurationChange(1200));
        assertEquals(Set.of("id", "memberId", "state", "plannedStart", "startedAt", "deadline", "endedAt",
                "plannedBy", "requestId", "reservationId", "durationSeconds"), fieldNames(changed));
        assertEquals(planned, changed.get("id").asLong());
        assertEquals("planned", changed.get("state").asText());
        assertEquals(T0.plusSeconds(3600).toString(), changed.get("plannedStart").asText());
        assertEquals(1200, changed.get("durationSeconds").asInt());
        assertTrue(changed.get("deadline").isNull());
        JsonNode reservation = sessionsApi.jokerOverview(session).get("reservations").get(0);
        assertEquals(600, reservation.get("durationSeconds").asInt(), "the joker keeps its duration");
        assertEquals(1200, reservation.get("plannedBreak").get("durationSeconds").asInt());
        as(game.anna());
        assertEquals(1200, statusApi.status().path("status").get("plannedBreaks").get(0).get("durationSeconds")
                .asInt());
        asOperator();
        assertCode(409, () -> sessionsApi.stopBreak(session, planned));
        assertCode(400, () -> sessionsApi.changeBreakDuration(session, planned,
                new GameSessionResource.DurationChange(null)));
        assertCode(400, () -> sessionsApi.changeBreakDuration(session, planned, null));
        assertCode(400, () -> sessionsApi.changeBreakDuration(session, planned,
                new GameSessionResource.DurationChange(0)));
        assertCode(400, () -> sessionsApi.changeBreakDuration(session, planned,
                new GameSessionResource.DurationChange(86401)));
        assertCode(404, () -> sessionsApi.changeBreakDuration(session, planned + 1000,
                new GameSessionResource.DurationChange(600)));
        assertCode(404, () -> sessionsApi.stopBreak(session, planned + 1000));

        // A running break: the new length counts from its start and must end after now; then it is stopped.
        as(game.anna());
        long requestId = requestsApi.submit(new GameRequestService.Submission(GameRequest.BREAK, null, null,
                null)).get("id").asLong();
        asOperator();
        sessionsApi.claimRequest(session, requestId, HEADER);
        long running = deliver(session, List.of(new GameRequestService.Completion(requestId, GameRequest.SUCCEEDED,
                null, null)), new GameOperation.BreakStarted(requestId)).get("operations").get(0).get("id").asLong();
        clock.advance(Duration.ofSeconds(60));
        assertCode(409, () -> sessionsApi.changeBreakDuration(session, running,
                new GameSessionResource.DurationChange(60)));
        JsonNode longer = sessionsApi.changeBreakDuration(session, running,
                new GameSessionResource.DurationChange(900));
        assertEquals("active", longer.get("state").asText());
        assertEquals(T0.toString(), longer.get("startedAt").asText());
        assertEquals(T0.plusSeconds(900).toString(), longer.get("deadline").asText());
        assertEquals(900, longer.get("durationSeconds").asInt());
        as(game.anna());
        assertEquals(T0.plusSeconds(900).toString(), statusApi.status().path("status").get("break").get("endsAt")
                .asText());
        asOperator();
        JsonNode stopped = sessionsApi.stopBreak(session, running);
        assertEquals("ended", stopped.get("state").asText());
        assertEquals(T0.plusSeconds(60).toString(), stopped.get("endedAt").asText());
        assertEquals(T0.plusSeconds(900).toString(), stopped.get("deadline").asText());
        as(game.anna());
        assertFalse(statusApi.status().path("status").get("break").get("active").asBoolean());
        asOperator();
        assertCode(409, () -> sessionsApi.stopBreak(session, running));
        assertCode(409, () -> sessionsApi.changeBreakDuration(session, running,
                new GameSessionResource.DurationChange(1200)));

        // A running hunter proximity joker: from its start, the new deadline after now.
        JsonNode started = sessionsApi.startHunterProximity(session,
                new GameSessionResource.HunterProximityStart(game.ben().id(), 600, true));
        long joker = started.get("id").asLong();
        JsonNode extended = sessionsApi.changeHunterProximityDuration(session, joker,
                new GameSessionResource.DurationChange(1800));
        assertEquals(Set.of("id", "memberId", "state", "startedAt", "deadline", "durationSeconds", "endedAt",
                "endReason", "requestId", "reservationId", "overAllocated"), fieldNames(extended));
        assertEquals("active", extended.get("state").asText());
        assertEquals(T0.plusSeconds(60).plusSeconds(1800).toString(), extended.get("deadline").asText());
        assertEquals(1800, extended.get("durationSeconds").asInt());
        clock.advance(Duration.ofSeconds(30));
        assertCode(409, () -> sessionsApi.changeHunterProximityDuration(session, joker,
                new GameSessionResource.DurationChange(30)));
        assertCode(400, () -> sessionsApi.changeHunterProximityDuration(session, joker,
                new GameSessionResource.DurationChange(null)));
        assertCode(404, () -> sessionsApi.changeHunterProximityDuration(session, joker + 1000,
                new GameSessionResource.DurationChange(600)));
        sessionsApi.stopHunterProximity(session, joker);
        assertCode(409, () -> sessionsApi.changeHunterProximityDuration(session, joker,
                new GameSessionResource.DurationChange(3600)));
        assertEquals(List.of(), reconcile(session));
    }

    @Test
    void membersUseAndSeeOnlyTheirOwnJokersRequestsAndPings() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 2);
        grant(session, game.anna(), GameJokerRepository.FAKE_PING, 2);
        grant(session, game.ben(), GameJokerRepository.FAKE_PING, 1);
        timetable(timetables, session, List.of(game.anna(), game.ben()), row(T0.plus(Duration.ofHours(1)),
                game.anna(), "p", game.ben(), "b"));

        as(game.anna());
        JsonNode own = jokersApi.own();
        // Untimed types one item each, timed types (break, hunter proximity) one empty item without a duration.
        assertEquals(5, own.get("inventories").size());
        assertEquals(GameJokerRepository.BREAK, own.get("inventories").get(3).get("type").asText());
        assertTrue(own.get("inventories").get(3).get("durationSeconds").isNull());
        assertEquals(GameSettings.OWN_GROUP, own.get("groupHunterPingRecipients").asText());
        assertEquals(1, own.get("timetableEntries").size());
        assertEquals(3, own.get("pingsPerSpeedhunt").asInt());
        JsonNode fake = requestsApi.submit(new GameRequestService.Submission(GameRequest.FAKE_PING, null, null,
                json("{\"pingNumber\": 2, \"latitude\": 1.5, \"longitude\": 7}")));
        assertEquals("pending", fake.get("status").asText());
        assertEquals(1, requestsApi.list(0).size());
        JsonNode timetable = timetableApi.timetable();
        assertEquals(1, timetable.size());
        assertEquals(game.anna().id(), timetable.get(0).get("memberId").asLong());
        assertTrue(timetable.get(0).get("fakeAllowed").asBoolean());
        assertFalse(timetable.get(0).has("content"));

        as(game.ben());
        assertEquals(0, requestsApi.list(0).size());
        assertCode(403, () -> requestsApi.cancel(fake.get("id").asLong()));
        JsonNode benFake = requestsApi.submit(new GameRequestService.Submission(GameRequest.FAKE_PING, null, null,
                json("{\"pingNumber\": 1, \"latitude\": 2.5, \"longitude\": 7}")));
        asOperator();
        for (JsonNode request : List.of(fake, benFake)) {
            long id = request.get("id").asLong();
            sessionsApi.claimRequest(session, id, HEADER);
            deliver(session, List.of(new GameRequestService.Completion(id, GameRequest.SUCCEEDED, null, null)));
        }
        as(game.anna());
        JsonNode reservations = jokersApi.own().get("reservations");
        long annaReservation = reservations.get(0).get("id").asLong();
        assertFalse(reservations.get(0).path("fake").has("boundRunId"));
        assertEquals(1, ((JsonNode) statusApi.status()).path("status").path("fakes").size());

        // Probing another owner's reservation answers exactly like a missing one.
        as(game.ben());
        long benReservation = jokersApi.own().get("reservations").get(0).get("id").asLong();
        WebApplicationException other = assertThrows(WebApplicationException.class,
                () -> jokersApi.cancel(annaReservation));
        WebApplicationException missing = assertThrows(WebApplicationException.class,
                () -> jokersApi.cancel(annaReservation + benReservation + 1000));
        assertEquals(404, other.getResponse().getStatus());
        assertEquals(missing.getResponse().getStatus(), other.getResponse().getStatus());
        assertEquals(missing.getMessage(), other.getMessage());
        assertEquals("released", jokersApi.cancel(benReservation).get("status").asText());

        // Hunters see the pool and the times of hunter-facing pings; spectators no jokers but the pings.
        as(game.hunter());
        JsonNode poolView = jokersApi.own();
        assertEquals(GameJokerRepository.SPEEDHUNT, poolView.get("inventories").get(0).get("type").asText());
        assertEquals(List.of(T0.plus(Duration.ofHours(1)).toString()),
                timetableApi.timetable().findValuesAsText("scheduledAt"));
        assertFalse(timetableApi.timetable().get(0).has("memberId"));
        assertEquals(0, requestsApi.list(0).size());
        as(game.spectator());
        assertCode(403, jokersApi::own);
        assertCode(403, () -> jokersApi.cancel(annaReservation));
        assertEquals(1, timetableApi.timetable().size());
        assertEquals(game.anna().id(), timetableApi.timetable().get(0).get("memberId").asLong());
    }

    @Test
    void aMemberReportsTheAlertTheirOwnPhoneShows() throws Exception {
        Game game = game();
        as(game.anna());
        notificationsApi.shown(new GameNotificationResource.ShownRequest("exit-anna", "phone:1_a-b"));
        verify(outbox).shown(game.anna().userId(), "exit-anna", "phone:1_a-b");
        for (var request : new GameNotificationResource.ShownRequest[] {null,
                new GameNotificationResource.ShownRequest(null, "phone"),
                new GameNotificationResource.ShownRequest("alert", null),
                new GameNotificationResource.ShownRequest("not an id", "phone"),
                new GameNotificationResource.ShownRequest("alert", " "),
                new GameNotificationResource.ShownRequest("alert", "one,two")}) {
            assertCode(400, () -> notificationsApi.shown(request));
        }
        verifyNoMoreInteractions(outbox);
    }

    @Test
    void anAppReportsTheLanguageItShows() throws Exception {
        // An account without a game may do so, too; its phone must be registered for it.
        caller = user();
        User user = new User();
        when(storage.getObject(eq(User.class), any())).thenReturn(user);
        when(languages.report(user, "phone:1_a-b", "de")).thenReturn(true);
        notificationsApi.language(new GameNotificationResource.LanguageRequest("de", "phone:1_a-b"));
        for (var request : new GameNotificationResource.LanguageRequest[] {null,
                new GameNotificationResource.LanguageRequest("de", "another"),
                new GameNotificationResource.LanguageRequest("de", "one,two"),
                new GameNotificationResource.LanguageRequest("de", null),
                new GameNotificationResource.LanguageRequest(null, "phone:1_a-b"),
                new GameNotificationResource.LanguageRequest("d", "phone:1_a-b")}) {
            assertCode(400, () -> notificationsApi.language(request));
        }
    }

    @Test
    void notificationsAndProximityResolveTheCallersMembership() throws Exception {
        Game game = game();
        long session = game.session();
        long other = session();
        String generation = notificationsApi.initialize(session).get("generation").asText();
        assertEquals(generation, notificationsApi.initialize(session).get("generation").asText());
        String time = T0.toString();
        notificationsApi.create(new GameNotificationResource.CreateRequest(session, generation,
                new GameNotificationService.Alert("caught-1", "playerCaught", "session", time, "Europe/Zurich",
                        "Player caught", null, null, null)));
        notificationsApi.create(new GameNotificationResource.CreateRequest(session, generation,
                new GameNotificationService.Alert("exit-anna", "geofenceExit", "user", time, "Europe/Zurich",
                        "You left the zone", null, game.anna().id(), game.anna().id())));
        notificationsApi.create(new GameNotificationResource.CreateRequest(session, generation,
                new GameNotificationService.Alert("hunt-1", "speedhunt", "hunters", time, "Europe/Zurich",
                        "Speedhunt started", null, null, null)));

        as(game.anna());
        JsonNode page = notificationsApi.list(null, generation, null, 0);
        assertEquals(List.of("caught-1", "exit-anna"), page.get("items").findValuesAsText("id"));
        assertEquals(time, page.get("items").get(0).get("occurredAt").asText());
        assertCode(403, () -> notificationsApi.list(other, null, null, 0));
        as(game.ben());
        assertEquals(List.of("caught-1"), notificationsApi.list(null, null, null, 0).get("items")
                .findValuesAsText("id"));
        as(game.hunter());
        assertEquals(List.of("caught-1", "hunt-1"), notificationsApi.list(session, null, null, 0).get("items")
                .findValuesAsText("id"));
        asOperator();
        assertEquals(3, notificationsApi.list(session, null, null, 0).get("items").size());
        String replacement = UUID.randomUUID().toString();
        assertEquals(replacement, notificationsApi.reset(session, new GameNotificationResource.ResetRequest(
                generation, replacement)).get("generation").asText());
        assertEquals(0, notificationsApi.list(session, null, null, 0).get("items").size());

        // Proximity: the operator publishes a reciprocal grant pair and a circle.
        String expires = T0.plus(Duration.ofMinutes(10)).toString();
        JsonNode published = proximityApi.replace(session, new GameProximityResource.ReplaceRequest(0L, List.of(
                new GameProximityService.GrantInput("ep-1", game.anna().id(), game.ben().id(), expires,
                        GameProximityService.OVERDUE, null, null),
                new GameProximityService.GrantInput("ep-1", game.ben().id(), game.anna().id(), expires,
                        GameProximityService.OVERDUE, null, null)),
                List.of(new GameProximityService.CircleInput("circle-1", 47.0, 8.0, 200, expires,
                        List.of(game.anna().id(), game.carl().id()))), null));
        assertEquals(1, published.get("revision").asLong());
        assertEquals(1, proximityApi.get(session).get("circles").size());
        assertCode(409, () -> proximityApi.replace(session, new GameProximityResource.ReplaceRequest(0L,
                List.of(), List.of(), List.of())));

        as(game.anna());
        assertEquals(List.of(new GameProximityResource.Access(game.ben().id(), game.ben().trackerId(), expires)),
                proximityApi.access());
        assertCode(403, proximityApi::circles);
        assertCode(403, () -> proximityApi.get(session));
        as(game.carl());
        assertEquals(List.of(), proximityApi.access());
        as(game.hunter());
        JsonNode circles = proximityApi.circles();
        assertEquals(1, circles.size());
        assertEquals(1, circles.get(0).get("playerCount").asInt());
        assertEquals(1, circles.get(0).get("supporterCount").asInt());
        assertFalse(fieldNames(circles).contains("memberIds"));
        assertEquals(expires, circles.get(0).get("expiresAt").asText());
        assertCode(403, proximityApi::access);
        as(game.spectator());
        assertEquals(1, proximityApi.circles().size());

        asOperator();
        assertEquals(2, proximityApi.reset(session).get("revision").asLong());
        as(game.anna());
        assertEquals(List.of(), proximityApi.access());
        assertTrue(Instant.parse(expires).isAfter(T0));
    }

    // Proximity phases and monitoring rows ------------------------------------------------------------------

    private static GameProximityService.GrantInput grant(String episode, GameMember recipient, GameMember target,
                                                         String expires, String phase, String deadline,
                                                         Integer remaining) {
        return new GameProximityService.GrantInput(episode, recipient.id(), target.id(), expires, phase, deadline,
                remaining);
    }

    private static List<GameProximityService.GrantInput> episode(String episode, GameMember a, GameMember b,
                                                                 String expires, String phase, String deadline,
                                                                 Integer remaining) {
        return List.of(grant(episode, a, b, expires, phase, deadline, remaining),
                grant(episode, b, a, expires, phase, deadline, remaining));
    }

    private static GameProximityService.MemberInput row(GameMember member, String outsideSince, String liveAt,
                                                        String location, String lastFixAt, String expires) {
        return new GameProximityService.MemberInput(member.id(), outsideSince, liveAt, location, lastFixAt,
                expires, null, null, null);
    }

    /** A monitoring row that only counts the hunters inside a hunter proximity joker's alert radius. */
    private static GameProximityService.MemberInput hunters(GameMember member, String expires, Integer inside,
                                                            String since) {
        return new GameProximityService.MemberInput(member.id(), null, null, null, null, expires, inside, since,
                inside == null ? null : false);
    }

    private JsonNode publish(long session, long revision, List<GameProximityService.GrantInput> grants,
                             List<GameProximityService.MemberInput> rows) throws Exception {
        return proximityApi.replace(session, new GameProximityResource.ReplaceRequest(revision, grants, null, rows));
    }

    /** The members the {@code game-status} invalidations named; null when one named the whole session. */
    private Set<Long> statusTargets() {
        Set<Long> result = new HashSet<>();
        for (var invalidation : publisher.topic(org.traccar.game.GamePublisher.STATUS)) {
            if (invalidation.members() == null) {
                return null;
            }
            result.addAll(invalidation.members());
        }
        return result;
    }

    @Test
    void proximityPublicationsCheckPhasesEpisodesAndMonitoringRows() throws Exception {
        Game game = game();
        long session = game.session();
        GameMember foreign = bound(session(), "player");
        String expires = T0.plus(Duration.ofMinutes(2)).toString();
        String deadline = T0.plus(Duration.ofMinutes(1)).toString();
        String later = T0.plus(Duration.ofMinutes(3)).toString();
        String before = T0.minus(Duration.ofMinutes(1)).toString();
        GameMember anna = game.anna();
        GameMember ben = game.ben();
        List<List<GameProximityService.GrantInput>> invalidGrants = List.of(
                episode("e", anna, ben, expires, "close", null, null),
                episode("e", anna, ben, expires, "close", deadline, 30),
                episode("e", anna, ben, expires, "paused", null, null),
                episode("e", anna, ben, expires, "paused", deadline, 30),
                episode("e", anna, ben, expires, "paused", null, -1),
                episode("e", anna, ben, expires, "overdue", deadline, null),
                episode("e", anna, ben, expires, "overdue", null, 30),
                episode("e", anna, ben, expires, "separating", null, null),
                episode("e", anna, ben, expires, "near", deadline, null),
                episode("e", anna, ben, expires, null, null, null),
                episode("e", anna, ben, expires, "close", "2026-01-15T13:01:00+01:00", null),
                // Both grants of an episode carry the same state.
                List.of(grant("e", anna, ben, expires, "close", deadline, null),
                        grant("e", ben, anna, expires, "close", later, null)),
                List.of(grant("e", anna, ben, expires, "close", deadline, null),
                        grant("e", ben, anna, expires, "separating", deadline, null)),
                List.of(grant("e", anna, ben, expires, "paused", null, 30),
                        grant("e", ben, anna, expires, "paused", null, 31)));
        for (var grants : invalidGrants) {
            assertCode(400, () -> publish(session, 0, grants, List.of()));
        }
        List<List<GameProximityService.MemberInput>> invalidRows = List.of(
                List.of(row(anna, null, null, null, null, expires)),
                List.of(row(anna, null, null, "late", null, expires)),
                List.of(row(anna, before, T0.minus(Duration.ofMinutes(2)).toString(), null, null, expires)),
                List.of(row(anna, null, later, "stale", before, expires)),
                List.of(row(anna, before, null, null, before, expires)),
                List.of(row(anna, before, null, null, null, null)),
                List.of(row(anna, "2026-01-15T12:59:00+01:00", null, null, null, expires)),
                List.of(row(anna, before, null, null, null, expires), row(anna, null, null, "missing", null,
                        expires)),
                List.of(row(game.hunter(), before, null, null, null, expires)),
                List.of(row(foreign, before, null, null, null, expires)));
        for (var rows : invalidRows) {
            assertCode(400, () -> publish(session, 0, List.of(), rows));
        }
        assertEquals(0, proximityApi.get(session).get("revision").asLong());

        // Every phase, and rows outside the playing field and with stale or missing GPS.
        List<GameProximityService.GrantInput> grants = new ArrayList<>(episode("ab", anna, ben, expires, "close",
                deadline, null));
        grants.addAll(episode("ac", anna, game.carl(), expires, "paused", null, 45));
        grants.addAll(episode("bc", ben, game.carl(), expires, "separating", later, null));
        List<GameProximityService.MemberInput> rows = List.of(row(game.carl(), before, later, null, null, expires),
                row(anna, null, null, "stale", before, expires), row(ben, null, null, "missing", null, expires));
        JsonNode published = publish(session, 0, grants, rows);
        assertEquals(1, published.get("revision").asLong());
        JsonNode first = published.get("grants").get(0);
        assertEquals("ab", first.get("episodeId").asText());
        assertEquals("close", first.get("phase").asText());
        assertEquals(deadline, first.get("deadline").asText());
        assertTrue(first.get("remainingSeconds").isNull());
        assertEquals(45, published.get("grants").get(2).get("remainingSeconds").asInt());
        assertEquals(3, published.get("members").size());
        JsonNode carl = published.get("members").get(2);
        assertEquals(game.carl().id(), carl.get("memberId").asLong());
        assertEquals(before, carl.get("outsideSince").asText());
        assertEquals(later, carl.get("liveAt").asText());
        assertEquals(expires, carl.get("expiresAt").asText());
        // A retry of the same content, in another order, answers the current state.
        List<GameProximityService.GrantInput> reordered = new ArrayList<>(grants);
        java.util.Collections.reverse(reordered);
        assertEquals(1, publish(session, 0, reordered, List.of(rows.get(2), rows.get(1), rows.get(0)))
                .get("revision").asLong());
        assertEquals(1, publish(session, 1, grants, rows).get("revision").asLong());
        assertEquals(published, proximityApi.get(session));

        // Only operators publish and read the content; members keep their own endpoints.
        as(anna);
        assertCode(403, () -> publish(session, 1, List.of(), List.of()));
        assertCode(403, () -> proximityApi.get(session));
        assertCode(403, proximityApi::circles);
        assertEquals(2, proximityApi.access().size());
        as(game.hunter());
        assertCode(403, proximityApi::access);
        assertEquals(0, proximityApi.circles().size());
        // The purge runs across sessions: leave nothing behind for the other cases.
        asOperator();
        assertEquals(2, proximityApi.reset(session).get("revision").asLong());
    }

    @Test
    void proximityChangesReachOnlyTheirParticipantsAndTheSpectatorAndThePurgeEndsExpiredRows() throws Exception {
        Game game = game();
        long session = game.session();
        GameProximityService service = services.stream().filter(GameProximityService.class::isInstance)
                .map(GameProximityService.class::cast).findFirst().orElseThrow();
        Instant lease = T0.plus(Duration.ofMinutes(2));
        String circleAt = T0.plus(Duration.ofSeconds(90)).toString();
        String outside = T0.minus(Duration.ofMinutes(1)).toString();
        String liveAt = T0.plus(Duration.ofMinutes(4)).toString();
        as(game.hunter());
        JsonNode hunterBefore = statusApi.status();
        asOperator();
        publisher.clear();
        publish(session, 0, episode("ab", game.anna(), game.ben(), lease.toString(), "close", circleAt, null),
                List.of(row(game.carl(), outside, liveAt, null, null, lease.toString())));
        assertEquals(Set.of(game.anna().id(), game.ben().id(), game.carl().id(), game.spectator().id()),
                statusTargets());
        // No circle changed: hunters are not told about proximity either.
        assertEquals(List.of(), publisher.topic(org.traccar.game.GamePublisher.PROXIMITY));

        as(game.anna());
        JsonNode anna = statusApi.status().get("status");
        assertEquals(1, anna.get("proximity").size());
        JsonNode episode = anna.get("proximity").get(0);
        assertEquals(game.ben().id(), episode.get("memberId").asLong());
        assertEquals(game.ben().displayName(), episode.get("name").asText());
        assertEquals("close", episode.get("phase").asText());
        assertEquals(circleAt, episode.get("deadline").asText());
        assertFalse(episode.has("remainingSeconds"));
        assertFalse(episode.has("expiresAt"));
        assertFalse(anna.get("exposed").asBoolean());
        assertFalse(anna.has("monitoring"));
        assertFalse(anna.has("hunterPositions"));
        assertEquals(0, anna.get("live").size());
        assertEquals(0, anna.get("receiving").size());
        as(game.carl());
        JsonNode carl = statusApi.status().get("status");
        assertEquals(outside, carl.path("monitoring").path("outsideSince").asText());
        assertEquals(liveAt, carl.path("monitoring").path("liveAt").asText());
        assertFalse(carl.path("monitoring").has("location"));
        assertFalse(fieldNames(carl).contains("expiresAt"));
        assertEquals(0, carl.get("proximity").size());
        as(game.hunter());
        JsonNode hunter = statusApi.status();
        assertEquals(hunterBefore, hunter);
        for (String field : List.of("proximity", "monitoring", "exposed", "live", "receiving", "hunterPositions")) {
            assertFalse(hunter.get("status").has(field), field);
        }
        as(game.spectator());
        JsonNode spectator = statusApi.status().get("status");
        assertEquals(List.of(game.anna().id(), game.ben().id()), List.of(
                spectator.path("proximity").get(0).path("memberIds").get(0).asLong(),
                spectator.path("proximity").get(0).path("memberIds").get(1).asLong()));
        assertEquals(game.carl().id(), spectator.path("monitoring").get(0).get("memberId").asLong());
        assertFalse(fieldNames(spectator).contains("episodeId"));

        // The purge deletes the rows whose lease expired and tells their participants and the spectator again;
        // the revision stays.
        asOperator();
        clock.set(lease);
        publisher.clear();
        assertEquals(3, service.purgeExpired());
        assertEquals(Set.of(game.anna().id(), game.ben().id(), game.carl().id(), game.spectator().id()),
                statusTargets());
        assertEquals(1, publisher.proximityAccess.size());
        JsonNode purged = proximityApi.get(session);
        assertEquals(1, purged.get("revision").asLong());
        assertEquals(0, purged.get("members").size());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_monitoring_members WHERE gamesessionid = ?", session));
        publisher.clear();
        assertEquals(0, service.purgeExpired());
        assertTrue(publisher.invalidations.isEmpty());

        // A reset clears what is left and tells only the participants it concerned.
        String renewed = lease.plus(Duration.ofMinutes(2)).toString();
        publish(session, 1, List.of(), List.of(row(game.anna(), null, null, "missing", null, renewed)));
        publisher.clear();
        assertEquals(3, proximityApi.reset(session).get("revision").asLong());
        assertEquals(Set.of(game.anna().id(), game.spectator().id()), statusTargets());
        // A reset of empty content changes nothing and tells nobody.
        publisher.clear();
        assertEquals(3, proximityApi.reset(session).get("revision").asLong());
        assertTrue(publisher.invalidations.isEmpty());
    }

    // Transport and buildings -------------------------------------------------------------------------------

    private static JsonNode body(Response response) {
        assertEquals(200, response.getStatus());
        return (JsonNode) response.getEntity();
    }

    /** The JSON of a refusal, with its codes checked. */
    private static JsonNode refusal(Response response, String... codes) {
        assertEquals(422, response.getStatus());
        assertEquals("application/json", response.getMediaType().toString());
        JsonNode body = (JsonNode) response.getEntity();
        assertEquals(List.of(codes), body.get("errors").findValuesAsText("code"));
        assertEquals(body.get("errors").get(0).get("message"), body.get("message"));
        return body;
    }

    private Response enterTransport(String type, Integer stations, GameTransportService.LeaveFirst leave)
            throws Exception {
        return transportApi.enter(new GameTransportService.Enter(type, stations, null, null,
                UUID.randomUUID().toString().replace("-", ""), leave, null, null));
    }

    @Test
    void transportAnswersEachRoleAsDocumented() throws Exception {
        long session = session("{\"transport\": {\"publicTransport\": {\"active\": true, \"limit\": \"stations\","
                + " \"player_amount\": 6}, \"building\": {\"active\": true, \"limit\": \"minutes\","
                + " \"player_amount\": 30, \"player_visit_amount\": 15, \"on_exceeded\": \"automatic\"}}}");
        lease(session, EPOCH);
        clock.advance(Duration.ofMinutes(10));
        GameMember anna = members.bindTracker(session, members.bindAccount(session,
                plan(session, "player", "Anna").id(), user()).id(), device());
        GameMember carl = members.bindAccount(session, plan(session, "supporter", "Carl").id(), user());
        GameMember hunter = bound(session, "hunter");
        GameMember spectator = bound(session, "spectator");
        publisher.clear();

        JsonNode granted = body(sessionsApi.changeJokers(session, new GameJokerService.Change(anna.id(),
                "publicTransport", 3, null, "Lost their way")));
        assertEquals(json("{\"memberId\": " + anna.id() + ", \"type\": \"publicTransport\", \"unit\": \"stations\","
                + " \"limit\": 6, \"granted\": 3, \"allowed\": 9, \"used\": 0, \"left\": 9, \"available\": 3,"
                + " \"grantable\": true}"), json(granted.toString()));

        as(anna);
        JsonNode ride = body(enterTransport("publicTransport", 4, null));
        long rideId = ride.get("entryId").asLong();
        clock.advance(Duration.ofSeconds(150));
        long visitId = body(enterTransport("building", null, new GameTransportService.LeaveFirst(rideId, 7)))
                .get("entryId").asLong();
        clock.advance(Duration.ofMinutes(5));
        JsonNode own = transportApi.own();
        String first = "{\"id\": " + rideId + ", \"memberId\": " + anna.id() + ", \"type\": \"publicTransport\","
                + " \"enteredAt\": \"2026-01-15T12:10:00Z\", \"leftAt\": \"2026-01-15T12:12:30Z\", \"stations\": 7,"
                + " \"countedSeconds\": 150, \"timeLimitAt\": null, \"overFrom\": null, \"createdBy\": \"member\","
                + " \"changedBy\": \"Anna\", \"changedAt\": \"2026-01-15T12:12:30Z\", \"revision\": 2}";
        String second = "{\"id\": " + visitId + ", \"memberId\": " + anna.id() + ", \"type\": \"building\","
                + " \"enteredAt\": \"2026-01-15T12:12:30Z\", \"leftAt\": null, \"stations\": null,"
                + " \"countedSeconds\": 300, \"timeLimitAt\": \"2026-01-15T12:27:30Z\", \"overFrom\": null,"
                + " \"createdBy\": \"member\", \"changedBy\": null, \"changedAt\": null, \"revision\": 1}";
        String totals = "{\"memberId\": " + anna.id() + ", \"type\": \"publicTransport\", \"unit\": \"stations\","
                + " \"limit\": 6, \"jokers\": 3, \"allowed\": 9, \"used\": 7, \"left\": 2, \"visitLimit\": null,"
                + " \"over\": false, \"rides\": 1, \"stations\": 7, \"missingStations\": 0,"
                + " \"countedSeconds\": 150}, {\"memberId\": " + anna.id() + ", \"type\": \"building\","
                + " \"unit\": \"minutes\", \"limit\": 1800, \"jokers\": 0, \"allowed\": 1800, \"used\": 300,"
                + " \"left\": 1500, \"visitLimit\": 900, \"over\": false, \"rides\": 1, \"stations\": 0,"
                + " \"missingStations\": 0, \"countedSeconds\": 300}";
        String types = "[{\"type\": \"publicTransport\", \"unit\": \"stations\", \"onExceeded\": \"operator\"},"
                + " {\"type\": \"building\", \"unit\": \"minutes\", \"onExceeded\": \"automatic\"}]";
        String person = "{\"memberId\": " + anna.id() + ", \"name\": \"Anna\", \"role\": \"player\","
                + " \"number\": 1, \"totals\": [" + totals + "], \"entries\": [" + first + ", " + second + "]}";
        assertEquals(json("{\"gameSessionId\": " + session + ", \"memberId\": " + anna.id() + ","
                + " \"role\": \"player\", \"serverTime\": \"2026-01-15T12:17:30Z\", \"running\": true,"
                + " \"types\": " + types + ", \"members\": [" + person + "]}"), json(own.toString()));

        JsonNode refused = refusal(enterTransport("publicTransport", 1, null), "openEntry");
        assertEquals(json(second), json(refused.get("errors").get(0).get("entry").toString()));
        assertFalse(refusal(enterTransport("taxi", null, null), "inactive").get("errors").get(0).has("entry"));

        as(spectator);
        JsonNode everyone = transportApi.own();
        assertEquals("spectator", everyone.get("role").asText());
        assertEquals(json(person), json(everyone.get("members").get(0).toString()));
        assertEquals(carl.id(), everyone.get("members").get(1).get("memberId").asLong());
        assertEquals(2, everyone.get("members").size());
        assertCode(403, () -> enterTransport("building", null, null));
        assertCode(403, () -> sessionsApi.transport(session));
        as(hunter);
        assertCode(403, () -> transportApi.own());
        assertCode(403, () -> enterTransport("building", null, null));

        asOperator();
        JsonNode overview = sessionsApi.transport(session);
        assertEquals("[{\"startedAt\":\"2026-01-15T12:00:00Z\",\"stoppedAt\":null}]",
                overview.get("runPeriods").toString());
        assertEquals(json("[" + first + ", " + second + "]"), json(overview.get("entries").toString()));
        assertEquals(4, overview.get("totals").size());
        assertEquals(overview, ((JsonNode) sessionsApi.snapshot(session).getEntity()).get("transport"));

        // An operator adds, corrects and deletes, with a preview first.
        String entered = "2026-01-15T12:01:00Z";
        JsonNode preview = body(sessionsApi.previewTransport(session, new GameTransportService.PreviewInput(null,
                anna.id(), "publicTransport", entered, "2026-01-15T12:05:00Z", 4, null)));
        assertTrue(preview.get("totals").get(0).get("over").asBoolean());
        assertTrue(preview.get("asks").asBoolean());
        JsonNode exceeded = body(sessionsApi.addTransport(session, new GameTransportService.Add(anna.id(),
                "publicTransport", entered, "2026-01-15T12:05:00Z", 4, "key-1")));
        long added = exceeded.get("entryId").asLong();
        long violation = exceeded.get("violations").get(0).get("id").asLong();
        String after = "{\"id\": " + added + ", \"memberId\": " + anna.id() + ", \"type\": \"publicTransport\","
                + " \"enteredAt\": \"2026-01-15T12:01:00Z\", \"leftAt\": \"2026-01-15T12:05:00Z\", \"stations\": 4,"
                + " \"countedSeconds\": 240, \"timeLimitAt\": null, \"overFrom\": null, \"createdBy\": \"operator\","
                + " \"changedBy\": null, \"changedAt\": null, \"revision\": 1}";
        String by = exceeded.at("/violations/0/changeDetail/by").asText();
        assertTrue(by.startsWith("Operator"), by);
        assertEquals(json("[{\"id\": " + violation + ", \"memberId\": " + anna.id() + ", \"memberName\": \"Anna\","
                + " \"type\": \"publicTransport\", \"entryId\": " + added + ", \"scope\": \"game\","
                + " \"unit\": \"stations\", \"used\": 11, \"allowed\": 9, \"cause\": \"operator\","
                + " \"changeDetail\": {\"before\": null, \"after\": " + after + ", \"by\": \"" + by + "\"},"
                + " \"decision\": \"operator\", \"state\": \"waiting\", \"liveUploadId\": null, \"decidedBy\": null,"
                + " \"decidedAt\": null, \"occurredAt\": \"2026-01-15T12:17:30Z\", \"clearedAt\": null}]"),
                json(exceeded.get("violations").toString()));

        // Only operators decide, and each violation once.
        var untilLeft = new GameTransportService.Penalty(10, null);
        as(anna);
        assertCode(403, () -> sessionsApi.penalizeTransport(session, violation, untilLeft));
        assertCode(403, () -> sessionsApi.ignoreTransport(session, violation));
        asOperator();
        assertCode(404, () -> sessionsApi.ignoreTransport(session, 987654));
        assertCode(400, () -> sessionsApi.penalizeTransport(session, violation, null));
        JsonNode finished = refusal(sessionsApi.penalizeTransport(session, violation, untilLeft), "changed");
        assertEquals(added, finished.get("errors").get(0).get("entry").get("id").asLong());
        JsonNode decided = body(sessionsApi.penalizeTransport(session, violation,
                new GameTransportService.Penalty(10, 600))).get("violations").get(0);
        assertEquals("penalized", decided.get("state").asText());
        assertEquals(by, decided.get("decidedBy").asText());
        assertEquals("2026-01-15T12:17:30Z", decided.get("decidedAt").asText());
        assertEquals("penalty", ((JsonNode) sessionsApi.snapshot(session).getEntity())
                .at("/state/liveUploads/0/purpose").asText());
        refusal(sessionsApi.penalizeTransport(session, violation, new GameTransportService.Penalty(10, 600)),
                "decided");
        refusal(sessionsApi.ignoreTransport(session, violation), "decided");
        body(sessionsApi.editTransport(session, added, new GameTransportService.Edit(1L, "publicTransport", entered,
                "2026-01-15T12:06:00Z", 1)));
        JsonNode outdated = refusal(sessionsApi.editTransport(session, added, new GameTransportService.Edit(1L,
                "publicTransport", entered, "2026-01-15T12:07:00Z", 1)), "changed");
        assertEquals(2, outdated.get("errors").get(0).get("entry").get("revision").asInt());
        refusal(sessionsApi.deleteTransport(session, added, 1L), "changed");
        assertEquals(2, body(sessionsApi.deleteTransport(session, added, 2L)).get("entries").size());
        assertCode(404, () -> sessionsApi.deleteTransport(session, added, 2L));

        // The refusals of jokers and settings have the same shape.
        refusal(sessionsApi.changeJokers(session, new GameJokerService.Change(carl.id(), "building", 1, null, null)),
                "noLimit");
        refusal(sessionsApi.updateSettings(session, new GameSessionResource.DocumentUpdate(1L, 1,
                json("{\"game_settings\": {}}"))), "limitInUse", "limitInUse");
        as(anna);
        body(transportApi.leave(visitId, new GameTransportService.Leave(null, null, null)));
        assertEquals(7, refusal(transportApi.stations(rideId, new GameTransportService.Stations(2, 6)), "changed")
                .get("errors").get(0).get("entry").get("stations").asInt());
        body(transportApi.stations(rideId, new GameTransportService.Stations(2, 7)));
        // The page of another account on the same phone.
        refusal(transportApi.enter(new GameTransportService.Enter("taxi", null, null, null, "other-account", null,
                null, carl.id())), "otherMember");
    }

}
