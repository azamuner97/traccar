/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.GroupedModel;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The links of a session's accounts to its trackers, copies and groups, derived from the members, the resource rows
 * and the switches of {@link GameSessionAccess}. They exist only while the session is open:
 *
 * <ul>
 * <li>a hunter sees the group of the real hunters, and per participant role the group of the copies for hunters;</li>
 * <li>a player or supporter sees the own tracker, every other participant's copy for the own role as a single device,
 * and the group with the hunters' copies made for them. Never a copy of themselves: it would show which pings about
 * them were sent, the speedhunt pings among them;</li>
 * <li>a spectator sees the real groups;</li>
 * <li>with a switch on, the group of the real trackers replaces the copies.</li>
 * </ul>
 *
 * <p>Administrators are linked to every group of the session in every phase, because Traccar sends live positions only
 * along links. Their other links are left alone.
 *
 * <p>The tracker of a retired member and the copies that show it are in no group, so only administrators see them,
 * through links of their own. Their tracks stay until the session is deleted.
 *
 * <p>{@link #sync} compares this with what is stored and writes the difference. It touches only links between accounts
 * that play in the session, or did until this change, and devices and groups of the session.
 */
final class GameMemberAccess {

    /** What belonged to the session until this change: its links go. */
    record Former(Set<Long> accounts, Set<Long> devices, Set<Long> groups) {

        static final Former NONE = new Former(Set.of(), Set.of(), Set.of());

        static Former accounts(Set<Long> accounts) {
            return new Former(accounts, Set.of(), Set.of());
        }

        /** The account and the tracker that a member had and does not have any more. */
        static Former of(GameMember before, GameMember after) {
            // Not openUserId: an account that never played can have links that somebody else made.
            return new Former(gone(before.userId(), after.userId()), gone(before.trackerId(), after.trackerId()),
                    Set.of());
        }

        /** The device or group of a resource row that was replaced. */
        static Former of(GameResource resource) {
            Set<Long> ids = resource.resourceId() == null ? Set.of() : Set.of(resource.resourceId());
            return resource.kind() == GameResource.Kind.MIRROR ? new Former(Set.of(), ids, Set.of())
                    : new Former(Set.of(), Set.of(), ids);
        }

        private static Set<Long> gone(Long before, Long after) {
            return before == null || before.equals(after) ? Set.of() : Set.of(before);
        }
    }

    /** What one account sees. */
    record View(Set<Long> devices, Set<Long> groups) {
        View() {
            this(new HashSet<>(), new HashSet<>());
        }
    }

    private static final List<String> PARTICIPANTS = List.of(GameMember.PLAYER, GameMember.SUPPORTER);

    private final List<GameMember> members;
    private final List<GameResource.Mirror> mirrors;
    private final List<GameResource.Group> groups;
    private final Set<GameSessionAccess.Switch> switches;

    private GameMemberAccess(GameTransaction transaction, long sessionId) throws SQLException {
        members = GameMemberRepository.list(transaction, sessionId);
        mirrors = GameResourceRepository.mirrors(transaction, sessionId);
        groups = GameResourceRepository.groups(transaction, sessionId);
        switches = GameSessionAccess.read(transaction, sessionId);
    }

    // What an account may see -------------------------------------------------------------------------------

    /** Adds the group of a purpose, if the session has it. */
    private void group(View view, String purpose, Long memberId) {
        groups.stream().filter(group -> group.active() && group.groupId() != null && group.purpose().equals(purpose)
                && Objects.equals(group.memberId(), memberId)).forEach(group -> view.groups().add(group.groupId()));
    }

    /** The purpose of the group with the copies of {@code source} for {@code destination}: "playerToHunter". */
    static String copies(String source, String destination) {
        return source + "To" + destination.substring(0, 1).toUpperCase() + destination.substring(1);
    }

    /** Adds the copies of the other participants of a role that are made for the viewer's role. */
    private void copies(View view, GameMember viewer, String target) {
        Set<Long> sources = new HashSet<>();
        members.stream().filter(member -> member.active() && target.equals(member.role())
                && member.id() != viewer.id()).forEach(member -> sources.add(member.id()));
        mirrors.stream().filter(mirror -> mirror.active() && mirror.deviceId() != null
                && viewer.role().equals(mirror.destinationRole()) && sources.contains(mirror.sourceMemberId()))
                .forEach(mirror -> view.devices().add(mirror.deviceId()));
    }

    private View view(GameMember viewer) {
        View view = new View();
        String role = viewer.role();
        if (GameMember.SPECTATOR.equals(role)) {
            GameMember.TRACKED.forEach(target -> group(view, target, null));
            return view;
        }
        boolean hunter = GameMember.HUNTER.equals(role);
        if (hunter) {
            group(view, GameMember.HUNTER, null);
        } else if (viewer.trackerId() != null) {
            view.devices().add(viewer.trackerId());
        }
        for (String target : hunter ? PARTICIPANTS : GameMember.TRACKED) {
            if (switches.contains(new GameSessionAccess.Switch(role, target))) {
                group(view, target, null);
            } else if (hunter) {
                group(view, copies(target, role), null);
            } else if (GameMember.HUNTER.equals(target)) {
                group(view, copies(target, role), viewer.id());
            } else {
                copies(view, viewer, target);
            }
        }
        return view;
    }

    /** The trackers of retired members and the copies that show them, which only administrators see. */
    private Set<Long> retiredDevices() {
        Set<Long> result = new HashSet<>();
        Set<Long> retired = new HashSet<>();
        members.stream().filter(member -> !member.active()).forEach(member -> {
            retired.add(member.id());
            result.add(member.trackerId());
        });
        mirrors.stream().filter(mirror -> retired.contains(mirror.sourceMemberId()))
                .forEach(mirror -> result.add(mirror.deviceId()));
        result.remove(null);
        return result;
    }

    /** What every account that plays in the session now may see. */
    static Map<Long, View> wanted(GameTransaction transaction, long sessionId) throws SQLException {
        return new GameMemberAccess(transaction, sessionId).wanted();
    }

    private Map<Long, View> wanted() {
        Map<Long, View> result = new HashMap<>();
        members.stream().filter(member -> member.openUserId() != null)
                .forEach(member -> result.put(member.openUserId(), view(member)));
        return result;
    }

    // Stored links ------------------------------------------------------------------------------------------

    private enum Property {
        DEVICE("tc_user_device", "deviceid", Device.class),
        GROUP("tc_user_group", "groupid", Group.class);

        private final String table;
        private final String column;
        private final Class<? extends GroupedModel> type;

        Property(String table, String column, Class<? extends GroupedModel> type) {
            this.table = table;
            this.column = column;
            this.type = type;
        }

        private static Property of(Class<? extends GroupedModel> type) {
            return DEVICE.type.equals(type) ? DEVICE : GROUP;
        }
    }

    /** The devices or groups that accounts are linked to directly. */
    static Map<Long, Set<Long>> links(GameTransaction transaction, Class<? extends GroupedModel> type,
                                      Set<Long> accounts) throws SQLException {
        Map<Long, Set<Long>> result = new HashMap<>();
        if (!accounts.isEmpty()) {
            Property property = Property.of(type);
            transaction.list("SELECT userid, " + property.column + " FROM " + property.table + " WHERE userid IN ("
                    + String.join(", ", Collections.nCopies(accounts.size(), "?")) + ")",
                    rows -> result.computeIfAbsent(rows.getLong(1), key -> new HashSet<>()).add(rows.getLong(2)),
                    accounts.toArray());
        }
        return result;
    }

    /** Whether each of these links, which a change added or removed, exists now. */
    static Map<GamePublisher.AccessLink, Boolean> stored(GameTransaction transaction,
                                                         List<GamePublisher.AccessLink> links) throws SQLException {
        Set<Long> accounts = new HashSet<>();
        links.forEach(link -> accounts.add(link.userId()));
        Map<Long, Set<Long>> devices = links(transaction, Device.class, accounts);
        Map<Long, Set<Long>> groups = links(transaction, Group.class, accounts);
        Map<GamePublisher.AccessLink, Boolean> result = new HashMap<>();
        for (GamePublisher.AccessLink link : links) {
            result.put(link, (Property.of(link.property()) == Property.DEVICE ? devices : groups)
                    .getOrDefault(link.userId(), Set.of()).contains(link.propertyId()));
        }
        return result;
    }

    /** Gives an account the wanted links and takes the other ones of {@code owned} away. */
    private static void write(GameTransaction transaction, Property property, long account, Set<Long> stored,
                              Set<Long> wanted, Set<Long> owned, List<GamePublisher.AccessLink> changed)
            throws SQLException {
        for (long id : new TreeSet<>(owned)) {
            boolean want = wanted.contains(id);
            if (want == stored.contains(id)) {
                continue;
            }
            // The tables have no unique key, so a link is added only when none is stored; a deletion takes every row.
            transaction.update(want ? "INSERT INTO " + property.table + " (userid, " + property.column
                    + ") VALUES (?, ?)" : "DELETE FROM " + property.table + " WHERE userid = ? AND "
                    + property.column + " = ?", account, id);
            changed.add(new GamePublisher.AccessLink(account, property.type, id, want));
        }
    }

    /** Takes devices out of the groups of the session, and returns those that were in one. */
    private static Set<Long> ungroup(GameTransaction transaction, Set<Long> devices) throws SQLException {
        Set<Long> result = new HashSet<>();
        for (long id : new TreeSet<>(devices)) {
            if (transaction.update("UPDATE tc_devices SET groupid = NULL WHERE id = ? AND groupid IN (SELECT groupid"
                    + " FROM tc_game_session_groups WHERE gamesessionid = ?)", id, transaction.session()) > 0) {
                result.add(id);
            }
        }
        return result;
    }

    /**
     * Makes the stored links those that the members have now, inside the change that made them differ, and tells the
     * caches and the accounts after the commit. What shows a retired member leaves the groups, through which others
     * would go on seeing it; administrators are linked to it directly. Returns the links that changed.
     */
    static List<GamePublisher.AccessLink> sync(GameTransaction transaction, GamePublisher publisher, Former former)
            throws SQLException {
        GameMemberAccess access = new GameMemberAccess(transaction, transaction.session());
        Set<Long> devices = new HashSet<>(former.devices());
        access.members.stream().map(GameMember::trackerId).filter(Objects::nonNull).forEach(devices::add);
        access.mirrors.stream().map(GameResource.Mirror::deviceId).filter(Objects::nonNull).forEach(devices::add);
        Set<Long> sessionGroups = new HashSet<>();
        access.groups.stream().map(GameResource.Group::groupId).filter(Objects::nonNull).forEach(sessionGroups::add);
        Set<Long> groups = new HashSet<>(former.groups());
        groups.addAll(sessionGroups);

        Set<Long> retired = access.retiredDevices();
        Set<Long> ungrouped = ungroup(transaction, retired);

        Map<Long, View> wanted = access.wanted();
        former.accounts().forEach(account -> wanted.putIfAbsent(account, new View()));
        Set<Long> administrators = new HashSet<>(transaction.list(
                "SELECT id FROM tc_users WHERE administrator = TRUE", rows -> rows.getLong(1)));
        Set<Long> accounts = new TreeSet<>(wanted.keySet());
        accounts.addAll(administrators);
        Map<Long, Set<Long>> storedDevices = links(transaction, Device.class, accounts);
        Map<Long, Set<Long>> storedGroups = links(transaction, Group.class, accounts);

        List<GamePublisher.AccessLink> changed = new ArrayList<>();
        for (long account : accounts) {
            Set<Long> stored = storedGroups.getOrDefault(account, Set.of());
            if (administrators.contains(account)) {
                write(transaction, Property.GROUP, account, stored, sessionGroups, sessionGroups, changed);
                write(transaction, Property.DEVICE, account, storedDevices.getOrDefault(account, Set.of()),
                        retired, retired, changed);
                continue;
            }
            write(transaction, Property.GROUP, account, stored, wanted.get(account).groups(), groups, changed);
            write(transaction, Property.DEVICE, account, storedDevices.getOrDefault(account, Set.of()),
                    wanted.get(account).devices(), devices, changed);
        }
        if (!ungrouped.isEmpty()) {
            // Those whose links changed too are told with them.
            changed.forEach(link -> accounts.remove(link.userId()));
            transaction.afterCommit(() -> publisher.resources(
                    GamePublisher.Resources.devices(ungrouped), accounts));
        }
        if (!changed.isEmpty()) {
            transaction.afterCommit(() -> publisher.access(List.copyOf(changed)));
        }
        return changed;
    }

}
