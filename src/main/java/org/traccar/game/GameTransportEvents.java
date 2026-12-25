/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;

/**
 * The {@code transport} execution events, with {@code data.type}:
 * <ul>
 * <li>{@code entered}: a participant entered; {@code late} when the tap arrived more than
 * {@value GameTransport#LATE_SECONDS} s after its time, {@code changedLine} when it ended their open entry of the
 * same type at the same moment.</li>
 * <li>{@code left}: an entry of the participant ended, with {@code late}.</li>
 * <li>{@code changed}: an entry was corrected {@code by} someone; {@code before} is the entry before it, and
 * {@code lowered} is true when it has fewer stations now.</li>
 * <li>{@code added} and {@code deleted}: an operator ({@code by}) added or deleted an entry.</li>
 * <li>{@code exceeded}: a limit was exceeded; {@code violation} says which and what happens now, {@code entry} is
 * the entry it belongs to, which can be another one than the changed one.</li>
 * <li>{@code withinLimit}: the person is within the limit of {@code violation} again, because of {@code cause}.</li>
 * <li>{@code decided}: an operator ({@code by}) started the penalty of a {@code violation} or ignored it.</li>
 * <li>{@code reminded}: the server reminded the person about {@code entry}; {@code kind} says of what
 * ({@link GameTransportReminders}), and {@code first} of a reminder about an entry that is open for a long time whether
 * it is the first one.</li>
 * </ul>
 * Every event names {@code memberId}, {@code memberLabel}, {@code displayName}, {@code trackerId} (when bound),
 * {@code entryType} and the whole {@code entry} after the change (a deleted one as it was; the events about a
 * violation have none when its entry was deleted). The events go to administrators only. The English {@code message}
 * is the Tool's fallback.
 */
public final class GameTransportEvents {

    public static final String ENTERED = "entered";
    public static final String LEFT = "left";
    public static final String CHANGED = "changed";
    public static final String ADDED = "added";
    public static final String DELETED = "deleted";
    public static final String EXCEEDED = "exceeded";
    public static final String WITHIN_LIMIT = "withinLimit";
    public static final String DECIDED = "decided";
    public static final String REMINDED = "reminded";

    /** What a violation and its entry may take of an event; beyond it {@code changeDetail} is left out. */
    private static final int MAX_VIOLATION = GameEvent.MAX_DATA - 1024;

    private static final ObjectMapper JSON = JsonMapper.builder()
            .addModule(new SimpleModule().addSerializer(Instant.class, ToStringSerializer.instance))
            .build();

    private GameTransportEvents() {
    }

    /** What every event names. */
    private static GameEventData data(GameTransaction transaction, long sessionId, String type,
                                      GameTransport.EntryView entry) throws SQLException {
        GameEventData data = new GameEventData(type);
        String name = data.person(transaction, sessionId, entry.memberId());
        return data.code("memberLabel", name).code("entryType", entry.type()).set("entry", JSON.valueToTree(entry));
    }

    /** An entry as the API shows it, or null. */
    static JsonNode json(GameTransport.EntryView entry) {
        return entry == null ? null : JSON.valueToTree(entry);
    }

    private static String name(GameTransaction transaction, long sessionId, GameTransport.EntryView entry)
            throws SQLException {
        return GameMemberRepository.find(transaction, sessionId, entry.memberId())
                .map(member -> GameEventData.displayName(member.displayName())).orElse("member " + entry.memberId());
    }

    /** "ride at 2026-01-15T12:00:00Z (taxi)". */
    private static String title(GameTransport.EntryView entry) {
        return GameTransport.BUILDING.equals(entry.type()) ? "building visit at " + entry.enteredAt()
                : "ride at " + entry.enteredAt() + " (" + GameTransport.label(entry.type()) + ")";
    }

    private static String stations(GameTransport.EntryView entry, String before) {
        return entry.stations() == null ? "" : before + GameTransport.amount(GameTransport.STATIONS, entry.stations());
    }

    private static String by(String actor) {
        return actor == null ? "" : " by " + actor;
    }

    static void entered(GameTransaction transaction, GamePublisher publisher, long sessionId,
                        GameTransport.EntryView entry, boolean late, boolean changedLine) throws SQLException {
        data(transaction, sessionId, ENTERED, entry).put("late", late).put("changedLine", changedLine)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT, name(transaction, sessionId, entry)
                        + " entered " + (GameTransport.BUILDING.equals(entry.type()) ? "a building"
                                : GameTransport.label(entry.type())) + stations(entry, " for ")
                        + (late ? " at " + entry.enteredAt() : "") + ".");
    }

    static void left(GameTransaction transaction, GamePublisher publisher, long sessionId,
                     GameTransport.EntryView entry, boolean late) throws SQLException {
        data(transaction, sessionId, LEFT, entry).put("late", late)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT, name(transaction, sessionId, entry)
                        + " left " + (GameTransport.BUILDING.equals(entry.type()) ? "a building"
                                : GameTransport.label(entry.type())) + " after "
                        + GameTransport.amount(GameTransport.MINUTES, entry.countedSeconds() / 60)
                        + stations(entry, " and ") + (late ? " at " + entry.leftAt() : "") + ".");
    }

    static void changed(GameTransaction transaction, GamePublisher publisher, long sessionId,
                        GameTransport.EntryView before, GameTransport.EntryView entry, String by)
            throws SQLException {
        boolean lowered = before.type().equals(entry.type()) && before.stations() != null
                && (entry.stations() == null || entry.stations() < before.stations());
        data(transaction, sessionId, CHANGED, entry).set("before", JSON.valueToTree(before)).name("by", by)
                .put("lowered", lowered)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT, "The " + title(before) + " of "
                        + name(transaction, sessionId, entry) + " was changed" + by(by) + ".");
    }

    static void added(GameTransaction transaction, GamePublisher publisher, long sessionId,
                      GameTransport.EntryView entry, String by) throws SQLException {
        data(transaction, sessionId, ADDED, entry).name("by", by)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT, "A " + title(entry) + " of "
                        + name(transaction, sessionId, entry) + " was added" + by(by) + ".");
    }

    static void deleted(GameTransaction transaction, GamePublisher publisher, long sessionId,
                        GameTransport.EntryView entry, String by) throws SQLException {
        data(transaction, sessionId, DELETED, entry).name("by", by)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT, "The " + title(entry) + " of "
                        + name(transaction, sessionId, entry) + " was deleted" + by(by) + ".");
    }

    static void reminded(GameTransaction transaction, GamePublisher publisher, long sessionId,
                         GameTransport.EntryView entry, String kind, Boolean first) throws SQLException {
        String what = switch (kind) {
            case GameTransportReminders.TIME_ALMOST_UP -> "that the time is almost up";
            case GameTransportReminders.STATIONS_MISSING -> "to enter the number of stations";
            default -> "that the entry is still open";
        };
        data(transaction, sessionId, REMINDED, entry).code("kind", kind).put("first", first)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT, name(transaction, sessionId, entry)
                        + " was reminded " + what + ": " + title(entry) + ".");
    }

    // Violations --------------------------------------------------------------------------------------------

    /** The data of an event about a violation; {@code entry} is the one it belongs to, or null. */
    private static GameEventData data(GameTransaction transaction, long sessionId, String type,
                                      GameTransport.Violation violation, GameTransport.EntryView entry)
            throws SQLException {
        GameEventData data = new GameEventData(type);
        String name = data.person(transaction, sessionId, violation.memberId());
        data.code("memberLabel", name).code("entryType", violation.type());
        ObjectNode content = JSON.valueToTree(violation);
        int size = content.toString().getBytes(StandardCharsets.UTF_8).length;
        if (entry != null) {
            JsonNode shown = json(entry);
            data.set("entry", shown);
            size += shown.toString().getBytes(StandardCharsets.UTF_8).length;
        }
        if (size > MAX_VIOLATION) {
            content.remove("changeDetail");
        }
        return data.set("violation", content);
    }

    private static String name(GameTransport.Violation violation) {
        return GameEventData.displayName(violation.memberName());
    }

    static void exceeded(GameTransaction transaction, GamePublisher publisher, long sessionId,
                         GameTransport.Violation violation, GameTransport.EntryView entry) throws SQLException {
        String then = violation.waiting() ? "; an operator decides"
                : violation.liveUploadId() == null ? "; a live ping starts when the game runs" : "; a live ping runs";
        data(transaction, sessionId, EXCEEDED, violation, entry)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT, name(violation)
                        + " exceeded the limit for " + GameTransport.label(violation.type()) + ": "
                        + GameTransport.exceededText(violation.unit(), violation.scope(), violation.used(),
                                violation.allowed()) + then + ".");
    }

    static void withinLimit(GameTransaction transaction, GamePublisher publisher, long sessionId,
                            GameTransport.Violation violation, GameTransport.EntryView entry, String cause)
            throws SQLException {
        data(transaction, sessionId, WITHIN_LIMIT, violation, entry).code("cause", cause)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT, name(violation)
                        + " is within the limit for " + GameTransport.label(violation.type()) + " again.");
    }

    static void decided(GameTransaction transaction, GamePublisher publisher, long sessionId,
                        GameTransport.Violation violation, GameTransport.EntryView entry, String by)
            throws SQLException {
        data(transaction, sessionId, DECIDED, violation, entry).name("by", by)
                .write(transaction, publisher, sessionId, GameEvent.TRANSPORT,
                        (GameTransport.PENALIZED.equals(violation.state()) ? "A penalty for " : "No penalty for ")
                                + name(violation) + " (" + GameTransport.label(violation.type())
                                + ") was decided" + by(by) + ".");
    }

}
