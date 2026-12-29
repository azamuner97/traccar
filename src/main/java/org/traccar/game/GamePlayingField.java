/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A geofence that a session uses as a playing field: hidden, shown (announced on the map) or active. {@code applies}
 * are the roles whose playing field it is, {@code sees} the roles that only see it, both in the order of
 * {@link #ROLES}.
 *
 * <p>{@code showAt} and {@code activeAt} are still to come; {@code shownAt} and {@code activatedAt} say since when the
 * field really is shown and active, and are null while it is not. Name and boundary are those of the geofence.
 * {@code appliesSince} is when an active field got its present boundary and groups: no earlier location says whether
 * somebody is inside it.
 */
public record GamePlayingField(long id, long gameSessionId, Long geofenceId, long revision, String name, String area,
                               List<String> applies, List<String> sees, String state, Instant showAt,
                               Instant activeAt, Instant shownAt, Instant activatedAt, Instant appliesSince,
                               Instant remindedAt) {

    public static final String HIDDEN = "hidden";
    public static final String SHOWN = "shown";
    public static final String ACTIVE = "active";

    public static final List<String> ROLES = List.of(GameMember.PLAYER, GameMember.SUPPORTER, GameMember.HUNTER);

    /** How long before the activation those it applies to are reminded. */
    static final Duration REMINDER = Duration.ofMinutes(15);

    boolean hidden() {
        return HIDDEN.equals(state);
    }

    boolean shown() {
        return SHOWN.equals(state);
    }

    boolean active() {
        return ACTIVE.equals(state);
    }

    /** Whether a time is planned for the field. */
    boolean timed() {
        return showAt != null || activeAt != null;
    }

    boolean anyGroup() {
        return !applies.isEmpty() || !sees.isEmpty();
    }

    /** Whether the members of a role see the field on their map now; spectators see every field that is not hidden. */
    boolean visibleTo(String role) {
        return !hidden() && (GameMember.SPECTATOR.equals(role) || applies.contains(role) || sees.contains(role));
    }

    /** Whether the field is the playing field of a role now. */
    boolean activeFor(String role) {
        return active() && applies.contains(role);
    }

    /** Whether the reminder is due, which people get only if they knew of the field for longer. */
    boolean reminderDue(Instant now) {
        if (!shown() || activeAt == null || remindedAt != null) {
            return false;
        }
        Instant reminder = activeAt.minus(REMINDER);
        return !now.isBefore(reminder) && !shownAt.isAfter(reminder);
    }

    GamePlayingField withId(long value) {
        return new GamePlayingField(value, gameSessionId, geofenceId, revision, name, area, applies, sees, state,
                showAt, activeAt, shownAt, activatedAt, appliesSince, remindedAt);
    }

    GamePlayingField withRevision(long value) {
        return new GamePlayingField(id, gameSessionId, geofenceId, value, name, area, applies, sees, state, showAt,
                activeAt, shownAt, activatedAt, appliesSince, remindedAt);
    }

    GamePlayingField withContent(String newName, String newArea) {
        return new GamePlayingField(id, gameSessionId, geofenceId, revision, newName, newArea, applies, sees, state,
                showAt, activeAt, shownAt, activatedAt, appliesSince, remindedAt);
    }

    GamePlayingField withGroups(List<String> newApplies, List<String> newSees) {
        return new GamePlayingField(id, gameSessionId, geofenceId, revision, name, area, newApplies, newSees, state,
                showAt, activeAt, shownAt, activatedAt, appliesSince, remindedAt);
    }

    /** The planned times; the reminder belongs to the activation it told about. */
    GamePlayingField withTimes(Instant newShowAt, Instant newActiveAt) {
        return new GamePlayingField(id, gameSessionId, geofenceId, revision, name, area, applies, sees, state,
                newShowAt, newActiveAt, shownAt, activatedAt, appliesSince,
                Objects.equals(activeAt, newActiveAt) ? remindedAt : null);
    }

    /** An active field whose boundary or groups are other ones from {@code now} on. */
    GamePlayingField changed(Instant now) {
        return new GamePlayingField(id, gameSessionId, geofenceId, revision, name, area, applies, sees, state, showAt,
                activeAt, shownAt, activatedAt, now, remindedAt);
    }

    GamePlayingField reminded(Instant now) {
        return new GamePlayingField(id, gameSessionId, geofenceId, revision, name, area, applies, sees, state, showAt,
                activeAt, shownAt, activatedAt, appliesSince, now);
    }

    GamePlayingField toShown(Instant now) {
        return new GamePlayingField(id, gameSessionId, geofenceId, revision, name, area, applies, sees, SHOWN, null,
                activeAt, now, null, null, null);
    }

    GamePlayingField toActive(Instant now) {
        return new GamePlayingField(id, gameSessionId, geofenceId, revision, name, area, applies, sees, ACTIVE, null,
                null, shownAt == null ? now : shownAt, now, now, null);
    }

    GamePlayingField toHidden() {
        return new GamePlayingField(id, gameSessionId, geofenceId, revision, name, area, applies, sees, HIDDEN, null,
                null, null, null, null, null);
    }

}
