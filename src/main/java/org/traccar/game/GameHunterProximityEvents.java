/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.SQLException;
import java.time.Instant;

/**
 * The execution events of hunter proximity jokers (B5), category {@code hunterProximity}, each with
 * {@code data.type}:
 * <ul>
 * <li>{@code started}: a joker started, with a {@code jokerHunterProximity} request ({@code hunterProximityStarted})
 * or by an operator.</li>
 * <li>{@code ended}: it ended, {@code endReason} {@code deadline}, {@code stopped} (an operator), {@code caught} or
 * {@code retired}.</li>
 * <li>{@code durationChanged}: an operator changed its length (API 16): {@code durationSeconds} and
 * {@code deadline} are the new ones, counted from {@code startedAt}, with {@code previousDurationSeconds},
 * {@code previousDeadline} and {@code actor}.</li>
 * </ul>
 * Every event names {@code hunterProximityId}, {@code memberId}, {@code displayName}, {@code trackerId} (when bound),
 * {@code startedAt}, {@code deadline}, {@code durationSeconds}, {@code requestId} and {@code reservationId} (when
 * present) and {@code overAllocated}. Events go to administrators only; the Tool starts and stops watching the
 * distances from them. The English {@code message} is the Tool's fallback.
 */
public final class GameHunterProximityEvents {

    public static final String STARTED = "started";
    public static final String ENDED = "ended";
    public static final String DURATION_CHANGED = "durationChanged";

    private GameHunterProximityEvents() {
    }

    /** The fields every event carries; returns the member's display name. */
    private static String base(GameTransaction transaction, long sessionId, GameState.HunterProximity row,
                               String type, ObjectNode data) throws SQLException {
        var member = GameMemberRepository.find(transaction, sessionId, row.memberId()).orElse(null);
        String name = member == null ? "member " + row.memberId() : member.displayName();
        data.put("type", type);
        data.put("hunterProximityId", row.id());
        data.put("memberId", row.memberId());
        data.put("displayName", name);
        if (member != null && member.trackerId() != null) {
            data.put("trackerId", member.trackerId());
        }
        data.put("startedAt", row.startedAt().toString());
        data.put("deadline", row.deadline().toString());
        data.put("durationSeconds", row.durationSeconds());
        if (row.requestId() != null) {
            data.put("requestId", row.requestId());
        }
        if (row.reservationId() != null) {
            data.put("reservationId", row.reservationId());
        }
        boolean overAllocated = row.reservationId() != null && GameJokerRepository.reservation(transaction,
                sessionId, row.reservationId()).map(GameJokerRepository.Reservation::overAllocated).orElse(false);
        data.put("overAllocated", overAllocated);
        return name;
    }

    static void started(GameTransaction transaction, GamePublisher publisher, long sessionId,
                        GameState.HunterProximity row) throws SQLException {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        String name = base(transaction, sessionId, row, STARTED, data);
        GameLogService.event(transaction, publisher, sessionId, GameEvent.HUNTER_PROXIMITY, "The hunter proximity"
                + " joker of " + name + " is on until " + row.deadline() + " ("
                + GameBreakEvents.minutes(row.startedAt(), row.deadline()) + " min): " + name
                + " is alerted when hunters come within the alert radius.", data);
    }

    static void ended(GameTransaction transaction, GamePublisher publisher, long sessionId,
                      GameState.HunterProximity row, String reason) throws SQLException {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        String name = base(transaction, sessionId, row, ENDED, data);
        data.put("endReason", reason);
        String why = switch (reason) {
            case GameHunterProximityRepository.DEADLINE -> "time is up";
            case GameHunterProximityRepository.STOPPED -> "stopped by an operator";
            case GameHunterProximityRepository.CAUGHT -> name + " was caught";
            default -> name + " was retired";
        };
        GameLogService.event(transaction, publisher, sessionId, GameEvent.HUNTER_PROXIMITY, "The hunter proximity"
                + " joker of " + name + " ended (" + why + ").", data);
    }

    static void durationChanged(GameTransaction transaction, GamePublisher publisher, long sessionId,
                                GameState.HunterProximity row, int previousSeconds, Instant previousDeadline,
                                String actor) throws SQLException {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        String name = base(transaction, sessionId, row, DURATION_CHANGED, data);
        data.put("previousDurationSeconds", previousSeconds);
        data.put("previousDeadline", previousDeadline.toString());
        if (actor != null) {
            data.put("actor", actor);
        }
        GameLogService.event(transaction, publisher, sessionId, GameEvent.HUNTER_PROXIMITY, "The hunter proximity"
                + " joker of " + name + " is now on until " + row.deadline() + " ("
                + GameBreakEvents.minutes(row.startedAt(), row.deadline()) + " min in all; changed by an operator).",
                data);
    }

}
