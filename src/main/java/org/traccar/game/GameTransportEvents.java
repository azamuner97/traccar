/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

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
 * </ul>
 * Every event names {@code memberId}, {@code memberLabel}, {@code displayName}, {@code trackerId} (when bound),
 * {@code entryType} and the whole {@code entry} after the change (a deleted one as it was). The events go to
 * administrators only. The English {@code message} is the Tool's fallback.
 */
public final class GameTransportEvents {

    public static final String ENTERED = "entered";
    public static final String LEFT = "left";
    public static final String CHANGED = "changed";
    public static final String ADDED = "added";
    public static final String DELETED = "deleted";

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

}
