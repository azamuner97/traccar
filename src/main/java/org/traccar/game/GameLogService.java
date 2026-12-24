/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The append-only session log (tc_game_session_logs), read by operators.
 *
 * <p>Rows of the source {@code server} are execution events ({@link GameEvent}): the server writes them for the
 * changes it makes and pushes them to administrators after commit. Rows of the source {@code tool} are entries the
 * controlling Tool appends for what only it observes; each has a {@code key} that is unique in its session, so an
 * entry sent again is stored once. Both carry {@code data} with their {@code type}.
 */
@Singleton
public class GameLogService {

    public static final int MAX_BATCH = 500;
    public static final int MAX_MESSAGE = 16384;
    public static final int MAX_TYPE = 64;

    /** Who wrote a row: the server (an execution event) or the controlling Tool. */
    public static final String SERVER = "server";
    public static final String TOOL = "tool";

    /** The categories of the Tool's entries. */
    public static final Set<String> TOOL_CATEGORIES = Set.of("field", "location", "distance", "speed", "timetable",
            "live", "speedhunt", "joker", "game", "transport");
    /** How much attention a Tool entry needs ({@code data.severity}). */
    public static final Set<String> SEVERITIES = Set.of("error", "warning", "info", "success");

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9:._-]{1,80}");

    /**
     * A log entry as submitted; {@code occurredAt} is an ISO-8601 instant. {@code data} is a JSON object of at most
     * {@value GameEvent#MAX_DATA} bytes with a {@code type} and a {@code severity}.
     */
    public record LogInput(String key, String category, String occurredAt, String message, JsonNode data) {
    }

    /** A log row; {@code key} is set on the Tool's entries only. */
    public record LogEntry(long id, String source, String key, String category, Instant occurredAt, String message,
                           JsonNode data) {
    }

    public record LogPage(List<LogEntry> items, String nextCursor, boolean hasMore) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final GameTransactions transactions;
    private final GamePublisher publisher;

    @Inject
    public GameLogService(GameTransactions transactions, GamePublisher publisher) {
        this.transactions = transactions;
        this.publisher = publisher;
    }

    private static String category(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,32}")) {
            throw GameErrors.invalid("Invalid log category");
        }
        return value;
    }

    /** The serialized data of an execution event or a Tool entry, or null when it exceeds the size limit. */
    private static String serialize(JsonNode data) {
        String json;
        try {
            json = JSON.writeValueAsString(data);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalArgumentException(error);
        }
        return json.getBytes(StandardCharsets.UTF_8).length > GameEvent.MAX_DATA ? null : json;
    }

    /** Stores the Tool's entries, all or none; entries whose key the session already has are skipped. */
    public void append(long sessionId, List<LogInput> entries) throws Exception {
        transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            append(transaction, publisher, sessionId, entries);
            return null;
        });
    }

    /**
     * Appends the Tool's entries inside a transaction that holds the session lock (also from effects deliveries).
     * An entry whose key the session has already, or that occurs earlier in the batch, is skipped. Operators are
     * told after commit when at least one entry was stored.
     */
    static void append(GameTransaction transaction, GamePublisher publisher, long sessionId, List<LogInput> entries)
            throws SQLException {
        if (entries == null || entries.isEmpty() || entries.size() > MAX_BATCH) {
            throw GameErrors.invalid("Invalid log batch");
        }
        if (transaction.session() != sessionId) {
            throw new IllegalStateException("Log entries belong to the locked session");
        }
        List<Instant> times = new ArrayList<>();
        List<String> data = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (LogInput entry : entries) {
            if (entry == null || entry.message() == null || entry.message().length() > MAX_MESSAGE) {
                throw GameErrors.invalid("Invalid log entry");
            }
            if (entry.key() == null || !KEY.matcher(entry.key()).matches()) {
                throw GameErrors.invalid("Invalid log entry key");
            }
            if (entry.category() == null || !TOOL_CATEGORIES.contains(entry.category())) {
                throw GameErrors.invalid("Invalid log category");
            }
            times.add(GameTime.parse(entry.occurredAt(), "log time"));
            data.add(entryData(entry.data()));
            keys.add(entry.key());
        }
        Object[] parameters = new Object[keys.size() + 1];
        parameters[0] = sessionId;
        int index = 1;
        for (String key : keys) {
            parameters[index++] = key;
        }
        Set<String> known = new HashSet<>(transaction.list("SELECT entrykey FROM tc_game_session_logs"
                + " WHERE gamesessionid = ? AND entrykey IN (?" + ", ?".repeat(keys.size() - 1) + ")",
                rows -> rows.getString(1), parameters));
        boolean stored = false;
        for (int i = 0; i < entries.size(); i++) {
            LogInput entry = entries.get(i);
            if (known.add(entry.key())) {
                transaction.update("INSERT INTO tc_game_session_logs (gamesessionid, source, entrykey, category,"
                        + " occurredat, message, data) VALUES (?, ?, ?, ?, ?, ?, ?)", sessionId, TOOL, entry.key(),
                        entry.category(), times.get(i), entry.message(), data.get(i));
                stored = true;
            }
        }
        if (stored) {
            transaction.afterCommit(() -> publisher.operators(GamePublisher.LOG));
        }
    }

    /** Validates a Tool entry's data and returns it serialized. */
    private static String entryData(JsonNode data) {
        if (data == null || !data.isObject()) {
            throw GameErrors.invalid("Log entry data must be a JSON object");
        }
        JsonNode type = data.get("type");
        if (type == null || !type.isTextual() || type.textValue().isBlank() || type.textValue().length() > MAX_TYPE) {
            throw GameErrors.invalid("Invalid log entry type");
        }
        JsonNode severity = data.get("severity");
        if (severity == null || !severity.isTextual() || !SEVERITIES.contains(severity.textValue())) {
            throw GameErrors.invalid("Invalid log entry severity");
        }
        String json = serialize(data);
        if (json == null) {
            throw GameErrors.invalid("Log entry data exceeds " + GameEvent.MAX_DATA + " bytes");
        }
        return json;
    }

    /**
     * Writes an execution event inside a transaction that holds the session lock. The transaction pushes its events
     * to administrators once after commit, in the session's event ID order. {@code data} is a JSON object of at most
     * {@value GameEvent#MAX_DATA} bytes.
     */
    public static GameEvent event(GameTransaction transaction, GamePublisher publisher, long sessionId,
                                  String category, String message, JsonNode data) throws SQLException {
        if (!GameEvent.CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("Unknown game event category " + category);
        }
        if (data == null || !data.isObject()) {
            throw new IllegalArgumentException("Game event data must be a JSON object");
        }
        String json = serialize(data);
        if (json == null) {
            throw new IllegalArgumentException("Game event data exceeds " + GameEvent.MAX_DATA + " bytes");
        }
        if (transaction.session() != sessionId) {
            throw new IllegalStateException("A game event belongs to the locked session");
        }
        String text = truncate(message);
        Instant now = transaction.now();
        long id = transaction.insert("INSERT INTO tc_game_session_logs (gamesessionid, source, category, occurredat,"
                + " message, data) VALUES (?, ?, ?, ?, ?, ?)", sessionId, SERVER, category, now, text, json);
        GameEvent event = new GameEvent(id, sessionId, category, now.toString(), text, data.deepCopy());
        transaction.event(publisher, event);
        return event;
    }

    /**
     * Cuts a message to {@value #MAX_MESSAGE} UTF-16 code units, the unit of the limit, without splitting a surrogate
     * pair (review WC-9).
     */
    static String truncate(String message) {
        if (message.length() <= MAX_MESSAGE) {
            return message;
        }
        int end = Character.isHighSurrogate(message.charAt(MAX_MESSAGE - 1))
                && Character.isLowSurrogate(message.charAt(MAX_MESSAGE)) ? MAX_MESSAGE - 1 : MAX_MESSAGE;
        return message.substring(0, end);
    }

    private static JsonNode data(String value) {
        if (value == null) {
            return null;
        }
        try {
            return JSON.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return null;
        }
    }

    /**
     * One page of the log in insertion order, optionally of one category, after {@code cursor}. With {@code events}
     * only execution events (source {@code server}) are listed, so the Tool catches up by the last event ID it showed.
     */
    public LogPage list(long sessionId, String cursor, int requestedLimit, String category, boolean events)
            throws Exception {
        int limit = requestedLimit == 0 ? 500 : requestedLimit;
        if (limit < 1 || limit > 1000 || cursor != null && !cursor.matches("[0-9]{1,18}")) {
            throw GameErrors.invalid("Invalid log pagination");
        }
        String filter = category == null ? null : category(category);
        long after = cursor == null ? 0 : Long.parseLong(cursor);
        return transactions.read(transaction -> {
            GameDocumentService.sessionExists(transaction, sessionId);
            List<LogEntry> items = transaction.list("SELECT id, source, entrykey, category, occurredat, message, data"
                    + " FROM tc_game_session_logs WHERE gamesessionid = ? AND id > ?"
                    + (events ? " AND source = '" + SERVER + "'" : "")
                    + (filter == null ? "" : " AND category = ?") + " ORDER BY id", limit + 1,
                    rows -> new LogEntry(rows.getLong("id"), rows.getString("source"), rows.getString("entrykey"),
                            rows.getString("category"), GameTime.get(rows, "occurredat"), rows.getString("message"),
                            data(rows.getString("data"))),
                    filter == null ? new Object[] {sessionId, after} : new Object[] {sessionId, after, filter});
            boolean more = items.size() > limit;
            List<LogEntry> page = more ? items.subList(0, limit) : items;
            String next = page.isEmpty() ? Long.toString(after) : Long.toString(page.getLast().id());
            return new LogPage(List.copyOf(page), next, more);
        });
    }

}
