/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The playing fields of one session inside one transaction: every change of a field, by an operator or by its time,
 * goes through here. The changes are collected first, and {@link #finish} then writes what differs, so a field that
 * several changes concern is written, linked, announced and logged once, by what it was and what it is now:
 *
 * <ol>
 * <li>its row, and what the map reads from the geofence's attributes;</li>
 * <li>its links to the members' accounts and trackers ({@link GamePlayingFieldLinks});</li>
 * <li>while the game runs, the messages to members ({@link GamePlayingFieldNotices});</li>
 * <li>the log events, once the game was started ({@link GamePlayingFieldEvents});</li>
 * <li>after commit, the caches and the clients.</li>
 * </ol>
 *
 * <p>An activated field takes its groups from the active field that applied to them. That one stays active for the
 * groups it has left; when none is left it is hidden and keeps its choice of groups, so it can be used again.
 */
final class GamePlayingFields {

    /** The attributes of a geofence that the map reads. */
    static final String HIDE = "hide";
    static final String STATE = "traccarToolFieldState";
    static final String FROM = "traccarToolFieldFrom";
    static final String ROLES = "traccarToolFieldRoles";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final GameTransaction transaction;
    private final GamePublisher publisher;
    private final long sessionId;
    private final Instant now;

    /** The fields as they are stored, and as the changes leave them. */
    private final Map<Long, GamePlayingField> before = new LinkedHashMap<>();
    private final Map<Long, GamePlayingField> fields = new LinkedHashMap<>();
    /** Fields whose geofence was deleted in Traccar. */
    private final List<GamePlayingField> gone = new ArrayList<>();
    private final Map<Long, GamePlayingFieldRepository.Geofence> geofences = new HashMap<>();
    /** The fields that lost groups to a field, and the groups they had before they lost the first one. */
    private final Map<Long, Set<Long>> replaced = new HashMap<>();
    private final Map<Long, GamePlayingField> choices = new HashMap<>();
    private final Set<Long> deletedGeofences = new HashSet<>();

    /** Reads the fields of the session, which the transaction must have locked, and locks their geofences. */
    GamePlayingFields(GameTransaction transaction, GamePublisher publisher) throws SQLException {
        this.transaction = transaction;
        this.publisher = publisher;
        this.sessionId = transaction.session();
        this.now = transaction.now();
        List<GamePlayingField> stored = GamePlayingFieldRepository.all(transaction, sessionId);
        lock(stored.stream().map(GamePlayingField::geofenceId).filter(Objects::nonNull).toList());
        for (GamePlayingField field : stored) {
            GamePlayingFieldRepository.Geofence geofence = geofences.get(field.geofenceId());
            if (geofence == null) {
                gone.add(field);
            } else {
                GamePlayingField current = field.withContent(geofence.name(), geofence.area());
                before.put(field.id(), current);
                fields.put(field.id(), current);
            }
        }
    }

    private void lock(List<Long> ids) throws SQLException {
        GamePlayingFieldRepository.lockGeofences(transaction, ids)
                .forEach(geofence -> geofences.put(geofence.id(), geofence));
    }

    // Reads -------------------------------------------------------------------------------------------------

    /** The fields as the changes so far leave them. */
    Collection<GamePlayingField> all() {
        return fields.values();
    }

    /** The field of a geofence, if the session uses it. */
    Optional<GamePlayingField> of(long geofenceId) {
        return fields.values().stream().filter(field -> field.geofenceId() == geofenceId).findFirst();
    }

    /** A geofence, locked, whether or not a session uses it. */
    Optional<GamePlayingFieldRepository.Geofence> geofence(long id) throws SQLException {
        if (!geofences.containsKey(id)) {
            lock(List.of(id));
        }
        return Optional.ofNullable(geofences.get(id));
    }

    // Changes -----------------------------------------------------------------------------------------------

    /** Takes a geofence into the session, as a hidden field. */
    void add(GamePlayingField field) throws SQLException {
        GamePlayingField added = field.withRevision(1);
        long id = GamePlayingFieldRepository.insert(transaction, added);
        fields.put(id, added.withId(id));
    }

    /** Changes the content, groups or times of a field; a group an active field got is taken from the one before. */
    void edit(GamePlayingField field) throws SQLException {
        GamePlayingField stored = before.get(field.id());
        boolean moved = !Objects.equals(stored.activeAt(), field.activeAt());
        boolean other = !field.area().equals(stored.area()) || !field.applies().equals(stored.applies());
        // The message about the new time is the reminder when less than its time is left.
        fields.put(field.id(), field.active() && other ? field.changed(now)
                : moved && field.reminderDue(now) && GameExecutionService.running(transaction, sessionId)
                ? field.reminded(now) : field);
        if (field.active()) {
            take(field);
        }
    }

    void show(GamePlayingField field) {
        fields.put(field.id(), field.toShown(now));
    }

    void activate(GamePlayingField field) {
        fields.put(field.id(), field.toActive(now));
        take(field);
    }

    void hide(GamePlayingField field) {
        fields.put(field.id(), field.toHidden());
    }

    /** Deletes a field with its geofence. */
    void delete(GamePlayingField field) throws SQLException {
        fields.remove(field.id());
        deleteGeofence(field.geofenceId());
    }

    /** Deletes a geofence; one that no session uses needs nothing but {@link #finish}. */
    void deleteGeofence(long id) {
        deletedGeofences.add(id);
    }

    private boolean wasActive(long id) {
        return before.containsKey(id) && before.get(id).active();
    }

    /** Whether a field was activated and replaced by the same change, so nobody ever had it. */
    private boolean skipped(long id) {
        return !wasActive(id) && replaced.values().stream().anyMatch(others -> others.contains(id))
                && fields.get(id).hidden();
    }

    /** Removes the groups of a field from the other active fields that apply to them. */
    private void take(GamePlayingField field) {
        for (GamePlayingField other : List.copyOf(fields.values())) {
            if (other.id() == field.id() || !other.active()
                    || other.applies().stream().noneMatch(field.applies()::contains)) {
                continue;
            }
            choices.putIfAbsent(other.id(), other);
            Set<Long> others = replaced.computeIfAbsent(field.id(), id -> new HashSet<>());
            others.add(other.id());
            List<String> left = other.applies().stream().filter(role -> !field.applies().contains(role)).toList();
            if (left.isEmpty() && !wasActive(other.id())) {
                // Both times passed during an outage: what the skipped field replaced, this one replaces.
                others.addAll(replaced.getOrDefault(other.id(), Set.of()));
                replaced.remove(other.id());
            }
            GamePlayingField choice = choices.get(other.id());
            fields.put(other.id(), left.isEmpty() ? other.withGroups(choice.applies(), choice.sees()).toHidden()
                    : other.withGroups(left, other.sees()));
        }
    }

    /**
     * Makes the changes whose time has come. Nothing is replayed after an outage: a field goes straight to the state
     * that is due now. Activations follow their times, so of two that replace each other the later one stays. The
     * reminder needs a running game; if it starts too late for one, it comes at the start.
     */
    void apply() throws SQLException {
        for (GamePlayingField field : List.copyOf(fields.values())) {
            boolean activation = field.activeAt() != null && !field.activeAt().isAfter(now);
            if (!activation && field.hidden() && field.showAt() != null && !field.showAt().isAfter(now)) {
                show(field);
            }
        }
        fields.values().stream().filter(field -> field.activeAt() != null && !field.activeAt().isAfter(now))
                .sorted(Comparator.comparing(GamePlayingField::activeAt).thenComparing(GamePlayingField::id))
                .toList().forEach(this::activate);
        if (GameExecutionService.running(transaction, sessionId)) {
            for (GamePlayingField field : List.copyOf(fields.values())) {
                if (field.reminderDue(now)) {
                    fields.put(field.id(), field.reminded(now));
                }
            }
        }
    }

    // Writing -----------------------------------------------------------------------------------------------

    private record Change(GamePlayingField before, GamePlayingField after) {

        /** Whether only the reminder was sent: nothing that an operator edits or a member sees changed. */
        boolean reminder() {
            return before != null && after != null && before.reminded(after.remindedAt()).equals(after);
        }
    }

    /** What the map needs to know, in the attributes of the geofence; the other attributes stay. */
    private static String attributes(String stored, GamePlayingField field) {
        try {
            JsonNode parsed = stored == null || stored.isBlank() ? null : JSON.readTree(stored);
            ObjectNode attributes = parsed instanceof ObjectNode object ? object
                    : JsonNodeFactory.instance.objectNode();
            ObjectNode original = attributes.deepCopy();
            attributes.remove(List.of(HIDE, STATE, FROM, ROLES));
            if (field.hidden()) {
                attributes.put(HIDE, true);
            } else {
                attributes.put(STATE, field.state());
                if (field.activeAt() != null) {
                    attributes.put(FROM, field.activeAt().toString());
                }
                if (!field.applies().isEmpty()) {
                    attributes.put(ROLES, String.join(",", field.applies()));
                }
            }
            return attributes.equals(original) ? stored : JSON.writeValueAsString(attributes);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("The attributes of a geofence are not readable", error);
        }
    }

    /** Writes a field's name, boundary and attributes to its geofence; whether anything differed. */
    private boolean writeGeofence(GamePlayingField field) throws SQLException {
        GamePlayingFieldRepository.Geofence stored = geofences.get(field.geofenceId());
        GamePlayingFieldRepository.Geofence geofence = new GamePlayingFieldRepository.Geofence(stored.id(),
                field.name(), field.area(), attributes(stored.attributes(), field));
        if (geofence.equals(stored)) {
            return false;
        }
        GamePlayingFieldRepository.updateGeofence(transaction, geofence);
        return true;
    }

    /** An active field may get another boundary in Traccar now. */
    void editing(long geofenceId) throws SQLException {
        var field = of(geofenceId);
        if (field.isPresent() && field.get().active()) {
            GamePlayingFieldRepository.update(transaction, field.get().changed(now));
        }
    }

    /** Writes a field's attributes again if its geofence was stored with others. */
    void restoreAttributes(long geofenceId) throws SQLException {
        var field = of(geofenceId);
        if (field.isPresent() && writeGeofence(field.get())) {
            publish(Set.of(geofenceId), List.of());
        }
    }

    private void publish(Set<Long> updated, List<GamePublisher.GeofenceLink> links) {
        if (!updated.isEmpty() || !deletedGeofences.isEmpty() || !links.isEmpty()) {
            transaction.afterCommit(() -> publisher.geofences(new GamePublisher.Geofences(Set.copyOf(updated),
                    Set.copyOf(deletedGeofences), List.copyOf(links))));
        }
        transaction.afterCommit(() -> publisher.operators(GamePublisher.PLAYING_FIELDS));
    }

    private List<Change> changes() {
        List<Change> result = new ArrayList<>();
        gone.forEach(field -> result.add(new Change(field, null)));
        before.forEach((id, field) -> {
            if (!field.equals(fields.get(id))) {
                result.add(new Change(field, fields.get(id)));
            }
        });
        fields.forEach((id, field) -> {
            if (!before.containsKey(id)) {
                result.add(new Change(null, field));
            }
        });
        return result;
    }

    /** Writes and tells what the changes made different; does nothing when they left everything as it was. */
    void finish(GamePlayingFieldEvents.Cause cause) throws SQLException {
        List<Change> changes = changes();
        if (changes.isEmpty() && deletedGeofences.isEmpty()) {
            return;
        }
        List<GameMember> members = GameMemberRepository.list(transaction, sessionId);
        Set<Long> updated = new HashSet<>();
        List<GamePublisher.GeofenceLink> links = new ArrayList<>();
        for (Change change : changes) {
            GamePlayingField field = change.after();
            if (field == null) {
                GamePlayingFieldRepository.delete(transaction, change.before());
                continue;
            }
            if (change.before() != null) {
                GamePlayingFieldRepository.update(transaction, change.reminder() ? field
                        : field.withRevision(change.before().revision() + 1));
            }
            if (writeGeofence(field)) {
                updated.add(field.geofenceId());
            }
            links.addAll(GamePlayingFieldLinks.sync(transaction, members, field));
        }
        for (long id : deletedGeofences) {
            GamePlayingFieldRepository.deleteGeofence(transaction, id);
        }
        publish(updated, links);
        if (!changes.isEmpty()) {
            transaction.bumpSession();
            invalidateStatus(members);
            tell(changes, members);
            log(changes, cause);
        }
    }

    /** The next field of a role, as its status shows it. */
    private static Optional<GameStatus.NextField> next(Collection<GamePlayingField> fields, String role) {
        return fields.stream().filter(field -> field.shown() && field.activeAt() != null
                        && field.applies().contains(role))
                .min(Comparator.comparing(GamePlayingField::activeAt).thenComparing(GamePlayingField::id))
                .map(GameStatus.NextField::of);
    }

    /** The members of the roles whose next field changed read their status again. */
    private void invalidateStatus(List<GameMember> members) {
        List<GamePlayingField> old = new ArrayList<>(before.values());
        old.addAll(gone);
        Set<Long> concerned = new HashSet<>();
        for (String role : GamePlayingField.ROLES) {
            if (!next(old, role).equals(next(fields.values(), role))) {
                members.stream().filter(member -> member.active() && role.equals(member.role()))
                        .forEach(member -> concerned.add(member.id()));
            }
        }
        if (!concerned.isEmpty()) {
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.STATUS, concerned)));
        }
    }

    private void tell(List<Change> changes, List<GameMember> members) throws SQLException {
        if (!GameExecutionService.running(transaction, sessionId)) {
            return;
        }
        GamePlayingFieldNotices notices = new GamePlayingFieldNotices(transaction, publisher, members);
        for (Change change : changes) {
            if (change.reminder()) {
                notices.remind(change.after());
            } else if (change.after() == null || !skipped(change.after().id())) {
                notices.changed(change.before(), change.after(), fields.values());
            }
        }
    }

    private void log(List<Change> changes, GamePlayingFieldEvents.Cause cause) throws SQLException {
        if (!GameChangeEvents.started(transaction, sessionId)) {
            return;
        }
        Set<Long> named = new HashSet<>();
        Map<Long, Map<GamePlayingField, GamePlayingField>> uses = new HashMap<>();
        replaced.forEach((id, others) -> {
            Map<GamePlayingField, GamePlayingField> ended = new LinkedHashMap<>();
            for (long other : others) {
                // One that was not active before never applied to anybody: it has an event of its own.
                if (wasActive(other)) {
                    ended.put(before.get(other), fields.get(other));
                    named.add(other);
                }
            }
            uses.put(id, ended);
        });
        for (Change change : changes) {
            GamePlayingField field = change.after() == null ? change.before() : change.after();
            if (change.reminder() || named.contains(field.id())) {
                continue;
            }
            GamePlayingFieldEvents.changed(transaction, publisher, change.before(), change.after(),
                    uses.getOrDefault(field.id(), Map.of()), gone.contains(change.before())
                            ? new GamePlayingFieldEvents.Cause(false, null) : cause);
        }
    }

    /** The session opens: what fell due while it was not open happens now, and its members see their fields. */
    void open() throws SQLException {
        apply();
        finish(new GamePlayingFieldEvents.Cause(true, null));
        List<GameMember> members = GameMemberRepository.list(transaction, sessionId);
        List<GamePublisher.GeofenceLink> links = new ArrayList<>();
        for (GamePlayingField field : fields.values()) {
            links.addAll(GamePlayingFieldLinks.sync(transaction, members, field));
        }
        GamePlayingFieldLinks.publish(transaction, publisher, links);
    }

    /**
     * Before the session is deleted: its geofences are hidden and nobody of its members keeps a link to them, so they
     * can be used by another session. The rows go with the session.
     */
    void release() throws SQLException {
        List<GameMember> members = GameMemberRepository.list(transaction, sessionId);
        Set<Long> updated = new HashSet<>();
        List<GamePublisher.GeofenceLink> links = new ArrayList<>();
        for (GamePlayingField field : fields.values()) {
            GamePlayingField unused = field.toHidden();
            if (writeGeofence(unused)) {
                updated.add(unused.geofenceId());
            }
            links.addAll(GamePlayingFieldLinks.sync(transaction, members, unused));
        }
        if (!fields.isEmpty()) {
            publish(updated, links);
        }
    }

}
