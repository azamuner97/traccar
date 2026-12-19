/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * One typed game state operation of an effects delivery (plan §3.2), in JSON {@code {"type": "catch", ...}}.
 *
 * <p>The server validates each operation against the current state of its row and answers 409 for an illegal
 * transition. Times are ISO-8601 instants. Speedhunt fakes are not operations: a run's first delivered ping binds
 * every armed speedhunt fake, and the server applies the target's own fake to the target's hunter mirror positions.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
    @JsonSubTypes.Type(value = GameOperation.Catch.class, name = "catch"),
    @JsonSubTypes.Type(value = GameOperation.Release.class, name = "release"),
    @JsonSubTypes.Type(value = GameOperation.PingDelivered.class, name = "pingDelivered"),
    @JsonSubTypes.Type(value = GameOperation.PingFailed.class, name = "pingFailed"),
    @JsonSubTypes.Type(value = GameOperation.RunEnded.class, name = "runEnded"),
    @JsonSubTypes.Type(value = GameOperation.LiveUploadStarted.class, name = "liveUploadStarted"),
    @JsonSubTypes.Type(value = GameOperation.LiveUploadChanged.class, name = "liveUploadChanged"),
    @JsonSubTypes.Type(value = GameOperation.LiveUploadEnded.class, name = "liveUploadEnded"),
    @JsonSubTypes.Type(value = GameOperation.BreakStarted.class, name = "breakStarted"),
    @JsonSubTypes.Type(value = GameOperation.BreakCancelled.class, name = "breakCancelled"),
    @JsonSubTypes.Type(value = GameOperation.HunterProximityStarted.class, name = "hunterProximityStarted"),
    @JsonSubTypes.Type(value = GameOperation.Checkpoint.class, name = "checkpoint"),
})
public sealed interface GameOperation {

    /** The operation's name in the delivery and its outcome. */
    default String name() {
        JsonSubTypes.Type[] types = GameOperation.class.getAnnotation(JsonSubTypes.class).value();
        for (JsonSubTypes.Type type : types) {
            if (type.value() == getClass()) {
                return type.name();
            }
        }
        return getClass().getSimpleName();
    }

    /** A player or supporter is caught: their open requests end and their armed plans and break end. */
    record Catch(long memberId, String actor) implements GameOperation {
    }

    record Release(long memberId) implements GameOperation {
    }

    /**
     * A logical speedhunt ping reached its audiences. Ping 1 of a member without a running speedhunt starts a run
     * with the audience flags, uses a joker of the hunters' pool (the one held for the target, or one more, beyond
     * the allocation only with {@code overAllocate}) and binds the armed speedhunt fakes. Later pings must be the
     * next number. A live ping names its live upload, whose first delivered sample this is. {@code source} is
     * {@code real} or {@code operatorFake}; the server stores {@code jokerFake} when the target's own fake applies.
     */
    record PingDelivered(long targetMemberId, int number, String mode, String source, Boolean toHunters,
                         Boolean toPlayers, Boolean toSupporters, Long requestId, Long liveUploadId,
                         String startedBy, Boolean overAllocate) implements GameOperation {
    }

    /**
     * A ping reached nobody; it leaves no row. Without a running speedhunt on the target, a pool joker armed for
     * the start of one is returned.
     */
    record PingFailed(long targetMemberId, String reason) implements GameOperation {
    }

    /** The target's running speedhunt ends: {@code completed} at the ping limit or {@code terminated}. */
    record RunEnded(long targetMemberId, String outcome, String reason) implements GameOperation {
    }

    /**
     * Repeated uploads start, run by the server at {@code intervalSeconds} until {@code deadline} (plan phase 2): a
     * live speedhunt ping, manual or geofence live tracking of {@code sourceMemberId} to exactly one audience (one
     * stream per target: at most one active manual or geofence upload per member and audience), or a live hunter
     * relay to {@code recipientMemberId}. A hunter relay with {@code useJoker} uses one "Get hunter positions" joker
     * with its first tick that delivers; {@code overAllocate} allows that use beyond the allocation. A live speedhunt
     * ping's first delivered sample is ping {@code pingNumber} (default: the next ping of the target's speedhunt)
     * started by {@code startedBy}; when it starts a speedhunt, {@code overAllocate} allows a pool joker beyond the
     * allocation.
     */
    record LiveUploadStarted(String purpose, Long sourceMemberId, Long recipientMemberId, boolean toHunters,
                             boolean toPlayers, boolean toSupporters, int intervalSeconds, String deadline,
                             String reason, Long requestId, Boolean useJoker, Boolean overAllocate,
                             Integer pingNumber, String startedBy) implements GameOperation {
    }

    /**
     * A tick of an active live upload that delivered: server-internal, never part of a delivery (the server runs
     * live uploads). It records the sample, uses a relay's joker on its first delivering tick and applies a live
     * ping's joker fake.
     */
    record LiveUploadSample(long liveUploadId, Boolean useJoker, Boolean overAllocate) implements GameOperation {
        @Override
        public String name() {
            return "liveUploadSample";
        }
    }

    /**
     * An active manual live upload gets a new {@code deadline} (null: it runs until stopped) and {@code reason} (null
     * or blank: none); both replace the current values.
     */
    record LiveUploadChanged(long liveUploadId, String deadline, String reason) implements GameOperation {
    }

    /** An active live upload ends: an operator's stop, a {@code speedhuntStopLivePing} request. */
    record LiveUploadEnded(long liveUploadId, String endReason) implements GameOperation {
    }

    /**
     * The immediate break of a {@code jokerBreak} request that succeeds in the same delivery ({@code requestId}). It
     * lasts the duration of the request's break joker from now; the Tool sets no deadline. Planned breaks start, wait,
     * end and are missed on the server ({@link GameBreakRunner}).
     */
    record BreakStarted(Long requestId) implements GameOperation {
    }

    /** A planned or waiting break is cancelled by an operator; its joker returns. */
    record BreakCancelled(long breakId, String detail) implements GameOperation {
    }

    /**
     * The hunter proximity joker of a {@code jokerHunterProximity} request ({@code requestId}) that succeeds in the
     * same delivery (400 otherwise; a request that succeeds without it is refused too) starts now and lasts the
     * duration of the request's joker. Refused (409) while the game is stopped. The deadline ends it on the server
     * ({@link GameHunterProximityRunner}).
     */
    record HunterProximityStarted(Long requestId) implements GameOperation {
    }

    /** A component checkpoint written with the delivery. */
    record Checkpoint(String component, long expectedRevision, int schemaVersion, JsonNode document)
            implements GameOperation {
    }

}
