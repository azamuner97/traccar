package org.traccar.api.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.traccar.Main;
import org.traccar.game.GameApp;
import org.traccar.game.GameControllerService;
import org.traccar.game.GameSessionService;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.CookieManager;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A game from the first account to the deletion of the session, over HTTP, with the server as it runs in production:
 * {@link Main} in a process of its own, because it is made for one start per process. The rules have their own tests;
 * this one finds what only the whole has, like bindings, filters and how answers are written.
 */
public class GameServerHttpTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String JSON = "application/json";
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final Map<String, String> GROUPS = Map.of("player", "Players", "supporter", "Supporters",
            "hunter", "Hunters");

    @TempDir
    private Path directory;

    private Process server;
    private String url;
    private String positions;

    private record Answer(int status, String type, String text) {
        JsonNode json() throws IOException {
            assertEquals(JSON, type, text);
            return MAPPER.readTree(text);
        }
    }

    /** Somebody with a browser of their own. */
    private final class Person {
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(5)).build();
        private String epoch;
        private String login;

        private Answer send(String method, String target, String type, String body) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(target)).timeout(Duration.ofSeconds(20)).method(method,
                    body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            if (body != null) {
                request.header("Content-Type", type);
            }
            if (epoch != null) {
                request.header(GameControllerService.EPOCH_HEADER, epoch);
            }
            if (login != null) {
                request.header("Authorization", "Bearer " + login);
            }
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.headers().firstValue("Content-Type")
                    .map(value -> value.split(";")[0]).orElse(null), response.body());
        }

        private Answer call(int status, String method, String path, Object body) throws Exception {
            Answer answer = send(method, url + "/api/" + path, JSON,
                    body == null ? null : MAPPER.writeValueAsString(body));
            assertEquals(status, answer.status(), method + " " + path + ": " + answer.text());
            return answer;
        }

        private JsonNode get(String path) throws Exception {
            return call(200, "GET", path, null).json();
        }

        private JsonNode post(String path, Object body) throws Exception {
            return call(200, "POST", path, body).json();
        }

        private JsonNode put(String path, Object body) throws Exception {
            return call(200, "PUT", path, body).json();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    /** Without the tests: they are in the packages where the server looks for its protocols. */
    private static String classPath() throws Exception {
        Path tests = Path.of(GameServerHttpTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(entry -> !Path.of(entry).equals(tests)).collect(Collectors.joining(File.pathSeparator));
    }

    @BeforeEach
    void start() throws Exception {
        directory = directory.toRealPath();
        int port = freePort();
        int uploads = freePort();
        url = "http://127.0.0.1:" + port;
        positions = "http://127.0.0.1:" + uploads;
        Properties config = new Properties();
        config.putAll(Map.of(
                "database.driver", "org.h2.Driver",
                "database.url", "jdbc:h2:mem:server;DB_CLOSE_DELAY=-1",
                "database.user", "sa",
                "database.password", "",
                "database.changelog", Path.of("schema/changelog-master.xml").toAbsolutePath().toString(),
                "web.address", "127.0.0.1",
                "web.port", Integer.toString(port)));
        config.putAll(Map.of(
                "web.path", Files.createDirectory(directory.resolve("web")).toString(),
                "web.override", Files.createDirectory(directory.resolve("override")).toString(),
                "protocols.enable", "osmand",
                "osmand.address", "127.0.0.1",
                "osmand.port", Integer.toString(uploads),
                "server.buffering.threshold", "1000",
                "game.positionUrl", positions,
                "notificator.types", "traccar",
                "logger.console", "true"));
        Path file = directory.resolve("traccar.xml");
        try (var output = Files.newOutputStream(file)) {
            config.storeToXML(output, null);
        }
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-cp", classPath(), Main.class.getName(), file.toString())
                .directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve("server.log").toFile());
        // Variables of this computer could name another database. One that no setting has any more is no obstacle.
        process.environment().clear();
        process.environment().putAll(Map.of("CONFIG_USE_ENVIRONMENT_VARIABLES", "true",
                "GAME_SESSIONS_CREDENTIAL_KEY", "left from an earlier version"));
        server = process.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::destroyForcibly));
        Person visitor = new Person();
        long end = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (true) {
            assertTrue(server.isAlive() && System.nanoTime() < end, () -> "The server did not start:\n" + log());
            try {
                if (visitor.send("GET", url + "/api/server", null, null).status() == 200) {
                    return;
                }
            } catch (IOException notYet) {
                // Refused until the web server listens.
            }
            Thread.sleep(100);
        }
    }

    @AfterEach
    void stop() throws Exception {
        server.destroy();
        if (!server.waitFor(20, TimeUnit.SECONDS)) {
            server.destroyForcibly().waitFor();
        }
    }

    private String log() {
        try {
            return Files.readString(directory.resolve("server.log"));
        } catch (IOException error) {
            return error.toString();
        }
    }

    private static ObjectNode place(String role, int number, String name, Long person) {
        return MAPPER.createObjectNode().put("role", role).put("number", number).put("displayName", name)
                .put("personId", person);
    }

    private static ObjectNode setup(long revision, List<ObjectNode> places) {
        ObjectNode result = MAPPER.createObjectNode().put("expectedRevision", revision);
        result.set("groups", MAPPER.valueToTree(GROUPS));
        result.putArray("realDeviceAccess").addObject().put("viewer", "supporter").put("target", "player");
        result.putArray("members").addAll(places);
        return result;
    }

    private static List<JsonNode> items(JsonNode array) {
        assertTrue(array instanceof ArrayNode, array.toString());
        return StreamSupport.stream(array.spliterator(), false).toList();
    }

    private static List<String> names(JsonNode array, String field) {
        return items(array).stream().map(item -> item.path(field).asText()).sorted().toList();
    }

    private static BlockingQueue<JsonNode> listen(Person person, String url) throws Exception {
        BlockingQueue<JsonNode> result = new LinkedBlockingQueue<>();
        person.client.newWebSocketBuilder().buildAsync(URI.create(url.replace("http", "ws") + "/api/socket"),
                new WebSocket.Listener() {
                    private final StringBuilder text = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                        text.append(data);
                        if (last) {
                            try {
                                result.add(MAPPER.readTree(text.toString()));
                            } catch (IOException error) {
                                throw new UncheckedIOException(error);
                            }
                            text.setLength(0);
                        }
                        return WebSocket.Listener.super.onText(socket, data, last);
                    }
                }).get(10, TimeUnit.SECONDS);
        return result;
    }

    /** Waits for the message with this text; the messages before it are given up. */
    private static JsonNode message(BlockingQueue<JsonNode> messages, String text) throws Exception {
        List<JsonNode> others = new ArrayList<>();
        for (JsonNode next; (next = messages.poll(10, TimeUnit.SECONDS)) != null; others.add(next)) {
            if (next.toString().contains(text)) {
                return next;
            }
        }
        throw new AssertionError("No " + text + " among " + others);
    }

    @Test
    void aGameFromTheFirstAccountToTheDeletion() throws Exception {
        String password = UUID.randomUUID().toString();
        Person operator = new Person();
        operator.call(401, "GET", "game-sessions", null);
        assertTrue(operator.post("users", Map.of("name", "Olga", "email", "olga@example.com", "password", password))
                .get("administrator").asBoolean());
        assertEquals(200, operator.send("POST", url + "/api/session", FORM, "email=" + URLEncoder.encode(
                "olga@example.com", StandardCharsets.UTF_8) + "&password=" + password).status());
        assertEquals(GameSessionService.API_VERSION, operator.get("game-sessions/capabilities").get("apiVersion")
                .asInt());

        // An invitation makes the account of Anna.
        String code = operator.post("game-invitations", Map.of("maxUses", 1)).get("code").asText();
        Person anna = new Person();
        assertEquals("account", anna.post("game-invitations/check", Map.of("code", code)).get("kind").asText());
        long person = anna.post("game-invitations/accept", Map.of("code", code, "name", "Anna", "password",
                UUID.randomUUID().toString())).get("id").asLong();
        assertEquals("none", anna.get("game-app/config").get("phase").asText());
        anna.call(204, "DELETE", "game-app/ready?phoneId=phone-1", null);

        // Her app registers the phone for the pushes with its own login, next to the one of a page.
        JsonNode before = anna.get("session");
        ((ObjectNode) before.get("attributes")).put("notificationTokens", "page");
        anna.put("users/" + person, before);
        Person app = new Person();
        app.login = anna.send("POST", url + "/api/session/token", FORM, "").text();
        app.call(204, "POST", "game-app/push", Map.of("token", "phone:1", "language", "de"));
        ((ObjectNode) before.get("attributes")).put("notificationTokens", "page,phone:1");
        assertEquals(before, anna.get("session"));
        app.call(400, "POST", "game-app/push", Map.of("token", "phone,2", "language", "de"));
        new Person().call(401, "POST", "game-app/push", Map.of("token", "stranger", "language", "de"));
        anna.call(403, "GET", "game-sessions", null);
        JsonNode refusal = anna.call(403, "GET", "game-status", null).json();
        assertFalse(refusal.get("message").asText().isBlank() || refusal.get("messageDe").asText().isBlank());

        // The notificator can be made. It sends nothing, because she has no phone.
        operator.call(204, "POST", "notifications/test/traccar", null);

        // The session and its setup.
        JsonNode created = operator.post("game-sessions", Map.of("name", "Whole game", "schemaVersion", 1, "config",
                Map.of("game_settings", Map.of())));
        String session = "game-sessions/" + created.get("id").asLong();
        assertEquals("prepared", created.get("phase").asText());
        operator.call(423, "POST", session + "/open", null);
        JsonNode lease = operator.post("game-controller/acquire", Map.of("instanceId", UUID.randomUUID().toString(),
                "label", "Test"));
        assertTrue(lease.get("acquired").asBoolean());
        operator.epoch = lease.path("lease").path("epoch").asText();

        long revision = operator.get(session + "/setup").get("revision").asLong();
        List<ObjectNode> places = List.of(place("player", 1, "Anna", person), place("supporter", 1, "Carl", null),
                place("hunter", 1, "Hugo", null), place("spectator", 1, "Sam", null));
        JsonNode rehearsed = operator.put(session + "/setup?dryRun=true", setup(revision, places));
        assertEquals(List.of("create", "create", "create", "create"), names(rehearsed.get("changes"), "action"));
        assertEquals(0, operator.get(session + "/setup").get("members").size());
        assertEquals(List.of(), items(operator.get("devices")));
        JsonNode made = operator.put(session + "/setup", setup(revision, places));
        JsonNode stored = operator.get(session + "/setup");
        assertEquals(made.get("members"), stored.get("members"));
        assertEquals(made.get("revision"), stored.get("revision"));
        assertEquals(List.of("Anna", "Carl", "Hugo", "Sam"), names(stored.get("members"), "displayName"));
        JsonNode member = items(stored.get("members")).stream()
                .filter(item -> item.path("displayName").asText().equals("Anna")).findFirst().orElseThrow();
        long tracker = member.get("trackerId").asLong();
        assertEquals("Anna", member.get("personName").asText());

        Answer stale = operator.call(409, "PUT", session + "/setup", setup(revision, places));
        assertEquals("text/plain", stale.type());
        assertTrue(stale.text().lines().findFirst().orElseThrow().contains("revision"), stale.text());
        JsonNode rejected = operator.call(422, "PUT", session + "/setup", setup(stored.get("revision").asLong(),
                List.of(place("player", 2, "Berta", null), place("wizard", 1, " ", null)))).json();
        assertFalse(rejected.get("message").asText().isBlank());
        assertTrue(items(rejected.get("errors")).stream().allMatch(error -> error.get("index").asInt() == 1
                && !error.get("code").asText().isBlank()), rejected.toString());
        for (Object malformed : List.of(List.of(), Map.of("expectedRevision", "new"), Map.of("members", Map.of()),
                setup(stored.get("revision").asLong(), List.of(place("player", 1, "Anna", person)
                        .put("number", "one"))))) {
            operator.call(400, "PUT", session + "/setup", malformed);
        }
        assertEquals(stored, operator.get(session + "/setup"));

        // Anna gets ready and sends a location.
        assertEquals("open", operator.post(session + "/open", null).get("phase").asText());
        assertEquals("Anna", anna.get("game-status").get("displayName").asText());
        JsonNode config = anna.get("game-app/config");
        assertEquals("open", config.get("phase").asText());
        assertEquals(positions, config.get("positionUrl").asText());
        JsonNode key = anna.post("game-app/ready", Map.of("phoneId", "phone-1", "phoneName", "Phone", "platform",
                "android", "appVersion", "1", "checks", GameApp.REQUIRED.stream().collect(Collectors.toMap(
                        check -> check, check -> true)), "batteryLevel", 90));
        BlockingQueue<JsonNode> told = listen(anna, url);
        // The key of the phone is for its locations only.
        app.login = key.get("key").asText();
        Answer refused = app.send("POST", url + "/api/game-app/push", JSON,
                "{\"token\": \"stranger\", \"language\": \"de\"}");
        assertTrue(refused.status() == 400 || refused.status() == 401, refused.toString());
        assertEquals(before, anna.get("session"));
        String upload = "id=" + key.get("key").asText() + "&timestamp=";
        long recorded = Instant.now().getEpochSecond();
        assertEquals(200, anna.send("POST", key.get("positionUrl").asText(), FORM, upload + recorded
                + "&lat=47.1&lon=8.5").status());
        message(told, "\"latitude\":47.1");
        for (Person viewer : List.of(operator, anna)) {
            JsonNode position = viewer.get("positions").get(0);
            assertEquals(tracker, position.get("deviceId").asLong());
            assertEquals(47.1, position.get("latitude").asDouble());
        }
        JsonNode ready = items(operator.get(session + "/ready")).stream()
                .filter(item -> item.get("displayName").asText().equals("Anna")).findFirst().orElseThrow();
        assertEquals("ready", ready.get("state").asText());
        assertNotNull(Instant.parse(ready.get("lastFixAt").asText()));

        // A closed session is not reset, an open one is, with the tracks.
        assertEquals("closed", operator.post(session + "/close", null).get("phase").asText());
        Map<String, String> reset = Map.of("resetId", UUID.randomUUID().toString());
        assertEquals("text/plain", operator.call(409, "POST", session + "/reset", reset).type());
        operator.post(session + "/open", null);
        assertEquals(1, operator.get("positions").size());
        told.clear();
        // One more location waits to be sorted while the game is reset.
        assertEquals(200, anna.send("POST", positions, FORM, upload + recorded + "&lat=47.2&lon=8.5").status());
        JsonNode notifications = operator.post(session + "/reset", reset);
        assertEquals(reset.get("resetId"), notifications.get("generation").asText());
        assertEquals(MAPPER.readTree("{\"invalidate\":[\"devices\",\"positions\"]}"),
                message(told, "\"invalidate\":[\"devices\""));
        assertEquals(notifications, operator.post(session + "/reset", reset));
        for (Person viewer : List.of(operator, anna)) {
            assertEquals(0, viewer.get("positions").size());
            assertTrue(viewer.get("devices").size() > 0);
            assertTrue(items(viewer.get("devices")).stream().allMatch(device -> device.get("positionId").asLong()
                    == 0));
        }
        assertEquals(0, operator.get("positions?deviceId=" + tracker + "&from=2000-01-01T00:00:00Z"
                + "&to=2100-01-01T00:00:00Z").size());
        items(operator.get(session + "/ready")).forEach(item -> assertTrue(item.get("lastFixAt").isNull()));

        // The first location of the new game is the only one; an upload without coordinates makes none.
        for (String location : List.of("&batt=50", "&lat=47.3&lon=8.5")) {
            assertEquals(200, anna.send("POST", positions, FORM, upload + Instant.now().getEpochSecond() + location)
                    .status());
        }
        assertTrue(message(told, "\"latitude\":").toString().contains("\"latitude\":47.3"));
        for (String query : List.of("positions", "positions?deviceId=" + tracker + "&from=1970-01-02T00:00:00Z"
                + "&to=2100-01-01T00:00:00Z")) {
            assertEquals(List.of("47.3"), names(operator.get(query), "latitude"), query);
        }

        // The session goes with everything that was made for it.
        Answer deleted;
        do {
            deleted = operator.send("DELETE", url + "/api/" + session, null, null);
            assertTrue(deleted.status() == 202 && deleted.json().get("remainingDevices").asInt() > 0
                    || deleted.status() == 204, deleted.toString());
        } while (deleted.status() == 202);
        assertNull(deleted.type());
        operator.call(404, "GET", session, null);
        assertEquals(0, operator.get("devices").size());
        assertEquals(0, operator.get("groups").size());
        assertEquals("none", anna.get("game-app/config").get("phase").asText());
        assertFalse(log().contains(" WARN: ") || log().contains("ERROR: "), this::log);
        assertFalse(log().contains(key.get("key").asText()));
    }

}
