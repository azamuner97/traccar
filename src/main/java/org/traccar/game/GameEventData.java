/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The data of an execution event that reports a change ({@link GameChangeEvents}, {@link GameJokerEvents}). Such an
 * event is written in the transaction of the change and must never make it fail, so texts are cleaned and shortened
 * here and the whole object is cut to {@link GameEvent#MAX_DATA}. Missing values are left out. Account e-mail addresses
 * never get into an event: labels fall back to them when an account has no name.
 */
final class GameEventData {

    /** The most items a {@code changes} list holds. */
    static final int MAX_CHANGES = 20;
    static final String CHANGES = "changes";

    private static final int NAME = 128;
    /** Texts up to this length are identifiers, times and codes, which are never shortened. */
    private static final int FIXED = 40;
    private static final String NO_NAME = "administrator";
    private static final Pattern ADDRESS = Pattern.compile("[^\\s@<>()\\[\\]\"',;:]+@[^\\s@<>()\\[\\]\"',;:]+");

    private final ObjectNode data = JsonNodeFactory.instance.objectNode();

    GameEventData(String type) {
        data.put("type", type);
    }

    GameEventData put(String field, Long value) {
        if (value != null) {
            data.put(field, value);
        }
        return this;
    }

    GameEventData put(String field, Integer value) {
        if (value != null) {
            data.put(field, value);
        }
        return this;
    }

    GameEventData put(String field, Boolean value) {
        if (value != null) {
            data.put(field, value);
        }
        return this;
    }

    GameEventData put(String field, Instant value) {
        if (value != null) {
            data.put(field, value.toString());
        }
        return this;
    }

    /** A code of the server's own, such as an outcome. */
    GameEventData code(String field, String value) {
        if (value != null) {
            data.put(field, value);
        }
        return this;
    }

    /** A person's or computer's name that comes from an account or the Tool. */
    GameEventData name(String field, String value) {
        return code(field, name(value));
    }

    GameEventData text(String field, String value, int length) {
        return code(field, text(value, length));
    }

    GameEventData set(String field, JsonNode value) {
        data.set(field, value);
        return this;
    }

    GameEventData strings(String field, List<String> values) {
        ArrayNode array = data.putArray(field);
        values.forEach(array::add);
        return this;
    }

    /**
     * Adds a member of the session: {@code memberId}, {@code trackerId} (when bound) and {@code displayName};
     * returns the display name.
     */
    String person(GameTransaction transaction, long sessionId, long memberId) throws SQLException {
        return person(data, memberId, GameMemberRepository.find(transaction, sessionId, memberId).orElse(null));
    }

    static String person(ObjectNode data, long memberId, GameMember member) {
        String name = member == null ? "member " + memberId : displayName(member.displayName());
        data.put("memberId", memberId);
        if (member != null && member.trackerId() != null) {
            data.put("trackerId", member.trackerId());
        }
        data.put("displayName", name);
        return name;
    }

    /** Writes the event in the transaction of the change it reports. */
    void write(GameTransaction transaction, GamePublisher publisher, long sessionId, String category, String message)
            throws SQLException {
        fit(data);
        GameLogService.event(transaction, publisher, sessionId, category, message, data);
    }

    // Texts -------------------------------------------------------------------------------------------------

    /** Without control characters and unpaired surrogates, which have no valid serialization. */
    private static String clean(String value) {
        return value.replaceAll("\\p{Cntrl}", " ").replaceAll("\\p{Cs}", "?").strip();
    }

    /** At most {@code length} UTF-16 code units with a final ellipsis, never splitting a surrogate pair. */
    private static String shorten(String value, int length) {
        if (value.length() <= length) {
            return value;
        }
        int end = length - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end) + "…";
    }

    private static String clean(String value, int length, String address) {
        if (value == null) {
            return null;
        }
        // Only the start of a very long text can remain, so only that is searched for addresses.
        String start = value.length() > length * 4 ? value.substring(0, length * 4) : value;
        String cleaned = shorten(ADDRESS.matcher(clean(start)).replaceAll(address), length);
        return cleaned.isEmpty() ? null : cleaned;
    }

    /** A member's name in the session, which the operator chose. */
    static String displayName(String value) {
        return value == null ? null : clean(value);
    }

    /** A free text, or null when it is blank. */
    static String text(String value, int length) {
        return clean(value, length, "(e-mail address)");
    }

    /** The label of an account or a Tool, or null when it is blank. */
    static String name(String value) {
        return clean(value, NAME, NO_NAME);
    }

    /** {@code ": reason."}, or a full stop without a reason, to end a message. */
    static String because(String reason) {
        String text = text(reason, 512);
        return text == null ? "." : ": " + text + (text.matches(".*[.!?…]") ? "" : ".");
    }

    /** "A", "A and B" or "A, B and C". */
    static String list(List<String> values) {
        return values.size() < 2 ? String.join("", values)
                : String.join(", ", values.subList(0, values.size() - 1)) + " and " + values.getLast();
    }

    // Size --------------------------------------------------------------------------------------------------

    private static int size(ObjectNode data) {
        return data.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    /** Cuts the data to the size limit: first the last items of its {@code changes}, then its longest texts. */
    static void fit(ObjectNode data) {
        while (size(data) > GameEvent.MAX_DATA) {
            if (data.get(CHANGES) instanceof ArrayNode changes && changes.size() > 1) {
                changes.remove(changes.size() - 1);
                continue;
            }
            ObjectNode owner = null;
            String longest = null;
            int length = FIXED;
            for (ObjectNode node : data.path(CHANGES).path(0) instanceof ObjectNode change
                    ? List.of(data, change) : List.of(data)) {
                for (Map.Entry<String, JsonNode> field : node.properties()) {
                    if (field.getValue().isTextual() && field.getValue().textValue().length() > length) {
                        owner = node;
                        longest = field.getKey();
                        length = field.getValue().textValue().length();
                    }
                }
            }
            if (owner == null) {
                return;
            }
            owner.put(longest, shorten(owner.get(longest).textValue(), Math.max(FIXED, length * 3 / 4)));
        }
    }

}
