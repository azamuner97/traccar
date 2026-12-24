package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Tool's entries of the session log: their validation, the key that makes a repeated upload harmless, the notice
 * to operators, and how they are told from execution events.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class GameSessionLogTest extends GameTestBase {

    private static final long EPOCH = 7;

    private GameLogService logs;
    private GameEffectsService effects;

    @Override
    protected void createServices() {
        logs = new GameLogService(transactions, publisher);
        effects = effectsService();
    }

    @BeforeEach
    void clearPublisher() {
        publisher.clear();
    }

    private static ObjectNode data() {
        return JsonNodeFactory.instance.objectNode().put("type", "field.entered").put("severity", "info");
    }

    private static GameLogService.LogInput input(String key, JsonNode data) {
        return new GameLogService.LogInput(key, "field", T0.toString(), "Line " + key, data);
    }

    private static GameLogService.LogInput input(String key) {
        return input(key, data());
    }

    private List<String> keys(long session) throws Exception {
        return strings("SELECT entrykey FROM tc_game_session_logs WHERE gamesessionid = ? AND source = 'tool'"
                + " ORDER BY id", session);
    }

    @Test
    void anEntryIsStoredOnceForItsKey() throws Exception {
        long session = session();
        long other = session();
        // The same key twice in one batch: the first one counts.
        logs.append(session, List.of(new GameLogService.LogInput("a:1", "field", T0.toString(), "first", data()),
                new GameLogService.LogInput("a:1", "game", T0.toString(), "again", data()), input("a:2")));
        assertEquals(List.of("a:1", "a:2"), keys(session));
        // In a second batch, next to a new one.
        logs.append(session, List.of(input("a:2"), input("a:3"), input("a:1")));
        assertEquals(List.of("a:1", "a:2", "a:3"), keys(session));
        assertEquals("first", logs.list(session, null, 0, null, false).items().getFirst().message());
        // Another session has its own keys, and keys differ by case.
        logs.append(other, List.of(input("a:1"), input("A:1")));
        assertEquals(List.of("a:1", "A:1"), keys(other));
        assertEquals(3, keys(session).size());
        // The database enforces it as well.
        assertThrows(java.sql.SQLException.class, () -> execute("INSERT INTO tc_game_session_logs (gamesessionid,"
                + " source, entrykey, category, occurredat, message) VALUES (?, 'tool', 'a:1', 'field', ?, 'x')",
                session, T0));
        assertThrows(java.sql.SQLException.class, () -> execute("INSERT INTO tc_game_session_logs (gamesessionid,"
                + " source, category, occurredat, message) VALUES (?, 'other', 'field', ?, 'x')", session, T0));
    }

    @Test
    void operatorsGetOneNoticePerBatchThatStoredSomething() throws Exception {
        long session = session();
        logs.append(session, List.of(input("n:1"), input("n:2"), input("n:3")));
        assertEquals(1, Collections.frequency(publisher.operatorTopics, GamePublisher.LOG));
        // Partly new: one. All known: none.
        logs.append(session, List.of(input("n:3"), input("n:4")));
        assertEquals(2, Collections.frequency(publisher.operatorTopics, GamePublisher.LOG));
        logs.append(session, List.of(input("n:1"), input("n:4")));
        assertEquals(2, Collections.frequency(publisher.operatorTopics, GamePublisher.LOG));
        // A refused batch stores nothing and tells nobody; members are never told.
        assertStatus(400, () -> logs.append(session, List.of(input("n:5"), input("bad key"))));
        assertEquals(4, keys(session).size());
        assertEquals(2, publisher.operatorTopics.size());
        assertTrue(publisher.invalidations.isEmpty() && publisher.events.isEmpty());
    }

    @Test
    void entriesNeedAValidKeyCategoryAndData() throws Exception {
        long session = session();
        List<GameLogService.LogInput> invalid = new ArrayList<>();
        for (String key : new String[] {null, "", "with space", "a/b", "\u00e4", "k".repeat(81), "a\n"}) {
            invalid.add(input(key));
        }
        for (String category : new String[] {null, "", "upload", "request", "Field"}) {
            invalid.add(new GameLogService.LogInput("ok", category, T0.toString(), "x", data()));
        }
        invalid.add(input("ok", null));
        invalid.add(input("ok", JsonNodeFactory.instance.nullNode()));
        invalid.add(input("ok", json("[]")));
        invalid.add(input("ok", json("\"text\"")));
        for (String text : List.of("{}", "{\"severity\": \"info\"}", "{\"type\": \"\", \"severity\": \"info\"}",
                "{\"type\": 5, \"severity\": \"info\"}", "{\"type\": null, \"severity\": \"info\"}",
                "{\"type\": \"" + "t".repeat(65) + "\", \"severity\": \"info\"}", "{\"type\": \"x\"}",
                "{\"type\": \"x\", \"severity\": \"fatal\"}", "{\"type\": \"x\", \"severity\": 1}")) {
            invalid.add(input("ok", json(text)));
        }
        invalid.add(new GameLogService.LogInput("ok", "field", "today", "x", data()));
        invalid.add(new GameLogService.LogInput("ok", "field", T0.toString(), null, data()));
        invalid.add(null);
        for (GameLogService.LogInput entry : invalid) {
            List<GameLogService.LogInput> batch = new ArrayList<>(List.of(input("good")));
            batch.add(entry);
            assertStatus(400, () -> logs.append(session, batch));
        }
        assertStatus(400, () -> logs.append(session, null));
        assertStatus(400, () -> logs.append(session, List.of()));
        assertStatus(400, () -> logs.append(session, Collections.nCopies(GameLogService.MAX_BATCH + 1,
                input("many"))));
        assertStatus(404, () -> logs.append(-1, List.of(input("good"))));
        assertTrue(keys(session).isEmpty());

        // The limits themselves are accepted, in every category and severity.
        int index = 0;
        for (String category : GameLogService.TOOL_CATEGORIES) {
            logs.append(session, List.of(new GameLogService.LogInput("c:" + index++, category, T0.toString(), "x",
                    data())));
        }
        for (String severity : GameLogService.SEVERITIES) {
            logs.append(session, List.of(input("s:" + index++, data().put("severity", severity))));
        }
        logs.append(session, List.of(input("k".repeat(80), data().put("type", "t".repeat(64)))));
        logs.append(session, List.of(input("AZaz09:._-")));
        int accepted = GameLogService.TOOL_CATEGORIES.size() + GameLogService.SEVERITIES.size() + 2;
        assertEquals(accepted, keys(session).size());
        List<GameLogService.LogInput> full = new ArrayList<>();
        for (int i = 0; i < GameLogService.MAX_BATCH; i++) {
            full.add(input("full:" + i));
        }
        logs.append(session, full);
        logs.append(session, full);
        assertEquals(accepted + GameLogService.MAX_BATCH, keys(session).size());
    }

    @Test
    void entryDataIsLimitedInUtf8Bytes() throws Exception {
        long session = session();
        int overhead = data().put("text", "").toString().getBytes(StandardCharsets.UTF_8).length;
        int free = GameEvent.MAX_DATA - overhead;
        String fits = "\uD83D\uDE80".repeat(free / 4) + "x".repeat(free % 4);
        logs.append(session, List.of(input("fits", data().put("text", fits))));
        assertEquals(fits, logs.list(session, null, 0, null, false).items().getFirst().data().get("text").asText());
        assertStatus(400, () -> logs.append(session, List.of(input("large", data().put("text", fits + "x")))));
        assertEquals(List.of("fits"), keys(session));
    }

    @Test
    void theLogNamesItsSourcesAndEventsAreTheServersRows() throws Exception {
        long session = session();
        logs.append(session, List.of(input("t:1")));
        GameEvent event = transactions.write(transaction -> {
            transaction.lockSession(session);
            return GameLogService.event(transaction, publisher, session, GameEvent.GAME, "Server line",
                    JsonNodeFactory.instance.objectNode().put("type", "test"));
        });
        logs.append(session, List.of(new GameLogService.LogInput("t:2", "game", T0.toString(), "Tool line", data())));

        var all = logs.list(session, null, 0, null, false).items();
        assertEquals(List.of("tool", "server", "tool"), all.stream().map(GameLogService.LogEntry::source).toList());
        assertEquals("t:1", all.get(0).key());
        assertNull(all.get(1).key());
        assertEquals("field.entered", all.get(0).data().get("type").asText());
        assertEquals("info", all.get(0).data().get("severity").asText());
        // A Tool entry has data as well, so only the source tells an event; also within a shared category.
        assertEquals(List.of(event.id()), logs.list(session, null, 0, null, true).items().stream()
                .map(GameLogService.LogEntry::id).toList());
        assertEquals(List.of("Server line"), logs.list(session, null, 0, "game", true).items().stream()
                .map(GameLogService.LogEntry::message).toList());
        assertEquals(List.of("Server line", "Tool line"), logs.list(session, null, 0, "game", false).items().stream()
                .map(GameLogService.LogEntry::message).toList());
    }

    @Test
    void theLogsOfADeliveryFollowTheSameRules() throws Exception {
        long session = session();
        lease(session, EPOCH);
        logs.append(session, List.of(input("d:1")));
        publisher.clear();
        String first = "delivery-" + UUID.randomUUID();
        var delivery = delivery(first, input("d:1"), input("d:2"), input("d:2"));
        effects.apply(session, EPOCH, delivery);
        assertEquals(List.of("d:1", "d:2"), keys(session));
        assertEquals(List.of(GamePublisher.LOG), publisher.operatorTopics);
        // A replay stores and announces nothing; neither does a new delivery of known entries.
        publisher.clear();
        assertTrue(effects.apply(session, EPOCH, delivery).replayed());
        effects.apply(session, EPOCH, delivery("delivery-" + UUID.randomUUID(), input("d:1"), input("d:2")));
        assertTrue(publisher.operatorTopics.isEmpty());
        // An invalid entry refuses the whole delivery.
        String refused = "delivery-" + UUID.randomUUID();
        assertStatus(400, () -> effects.apply(session, EPOCH, delivery(refused, input("d:3"), input("d:4", null))));
        assertEquals(List.of("d:1", "d:2"), keys(session));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_deliveries WHERE deliveryid = ?", refused));
        assertTrue(publisher.operatorTopics.isEmpty());
    }

    private static GameEffectsService.Delivery delivery(String id, GameLogService.LogInput... entries) {
        return new GameEffectsService.Delivery(id, List.of(), null, null, null, List.of(entries), null, null);
    }

}
