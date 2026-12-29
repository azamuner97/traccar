/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.WebApplicationException;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The playing fields of a session as operators read and change them: which geofence applies to which groups, who else
 * sees it, and when it is shown and activated. {@link GamePlayingFields} carries out what passes the checks here.
 *
 * <p>A geofence belongs to one session at most. One that no session uses is offered to every session, as long as it
 * is a simple polygon, the only shape that monitoring can evaluate.
 */
@Singleton
public class GamePlayingFieldService {

    /** A geofence that no session uses. */
    public record Available(long geofenceId, String name, String area) {
    }

    public record Overview(long gameSessionId, List<GamePlayingField> fields, List<Available> available) {
    }

    /**
     * The groups and times of a field, always complete, and optionally a new name and boundary: {@code area} as WKT or
     * {@code kml} as the text of a file with one polygon.
     */
    public record Input(Long expectedRevision, List<String> applies, List<String> sees, String showAt,
                        String activeAt, String name, String area, String kml) {
    }

    public record StateInput(Long expectedRevision, String state) {
    }

    private final GameTransactions transactions;
    private final GamePublisher publisher;

    @Inject
    public GamePlayingFieldService(GameTransactions transactions, GamePublisher publisher) {
        this.transactions = transactions;
        this.publisher = publisher;
    }

    // Reads -------------------------------------------------------------------------------------------------

    public Overview get(long sessionId) throws Exception {
        return transactions.read(transaction -> {
            GameDocumentService.sessionExists(transaction, sessionId);
            return overview(transaction, sessionId);
        });
    }

    private static Overview overview(GameTransaction transaction, long sessionId) throws SQLException {
        List<Available> available = GamePlayingFieldRepository.unused(transaction).stream()
                .filter(geofence -> GeofenceKml.simple(geofence.area()))
                .map(geofence -> new Available(geofence.id(), geofence.name(), geofence.area()))
                .sorted(Comparator.comparing(Available::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Available::geofenceId)).toList();
        return new Overview(sessionId, GamePlayingFieldRepository.list(transaction, sessionId), available);
    }

    // Input -------------------------------------------------------------------------------------------------

    private static List<String> roles(List<String> input) {
        List<String> roles = input == null ? List.of() : input;
        if (roles.stream().anyMatch(role -> role == null || !GamePlayingField.ROLES.contains(role))) {
            throw GameErrors.invalid("A playing field is for player, supporter and hunter");
        }
        return GamePlayingField.ROLES.stream().filter(roles::contains).toList();
    }

    private static String area(Input input) {
        if (input.kml() == null) {
            return input.area();
        }
        if (input.area() != null) {
            throw GameErrors.invalid("A new boundary is either an area or a KML file");
        }
        List<GeofenceKml.Polygon> polygons = GeofenceKml.read(input.kml(), input.name());
        if (polygons.size() != 1) {
            throw GameErrors.invalid("The file has " + polygons.size() + " polygons. A boundary needs exactly one.");
        }
        return polygons.getFirst().area();
    }

    // Checks ------------------------------------------------------------------------------------------------

    private static String quoted(GamePlayingField field) {
        return "“" + field.name() + "”";
    }

    private static void future(Instant before, Instant after, Instant now, String label) {
        if (after != null && !after.equals(before) && !after.isAfter(now)) {
            throw GameErrors.invalid("The time to " + label + " a field must be in the future");
        }
    }

    private static void checkGroupsAndTimes(GamePlayingField before, GamePlayingField field,
                                            Collection<GamePlayingField> all, Instant now) {
        if (field.applies().stream().anyMatch(field.sees()::contains)) {
            throw GameErrors.invalid("A field that applies to a group is visible to it anyway;"
                    + " a group is in one of the two lists only");
        }
        if (field.shown() && field.showAt() != null) {
            throw GameErrors.conflict(quoted(field) + " is shown already, so it has no time to show it");
        }
        if (field.active() && field.timed()) {
            throw GameErrors.conflict(quoted(field) + " is active already, so it has no planned times");
        }
        if (field.shown() && !field.anyGroup()) {
            throw GameErrors.conflict(quoted(field) + " is shown, so it needs a group; hide it instead");
        }
        if (field.active() && field.applies().isEmpty()) {
            throw GameErrors.conflict(quoted(field) + " is active, so it must apply to a group; hide it instead");
        }
        if (field.showAt() != null && !field.anyGroup()) {
            throw GameErrors.invalid("Choose the groups that will see the field first");
        }
        if (field.activeAt() != null && field.applies().isEmpty()) {
            throw GameErrors.invalid("Choose the groups the field will apply to first");
        }
        if (field.showAt() != null && field.activeAt() != null && field.showAt().isAfter(field.activeAt())) {
            throw GameErrors.invalid("A field cannot be shown after its activation");
        }
        future(before.showAt(), field.showAt(), now, "show");
        future(before.activeAt(), field.activeAt(), now, "activate");
        for (GamePlayingField other : all) {
            if (other.id() != field.id() && field.activeAt() != null && field.activeAt().equals(other.activeAt())
                    && other.applies().stream().anyMatch(field.applies()::contains)) {
                throw GameErrors.conflict(quoted(other) + " will be activated for the same group at the same time");
            }
        }
    }

    private static void checkBoundary(GamePlayingField field) {
        if (!GeofenceKml.simple(field.area())) {
            throw GameErrors.invalid("The boundary of " + quoted(field) + " is not a simple polygon with at least 3"
                    + " points");
        }
        if (field.area().length() > GeofenceKml.AREA_LENGTH) {
            throw GameErrors.invalid("The boundary of " + quoted(field) + " has too many points");
        }
    }

    /** Names that differ only in case count as the same, as for an upload. */
    private static void checkName(GameTransaction transaction, GamePlayingField field,
                                  Collection<GamePlayingField> all) throws SQLException {
        Stream<String> names = Stream.concat(
                all.stream().filter(other -> other.id() != field.id()).map(GamePlayingField::name),
                GamePlayingFieldRepository.unused(transaction).stream()
                        .filter(geofence -> geofence.id() != field.geofenceId()
                                && GeofenceKml.simple(geofence.area()))
                        .map(GamePlayingFieldRepository.Geofence::name));
        String name = field.name().toLowerCase(Locale.ROOT);
        if (names.anyMatch(other -> other.toLowerCase(Locale.ROOT).equals(name))) {
            throw GameErrors.conflict("Another geofence is called " + quoted(field) + "; choose another name");
        }
    }

    // Changes -----------------------------------------------------------------------------------------------

    private static void checkFree(Optional<Long> owner) {
        if (owner.isPresent()) {
            throw GameErrors.conflict("The geofence already belongs to game session " + owner.get());
        }
    }

    /** The field of a geofence, or what an available one is before the session takes it: revision 0, without groups. */
    private static GamePlayingField find(GameTransaction transaction, GamePlayingFields fields, long geofenceId)
            throws SQLException {
        var stored = fields.of(geofenceId);
        if (stored.isPresent()) {
            return stored.get();
        }
        var geofence = fields.geofence(geofenceId).orElseThrow(() -> GameErrors.notFound("Geofence not found"));
        checkFree(GamePlayingFieldRepository.owner(transaction, geofenceId));
        return new GamePlayingField(0, transaction.session(), geofenceId, 0, geofence.name(), geofence.area(),
                List.of(), List.of(), GamePlayingField.HIDDEN, null, null, null, null, null, null);
    }

    private static WebApplicationException staleRevision(GamePlayingField field) {
        return GameErrors.revisionConflict("Playing field " + quoted(field), field.revision());
    }

    /**
     * Takes an available geofence into the session (expected revision 0) or changes a field. Repeating the request
     * that was stored answers the current fields.
     */
    public Overview update(long sessionId, long geofenceId, Input input, String actor) throws Exception {
        long expected = input.expectedRevision();
        List<String> applies = roles(input.applies());
        List<String> sees = roles(input.sees());
        Instant showAt = GameTime.parseOptional(input.showAt(), "show time");
        Instant activeAt = GameTime.parseOptional(input.activeAt(), "activation time");
        String name = input.name() == null ? null
                : GameErrors.text(input.name(), GeofenceKml.NAME_LENGTH, "geofence name").strip();
        String area = area(input);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GamePlayingFields fields = new GamePlayingFields(transaction, publisher);
            GamePlayingField before = find(transaction, fields, geofenceId);
            GamePlayingField field = before.withGroups(applies, sees).withTimes(showAt, activeAt)
                    .withContent(name == null ? before.name() : name, area == null ? before.area() : area);
            boolean same = field.equals(before) && before.revision() > 0;
            if (expected != before.revision() && !(same && expected + 1 == before.revision())) {
                throw staleRevision(before);
            }
            if (same) {
                return overview(transaction, sessionId);
            }
            checkGroupsAndTimes(before, field, fields.all(), transaction.now());
            checkBoundary(field);
            if (before.revision() == 0 || !field.name().equals(before.name())) {
                checkName(transaction, field, fields.all());
            }
            if (before.revision() == 0) {
                fields.add(field);
            } else {
                fields.edit(field);
            }
            fields.finish(new GamePlayingFieldEvents.Cause(false, actor));
            return overview(transaction, sessionId);
        });
    }

    /** Shows, activates or hides a field now. Asking for the state it has changes nothing. */
    public Overview changeState(long sessionId, long geofenceId, StateInput input, String actor) throws Exception {
        long expected = input.expectedRevision();
        String state = input.state();
        if (!List.of(GamePlayingField.HIDDEN, GamePlayingField.SHOWN, GamePlayingField.ACTIVE)
                .contains(Objects.requireNonNullElse(state, ""))) {
            throw GameErrors.invalid("state must be hidden, shown or active");
        }
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GamePlayingFields fields = new GamePlayingFields(transaction, publisher);
            GamePlayingField field = fields.of(geofenceId)
                    .orElseThrow(() -> GameErrors.notFound("The game session does not use this geofence"));
            boolean same = field.state().equals(state) && !(field.hidden() && field.timed());
            if (expected != field.revision() && !(same && expected + 1 == field.revision())) {
                throw staleRevision(field);
            }
            if (same) {
                return overview(transaction, sessionId);
            }
            switch (state) {
                case GamePlayingField.SHOWN -> {
                    if (field.active()) {
                        throw GameErrors.conflict(quoted(field) + " is active; hide it first");
                    }
                    if (!field.anyGroup()) {
                        throw GameErrors.conflict("Choose the groups that will see " + quoted(field) + " first");
                    }
                    checkBoundary(field);
                    fields.show(field);
                }
                case GamePlayingField.ACTIVE -> {
                    if (field.applies().isEmpty()) {
                        throw GameErrors.conflict("Choose the groups " + quoted(field) + " will apply to first");
                    }
                    checkBoundary(field);
                    fields.activate(field);
                }
                default -> fields.hide(field);
            }
            fields.finish(new GamePlayingFieldEvents.Cause(false, actor));
            return overview(transaction, sessionId);
        });
    }

    private interface GeofenceWork {
        void run(GamePlayingFields fields) throws SQLException;
    }

    private void inItsSession(long geofenceId, GeofenceWork work) throws Exception {
        var owner = transactions.read(transaction -> GamePlayingFieldRepository.owner(transaction, geofenceId));
        if (owner.isPresent()) {
            transactions.write(transaction -> {
                transaction.lockSession(owner.get());
                work.run(new GamePlayingFields(transaction, publisher));
                return null;
            });
        }
    }

    /**
     * Before an edit in Traccar, which may bring another boundary: whoever reads that one also reads that no earlier
     * location counts for it.
     */
    public void editing(long geofenceId) throws Exception {
        inItsSession(geofenceId, fields -> fields.editing(geofenceId));
    }

    /**
     * After an edit in Traccar: a form or map opened before the field changed stores the geofence as it was then, and
     * members would not see their active field, or see it as announced. What the map reads follows the field.
     */
    public void edited(long geofenceId) throws Exception {
        inItsSession(geofenceId, fields -> fields.restoreAttributes(geofenceId));
    }

    /** Deletes a field with its geofence, or a geofence that no session uses (expected revision 0). */
    public void delete(long sessionId, long geofenceId, long expected, String actor) throws Exception {
        transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GamePlayingFields fields = new GamePlayingFields(transaction, publisher);
            GamePlayingField field = find(transaction, fields, geofenceId);
            if (field.revision() == 0 && !GeofenceKml.simple(field.area())) {
                throw GameErrors.notFound("The geofence is not one that game sessions can use");
            }
            if (expected != field.revision()) {
                throw staleRevision(field);
            }
            if (field.revision() == 0) {
                checkFree(GamePlayingFieldRepository.currentOwner(transaction, geofenceId));
                fields.deleteGeofence(geofenceId);
            } else {
                fields.delete(field);
            }
            fields.finish(new GamePlayingFieldEvents.Cause(false, actor));
            return null;
        });
    }

}
