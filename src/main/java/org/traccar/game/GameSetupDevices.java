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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The trackers, copies and groups of a session in Traccar, completed inside the transaction of the setup: what is
 * missing is created, what has another name, group or attribute is corrected, and nothing is deleted. So running it
 * again changes nothing, and what the Tool created before goes on being used.
 *
 * <p>A tracker that another session uses too stays as it is; the member gets a new one instead.
 *
 * <p>A copy that hunters see never carries a person's name, neither in its name nor in its attributes.
 */
final class GameSetupDevices {

    /** The width of the names of Traccar's devices. */
    static final int DEVICE_NAME = 128;

    private static final String ROLE = "traccarToolRole";
    private static final String NUMBER = "traccarToolRoleNumber";
    private static final String SESSION = "traccarToolGameSessionId";
    private static final String AUDIENCE = "traccarToolMirrorAudience";
    private static final String AUDIENCE_LABEL = "traccarToolMirrorAudienceLabel";
    private static final String SPEED_LIMIT = "speedLimit";
    private static final String CATEGORY = "person";
    /** Whether another session than that of the member {@code m} has its tracker too. */
    private static final String SHARED = "EXISTS (SELECT 1 FROM tc_game_session_members o"
            + " WHERE o.trackerid = m.trackerid AND o.gamesessionid <> m.gamesessionid)";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A device as it is stored. */
    private record Stored(String name, Long groupId, String category, String attributes) {
    }

    private final GameTransaction transaction;
    private final long sessionId;
    private final Map<String, String> names;
    private final Map<Long, Stored> devices = new HashMap<>();
    /** The groups by purpose, and member for those of one member. */
    private final Map<String, Long> groups = new HashMap<>();
    private final Set<Long> changedDevices = new HashSet<>();
    private final Set<Long> changedGroups = new HashSet<>();

    /** {@code names} are the group names by role. */
    GameSetupDevices(GameTransaction transaction, Map<String, String> names) throws SQLException {
        this.transaction = transaction;
        this.sessionId = transaction.session();
        this.names = names;
        transaction.list("SELECT id, name, groupid, category, attributes FROM tc_devices WHERE id IN"
                + " (SELECT trackerid FROM tc_game_session_members WHERE gamesessionid = ?)"
                + " OR id IN (SELECT deviceid FROM tc_game_mirrors WHERE gamesessionid = ?)",
                rows -> devices.put(rows.getLong("id"), new Stored(rows.getString("name"),
                        GameTransaction.longOrNull(rows, "groupid"), rows.getString("category"),
                        rows.getString("attributes"))), sessionId, sessionId);
    }

    /** The label of a member that every role may read: "Anarchist:in 3". */
    private String label(GameMember member) {
        return names.get(member.role()) + " " + member.number();
    }

    private static String clip(String name, int length) {
        if (name.length() <= length) {
            return name;
        }
        // Not between the two halves of an emoji.
        int end = Character.isHighSurrogate(name.charAt(length - 1)) ? length - 1 : length;
        return name.substring(0, end).strip();
    }

    /** The name of a tracker, with the person's name cut where Traccar's column ends. */
    static String trackerName(String label, String displayName) {
        return label + " (" + clip(displayName, DEVICE_NAME - label.length() - 3) + ")";
    }

    // Groups ------------------------------------------------------------------------------------------------

    private static String key(String purpose, Long memberId) {
        return memberId == null ? purpose : purpose + " " + memberId;
    }

    private void group(String purpose, Long memberId, String name) throws SQLException {
        GameResource.Group row = GameResourceRepository.groupByPurpose(transaction, sessionId, purpose, memberId)
                .orElse(null);
        Long id = row == null ? null : row.groupId();
        if (id == null) {
            id = transaction.insert("INSERT INTO tc_groups (name, attributes) VALUES (?, '{}')", name);
            changedGroups.add(id);
        } else if (!transaction.first("SELECT name FROM tc_groups WHERE id = ?", rows -> rows.getString(1), id)
                .equals(Optional.of(name))) {
            transaction.update("UPDATE tc_groups SET name = ? WHERE id = ?", name, id);
            changedGroups.add(id);
        }
        if (row == null) {
            GameResourceRepository.insertGroup(transaction, sessionId, id, purpose, memberId);
        } else {
            if (row.groupId() == null) {
                GameResourceRepository.setResource(transaction, GameResource.Kind.GROUP, sessionId, row.id(), id);
            }
            activate(row);
        }
        groups.put(key(purpose, memberId), id);
    }

    private void activate(GameResource row) throws SQLException {
        if (!row.active()) {
            GameResourceRepository.setState(transaction, row.kind(), sessionId, row.id(), GameResource.ACTIVE);
        }
    }

    /** The real groups and those of the copies, before the members, whose events name them. */
    void groups() throws SQLException {
        for (var group : names.entrySet()) {
            group(group.getKey(), null, group.getValue());
        }
        for (String source : names.keySet()) {
            for (String viewer : names.keySet()) {
                if (GameMember.hasState(source)) {
                    group(GameMemberAccess.copies(source, viewer), null, names.get(source) + " to "
                            + names.get(viewer));
                }
            }
        }
    }

    // Devices -----------------------------------------------------------------------------------------------

    private static ObjectNode attributes(String stored) {
        try {
            JsonNode node = stored == null ? null : JSON.readTree(stored);
            return node instanceof ObjectNode object ? object : JsonNodeFactory.instance.objectNode();
        } catch (JsonProcessingException error) {
            return JsonNodeFactory.instance.objectNode();
        }
    }

    private ObjectNode attributes(GameMember source) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put(ROLE, source.role());
        result.put(NUMBER, source.number());
        result.put(SESSION, sessionId);
        return result;
    }

    private ObjectNode attributes(GameMember source, String audience, String audienceLabel) {
        ObjectNode result = attributes(source);
        result.put(GameMirrorDevices.MARKER, true);
        result.put(AUDIENCE, audience);
        result.put(AUDIENCE_LABEL, audienceLabel);
        return result;
    }

    /** Creates a device, or corrects a stored one, whose other attributes stay. Returns its ID. */
    private long device(Long id, String name, long group, ObjectNode wanted) throws SQLException {
        Stored stored = id == null ? null : devices.get(id);
        if (stored == null) {
            long created = transaction.insert("INSERT INTO tc_devices (name, uniqueid, groupid, category, attributes)"
                    + " VALUES (?, ?, ?, ?, ?)", name, UUID.randomUUID().toString(), group, CATEGORY,
                    wanted.toString());
            changedDevices.add(created);
            return created;
        }
        ObjectNode before = attributes(stored.attributes());
        ObjectNode after = before.deepCopy();
        after.setAll(wanted);
        // Compared as they are written: a number read from the database has another node type than a new one.
        if (!name.equals(stored.name()) || !Objects.equals(stored.groupId(), group)
                || !CATEGORY.equals(stored.category()) || !after.toString().equals(before.toString())) {
            transaction.update("UPDATE tc_devices SET name = ?, groupid = ?, category = ?, attributes = ?"
                    + " WHERE id = ?", name, group, CATEGORY, after.toString(), id);
            changedDevices.add(id);
        }
        return id;
    }

    private void copy(Map<String, GameResource.Mirror> rows, GameMember source, String role, Long memberId,
                      String name, long group, ObjectNode attributes) throws SQLException {
        GameResource.Mirror row = rows.get(source.id() + " " + role + " " + memberId);
        long id = device(row == null ? null : row.deviceId(), name, group, attributes);
        if (row == null) {
            GameResourceRepository.insertMirror(transaction, sessionId, id, source.id(), role, memberId);
        } else {
            if (row.deviceId() == null) {
                GameResourceRepository.setResource(transaction, GameResource.Kind.MIRROR, sessionId, row.id(), id);
            }
            activate(row);
        }
    }

    /** The trackers, the copies and the groups of single members, for the active members as they are stored now. */
    void devices() throws SQLException {
        GameSettings settings = GameSettings.read(transaction, sessionId);
        List<GameMember> active = GameMemberRepository.list(transaction, sessionId).stream()
                .filter(member -> member.active() && GameMember.TRACKED.contains(member.role())).toList();
        Set<String> roles = new HashSet<>(List.of(GameMember.PLAYER, GameMember.HUNTER));
        active.forEach(member -> roles.add(member.role()));
        Map<String, GameResource.Mirror> rows = new HashMap<>();
        GameResourceRepository.mirrors(transaction, sessionId).forEach(row -> rows.put(
                row.sourceMemberId() + " " + row.destinationRole() + " " + row.destinationMemberId(), row));
        Set<Long> shared = new HashSet<>(transaction.list("SELECT m.trackerid FROM tc_game_session_members m"
                + " WHERE m.gamesessionid = ? AND " + SHARED, result -> result.getLong(1), sessionId));
        for (GameMember member : active) {
            String name = trackerName(label(member), member.displayName());
            ObjectNode attributes = attributes(member);
            attributes.put(SPEED_LIMIT, settings.speedLimitKnots(member.role()));
            long tracker = device(shared.contains(member.trackerId()) ? null : member.trackerId(), name,
                    groups.get(member.role()), attributes);
            if (!Long.valueOf(tracker).equals(member.trackerId())) {
                GameMemberRepository.setTracker(transaction, sessionId, member.id(), tracker);
            }
            if (!GameMember.hasState(member.role())) {
                continue;
            }
            for (String role : roles) {
                copy(rows, member, role, null, GameMember.HUNTER.equals(role) ? label(member) : name,
                        groups.get(GameMemberAccess.copies(member.role(), role)),
                        attributes(member, role, names.get(role)));
            }
            String purpose = GameMemberAccess.copies(GameMember.HUNTER, member.role());
            group(purpose, member.id(), names.get(GameMember.HUNTER) + " to " + label(member));
            for (GameMember hunter : active) {
                if (GameMember.HUNTER.equals(hunter.role())) {
                    copy(rows, hunter, null, member.id(), label(hunter), groups.get(key(purpose, member.id())),
                            attributes(hunter, member.role(), label(member)));
                }
            }
        }
    }

    /** Gives the trackers of the active members, except shared ones, the speed limits of changed settings. */
    static void speedLimits(GameTransaction transaction, GamePublisher publisher, GameSettings settings)
            throws SQLException {
        record Tracker(long id, String role, String attributes) {
        }
        Set<Long> changed = new HashSet<>();
        for (Tracker tracker : transaction.list("SELECT d.id, m.role, d.attributes FROM tc_game_session_members m"
                + " JOIN tc_devices d ON d.id = m.trackerid WHERE m.gamesessionid = ? AND m.state = ? AND NOT " + SHARED
                + " ORDER BY d.id",
                rows -> new Tracker(rows.getLong(1), rows.getString(2), rows.getString(3)), transaction.session(),
                GameMember.ACTIVE)) {
            ObjectNode attributes = attributes(tracker.attributes());
            double limit = settings.speedLimitKnots(tracker.role());
            if (attributes.path(SPEED_LIMIT).asDouble(-1) != limit) {
                attributes.put(SPEED_LIMIT, limit);
                transaction.update("UPDATE tc_devices SET attributes = ? WHERE id = ?", attributes.toString(),
                        tracker.id());
                changed.add(tracker.id());
            }
        }
        publish(transaction, publisher, GamePublisher.Resources.devices(changed));
    }

    /** After the commit, caches and the accounts that see the session load what changed. */
    void publish(GamePublisher publisher) throws SQLException {
        publish(transaction, publisher, new GamePublisher.Resources(
                changedDevices, changedGroups, Set.of(), Set.of()));
    }

    static void publish(GameTransaction transaction, GamePublisher publisher, GamePublisher.Resources changed)
            throws SQLException {
        if (changed.isEmpty()) {
            return;
        }
        Set<Long> accounts = GameMemberAccounts.playing(transaction, transaction.session());
        accounts.addAll(transaction.list("SELECT id FROM tc_users WHERE administrator = TRUE",
                rows -> rows.getLong(1)));
        transaction.afterCommit(() -> publisher.resources(changed, accounts));
    }

}
