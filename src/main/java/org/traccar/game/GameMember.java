/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;
import java.util.List;

/**
 * A stable place in a game: session, role and number. {@code userId} is the account the member is bound to, in every
 * phase of the session; {@code openUserId} is the same account while it plays the member: in an open session. Whoever
 * asks what an account may do or learn now asks for the second. A retired member has no account but keeps its tracker.
 * {@code stateRevision} is the member state revision of a player or supporter and null for hunters and
 * spectators; it is operator and hunter data (plan §2.4).
 */
public record GameMember(long id, long gameSessionId, String role, int number, String displayName, Long userId,
                         @JsonIgnore Long openUserId, Long trackerId, String state, Instant createdAt,
                         Instant retiredAt, Long stateRevision) {

    public static final String PLAYER = "player";
    public static final String SUPPORTER = "supporter";
    public static final String HUNTER = "hunter";
    public static final String SPECTATOR = "spectator";
    /** The roles whose members have trackers. */
    public static final List<String> TRACKED = List.of(PLAYER, SUPPORTER, HUNTER);
    public static final String ACTIVE = "active";
    public static final String RETIRED = "retired";

    public boolean active() {
        return ACTIVE.equals(state);
    }

    /** The tracker while the member takes part: a retired member keeps its tracker only for what it did before. */
    public Long activeTrackerId() {
        return active() ? trackerId : null;
    }

    /** Players and supporters have a member state row: the lock target and revision of their game state. */
    public static boolean hasState(String role) {
        return PLAYER.equals(role) || SUPPORTER.equals(role);
    }

    /** "player 3", for messages. */
    public String label() {
        return role + " " + number;
    }

}
