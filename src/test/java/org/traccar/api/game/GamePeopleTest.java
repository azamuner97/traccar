package org.traccar.api.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.util.Modules;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.traccar.Main;
import org.traccar.MainModule;
import org.traccar.api.security.LoginResult;
import org.traccar.api.security.LoginService;
import org.traccar.api.signature.CryptoManager;
import org.traccar.api.signature.TokenManager;
import org.traccar.config.Config;
import org.traccar.game.GameInvitationService;
import org.traccar.game.GameMember;
import org.traccar.game.GameMemberService;
import org.traccar.game.GamePeopleService;
import org.traccar.game.GamePushLanguages;
import org.traccar.game.GamePushOutbox;
import org.traccar.game.GameSignIns;
import org.traccar.game.GameTestBase;
import org.traccar.game.GameText;
import org.traccar.helper.Hashing;
import org.traccar.model.User;
import org.traccar.notification.NotificatorManager;
import org.traccar.session.ConnectionManager;
import org.traccar.storage.DatabaseModule;
import org.traccar.storage.Storage;
import org.traccar.web.WebModule;
import org.traccar.web.WebServer;

import javax.sql.DataSource;
import java.net.CookieManager;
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
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * People and invitations through the real web server: filters, sign-in, tokens, HTTP sessions, WebSockets and the
 * access log, over the real schema. Runs on H2 ({@link GamePeopleH2Test}) and MySQL ({@link GamePeopleMySqlTest}).
 */
public abstract class GamePeopleTest extends GameTestBase {

    private static final String PASSWORD = "generated-password";
    private static final String OTHER = "another-password";

    @TempDir
    static Path directory;

    private Injector injector;
    private WebServer server;
    private int port;
    private Path accessLog;
    private Path serverLog;
    private Client admin;

    @Override
    protected void createServices() throws Exception {
        // The whole server keeps the zone it is loaded in, and later tests of this JVM use the same classes.
        TimeZone.setDefault(zone);
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Path files = Files.createDirectories(directory.resolve(UUID.randomUUID().toString()));
        accessLog = files.resolve("access.log");
        serverLog = files.resolve("server.log");
        Map<String, String> settings = Map.of("logger.file", serverLog.toString(), "logger.level", "info",
                "web.address", "127.0.0.1", "web.port", Integer.toString(port),
                "web.path", files.toString(), "web.override", files.resolve("override").toString(),
                "web.requestLog.path", accessLog.toString(), "media.path", files.resolve("media").toString());
        Files.createDirectories(files.resolve("media"));
        StringBuilder config = new StringBuilder("<?xml version='1.0' encoding='UTF-8'?>"
                + "<!DOCTYPE properties SYSTEM 'http://java.sun.com/dtd/properties.dtd'><properties>");
        settings.forEach((key, value) -> config.append("<entry key='").append(key).append("'>").append(value)
                .append("</entry>"));
        Files.writeString(files.resolve("config.xml"), config.append("</properties>"));
        injector = Guice.createInjector(new MainModule(files.resolve("config.xml").toString()),
                Modules.override(new DatabaseModule()).with(binder ->
                        binder.bind(DataSource.class).toInstance(source)), new WebModule());
        mainInjector(injector);
        server = injector.getInstance(WebServer.class);
        server.start();

        var hash = Hashing.createHash(PASSWORD);
        execute("UPDATE tc_users SET administrator = TRUE, email = 'operator', hashedpassword = ?, salt = ?"
                + " WHERE id = ?", hash.getHash(), hash.getSalt(), user());
        admin = new Client();
        assertEquals(200, admin.signIn("operator", PASSWORD).statusCode());
    }

    @AfterAll
    void stop() throws Exception {
        server.stop();
        mainInjector(null);
    }

    /** The web server hands its resources the injector of the running program. */
    private static void mainInjector(Injector injector) throws Exception {
        var field = Main.class.getDeclaredField("injector");
        field.setAccessible(true);
        field.set(null, injector);
    }

    @BeforeEach
    void closeRegistration() throws Exception {
        execute("UPDATE tc_servers SET registration = FALSE");
    }

    // Helpers -----------------------------------------------------------------------------------------------

    /** One phone or browser with its cookies. */
    private final class Client {
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        private String token;

        private HttpResponse<String> send(String method, String path, String type, String body) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/" + path))
                    .timeout(Duration.ofSeconds(20)).header("Accept", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body));
            if (body != null || !"GET".equals(method)) {
                request.header("Content-Type", type);
            }
            if (token != null) {
                request.header("Authorization", "Bearer " + token);
            }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }

        private HttpResponse<String> call(String method, String path, Object body) throws Exception {
            return send(method, path, "application/json", body == null ? null : mapper.writeValueAsString(body));
        }

        private int status(String method, String path) throws Exception {
            return call(method, path, null).statusCode();
        }

        private HttpResponse<String> signIn(String name, String password) throws Exception {
            return send("POST", "session", "application/x-www-form-urlencoded", "email="
                    + URLEncoder.encode(name, StandardCharsets.UTF_8) + "&password="
                    + URLEncoder.encode(password, StandardCharsets.UTF_8));
        }

        private HttpResponse<String> accept(String code, String name, String password) throws Exception {
            Map<String, String> body = new HashMap<>();
            body.put("code", code);
            body.put("name", name);
            body.put("password", password);
            return call("POST", "game-invitations/accept", body);
        }

        private String newToken() throws Exception {
            return ok(send("POST", "session/token", "application/x-www-form-urlencoded", "expiration="
                    + URLEncoder.encode(Instant.now().plus(Duration.ofDays(30)).toString(), StandardCharsets.UTF_8)));
        }

        private Socket socket() {
            return socket("");
        }

        private Socket socket(String query) {
            Socket socket = new Socket();
            http.newWebSocketBuilder().buildAsync(
                    URI.create("ws://127.0.0.1:" + port + "/api/socket" + query), socket).join();
            return socket;
        }
    }

    private static final class Socket implements WebSocket.Listener {
        private final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final List<String> messages = new CopyOnWriteArrayList<>();
        private final StringBuffer partial = new StringBuffer();

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                messages.add(partial.toString());
                partial.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            closed.complete(status);
            return null;
        }

        private void waitFor(String text) throws Exception {
            for (int i = 0; i < 100; i++) {
                if (messages.stream().anyMatch(message -> message.contains(text))) {
                    return;
                }
                Thread.sleep(50);
            }
            fail(text + " in " + messages);
        }
    }

    private static String ok(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private void refused(int status, String code, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        JsonNode body = json(response.body());
        assertEquals(code, body.get("code").asText());
        assertFalse(body.get("message").asText().isBlank());
        assertNotEquals(body.get("message").asText(), body.get("messageDe").asText());
    }

    private JsonNode invite(int maxUses) throws Exception {
        return json(ok(admin.call("POST", "game-invitations", Map.of("maxUses", maxUses))));
    }

    private String code(int maxUses) throws Exception {
        return invite(maxUses).get("code").asText();
    }

    private static String unique(String prefix) {
        return prefix + " " + UUID.randomUUID().toString().substring(0, 12);
    }

    private record Someone(long id, String name, Client phone) {
    }

    private Someone person() throws Exception {
        Client phone = new Client();
        String name = unique("Zoé");
        return new Someone(json(ok(phone.accept(code(1), name, PASSWORD))).get("id").asLong(), name, phone);
    }

    private String passwordCode(long person) throws Exception {
        return json(ok(admin.call("POST", "game-people/" + person + "/password-code", null))).get("code").asText();
    }

    private JsonNode listed(String path, long id) throws Exception {
        for (JsonNode item : json(ok(admin.call("GET", path, null)))) {
            if (item.get("id").asLong() == id) {
                return item;
            }
        }
        return null;
    }

    private long uses(String code) throws Exception {
        return number("SELECT uses FROM tc_game_invitations WHERE codehash = ?",
                com.google.common.hash.Hashing.sha256().hashString(code, StandardCharsets.UTF_8).toString());
    }

    private void refusedSocket(Client client, String query) {
        assertThrows(CompletionException.class, () -> client.socket(query));
    }

    private void assertSignedOut(Client client) throws Exception {
        assertEquals(401, client.status("GET", "session"));
        assertEquals(401, client.status("GET", "devices"));
        assertEquals(401, client.status("GET", "media/anything/device.png"));
        refusedSocket(client, "");
    }

    // Invitations -------------------------------------------------------------------------------------------

    @Test
    void anInvitationCreatesAnAccountAndSignsIn() throws Exception {
        Socket operator = admin.socket();
        operator.waitFor("positions");
        JsonNode invitation = invite(2);
        String code = invitation.get("code").asText();
        assertTrue(code.matches("[A-Z2-7]{32}"));
        assertEquals(2, invitation.get("maxUses").asInt());
        Duration left = Duration.between(Instant.now(), Instant.parse(invitation.get("expiresAt").asText()));
        assertTrue(left.compareTo(Duration.ofDays(7)) <= 0 && left.compareTo(Duration.ofDays(7).minusMinutes(5)) > 0);
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_invitations WHERE codehash = ?", code));

        Client phone = new Client();
        // As somebody types it from a poster.
        JsonNode check = json(ok(phone.call("POST", "game-invitations/check",
                Map.of("code", " " + code.toLowerCase() + "\n"))));
        assertEquals("account", check.get("kind").asText());
        assertTrue(check.get("name").isNull());
        assertEquals(invitation.get("expiresAt"), check.get("expiresAt"));
        assertEquals(0, uses(code));

        String name = unique("Zoë 祐子 Ωmega");
        operator.messages.clear();
        JsonNode user = json(ok(phone.accept(code, "  " + name + " ", PASSWORD)));
        long id = user.get("id").asLong();
        assertEquals(name, user.get("name").asText());
        assertEquals(name, user.get("email").asText());
        assertEquals(1, uses(code));
        operator.waitFor("game-people");
        assertEquals(user, json(ok(phone.call("GET", "session", null))));
        assertEquals(200, phone.status("GET", "devices"));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_actions WHERE userid = ? AND actiontype = 'login'", id));
        phone.socket().waitFor("positions");
        ok(new Client().signIn(name.toUpperCase(), PASSWORD));

        JsonNode person = listed("game-people", id);
        assertEquals(name, person.get("name").asText());
        assertFalse(person.get("blocked").asBoolean());
        assertEquals(0, person.get("sessions").size());
        assertNotNull(Instant.parse(person.get("createdAt").asText()));
        JsonNode item = listed("game-invitations", invitation.get("id").asLong());
        assertEquals("open", item.get("state").asText());
        assertEquals(1, item.get("uses").asInt());
        assertFalse(item.has("code"));
    }

    /** The account is the one the Tool created through Traccar until now. */
    @Test
    void theAccountEqualsOneOfTheTool() throws Exception {
        long person = person().id();
        String name = unique("tool");
        long expected = json(ok(admin.call("POST", "users", Map.of("name", name, "email", name, "password", PASSWORD,
                "administrator", false, "readonly", true, "deviceReadonly", true, "fixedEmail", true,
                "disableDrawings", true, "attributes", Map.of(
                        "activeMapStyles", "locationIqStreets,openFreeMap,googleRoad,googleSatellite",
                        "positionItems", "speed,deviceTime", "mapCluster", false, "speedUnit", "kmh"))))
                ).get("id").asLong();
        assertEquals(columns(expected), columns(person));
    }

    private Map<String, Object> columns(long id) throws Exception {
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("SELECT * FROM tc_users WHERE id = ?")) {
            query.setLong(1, id);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                Map<String, Object> result = new HashMap<>();
                for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                    String column = rows.getMetaData().getColumnName(i).toLowerCase();
                    if ("attributes".equals(column)) {
                        result.put(column, json(rows.getString(i)));
                    } else if (!Set.of("id", "name", "email", "hashedpassword", "salt").contains(column)) {
                        result.put(column, rows.getObject(i));
                    }
                }
                return result;
            }
        }
    }

    @Test
    void aCodeThatCannotBeUsedSaysWhy() throws Exception {
        Client phone = new Client();
        for (String path : List.of("check", "accept")) {
            for (String code : new String[] {"", "nothing", "A".repeat(32)}) {
                refused(404, "invalid", phone.call("POST", "game-invitations/" + path, Map.of("code", code)));
            }
            refused(404, "invalid", phone.call("POST", "game-invitations/" + path, Map.of()));
        }
        assertEquals(400, phone.status("POST", "game-invitations/check"));

        JsonNode revoked = invite(1);
        String path = "game-invitations/" + revoked.get("id").asLong();
        assertEquals(204, admin.status("DELETE", path));
        assertEquals(204, admin.status("DELETE", path));
        assertEquals(404, admin.status("DELETE", "game-invitations/999999"));
        assertEquals("revoked", listed("game-invitations", revoked.get("id").asLong()).get("state").asText());

        JsonNode expired = invite(1);
        execute("UPDATE tc_game_invitations SET expiresat = ? WHERE id = ?", Instant.now().minusSeconds(1),
                expired.get("id").asLong());
        assertEquals("expired", listed("game-invitations", expired.get("id").asLong()).get("state").asText());

        JsonNode used = invite(1);
        ok(new Client().accept(used.get("code").asText(), unique("used"), PASSWORD));
        assertEquals("used", listed("game-invitations", used.get("id").asLong()).get("state").asText());

        for (var item : Map.of("invalid", revoked, "expired", expired, "used", used).entrySet()) {
            String code = item.getValue().get("code").asText();
            int status = "invalid".equals(item.getKey()) ? 404 : 409;
            refused(status, item.getKey(), phone.call("POST", "game-invitations/check", Map.of("code", code)));
            refused(status, item.getKey(), phone.accept(code, unique("late"), PASSWORD));
        }
        assertEquals(404, phone.status("GET", "session"));
    }

    @Test
    void aRefusedNameOrPasswordUsesNothingUp() throws Exception {
        String code = code(1);
        Client phone = new Client();
        for (String name : new String[] {null, "", "  \t", "a\u0000b", "a\nb", "a\tb", "zero\u200Bwidth",
                "right\u202Eleft", "soft\u00ADhyphen", "nbsp\u00A0space", "line\u2028end", "filler\u3164",
                "blank\u2800", "variation\uFE0F", "two  spaces", "n".repeat(129)}) {
            refused(400, "nameInvalid", phone.accept(code, name, PASSWORD));
        }
        refused(409, "nameTaken", phone.accept(code, "OPERATOR", PASSWORD));
        String login = unique("ldap");
        execute("UPDATE tc_users SET login = ? WHERE id = ?", login, user());
        refused(409, "nameTaken", phone.accept(code, login.toUpperCase(), PASSWORD));
        refused(409, "nameTaken", phone.accept(code, person().name().toUpperCase(), PASSWORD));
        for (String password : new String[] {null, "", "1234567", "\uD83D\uDE00".repeat(4)}) {
            refused(400, "passwordInvalid", phone.accept(code, unique("short"), password));
        }
        assertEquals(0, uses(code));
        assertEquals(404, phone.status("GET", "session"));

        String longest = (UUID.randomUUID() + "ü".repeat(128)).substring(0, 128);
        assertEquals(longest, json(ok(phone.accept(code, longest, "8 chars!"))).get("name").asText());
    }

    /** Runs a call on several phones at the same moment and returns the answers. */
    private List<HttpResponse<String>> together(int count, java.util.function.IntFunction<String[]> input)
            throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(count);
        List<CompletableFuture<HttpResponse<String>>> calls = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String[] values = input.apply(i);
            calls.add(CompletableFuture.supplyAsync(() -> {
                try {
                    Client phone = new Client();
                    barrier.await(20, TimeUnit.SECONDS);
                    return phone.accept(values[0], values[1], PASSWORD);
                } catch (Exception error) {
                    throw new CompletionException(error);
                }
            }, task -> new Thread(task).start()));
        }
        List<HttpResponse<String>> result = new ArrayList<>();
        for (var call : calls) {
            result.add(call.get(60, TimeUnit.SECONDS));
        }
        return result;
    }

    @Test
    void onlyOneGetsTheLastUse() throws Exception {
        for (int round = 0; round < 5; round++) {
            String code = code(3);
            ok(new Client().accept(code, unique("first"), PASSWORD));
            ok(new Client().accept(code, unique("second"), PASSWORD));
            var answers = together(4, i -> new String[] {code, unique("last")});
            assertEquals(1, answers.stream().filter(answer -> answer.statusCode() == 200).count());
            for (var answer : answers) {
                if (answer.statusCode() != 200) {
                    refused(409, "used", answer);
                }
            }
            assertEquals(3, uses(code));
        }
    }

    @Test
    void onlyOneGetsAName() throws Exception {
        // One invitation each, so nothing but the name keeps them apart.
        for (int round = 0; round < 5; round++) {
            List<String> codes = List.of(code(1), code(1), code(1));
            String name = unique("same");
            var answers = together(3, i -> new String[] {codes.get(i), name});
            assertEquals(1, answers.stream().filter(answer -> answer.statusCode() == 200).count());
            for (int i = 0; i < 3; i++) {
                boolean won = answers.get(i).statusCode() == 200;
                if (!won) {
                    refused(409, "nameTaken", answers.get(i));
                }
                assertEquals(won ? 1 : 0, uses(codes.get(i)));
            }
        }
    }

    @Test
    void nobodyIsInvitedWhileAnybodyCanRegister() throws Exception {
        execute("UPDATE tc_servers SET registration = TRUE");
        refused(409, "registrationOpen", admin.call("POST", "game-invitations", Map.of("maxUses", 1)));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_servers WHERE registration = TRUE"));
        execute("UPDATE tc_servers SET registration = FALSE");
        for (int uses : new int[] {0, -1, 1001}) {
            assertEquals(400, admin.call("POST", "game-invitations", Map.of("maxUses", uses)).statusCode());
        }
        assertEquals(400, admin.call("POST", "game-invitations", Map.of()).statusCode());
        assertEquals(400, admin.status("POST", "game-invitations"));
    }

    @Test
    void onlyOperatorsManagePeople() throws Exception {
        Someone person = person();
        String base = "game-people/" + person.id();
        for (String call : List.of("GET game-people", "PUT " + base, "POST " + base + "/block",
                "POST " + base + "/unblock", "DELETE " + base, "POST " + base + "/password-code",
                "GET game-invitations", "POST game-invitations", "DELETE game-invitations/1")) {
            String[] parts = call.split(" ");
            Object body = parts[0].equals("PUT") || call.equals("POST game-invitations")
                    ? Map.of(parts[0].equals("PUT") ? "name" : "maxUses", 1) : null;
            assertEquals(403, person.phone().call(parts[0], parts[1], body).statusCode(), call);
            assertEquals(401, new Client().call(parts[0], parts[1], body).statusCode(), call);
        }
        for (String call : List.of("POST game-people/999999/block", "POST game-people/999999/unblock",
                "DELETE game-people/999999", "POST game-people/999999/password-code")) {
            assertEquals(404, admin.status(call.split(" ")[0], call.split(" ")[1]), call);
        }
        assertEquals(404, admin.call("PUT", "game-people/999999", Map.of("name", "nobody")).statusCode());
        // An account that is not a person is not found either.
        long operator = json(ok(admin.call("GET", "session", null))).get("id").asLong();
        assertEquals(404, admin.status("POST", "game-people/" + operator + "/block"));
        assertEquals(404, admin.status("DELETE", "game-people/" + operator));
    }

    @Test
    void operatorsNeedNoLease() throws Exception {
        Someone person = person();
        long session = session();
        lease(session, 7);
        try {
            ok(admin.call("PUT", "game-people/" + person.id(), Map.of("name", unique("renamed"))));
            ok(admin.call("POST", "game-people/" + person.id() + "/block", null));
            ok(admin.call("POST", "game-people/" + person.id() + "/unblock", null));
            passwordCode(person.id());
            assertEquals(204, admin.status("DELETE", "game-people/" + person.id()));
            code(1);
        } finally {
            stopGame(session);
            execute("DELETE FROM tc_game_controller WHERE id = 1");
        }
    }

    // Sign-ins ----------------------------------------------------------------------------------------------

    @Test
    void aNewPasswordEndsEveryOtherSignIn() throws Exception {
        Someone person = person();
        Client lost = person.phone();
        String token = lost.newToken();
        Client app = new Client();
        app.token = token;
        assertEquals(200, app.status("GET", "devices"));
        Socket bySession = lost.socket();
        Socket byToken = new Client().socket("?token=" + token);
        bySession.waitFor("positions");
        byToken.waitFor("positions");
        Client stranger = person().phone();
        Socket strangers = stranger.socket();

        String replaced = passwordCode(person.id());
        String code = passwordCode(person.id());
        Client phone = new Client();
        refused(404, "invalid", phone.accept(replaced, null, OTHER));
        JsonNode check = json(ok(phone.call("POST", "game-invitations/check", Map.of("code", code))));
        assertEquals("password", check.get("kind").asText());
        assertEquals(person.name(), check.get("name").asText());
        Duration left = Duration.between(Instant.now(), Instant.parse(check.get("expiresAt").asText()));
        assertTrue(left.compareTo(Duration.ofHours(24)) <= 0 && left.compareTo(Duration.ofHours(23)) > 0);
        refused(400, "passwordInvalid", phone.accept(code, null, "short"));
        assertEquals(200, lost.status("GET", "devices"));

        // The name comes from the person, whatever the request says.
        JsonNode user = json(ok(phone.accept(code, "somebody else", OTHER)));
        assertEquals(person.id(), user.get("id").asLong());
        assertEquals(person.name(), user.get("name").asText());
        assertEquals(1008, bySession.closed.get(10, TimeUnit.SECONDS));
        assertEquals(1008, byToken.closed.get(10, TimeUnit.SECONDS));
        assertSignedOut(lost);
        assertEquals(401, app.status("GET", "devices"));
        assertEquals(401, new Client().status("GET", "session?token=" + token));
        refusedSocket(new Client(), "?token=" + token);

        assertEquals(200, phone.status("GET", "session"));
        assertEquals(200, phone.status("GET", "devices"));
        phone.socket().waitFor("positions");
        Client renewed = new Client();
        renewed.token = phone.newToken();
        assertEquals(200, renewed.status("GET", "devices"));
        assertNotEquals(200, new Client().signIn(person.name(), PASSWORD).statusCode());
        ok(new Client().signIn(person.name(), OTHER));
        refused(409, "used", phone.accept(code, null, PASSWORD));

        assertEquals(200, stranger.status("GET", "devices"));
        assertFalse(strangers.closed.isDone());
    }

    /** Two changes in one millisecond still tell apart the sign-ins before, between and after them. */
    @Test
    void changesInTheSameMillisecondAreInOrder() throws Exception {
        GameSignIns signIns = new GameSignIns(transactions);
        var people = new GamePeopleService(transactions, signIns, mock(org.traccar.session.cache.CacheManager.class),
                mock(ConnectionManager.class), publisher);
        var invitations = new GameInvitationService(transactions, people, publisher);
        long id = invitations.accept(invitations.invite(1, null).code(), unique("fast"), PASSWORD).userId();
        long first = signIns.current(id);
        long second = invitations.accept(invitations.passwordCode(id, null).code(), null, OTHER).signInsFrom();
        long third = invitations.accept(invitations.passwordCode(id, null).code(), null, OTHER).signInsFrom();
        assertEquals(List.of(T0.toEpochMilli(), T0.toEpochMilli() + 1, T0.toEpochMilli() + 2),
                List.of(first, second, third));
        assertFalse(signIns.valid(id, first));
        assertFalse(signIns.valid(id, second));
        assertTrue(signIns.valid(id, third));
        // A server that starts later reads the same.
        assertEquals(third, new GameSignIns(transactions).current(id));
        assertTrue(publisher.operatorTopics.contains("game-people"));
    }

    /** Somebody whose old password was read before the change is not signed in after it. */
    @Test
    void theOldPasswordDoesNotOutliveAChangeDuringTheSignIn() throws Exception {
        Someone person = person();
        GameSignIns signIns = injector.getInstance(GameSignIns.class);
        Storage slow = mock(Storage.class);
        when(slow.getObject(eq(User.class), any())).thenAnswer(call -> {
            Object user = injector.getInstance(Storage.class).getObject(User.class, call.getArgument(1));
            ok(new Client().accept(passwordCode(person.id()), null, OTHER));
            return user;
        });
        LoginResult result = new LoginService(injector.getInstance(Config.class), slow,
                injector.getInstance(TokenManager.class), signIns,
                injector.getInstance(GameMemberService.class), null).login(person.name(), PASSWORD,
                (Integer) null);
        assertEquals(person.id(), result.getUser().getId());
        assertFalse(signIns.valid(person.id(), result.getSignInsFrom()));
    }

    @Test
    void aTokenFromBeforeCountsForAdministratorsOnly() throws Exception {
        long operator = json(ok(admin.call("GET", "session", null))).get("id").asLong();
        for (long id : List.of(operator, person().id())) {
            // As the server wrote them before tokens carried anything about their sign-in.
            byte[] data = mapper.writeValueAsBytes(Map.of("i", 1234567, "u", id, "e",
                    System.currentTimeMillis() + 100000));
            Client old = new Client();
            old.token = org.apache.commons.codec.binary.Base64.encodeBase64URLSafeString(
                    injector.getInstance(CryptoManager.class).sign(data));
            assertEquals(id == operator ? 200 : 401, old.status("GET", "devices"));
        }
    }

    @Test
    void anAdministratorsSignInsStayAsTheyWere() throws Exception {
        String name = unique("second operator");
        long id = json(ok(admin.call("POST", "users", Map.of("name", name, "email", name, "password", PASSWORD,
                "administrator", true)))).get("id").asLong();
        Client browser = new Client();
        JsonNode user = json(ok(browser.signIn(name, PASSWORD)));
        Client app = new Client();
        app.token = browser.newToken();
        Socket socket = browser.socket();
        ((com.fasterxml.jackson.databind.node.ObjectNode) user).put("password", OTHER);
        ok(browser.call("PUT", "users/" + id, user));
        assertEquals(200, browser.status("GET", "session"));
        assertEquals(200, app.status("GET", "devices"));
        assertFalse(socket.closed.isDone());
    }

    // Blocking ----------------------------------------------------------------------------------------------

    @Test
    void aBlockedPersonIsOutAtOnce() throws Exception {
        Someone person = person();
        JsonNode user = json(ok(person.phone().call("GET", "session", null)));
        ((com.fasterxml.jackson.databind.node.ObjectNode) user.get("attributes")).put("notificationTokens", "phone");
        ok(person.phone().call("PUT", "users/" + person.id(), user));
        String token = person.phone().newToken();
        Socket socket = person.phone().socket();
        socket.waitFor("positions");
        String code = passwordCode(person.id());

        JsonNode blocked = json(ok(admin.call("POST", "game-people/" + person.id() + "/block", null)));
        assertTrue(blocked.get("blocked").asBoolean());
        assertEquals(1008, socket.closed.get(10, TimeUnit.SECONDS));
        assertSignedOut(person.phone());
        assertEquals(401, new Client().status("GET", "session?token=" + token));
        refusedSocket(new Client(), "?token=" + token);
        assertNotEquals(200, new Client().signIn(person.name(), PASSWORD).statusCode());
        refused(404, "invalid", new Client().accept(code, null, OTHER));
        refused(409, "blocked", admin.call("POST", "game-people/" + person.id() + "/password-code", null));
        assertTrue(text("SELECT attributes FROM tc_users WHERE id = ?", person.id()).contains("notificationTokens"));

        NotificatorManager notificators = mock(NotificatorManager.class);
        var sender = GamePushOutbox.traccarSender(injector.getInstance(Storage.class), notificators,
                injector.getInstance(ConnectionManager.class), new GamePushLanguages(transactions), "traccar");
        assertThrows(IllegalStateException.class, () -> sender.send(person.id(), "traccar",
                new GameText("subject", null), new GameText("message", null), Set.of()));
        verifyNoInteractions(notificators);

        // Again, and back: signing in works, the old sign-ins stay ended.
        ok(admin.call("POST", "game-people/" + person.id() + "/block", null));
        assertFalse(json(ok(admin.call("POST", "game-people/" + person.id() + "/unblock", null)))
                .get("blocked").asBoolean());
        assertSignedOut(person.phone());
        ok(person.phone().signIn(person.name(), PASSWORD));
        assertEquals(200, person.phone().status("GET", "devices"));
    }

    @Test
    void aDisabledAccountHasNoSessionEither() throws Exception {
        String name = unique("disabled");
        ok(admin.call("POST", "users", Map.of("name", name, "email", name, "password", PASSWORD)));
        Client browser = new Client();
        ok(browser.signIn(name, PASSWORD));
        execute("UPDATE tc_users SET disabled = TRUE WHERE email = ?", name);
        assertEquals(401, browser.status("GET", "session"));
        refusedSocket(browser, "");
    }

    // People ------------------------------------------------------------------------------------------------

    @Test
    void aNewNameIsForSigningInAndForDisplay() throws Exception {
        Someone person = person();
        Socket socket = person.phone().socket();
        socket.waitFor("positions");
        String path = "game-people/" + person.id();
        String name = unique("Renée");
        assertEquals(name, json(ok(admin.call("PUT", path, Map.of("name", " " + name)))).get("name").asText());
        socket.waitFor("\"user\"");
        assertFalse(socket.closed.isDone());
        assertEquals(name, json(ok(person.phone().call("GET", "session", null))).get("email").asText());
        ok(new Client().signIn(name, PASSWORD));
        assertNotEquals(200, new Client().signIn(person.name(), PASSWORD).statusCode());

        // The same name in capitals is still the own one.
        ok(admin.call("PUT", path, Map.of("name", name.toUpperCase())));
        refused(409, "nameTaken", admin.call("PUT", path, Map.of("name", "Operator")));
        refused(400, "nameInvalid", admin.call("PUT", path, Map.of("name", "")));
        assertEquals(400, admin.status("PUT", path));
    }

    @Test
    void aMemberOfASessionCannotBeDeleted() throws Exception {
        Someone person = person();
        Socket socket = person.phone().socket();
        long session = session();
        GameMember member = plan(session, "hunter");
        members.bindAccount(session, member.id(), person.id());
        String name = sessions.get(session).name();
        JsonNode sessions = listed("game-people", person.id()).get("sessions");
        assertEquals(1, sessions.size());
        assertEquals(session, sessions.get(0).get("id").asLong());
        assertEquals(name, sessions.get(0).get("name").asText());
        assertEquals("hunter", sessions.get(0).get("role").asText());
        assertEquals(member.number(), sessions.get(0).get("number").asInt());

        var refusal = admin.call("DELETE", "game-people/" + person.id(), null);
        refused(409, "inSessions", refusal);
        assertEquals(name, json(refusal.body()).get("sessions").get(0).asText());
        assertTrue(json(refusal.body()).get("message").asText().contains(name));

        members.retire(session, member.id());
        passwordCode(person.id());
        assertEquals(204, admin.status("DELETE", "game-people/" + person.id()));
        assertEquals(1008, socket.closed.get(10, TimeUnit.SECONDS));
        assertEquals(401, person.phone().status("GET", "devices"));
        assertNull(listed("game-people", person.id()));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_users WHERE id = ?", person.id()));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_invitations WHERE userid = ?", person.id()));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_session_members WHERE id = ?", member.id()));
    }

    /** What people own is changed by the people service only, so nothing gets around its rules. */
    @Test
    void traccarsOwnEndpointsCannotChangeAPerson() throws Exception {
        Someone person = person();
        String path = "users/" + person.id();
        JsonNode user = json(ok(admin.call("GET", path, null)));
        for (var change : Map.<String, Object>of("administrator", true, "disabled", true, "userLimit", -1,
                "readonly", false, "deviceReadonly", false, "fixedEmail", false, "name", "new", "email", "new",
                "login", "new", "password", OTHER).entrySet()) {
            var changed = ((com.fasterxml.jackson.databind.node.ObjectNode) user).deepCopy();
            changed.set(change.getKey(), mapper.valueToTree(change.getValue()));
            assertEquals(409, admin.call("PUT", path, changed).statusCode(), change.getKey());
            assertTrue(person.phone().call("PUT", path, changed).statusCode() >= 400, change.getKey());
        }
        assertEquals(409, admin.status("DELETE", path));
        assertTrue(person.phone().status("DELETE", path) >= 400);
        String token = person.phone().newToken();
        assertEquals(409, new Client().send("POST", "password/update", "application/x-www-form-urlencoded",
                "token=" + token + "&password=" + OTHER).statusCode());
        assertEquals(user, json(ok(admin.call("GET", path, null))));
        ok(admin.call("PUT", path, user));
        ok(new Client().signIn(person.name(), PASSWORD));
    }

    /** A phone saves its push token with the whole account it knows, while the operator blocks the person. */
    @Test
    void anEditThatMeetsABlockDoesNotUndoIt() throws Exception {
        Someone person = person();
        JsonNode user = json(ok(person.phone().call("GET", "session", null)));
        ((com.fasterxml.jackson.databind.node.ObjectNode) user.get("attributes")).put("notificationTokens", "late");
        CompletableFuture<Integer> edit;
        try (var connection = source.getConnection();
             var block = connection.prepareStatement("UPDATE tc_users SET disabled = TRUE WHERE id = ?")) {
            connection.setAutoCommit(false);
            block.setLong(1, person.id());
            block.executeUpdate();
            edit = CompletableFuture.supplyAsync(() -> {
                try {
                    return person.phone().call("PUT", "users/" + person.id(), user).statusCode();
                } catch (Exception error) {
                    throw new CompletionException(error);
                }
            });
            // The edit has read the account and waits for its row.
            Thread.sleep(600);
            assertFalse(edit.isDone());
            connection.commit();
        }
        assertEquals(200, edit.get(20, TimeUnit.SECONDS));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_users WHERE id = ? AND disabled = TRUE", person.id()));
        assertTrue(text("SELECT attributes FROM tc_users WHERE id = ?", person.id()).contains("late"));
    }

    @Test
    void noPersonIsAnAdministrator() throws Exception {
        String code = code(1);
        var answer = new Client().call("POST", "game-invitations/accept", Map.of("code", code, "name", unique("root"),
                "password", PASSWORD, "administrator", true, "userLimit", -1));
        assertEquals(400, answer.statusCode());
        assertEquals(0, uses(code));

        long person = person().id();
        String passwordCode = passwordCode(person);
        assertTrue(member(person));
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", person);
        assertFalse(member(person));
        refused(404, "invalid", new Client().accept(passwordCode, null, OTHER));
        execute("UPDATE tc_users SET administrator = FALSE, disabled = TRUE WHERE id = ?", person);
        assertFalse(member(person));
        assertFalse(member(user()));
        assertFalse(member(json(ok(admin.call("GET", "session", null))).get("id").asLong()));
    }

    private boolean member(long id) throws Exception {
        return transactions.write(transaction -> GamePeopleService.mayBeMember(transaction, id));
    }

    // Privacy -----------------------------------------------------------------------------------------------

    @Test
    void noLogHasACodeANameOrAPassword() throws Exception {
        String code = code(1);
        String name = unique("Logged");
        Client phone = new Client();
        ok(phone.call("POST", "game-invitations/check", Map.of("code", code)));
        ok(phone.accept(code, name, PASSWORD));
        long person = json(ok(phone.call("GET", "session", null))).get("id").asLong();
        String passwordCode = passwordCode(person);
        refused(409, "nameTaken", new Client().accept(code(1), name, PASSWORD));
        ok(admin.call("POST", "game-people/" + person + "/block", null));
        refused(404, "invalid", phone.accept(passwordCode, null, PASSWORD));
        String log = "";
        for (int i = 0; i < 100 && !log.contains("game-invitations/accept"); i++) {
            Thread.sleep(50);
            log = Files.readString(accessLog);
        }
        assertTrue(log.contains("game-invitations/accept"));
        for (String secret : List.of(code, passwordCode, name, name.substring(7), PASSWORD)) {
            assertFalse(log.contains(secret));
            assertFalse(Files.readString(serverLog).contains(secret));
        }
    }

    // Access that outlives its reason ------------------------------------------------------------------------

    private HttpResponse<String> share(Client client, String kind, long id) throws Exception {
        return client.send("POST", "share/" + kind, "application/x-www-form-urlencoded", kind + "Id=" + id
                + "&expiration=" + URLEncoder.encode(Instant.now().plus(Duration.ofDays(900)).toString(),
                        StandardCharsets.UTF_8));
    }

    private Client account(String name, boolean administrator) throws Exception {
        ok(admin.call("POST", "users", Map.of("name", name, "email", name, "password", PASSWORD,
                "administrator", administrator)));
        Client client = new Client();
        ok(client.signIn(name, PASSWORD));
        return client;
    }

    private long id(Client client) throws Exception {
        return json(ok(client.call("GET", "session", null))).get("id").asLong();
    }

    @Test
    void nobodyInAGameSharesItsTrackers() throws Exception {
        Someone person = person();
        // An account from before there were people.
        Client old = account(unique("old"), false);
        long session = prepared("{}");
        long real = group();
        resources.addGroup(session, real, "player", null);
        GameMember player = plan(session, "player");
        long tracker = device();
        members.bindTracker(session, player.id(), tracker);
        members.bindAccount(session, player.id(), id(old));
        long copy = device();
        resources.addMirror(session, copy, player.id(), "hunter", null);
        long own = device();
        for (long account : List.of(person.id(), id(old))) {
            for (long device : List.of(tracker, copy, own)) {
                execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", account, device);
            }
            execute("INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)", account, real);
        }
        long shares = number("SELECT COUNT(*) FROM tc_users WHERE temporary = TRUE");
        for (Client client : List.of(person.phone(), old)) {
            assertEquals(403, share(client, "device", tracker).statusCode());
            assertEquals(403, share(client, "device", copy).statusCode());
            assertEquals(403, share(client, "group", real).statusCode());
        }
        assertEquals(403, share(person.phone(), "device", own).statusCode());
        assertEquals(shares, number("SELECT COUNT(*) FROM tc_users WHERE temporary = TRUE"));

        // Traccar's shares of anything else, and those of administrators.
        Client guest = new Client();
        guest.token = ok(share(old, "device", own));
        assertEquals(own, json(ok(guest.call("GET", "devices", null))).get(0).get("id").asLong());
        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", id(admin), tracker);
        ok(share(admin, "device", tracker));
    }

    @Test
    void anAdministratorWhoStopsBeingOneLosesTheSessions() throws Exception {
        String name = unique("former operator");
        Client former = account(name, true);
        long id = id(former);
        long session = prepared("{}");
        long group = group();
        injector.getInstance(org.traccar.game.GameResourceService.class).addGroup(session, group, "player", null);
        long outside = group();
        execute("INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)", id, outside);
        String links = "SELECT COUNT(*) FROM tc_user_group WHERE userid = ? AND groupid = ?";
        assertEquals(1, number(links, id, group));

        var user = (com.fasterxml.jackson.databind.node.ObjectNode) json(ok(former.call("GET", "session", null)));
        ok(admin.call("PUT", "users/" + id, user.put("administrator", false)));
        assertEquals(0, number(links, id, group));
        assertEquals(1, number(links, id, outside));

        // The same through OpenID, which carries the right with every sign-in.
        ok(admin.call("PUT", "users/" + id, user.put("administrator", true)));
        assertEquals(1, number(links, id, group));
        injector.getInstance(LoginService.class).login(name, name, false);
        assertEquals(0, number(links, id, group));
    }

    @Test
    void openIdNeverTakesOverAPerson() throws Exception {
        String name = unique("operator").replace(' ', '.') + "@example.ch";
        Client phone = new Client();
        long id = json(ok(phone.accept(code(1), name, PASSWORD))).get("id").asLong();
        LoginService login = injector.getInstance(LoginService.class);
        assertThrows(SecurityException.class, () -> login.login(name.toUpperCase(), "The operator", true));
        assertThrows(SecurityException.class, () -> login.login(name, name, (Boolean) null));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_users WHERE id = ? AND administrator = FALSE AND name = ?",
                id, name));
    }

}
