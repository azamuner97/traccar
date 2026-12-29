/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Execution events of the category {@code field}: a playing field was {@code shown}, became {@code active}, was
 * {@code hidden}, {@code edited} or {@code deleted}. Like the other changes of the setup they are written once the
 * game was started since the last reset ({@link GameChangeEvents#started}); a game's first start writes one with
 * {@code atStart} for each field that is shown or active already, so the log says which field a game began with.
 *
 * <p>An event holds the state after the change. When a use ends, it holds the groups and real times of that use. An
 * active field that loses groups to another one is in that one's {@code replaced} and has no event of its own.
 */
final class GamePlayingFieldEvents {

    static final String EDITED = "edited";
    static final String DELETED = "deleted";

    private GamePlayingFieldEvents() {
    }

    /** Who made a change: the time, or an operator (null when unknown, as for a geofence deleted in Traccar). */
    record Cause(boolean planned, String actor) {
    }

    private static ArrayNode roles(List<String> roles) {
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        roles.forEach(result::add);
        return result;
    }

    private static GameEventData data(GameTransaction transaction, String type, GamePlayingField field)
            throws SQLException {
        ArrayNode members = JsonNodeFactory.instance.arrayNode();
        for (GameMember member : GameMemberRepository.list(transaction, field.gameSessionId())) {
            if (member.active() && field.applies().contains(member.role())) {
                members.add(member.id());
            }
        }
        return new GameEventData(type).put("fieldId", field.id()).put("geofenceId", field.geofenceId())
                .code("name", GameEventData.displayName(field.name())).set("applies", roles(field.applies()))
                .set("sees", roles(field.sees())).set("memberIds", members).put("showAt", field.showAt())
                .put("activeAt", field.activeAt()).put("shownAt", field.shownAt())
                .put("activatedAt", field.activatedAt());
    }

    /** {@code for Anarchist:in and Tschugger}, or nothing without a group. */
    private static String groups(GameTransaction transaction, long sessionId, List<String> roles)
            throws SQLException {
        Map<String, String> names = GameMemberRepository.groupNames(transaction, sessionId);
        List<String> groups = roles.stream().map(role -> names.getOrDefault(role, role + "s")).toList();
        return groups.isEmpty() ? "" : " for " + GameEventData.list(groups);
    }

    /** At a game's first start: the field is shown or active already. */
    static void atStart(GameTransaction transaction, GamePublisher publisher, GamePlayingField field)
            throws SQLException {
        data(transaction, field.state(), field).put("atStart", true).write(transaction, publisher,
                field.gameSessionId(), GameEvent.FIELD, "At the start of the game the playing field "
                        + GameEventData.displayName(field.name()) + (field.active() ? " applies" : " is shown")
                        + groups(transaction, field.gameSessionId(), field.active() ? field.applies()
                                : union(field)) + ".");
    }

    private static List<String> union(GamePlayingField field) {
        return GamePlayingField.ROLES.stream()
                .filter(role -> field.applies().contains(role) || field.sees().contains(role)).toList();
    }

    private static List<String> edits(GamePlayingField before, GamePlayingField after) {
        List<String> result = new ArrayList<>();
        if (before != null && !before.name().equals(after.name())) {
            result.add("name");
        }
        if (before != null && !before.area().equals(after.area())) {
            result.add("boundary");
        }
        if (before == null ? after.anyGroup()
                : !before.applies().equals(after.applies()) || !before.sees().equals(after.sees())) {
            result.add("groups");
        }
        if (before == null ? after.timed() : !Objects.equals(before.showAt(), after.showAt())
                || !Objects.equals(before.activeAt(), after.activeAt())) {
            result.add("times");
        }
        return result;
    }

    /**
     * A field changed; {@code before} is null when the session just took the geofence, {@code after} when it is
     * deleted. {@code replaced} are the fields that lost groups to it, by how they were before.
     */
    static void changed(GameTransaction transaction, GamePublisher publisher, GamePlayingField before,
                        GamePlayingField after, Map<GamePlayingField, GamePlayingField> replaced, Cause cause)
            throws SQLException {
        String type;
        GamePlayingField field = after;
        List<String> edits = List.of();
        if (after == null) {
            type = DELETED;
            field = before;
        } else if (before != null && !before.state().equals(after.state())
                || before == null && !after.hidden()) {
            type = after.state();
            field = after.hidden() ? before : after;
        } else {
            type = EDITED;
            edits = edits(before, after);
            if (edits.isEmpty()) {
                // The session took a geofence without saying what for.
                return;
            }
        }
        long sessionId = field.gameSessionId();
        boolean ended = DELETED.equals(type) || GamePlayingField.HIDDEN.equals(type);
        GameEventData data = data(transaction, type, ended ? field.withTimes(null, null) : field);
        if (cause.planned()) {
            data.put("planned", true);
        }
        data.name("actor", cause.actor());
        if (EDITED.equals(type)) {
            data.strings(GameEventData.CHANGES, edits);
        }
        List<String> names = new ArrayList<>();
        if (!replaced.isEmpty()) {
            ArrayNode others = JsonNodeFactory.instance.arrayNode();
            for (var entry : replaced.entrySet()) {
                GamePlayingField use = entry.getKey();
                GamePlayingField now = entry.getValue();
                String name = GameEventData.displayName(use.name());
                names.add(name);
                ObjectNode other = others.addObject();
                other.put("fieldId", use.id()).put("geofenceId", use.geofenceId()).put("name", name)
                        .put("state", now.state());
                other.set("applies", roles(now.active() ? now.applies() : List.of()));
                other.set("sees", roles(now.active() ? now.sees() : List.of()));
                other.put("shownAt", use.shownAt().toString()).put("activatedAt", use.activatedAt().toString());
            }
            data.set("replaced", others);
        }
        String who = GameEventData.name(cause.actor());
        String message = "The playing field " + GameEventData.displayName(field.name()) + switch (type) {
            case GamePlayingField.SHOWN -> " is shown now" + groups(transaction, sessionId, union(field));
            case GamePlayingField.ACTIVE -> " applies now" + groups(transaction, sessionId, field.applies());
            case GamePlayingField.HIDDEN -> " was hidden";
            case DELETED -> " was deleted";
            default -> " was changed (" + String.join(", ", edits) + ")";
        } + (names.isEmpty() ? "" : " and replaces " + GameEventData.list(names))
                + (cause.planned() ? ", as planned." : who == null ? "." : ", by " + who + ".");
        data.write(transaction, publisher, sessionId, GameEvent.FIELD, message);
    }

}
