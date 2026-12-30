package org.traccar.api.game;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;
import org.traccar.game.GameApp;
import org.traccar.game.GameErrors;
import org.traccar.game.GameEvent;
import org.traccar.game.GameInvitationService;
import org.traccar.game.GameJokerService;
import org.traccar.game.GameLogService;
import org.traccar.game.GameOperation;
import org.traccar.game.GamePeopleService;
import org.traccar.game.GamePlayingField;
import org.traccar.game.GamePlayingFieldService;
import org.traccar.game.GameProximityService;
import org.traccar.game.GameSentPositionService;
import org.traccar.game.GameSessionService;
import org.traccar.game.GameSettings;
import org.traccar.game.GameSetup;
import org.traccar.game.GameSnapshotService;
import org.traccar.game.GameStatus;
import org.traccar.game.GameTransport;
import org.traccar.game.GameTransportService;
import org.yaml.snakeyaml.Yaml;

import java.io.Reader;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The game paths of {@code openapi.yaml} ({@code /game-*}) describe exactly the endpoints of the game resources of
 * data model 2 and the controller lease, every reference in the document resolves, the document names the server's
 * API version and exactly the operation types a delivery accepts, and the status projections and proximity inputs
 * have exactly the documented properties.
 */
public class GameApiContractTest {

    private static final java.nio.file.Path SPEC = java.nio.file.Path.of("openapi.yaml");
    private static final List<Class<?>> RESOURCES = List.of(GameSessionResource.class, GameStatusResource.class,
            GameRequestResource.class, GameJokerResource.class, GameTimetableResource.class,
            GameNotificationResource.class, GameProximityResource.class, GameControllerResource.class,
            GameTransportResource.class, GamePeopleResource.class, GameInvitationResource.class,
            GameAppResource.class);

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec() throws Exception {
        try (Reader reader = Files.newBufferedReader(SPEC)) {
            return (Map<String, Object>) new Yaml().load(reader);
        }
    }

    private static String method(Method method) {
        if (method.isAnnotationPresent(GET.class)) {
            return "get";
        } else if (method.isAnnotationPresent(POST.class)) {
            return "post";
        } else if (method.isAnnotationPresent(PUT.class)) {
            return "put";
        } else if (method.isAnnotationPresent(DELETE.class)) {
            return "delete";
        }
        return null;
    }

    private static Set<String> implemented() {
        Set<String> result = new TreeSet<>();
        for (Class<?> resource : RESOURCES) {
            String root = "/" + resource.getAnnotation(Path.class).value();
            for (Method method : resource.getDeclaredMethods()) {
                String verb = method(method);
                if (verb != null) {
                    Path path = method.getAnnotation(Path.class);
                    result.add(verb + " " + (path == null ? root : root + "/" + path.value()));
                }
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> documented(Map<String, Object> spec) {
        Set<String> result = new TreeSet<>();
        for (var entry : ((Map<String, Object>) spec.get("paths")).entrySet()) {
            if (!entry.getKey().startsWith("/game-")) {
                continue;
            }
            for (String key : ((Map<String, Object>) entry.getValue()).keySet()) {
                if (Set.of("get", "post", "put", "delete").contains(key)) {
                    result.add(key + " " + entry.getKey());
                }
            }
        }
        return result;
    }

    private static void references(Object node, List<String> result) {
        if (node instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if ("$ref".equals(key)) {
                    result.add((String) value);
                } else {
                    references(value, result);
                }
            });
        } else if (node instanceof List<?> list) {
            list.forEach(item -> references(item, result));
        }
    }

    @SuppressWarnings("unchecked")
    private static Object resolve(Map<String, Object> spec, String reference) {
        Object node = spec;
        for (String part : reference.substring(2).split("/")) {
            node = node instanceof Map<?, ?> map ? ((Map<String, Object>) map).get(part) : null;
        }
        return node;
    }

    /** The JSON property names of a record. */
    private static Set<String> properties(Class<?> type) {
        Set<String> result = new TreeSet<>();
        for (RecordComponent component : type.getRecordComponents()) {
            JsonProperty property = component.getAccessor().getAnnotation(JsonProperty.class);
            if (property == null) {
                property = component.getAnnotation(JsonProperty.class);
            }
            result.add(property == null ? component.getName() : property.value());
        }
        return result;
    }

    /** The documented properties of a component schema, including those of its {@code allOf} parts. */
    @SuppressWarnings("unchecked")
    private static Set<String> documented(Map<String, Object> spec, String name) {
        Map<String, Object> schema = (Map<String, Object>) resolve(spec, "#/components/schemas/" + name);
        assertNotNull(schema, name);
        Set<String> result = new TreeSet<>();
        if (schema.get("properties") instanceof Map<?, ?> properties) {
            properties.keySet().forEach(key -> result.add((String) key));
        }
        if (schema.get("allOf") instanceof List<?> parts) {
            for (Object part : parts) {
                Map<String, Object> map = (Map<String, Object>) part;
                if (map.get("$ref") instanceof String reference) {
                    result.addAll(documented(spec, reference.substring(reference.lastIndexOf('/') + 1)));
                } else if (map.get("properties") instanceof Map<?, ?> properties) {
                    properties.keySet().forEach(key -> result.add((String) key));
                }
            }
        }
        return result;
    }

    @Test
    void theDocumentNamesTheApiVersion() throws Exception {
        assertEquals(GameSessionService.API_VERSION, resolve(spec(),
                "#/components/schemas/GameCapabilities/properties/apiVersion/const"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDocumentNamesEveryOperationTypeADeliveryAccepts() throws Exception {
        Set<String> accepted = new TreeSet<>();
        for (JsonSubTypes.Type type : GameOperation.class.getAnnotation(JsonSubTypes.class).value()) {
            accepted.add(type.name());
        }
        assertTrue(accepted.contains("liveUploadChanged"));
        assertEquals(accepted, new TreeSet<>((List<String>) resolve(spec(),
                "#/components/schemas/GameOperation/properties/type/enum")));
    }

    /** Every documented event category and log category is accepted, and every accepted one is documented. */
    @Test
    @SuppressWarnings("unchecked")
    void theDocumentNamesEveryLogCategoryAndField() throws Exception {
        Map<String, Object> spec = spec();
        assertEquals(new TreeSet<>(GameEvent.CATEGORIES), new TreeSet<>((List<String>) resolve(spec,
                "#/components/schemas/GameEvent/properties/category/enum")));
        String input = "#/components/schemas/GameLogEntryInput/properties/";
        assertEquals(new TreeSet<>(GameLogService.TOOL_CATEGORIES), new TreeSet<>((List<String>) resolve(spec,
                input + "category/enum")));
        assertEquals(new TreeSet<>(GameLogService.SEVERITIES), new TreeSet<>((List<String>) resolve(spec,
                input + "data/properties/severity/enum")));
        assertEquals(properties(GameLogService.LogInput.class), documented(spec, "GameLogEntryInput"));
        assertEquals(properties(GameLogService.LogEntry.class), ((Map<String, Object>) resolve(spec,
                "#/components/schemas/GameLogPage/properties/items/items/properties")).keySet());
    }

    @Test
    void statusProjectionsAndProximityInputsHaveTheDocumentedProperties() throws Exception {
        Map<String, Object> spec = spec();
        Map<String, Class<?>> schemas = Map.ofEntries(
                Map.entry("GamePlayerView", GameStatus.PlayerView.class),
                Map.entry("GameHunterView", GameStatus.HunterView.class),
                Map.entry("GameSpectatorView", GameStatus.SpectatorView.class),
                Map.entry("GameOwnLive", GameStatus.OwnLive.class),
                Map.entry("GameNextField", GameStatus.NextField.class),
                Map.entry("GameHunterPositions", GameStatus.HunterPositions.class),
                Map.entry("GameReceivingLive", GameStatus.Receiving.class),
                Map.entry("GameProximityEpisode", GameStatus.ProximityEpisode.class),
                Map.entry("GameMonitoring", GameStatus.Monitoring.class),
                Map.entry("GameMemberMonitoring", GameStatus.MemberMonitoring.class),
                Map.entry("GameProximityPair", GameStatus.ProximityPair.class),
                Map.entry("GameLiveShare", GameStatus.LiveShare.class),
                Map.entry("GameProximityGrantInput", GameProximityService.GrantInput.class),
                Map.entry("GameProximityMemberInput", GameProximityService.MemberInput.class),
                Map.entry("GameProximityReplace", GameProximityResource.ReplaceRequest.class));
        schemas.forEach((name, type) -> assertEquals(properties(type), documented(spec, name), name));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ownPingsHaveTheDocumentedProperties() throws Exception {
        Map<String, Object> spec = spec();
        Map<String, Class<?>> schemas = Map.of(
                "GameStatus", GameStatus.Status.class,
                "GameSentPings", GameSentPositionService.Sent.class,
                "GameSentEntry", GameSentPositionService.Entry.class,
                "GameSentPlace", GameSentPositionService.Place.class,
                "GameSentPosition", GameSentPositionService.Position.class,
                "GameSentPositions", GameSentPositionService.Track.class);
        schemas.forEach((name, type) -> assertEquals(properties(type), documented(spec, name), name));
        // The kinds a member may see, and no speedhunt or relay among them.
        assertEquals(List.of("silenthunt", "manual", "live", "outside", "penalty"), resolve(spec,
                "#/components/schemas/GameSentKind/enum"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void transportAndPlayingFieldObjectsHaveTheDocumentedProperties() throws Exception {
        Map<String, Object> spec = spec();
        Map<String, Class<?>> schemas = Map.ofEntries(
                Map.entry("GameTransportActiveType", GameTransport.TypeView.class),
                Map.entry("GameTransportEntry", GameTransport.EntryView.class),
                Map.entry("GameTransportTotal", GameTransport.Total.class),
                Map.entry("GameTransportViolation", GameTransport.Violation.class),
                Map.entry("GameTransportJokers", GameTransport.JokerRow.class),
                Map.entry("GameTransportRefusal", GameApiResource.Refusals.class),
                Map.entry("GameOwnTransport", GameTransportService.OwnDocument.class),
                Map.entry("GameTransport", GameTransportService.Overview.class),
                Map.entry("GameTransportEnter", GameTransportService.Enter.class),
                Map.entry("GameTransportLeave", GameTransportService.Leave.class),
                Map.entry("GameTransportStations", GameTransportService.Stations.class),
                Map.entry("GameTransportAdd", GameTransportService.Add.class),
                Map.entry("GameTransportEdit", GameTransportService.Edit.class),
                Map.entry("GameTransportPreviewInput", GameTransportService.PreviewInput.class),
                Map.entry("GameTransportPreview", GameTransportService.Preview.class),
                Map.entry("GameTransportPenalty", GameTransportService.Penalty.class),
                Map.entry("GamePlayingField", GamePlayingField.class),
                Map.entry("GamePlayingFields", GamePlayingFieldService.Overview.class),
                Map.entry("GameAvailableGeofence", GamePlayingFieldService.Available.class),
                Map.entry("GamePlayingFieldInput", GamePlayingFieldService.Input.class),
                Map.entry("GamePlayingFieldStateChange", GamePlayingFieldService.StateInput.class),
                Map.entry("GameJokerOverview", GameJokerService.Overview.class),
                Map.entry("GamePeopleInOtherSession", GameErrors.PeopleElsewhere.class),
                Map.entry("GameStatusRefusal", GameErrors.NoGame.class),
                Map.entry("GameSnapshot", GameSnapshotService.Snapshot.class));
        schemas.forEach((name, type) -> assertEquals(properties(type), documented(spec, name), name));
        assertEquals(properties(GameTransportService.MemberView.class), ((Map<String, Object>) resolve(spec,
                "#/components/schemas/GameOwnTransport/properties/members/items/properties")).keySet());
        assertEquals(GameTransport.TYPES, resolve(spec, "#/components/schemas/GameTransportType/enum"));
        Set<String> types = new TreeSet<>(GameTransport.TYPES);
        types.add(GameSettings.OPEN_REMINDER);
        assertEquals(types, documented(spec, "GameTransportSettings"));
    }

    @Test
    void peopleAndInvitationsHaveTheDocumentedProperties() throws Exception {
        Map<String, Object> spec = spec();
        Map<String, Class<?>> schemas = Map.of(
                "GamePerson", GamePeopleService.Person.class,
                "GamePersonName", GamePeopleResource.NameRequest.class,
                "GameInvitation", GameInvitationService.Invitation.class,
                "GameInvitationInput", GameInvitationResource.InviteRequest.class,
                "GameInvitationCode", GameInvitationService.Created.class,
                "GameInvitationCheck", GameInvitationService.Check.class,
                "GameInvitationAccept", GameInvitationResource.AcceptRequest.class);
        schemas.forEach((name, type) -> assertEquals(properties(type), documented(spec, name), name));
        assertEquals(properties(GamePeopleService.Session.class), documented(spec, "GamePersonSession"));
    }

    @Test
    void theAppAndItsPhonesHaveTheDocumentedProperties() throws Exception {
        Map<String, Object> spec = spec();
        Map<String, Class<?>> schemas = Map.of(
                "GameAppConfig", GameApp.Config.class,
                "GameAppPhone", GameApp.Phone.class,
                "GameAppKey", GameApp.Key.class,
                "GameMemberReady", GameApp.Ready.class,
                "GameSimulationRequest", GameSessionResource.SimulationRequest.class,
                "GameSimulationKey", GameApp.SimulationKey.class,
                "GamePhonesSending", GameErrors.PhonesSending.class);
        schemas.forEach((name, type) -> assertEquals(properties(type), documented(spec, name), name));
    }

    @Test
    void everyEndpointIsDocumentedAndNothingElse() throws Exception {
        assertEquals(implemented(), documented(spec()));
    }

    @Test
    void everyReferenceResolves() throws Exception {
        Map<String, Object> spec = spec();
        List<String> references = new ArrayList<>();
        references(spec, references);
        assertFalse(references.isEmpty());
        for (String reference : references) {
            assertTrue(reference.startsWith("#/"), reference);
            assertNotNull(resolve(spec, reference), reference);
        }
    }

}
