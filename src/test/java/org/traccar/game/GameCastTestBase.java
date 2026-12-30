package org.traccar.game;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A session set up as the Tool does it: Anna and Ben (players), Carl and Cleo (supporters), Hugo and Hera
 * (hunters), Sam and Sue (spectators), their trackers in the role groups, and all copies in their groups. The cast has
 * names for the devices and groups, so that a test says in words who sees what.
 */
abstract class GameCastTestBase extends GameTestBase {

    protected static final List<String> PARTICIPANTS = List.of("Anna", "Ben", "Carl", "Cleo");
    protected static final List<String> HUNTERS = List.of("Hugo", "Hera");
    protected static final List<String> EVERYBODY = List.of("Anna", "Ben", "Carl", "Cleo", "Hugo", "Hera", "Sam",
            "Sue");
    protected static final Map<String, String> ROLES = Map.of("Anna", "player", "Ben", "player", "Carl", "supporter",
            "Cleo", "supporter", "Hugo", "hunter", "Hera", "hunter", "Sam", "spectator", "Sue", "spectator");

    protected GamePhaseService phases;
    protected GameJokerService jokers;
    protected int operator;

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher), new GamePlayingFieldLinks(publisher),
                new GameTrackerKeys(source));
    }

    @Override
    protected void createServices() throws Exception {
        sessions = new GameSessionService(transactions, mapper, publisher);
        phases = new GamePhaseService(transactions, mapper, new GameProximityService(transactions, publisher),
                publisher);
        jokers = new GameJokerService(transactions, publisher);
        operator = user();
    }

    /** The people, trackers, copies and groups of a session. */
    protected final class Cast {
        final long session;
        final Map<String, Long> members = new HashMap<>();
        final Map<String, Integer> accounts = new HashMap<>();
        final Map<String, Long> devices = new HashMap<>();
        final Map<String, Long> groups = new HashMap<>();
        /** Resource rows by the name of their device or group. */
        final Map<String, Long> rows = new HashMap<>();

        /** A prepared session. {@code known} are the people who have an account already. */
        Cast(Map<String, Integer> known) throws Exception {
            session = prepared("{}");
            Map<String, Integer> numbers = new HashMap<>();
            List<GameSetup.Place> places = new ArrayList<>();
            for (String name : EVERYBODY) {
                accounts.put(name, known.containsKey(name) ? known.get(name) : user());
                setup.enrol(account(name));
                places.add(new GameSetup.Place(null, ROLES.get(name), numbers.merge(ROLES.get(name), 1, Integer::sum),
                        name, account(name)));
            }
            setup.change(session, none -> places);
            read();
        }

        /** Takes over what the session has now, by the names that tests use. */
        void read() throws Exception {
            Map<Long, String> names = new HashMap<>();
            for (GameMember member : GameCastTestBase.this.members.list(session)) {
                if (EVERYBODY.contains(member.displayName())) {
                    names.put(member.id(), member.displayName());
                    members.put(member.displayName(), member.id());
                    if (member.trackerId() != null) {
                        devices.put(member.displayName(), member.trackerId());
                    }
                }
            }
            for (GameResource.Mirror mirror : resources.mirrors(session)) {
                String name = names.get(mirror.sourceMemberId()) + ">" + (mirror.destinationRole() != null
                        ? mirror.destinationRole() : names.get(mirror.destinationMemberId()));
                devices.put(name, mirror.deviceId());
                rows.put(name, mirror.id());
            }
            for (GameResource.Group group : resources.groups(session)) {
                String name = group.memberId() == null ? group.purpose() : "huntersFor" + names.get(group.memberId());
                groups.put(name, group.groupId());
                rows.put(name, group.id());
            }
        }

        long account(String name) {
            return accounts.get(name);
        }

        /** What an account is linked to directly, every stored row, in words. */
        List<String> links(long account) throws Exception {
            List<String> result = new ArrayList<>();
            for (String id : strings("SELECT deviceid FROM tc_user_device WHERE userid = ?", account)) {
                result.add("device " + name(devices, id));
            }
            for (String id : strings("SELECT groupid FROM tc_user_group WHERE userid = ?", account)) {
                result.add("group " + name(groups, id));
            }
            return result.stream().sorted().toList();
        }

        List<String> links(String name) throws Exception {
            return links(account(name));
        }

        private String name(Map<String, Long> names, String id) {
            return names.entrySet().stream().filter(entry -> entry.getValue() == Long.parseLong(id))
                    .map(Map.Entry::getKey).findFirst().orElse("outside");
        }
    }

    protected Cast cast() throws Exception {
        return new Cast(Map.of());
    }

    protected Cast openCast() throws Exception {
        Cast cast = cast();
        phases.open(cast.session, operator);
        publisher.clear();
        return cast;
    }

    /** How many copies of a member an account sees, directly or through a group. */
    protected long copies(long source, long account) throws SQLException {
        return number("SELECT COUNT(*) FROM tc_game_mirrors c JOIN tc_devices d ON d.id = c.deviceid"
                + " WHERE c.sourcememberid = ? AND (d.id IN (SELECT deviceid FROM tc_user_device WHERE userid = ?)"
                + " OR d.groupid IN (SELECT groupid FROM tc_user_group WHERE userid = ?))", source, account, account);
    }

    /**
     * What must hold after every operation: an account plays a member exactly while the session is open and the
     * member is active and bound, and exactly then one history row of the two is open.
     */
    protected void assertMarkers() throws Exception {
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_session_members m JOIN tc_game_sessions s"
                + " ON s.id = m.gamesessionid WHERE COALESCE(m.openuserid, -1) <> CASE WHEN s.phase = 'open'"
                + " AND m.state = 'active' THEN COALESCE(m.userid, -1) ELSE -1 END"));
        assertEquals(strings("SELECT id FROM tc_game_session_members WHERE openuserid IS NOT NULL ORDER BY id"),
                strings("SELECT a.memberid FROM tc_game_member_accounts a JOIN tc_game_session_members m"
                        + " ON m.id = a.memberid AND m.openuserid = a.userid WHERE a.unboundat IS NULL"
                        + " ORDER BY a.memberid"));
        assertEquals(number("SELECT COUNT(*) FROM tc_game_session_members WHERE openuserid IS NOT NULL"),
                number("SELECT COUNT(*) FROM tc_game_member_accounts WHERE unboundat IS NULL"));
    }

}
