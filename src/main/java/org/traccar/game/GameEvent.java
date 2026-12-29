/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Set;

/**
 * An execution event (plan B5): a session log row of the source {@code server}, written in the transaction of the
 * change it reports (a change of the controller lease: right after it) and pushed after commit to administrators
 * only, as {@code {"gameEvents": [...]}}. Members never receive it, because it can carry fake and operator
 * coordinates. The Tool catches up from the log by {@code id}.
 */
public record GameEvent(long id, long gameSessionId, String category, String occurredAt, String message,
                        JsonNode data) {

    /** The game state changed, or a test event (phase 0). */
    public static final String GAME = "game";
    public static final String TIMETABLE = "timetable";
    public static final String LIVE = "live";
    public static final String RELAY = "relay";
    public static final String BREAK = "break";
    public static final String HUNTER_PROXIMITY = "hunterProximity";

    public static final String REQUEST = "request";
    public static final String JOKER = "joker";
    public static final String SPEEDHUNT = "speedhunt";
    public static final String CATCH = "catch";
    public static final String CONTROL = "control";
    public static final String SETTINGS = "settings";
    public static final String MEMBER = "member";
    public static final String PUSH = "push";
    /** Rides and building visits ({@link GameTransportEvents}). */
    public static final String TRANSPORT = "transport";
    /** Playing fields ({@link GamePlayingFieldEvents}). */
    public static final String FIELD = "field";

    public static final Set<String> CATEGORIES = Set.of(GAME, TIMETABLE, LIVE, RELAY, BREAK, HUNTER_PROXIMITY,
            REQUEST, JOKER, SPEEDHUNT, CATCH, CONTROL, SETTINGS, MEMBER, PUSH, TRANSPORT, FIELD);

    /** The largest serialized {@code data}, in UTF-8 bytes. */
    public static final int MAX_DATA = 4096;

}
