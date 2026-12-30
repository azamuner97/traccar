/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * What members see of the game (plan §3.3): the role projections of {@link GameStatusService}, computed from the
 * typed tables. Times are ISO-8601 strings, because Traccar's {@code ObjectMapper} has no JSR-310 module.
 *
 * <p>The projections follow this visibility matrix:
 * <ul>
 * <li>Players and supporters: the catch roster, anonymous speedhunt progress (also when it targets themselves),
 * the running-speedhunt fake choice, and only their own break, armed fakes and planned breaks; for the game page's
 * "Now" panel (game-status-panel-plan.md §4.3) their own manual and geofence live pings, the hunter positions they
 * receive, the manual and geofence live pings that reach their role, their own proximity episodes, whether a
 * proximity circle shows them, and their own monitoring row; their own hunter proximity joker.</li>
 * <li>Hunters: every participant's speedhunt state and active break under roster labels, the speedhunt limits, the
 * last target and the live shares that reach them.</li>
 * <li>Players, supporters and hunters: the announced playing field that applies to their role next, never one that
 * is still hidden.</li>
 * <li>Spectators: the hunters' view with display names and real trackers, and every participant's live shares
 * (speedhunt included, with their audiences), proximity episodes, monitoring rows and hunter proximity jokers.
 * Hunters never see a hunter proximity joker.</li>
 * </ul>
 * Players and supporters never get member state revisions, ping sources, fake plans of others, bound run references
 * or anything that names a speedhunt's target, so a target and a non-target get identical projections: a live
 * speedhunt ping is in no player's or supporter's {@code live} or {@code receiving}. The "Now" fields hold only
 * stable values (phases, absolute deadlines, booleans) and never a lease expiry, so the hash changes only with
 * transitions.
 */
public final class GameStatus {

    private GameStatus() {
    }

    /**
     * A member's status: the caller's own membership with their tracker ({@code trackerId}, left out without one),
     * whether the game runs (its game state, never whether a Tool is connected), whether the timetable runs
     * ({@code timetableRunning}: its execution toggle is on and the game runs, so the server sends due
     * timetable pings), the server time for countdowns, and the role projection.
     * {@code groups} names each role's group (player, supporter, hunter; a role without one is absent), which members
     * are labelled by ("Anarchist:in 2"). {@code hash} identifies the content of the projection, both flags, the
     * tracker, the group names and the drawing rights (not the session revision, which members never see), so it
     * changes only with what this member can observe.
     */
    public record Status(long gameSessionId, long memberId, String role, int number, String displayName,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Long trackerId, boolean running,
                         boolean timetableRunning, String serverTime, String hash, java.util.Map<String, String> groups,
                         Drawings drawings, Projection status) {
    }

    /** Whether a role may draw on the map, and whether its members see and edit each other's drawings. */
    public record Drawings(boolean edit, boolean shared) {
    }

    /** One of the role projections. */
    public sealed interface Projection permits PlayerView, HunterView, SpectatorView {
    }

    /**
     * The speedhunt currently running, without its target. {@code pingCount} and {@code pingLimit} are left out
     * while zero or unlimited; {@code pingHistory} lists the delivered pings of the current run.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SpeedhuntProgress(boolean active, Integer pingCount, Integer pingLimit,
                                    List<PingTime> pingHistory) {

        static final SpeedhuntProgress INACTIVE = new SpeedhuntProgress(false, null, null, null);
    }

    public record PingTime(int number, String sentAt) {
    }

    /** A break as hunters see it: active from {@code startedAt} until {@code endsAt}; inactive has no times. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Break(boolean active, String startedAt, String endsAt) {

        static final Break NONE = new Break(false, null, null);
    }

    /** The ping slots of a running speedhunt that any player or supporter may plan a fake on. */
    public record RunningFake(String runToken, int firstPing, int lastPing) {
    }

    /** The catch roster that players and supporters see. */
    public record RosterEntry(long memberId, String role, int number, String name, boolean caught) {
    }

    /** An armed fake of the owner: its use, coordinate and its timetable ping or speedhunt ping. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OwnFake(long reservationId, String use, double latitude, double longitude, Long entryId,
                          String scheduledAt, Integer pingNumber, String runToken) {
    }

    /**
     * A planned break of the owner, {@code planned} or {@code waiting}, lasting {@code durationSeconds} once it
     * starts; hunters never see one.
     */
    public record PlannedBreak(long breakId, Long reservationId, String startsAt, int durationSeconds, String state,
                               String plannedBy) {
    }

    /**
     * An own manual or geofence live ping or a penalty ({@code source} {@code manual}, {@code geofence} or
     * {@code penalty}) while the game runs: the audiences it reaches now (without {@code hunters} while a break
     * protects the member), its deadline (null when it has none) and the operator's reason. A penalty names the type,
     * unit and scope ({@code game} or {@code visit}) of the limit that was exceeded, without numbers; the others do not
     * have these fields.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OwnLive(String source, List<String> audiences, String endsAt, String reason, String penaltyType,
                          String penaltyUnit, String penaltyScope) {
    }

    /**
     * Hunter positions the member receives while the game runs: an active live relay ({@code live}, until
     * {@code liveUntil} when it has a deadline; {@code liveDelivered} once it has sent positions) and the newest
     * one-off relay ({@code lastDeliveredAt}).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HunterPositions(boolean live, String liveUntil, boolean liveDelivered, String lastDeliveredAt) {
    }

    /** Another participant's manual or geofence live ping that reaches the member's role, until {@code endsAt}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Receiving(long memberId, String name, String source, String endsAt) {
    }

    /**
     * A proximity episode of the member with another participant: {@code phase} {@code close} (circle at
     * {@code deadline}), {@code paused} ({@code remainingSeconds} left), {@code overdue} or {@code separating}
     * (shared access ends at {@code deadline}).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProximityEpisode(long memberId, String name, String phase, String deadline,
                                   Integer remainingSeconds) {
    }

    /**
     * The member's monitoring state as the Tool publishes it: outside the playing field since {@code outsideSince},
     * the automatic live ping due at {@code liveAt}, and {@code location} {@code stale} or {@code missing} with the
     * last fix time.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Monitoring(String outsideSince, String liveAt, String location, String lastFixAt) {
    }

    /**
     * The member's own hunter proximity joker (hunter-proximity-joker-plan.md §5.5): {@code {"active": false}} when
     * none is on. An active one runs from {@code startedAt} until {@code endsAt} with the session's alert radius;
     * {@code watching} is true only while the game runs, a Tool controls it and the member's own location is not
     * missing, otherwise {@code pausedReason} says why ({@code gameStopped}, {@code noController},
     * {@code ownGps}, checked in that order). While it is watched and the member's unexpired monitoring row counts
     * them, {@code huntersInside} is the number of hunters inside the alert radius, and {@code huntersInsideSince}
     * (only while above 0) when that count last went above 0 (§15.2); never which hunters or how far. While it is
     * watched, {@code outdated} says that the result may be wrong because of an old location: {@code own} (the
     * member's), {@code hunters} or {@code both}; null while all are fresh.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HunterProximity(boolean active, String startedAt, String endsAt, Integer radiusMeters,
                                  Boolean watching, String pausedReason, Integer huntersInside,
                                  String huntersInsideSince, String outdated) {

        static final HunterProximity NONE =
                new HunterProximity(false, null, null, null, null, null, null, null, null);
    }

    /** The shown playing field that applies to the member's role next, from {@code activeAt}. */
    public record NextField(String name, String activeAt) {

        static NextField of(GamePlayingField field) {
            return new NextField(field.name(), field.activeAt().toString());
        }
    }

    /**
     * {@code live}, {@code receiving} and {@code proximity} are lists (empty when nothing applies);
     * {@code hunterPositions}, {@code monitoring} and {@code nextField} are left out when nothing applies;
     * {@code hunterProximity} is always present.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlayerView(SpeedhuntProgress speedhunt, @JsonProperty("break") Break pause, RunningFake runningFake,
                             List<RosterEntry> participantOverview, List<OwnFake> fakes,
                             List<PlannedBreak> plannedBreaks, List<OwnLive> live, HunterPositions hunterPositions,
                             List<Receiving> receiving, List<ProximityEpisode> proximity, boolean exposed,
                             Monitoring monitoring, NextField nextField, HunterProximity hunterProximity)
            implements Projection {
    }

    /** A participant's speedhunt state; {@code revision} is the member state revision hunter requests carry. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ParticipantSpeedhunt(boolean running, int pings, List<PingTime> pingHistory, boolean startsRun,
                                       boolean live, String liveUntil, long revision) {
    }

    /** A player or supporter in the hunters' and spectators' roster; spectators also get the real tracker. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Participant(long memberId, String role, int number, String name, Long trackerId, boolean caught,
                              ParticipantSpeedhunt speedhunt, @JsonProperty("break") Break pause) {
    }

    public record RequestApprovals(boolean speedhuntStaticPing, boolean speedhuntLivePing) {
    }

    /** The speedhunt rules hunters check before they ask; {@code pingsPerSpeedhunt} is null when unlimited. */
    public record Limits(Integer pingsPerSpeedhunt, Double fixedLiveMinutes, boolean allowConsecutiveSpeedhunts,
                         String limitEnforcement, RequestApprovals requestApprovals) {
    }

    /**
     * A participant whose positions reach the hunters live; {@code source}: manual, geofence, speedhunt or penalty,
     * which names its {@code penaltyType} and is a share of its own beside the others. For spectators, a
     * participant's live upload to any audience, with the {@code audiences} it reaches now.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LiveShare(long memberId, String name, String endsAt, String source, String reason,
                            List<String> audiences, String penaltyType) {
    }

    /** {@code nextField} is left out when nothing is announced. */
    public record HunterView(SpeedhuntProgress speedhunt, List<Participant> participants, Limits limits,
                             Long lastSpeedhuntMemberId, List<LiveShare> liveShares,
                             @JsonInclude(JsonInclude.Include.NON_NULL) NextField nextField) implements Projection {
    }

    /** A participant's monitoring row, for spectators. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MemberMonitoring(long memberId, String outsideSince, String liveAt, String location,
                                   String lastFixAt) {
    }

    /** A proximity episode between two participants ({@code memberIds} ascending), for spectators. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProximityPair(List<Long> memberIds, String phase, String deadline, Integer remainingSeconds) {
    }

    /**
     * A participant's hunter proximity joker that is on, for spectators: whether the Tool watches the distances now,
     * and the hunters inside and {@code outdated} under the same rules as {@link HunterProximity}. Never in
     * {@link Participant}, which hunters receive too.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MemberHunterProximity(long memberId, String startedAt, String endsAt, Integer radiusMeters,
                                        boolean watching, Integer huntersInside, String huntersInsideSince,
                                        String outdated) {
    }

    /** {@code hunterProximity} lists the participants' hunter proximity jokers that are on (empty when none). */
    public record SpectatorView(SpeedhuntProgress speedhunt, List<Participant> participants, Limits limits,
                                List<LiveShare> liveShares, List<MemberMonitoring> monitoring,
                                List<ProximityPair> proximity, List<MemberHunterProximity> hunterProximity)
            implements Projection {
    }

    /** A session's speedhunts, newest first, with the same anonymous projection for every member. */
    public record History(long gameSessionId, List<HistoryRun> runs) {
    }

    /** {@code status} is {@code inProgress} or {@code finished}; the target and the outcome stay with operators. */
    public record HistoryRun(long runId, String startedAt, String status, List<HistoryPing> pings) {
    }

    /** {@code mode} is {@code static} or {@code live}; a ping's source never leaves the operators. */
    public record HistoryPing(long pingId, int number, String sentAt, String mode) {
    }

}
