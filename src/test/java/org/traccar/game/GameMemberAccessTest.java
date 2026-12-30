package org.traccar.game;

import org.junit.jupiter.api.Test;
import org.traccar.model.Device;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The links that the server derives from members, resource rows and access switches ({@link GameMemberAccess}). */
public abstract class GameMemberAccessTest extends GameCastTestBase {

    private static final List<GameSessionAccess.Switch> SWITCHES = List.of(
            new GameSessionAccess.Switch("player", "player"), new GameSessionAccess.Switch("player", "supporter"),
            new GameSessionAccess.Switch("player", "hunter"), new GameSessionAccess.Switch("supporter", "player"),
            new GameSessionAccess.Switch("supporter", "supporter"),
            new GameSessionAccess.Switch("supporter", "hunter"), new GameSessionAccess.Switch("hunter", "player"),
            new GameSessionAccess.Switch("hunter", "supporter"));

    /** What everybody sees without any switch. */
    private static final Map<String, List<String>> COPIES = Map.of(
            "Anna", List.of("device Anna", "device Ben>player", "device Carl>player", "device Cleo>player",
                    "group huntersForAnna"),
            "Ben", List.of("device Anna>player", "device Ben", "device Carl>player", "device Cleo>player",
                    "group huntersForBen"),
            "Carl", List.of("device Anna>supporter", "device Ben>supporter", "device Carl", "device Cleo>supporter",
                    "group huntersForCarl"),
            "Cleo", List.of("device Anna>supporter", "device Ben>supporter", "device Carl>supporter", "device Cleo",
                    "group huntersForCleo"),
            "Hugo", List.of("group hunter", "group playerToHunter", "group supporterToHunter"),
            "Hera", List.of("group hunter", "group playerToHunter", "group supporterToHunter"),
            "Sam", List.of("group hunter", "group player", "group supporter"),
            "Sue", List.of("group hunter", "group player", "group supporter"));

    /** What a switch replaces by the group of the real trackers. */
    private static Map<String, List<String>> expected(Set<GameSessionAccess.Switch> switches) {
        Map<String, List<String>> result = new HashMap<>();
        COPIES.forEach((name, links) -> result.put(name, new ArrayList<>(links)));
        for (GameSessionAccess.Switch item : switches) {
            Map<String, List<String>> replaced = switch (item.viewer() + " " + item.target()) {
                case "player player" -> Map.of("Anna", List.of("device Ben>player"),
                        "Ben", List.of("device Anna>player"));
                case "player supporter" -> Map.of("Anna", List.of("device Carl>player", "device Cleo>player"),
                        "Ben", List.of("device Carl>player", "device Cleo>player"));
                case "player hunter" -> Map.of("Anna", List.of("group huntersForAnna"),
                        "Ben", List.of("group huntersForBen"));
                case "supporter player" -> Map.of("Carl", List.of("device Anna>supporter", "device Ben>supporter"),
                        "Cleo", List.of("device Anna>supporter", "device Ben>supporter"));
                case "supporter supporter" -> Map.of("Carl", List.of("device Cleo>supporter"),
                        "Cleo", List.of("device Carl>supporter"));
                case "supporter hunter" -> Map.of("Carl", List.of("group huntersForCarl"),
                        "Cleo", List.of("group huntersForCleo"));
                case "hunter player" -> Map.of("Hugo", List.of("group playerToHunter"),
                        "Hera", List.of("group playerToHunter"));
                default -> Map.of("Hugo", List.of("group supporterToHunter"),
                        "Hera", List.of("group supporterToHunter"));
            };
            replaced.forEach((name, links) -> {
                assertTrue(result.get(name).removeAll(links));
                result.get(name).add("group " + item.target());
            });
        }
        result.replaceAll((name, links) -> links.stream().sorted().toList());
        return result;
    }

    private static Map<String, List<String>> actual(Cast cast) throws Exception {
        Map<String, List<String>> result = new HashMap<>();
        for (String name : EVERYBODY) {
            result.put(name, cast.links(name));
        }
        return result;
    }

    /** Saves switches and derives the links, as the setup of a session does. */
    private void access(Cast cast, Set<GameSessionAccess.Switch> switches) throws Exception {
        transactions.write(transaction -> {
            transaction.lockSession(cast.session);
            GameSessionAccess.replace(transaction, cast.session, switches);
            return GameMemberAccess.sync(transaction, publisher, GameMemberAccess.Former.NONE);
        });
    }

    @Test
    void everyRoleSeesWhatTheSwitchesSay() throws Exception {
        Cast cast = cast();
        actual(cast).forEach((name, links) -> assertEquals(List.of(), links, name));
        phases.open(cast.session, operator);
        assertEquals(expected(Set.of()), actual(cast));
        for (GameSessionAccess.Switch item : SWITCHES) {
            access(cast, Set.of(item));
            assertEquals(expected(Set.of(item)), actual(cast), item.toString());
        }
        access(cast, Set.copyOf(SWITCHES));
        assertEquals(expected(Set.copyOf(SWITCHES)), actual(cast));
        assertEquals(Set.copyOf(SWITCHES), transactions.read(transaction ->
                GameSessionAccess.read(transaction, cast.session)));

        phases.close(cast.session, operator);
        actual(cast).forEach((name, links) -> assertEquals(List.of(), links, name));
        // The switches belong to the session, so they count again when it opens.
        phases.open(cast.session, operator);
        assertEquals(expected(Set.copyOf(SWITCHES)), actual(cast));
    }

    @Test
    void whoCanSeeCopiesOfWhom() throws Exception {
        Cast cast = openCast();
        for (String viewer : EVERYBODY) {
            for (String source : EVERYBODY) {
                if (!viewer.equals(source)) {
                    assertEquals(GameMemberAccess.seesCopies(ROLES.get(viewer), ROLES.get(source)) ? 1 : 0,
                            copies(cast.members.get(source), cast.account(viewer)), viewer + " of " + source);
                }
            }
        }
        // A switch only takes copies away.
        access(cast, Set.copyOf(SWITCHES));
        for (String viewer : EVERYBODY) {
            for (String source : EVERYBODY) {
                assertEquals(0, copies(cast.members.get(source), cast.account(viewer)), viewer + " of " + source);
            }
        }
    }

    @Test
    void nobodySeesACopyOfThemselves() throws Exception {
        Cast cast = openCast();
        for (int mask = 0; mask < 1 << SWITCHES.size(); mask++) {
            Set<GameSessionAccess.Switch> switches = new java.util.HashSet<>();
            for (int i = 0; i < SWITCHES.size(); i++) {
                if ((mask & 1 << i) != 0) {
                    switches.add(SWITCHES.get(i));
                }
            }
            Map<Long, GameMemberAccess.View> views = transactions.write(transaction -> {
                transaction.lockSession(cast.session);
                GameSessionAccess.replace(transaction, cast.session, switches);
                return GameMemberAccess.wanted(transaction, cast.session);
            });
            for (String name : PARTICIPANTS) {
                var view = views.get(cast.account(name));
                assertTrue(view.devices().contains(cast.devices.get(name)));
                for (String role : GameMember.TRACKED) {
                    assertFalse(view.devices().contains(cast.devices.get(name + ">" + role)), name + switches);
                }
                assertFalse(view.groups().contains(cast.groups.get("playerToHunter")));
                assertFalse(view.groups().contains(cast.groups.get("supporterToHunter")));
            }
        }
    }

    @Test
    void onlyLinksOfTheSessionChangeAndNoneTwice() throws Exception {
        Cast cast = cast();
        int outsideDevice = device();
        int outsideGroup = group();
        long anna = cast.account("Anna");
        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", anna, outsideDevice);
        execute("INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)", anna, outsideGroup);
        // Left over from somebody's work in Traccar: a right link, and a wrong one stored twice.
        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", anna, cast.devices.get("Anna"));
        for (int i = 0; i < 2; i++) {
            execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", anna,
                    cast.devices.get("Anna>hunter"));
        }
        // Somebody outside the game keeps what they were given.
        int stranger = user();
        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", stranger, cast.devices.get("Anna"));

        phases.open(cast.session, operator);
        List<String> links = new ArrayList<>(expected(Set.of()).get("Anna"));
        links.addAll(List.of("device outside", "group outside"));
        assertEquals(links.stream().sorted().toList(), cast.links("Anna"));
        // Nothing to change: nothing is written and nobody is told.
        publisher.clear();
        access(cast, Set.of());
        assertTrue(publisher.access.isEmpty());
        assertEquals(links.stream().sorted().toList(), cast.links("Anna"));

        phases.close(cast.session, operator);
        assertEquals(List.of("device outside", "group outside"), cast.links("Anna"));
        assertEquals(List.of("device Anna"), cast.links(stranger));
    }

    @Test
    void administratorsSeeEveryGroupInEveryPhase() throws Exception {
        int admin = user();
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", admin);
        try {
            Cast cast = cast();
            List<String> all = cast.groups.keySet().stream().map(name -> "group " + name).sorted().toList();
            assertEquals(all, cast.links(admin));
            execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", admin, cast.devices.get("Anna"));
            phases.open(cast.session, operator);
            phases.close(cast.session, operator);
            assertEquals(java.util.stream.Stream.concat(java.util.stream.Stream.of("device Anna"), all.stream())
                    .toList(), cast.links(admin));
        } finally {
            execute("UPDATE tc_users SET administrator = FALSE WHERE id = ?", admin);
        }
    }

    @Test
    void bindingsChangeTheLinksOfEverybodyConcerned() throws Exception {
        Cast cast = openCast();
        Map<String, List<String>> before = actual(cast);
        long anna = cast.members.get("Anna");

        // Another phone plays Anna: the old account sees nothing any more, the new one all of it.
        int replacement = user();
        setup.person(cast.session, anna, (long) replacement);
        assertEquals(List.of(), cast.links("Anna"));
        assertEquals(before.get("Anna"), cast.links(replacement));
        assertEquals(1, publisher.access.size());
        assertEquals(Set.of(cast.account("Anna"), (long) replacement), Set.copyOf(publisher.access.getFirst().stream()
                .map(GamePublisher.AccessLink::userId).toList()));
        assertTrue(publisher.access.getFirst().contains(new GamePublisher.AccessLink(cast.account("Anna"),
                Device.class, cast.devices.get("Anna"), false)));
        setup.person(cast.session, anna, cast.account("Anna"));
        assertEquals(before, actual(cast));

        // Another tracker, because another session uses hers: the account sees it instead of the former one.
        long former = cast.devices.get("Anna");
        replacedTracker(cast.session, members.get(cast.session, anna));
        cast.read();
        assertNotEquals(former, cast.devices.get("Anna"));
        assertEquals(before, actual(cast));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_user_device WHERE deviceid = ?", former));

        // Anna leaves: she sees nothing, and nobody sees a copy of her as a single device.
        setup.retire(cast.session, anna);
        assertEquals(List.of(), cast.links("Anna"));
        assertFalse(cast.links("Ben").contains("device Anna>player"));
        assertFalse(cast.links("Carl").contains("device Anna>supporter"));
        assertEquals(before.get("Hugo"), cast.links("Hugo"));
        assertMarkers();
    }

    @Test
    void resourceRowsChangeTheLinks() throws Exception {
        Cast cast = openCast();
        Map<String, List<String>> before = actual(cast);

        setup.retiring(GameResource.Kind.MIRROR, cast.session, cast.rows.get("Anna>player"));
        assertFalse(cast.links("Ben").contains("device Anna>player"));
        setup.change(cast.session, places -> places);
        assertEquals(before, actual(cast));
        // A copy and a group that were deleted in Traccar are made again.
        execute("DELETE FROM tc_devices WHERE id = ?", cast.devices.get("Anna>player"));
        setup.change(cast.session, places -> places);
        cast.read();
        assertEquals(before, actual(cast));

        setup.retiring(GameResource.Kind.GROUP, cast.session, cast.rows.get("playerToHunter"));
        assertEquals(List.of("group hunter", "group supporterToHunter"), cast.links("Hugo"));
        execute("DELETE FROM tc_groups WHERE id = ?", cast.groups.get("playerToHunter"));
        setup.change(cast.session, places -> places);
        cast.read();
        assertEquals(before, actual(cast));
    }

    @Test
    void realTrackersForHuntersAndProtectingJokersExcludeEachOther() throws Exception {
        Cast cast = cast();
        long anna = cast.members.get("Anna");
        var allSwitches = Set.copyOf(SWITCHES);
        access(cast, allSwitches);
        jokers.change(cast.session, new GameJokerService.Change(anna, GameJokerRepository.FAKE_PING, 1, null, "test"),
                "Operator");

        var refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
                () -> phases.open(cast.session, operator));
        assertEquals(409, refused.getResponse().getStatus());
        assertTrue(refused.getMessage().contains("is switched on"), refused.getMessage());
        assertEquals("prepared", sessions.get(cast.session).phase());
        actual(cast).forEach((name, links) -> assertEquals(List.of(), links, name));
        assertMarkers();

        access(cast, Set.of(SWITCHES.get(0), SWITCHES.get(4)));
        phases.open(cast.session, operator);
        assertNotNull(sessions.get(cast.session).openedAt());

        // A group cannot bring the access later either: with the switch on, the real group is missing at first.
        execute("DELETE FROM tc_game_session_groups WHERE id = ?", cast.rows.get("player"));
        access(cast, allSwitches.stream().filter(item -> !item.target().equals("supporter"))
                .collect(java.util.stream.Collectors.toSet()));
        assertStatus(409, () -> setup.change(cast.session, places -> places));
        assertFalse(cast.links("Hugo").contains("group player"));
    }

    private void groupsOf(Cast cast, String device, long expected) throws Exception {
        assertEquals(expected, number("SELECT COALESCE(groupid, 0) FROM tc_devices WHERE id = ?",
                cast.devices.get(device)), device);
    }

    @Test
    void onlyAdministratorsSeeWhatShowsARetiredMember() throws Exception {
        int admin = user();
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", admin);
        try {
            Cast cast = openCast();
            groupsOf(cast, "Anna>hunter", cast.groups.get("playerToHunter"));
            setup.retire(cast.session, cast.members.get("Anna"));
            setup.retire(cast.session, cast.members.get("Hugo"));

            Set<String> shown = Set.of("Anna", "Anna>player", "Anna>supporter", "Anna>hunter", "Hugo", "Hugo>Anna",
                    "Hugo>Ben", "Hugo>Carl", "Hugo>Cleo");
            for (String device : shown) {
                groupsOf(cast, device, 0);
            }
            groupsOf(cast, "Ben", cast.groups.get("player"));
            groupsOf(cast, "Ben>hunter", cast.groups.get("playerToHunter"));
            assertTrue(cast.links(admin).containsAll(shown.stream().map(name -> "device " + name).toList()));
            assertEquals(shown.size() + cast.groups.size(), cast.links(admin).size());
            for (String name : EVERYBODY) {
                assertTrue(cast.links(name).stream().noneMatch(link -> shown.contains(link.substring(7))), name);
            }
            // Those who saw them through a group are told although their links stay.
            assertTrue(publisher.resources.entrySet().stream().anyMatch(entry ->
                    entry.getValue().devices().contains(cast.devices.get("Anna")) && entry.getKey().contains(cast.account("Sam"))
                            && entry.getKey().contains(cast.account("Hera"))));

            // Anna hunts now: the group of the copies for hunters has none of her.
            setup.add(cast.session, "hunter", "Anna", cast.account("Anna"));
            assertEquals(COPIES.get("Hugo"), cast.links("Anna"));
        } finally {
            execute("UPDATE tc_users SET administrator = FALSE WHERE id = ?", admin);
        }
    }

    @Test
    void aFormerAccountKeepsNoOldLinks() throws Exception {
        Cast cast = cast();
        for (String name : List.of("Sam", "Sue")) {
            execute("INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)", cast.account(name),
                    cast.groups.get("player"));
            execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", cast.account(name),
                    cast.devices.get("Anna"));
        }
        setup.person(cast.session, cast.members.get("Sam"), (long) user());
        setup.retire(cast.session, cast.members.get("Sue"));
        assertEquals(List.of(), cast.links("Sam"));
        assertEquals(List.of(), cast.links("Sue"));
    }

    @Test
    void aFormerAdministratorKeepsOnlyWhatAMemberSees() throws Exception {
        int admin = user();
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", admin);
        Cast cast = openCast();
        Cast other = cast();
        setup.retire(cast.session, cast.members.get("Anna"));
        assertEquals(cast.groups.size() + 4 + other.groups.size(), cast.links(admin).size());
        setup.account(cast.session, cast.members.get("Sue"), admin);
        execute("UPDATE tc_users SET administrator = FALSE WHERE id = ?", admin);
        members.administratorChanged(admin);
        assertEquals(COPIES.get("Sue"), cast.links(admin));
        assertEquals(COPIES.get("Sam"), cast.links("Sam"));
    }

}
