package org.traccar.game;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A session with everything the Tool sets up: Anna and Ben (players), Carl and Cleo (supporters), Hugo and Hera
 * (hunters), Sam and Sue (spectators), their trackers in the role groups, and all copies in their groups. Devices and
 * groups have names, so that a test says in words who sees what.
 */
abstract class GameCastTestBase extends GameTestBase {

    protected static final List<String> PARTICIPANTS = List.of("Anna", "Ben", "Carl", "Cleo");
    protected static final List<String> HUNTERS = List.of("Hugo", "Hera");
    protected static final List<String> EVERYBODY = List.of("Anna", "Ben", "Carl", "Cleo", "Hugo", "Hera", "Sam",
            "Sue");
    private static final Map<String, String> ROLES = Map.of("Anna", "player", "Ben", "player", "Carl", "supporter",
            "Cleo", "supporter", "Hugo", "hunter", "Hera", "hunter", "Sam", "spectator", "Sue", "spectator");

    protected GamePhaseService phases;
    protected GameJokerService jokers;
    protected int operator;

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher), new GameAccessRule(transactions),
                new GamePlayingFieldLinks(publisher), new GameTrackerKeys(source));
    }

    @Override
    protected void createServices() throws Exception {
        resources = new GameResourceService(transactions, publisher);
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

        /** A prepared session. {@code accounts} are the people who have one already. */
        Cast(Map<String, Integer> known) throws Exception {
            session = prepared("{}");
            for (String role : GameMember.TRACKED) {
                addGroup(role, role, null);
            }
            for (String role : List.of("player", "supporter")) {
                addGroup(role + "ToHunter", role + "ToHunter", null);
            }
            for (String name : EVERYBODY) {
                String role = ROLES.get(name);
                long member = plan(session, role, name).id();
                members.put(name, member);
                accounts.put(name, known.containsKey(name) ? known.get(name) : user());
                GameCastTestBase.this.members.bindAccount(session, member, accounts.get(name));
                if (!GameMember.SPECTATOR.equals(role)) {
                    addDevice(name, groups.get(role));
                    GameCastTestBase.this.members.bindTracker(session, member, devices.get(name));
                }
            }
            for (String source : PARTICIPANTS) {
                for (String role : GameMember.TRACKED) {
                    addMirror(source, role, null);
                }
                addGroup("huntersFor" + source, "hunterTo" + (ROLES.get(source).equals("player") ? "Player"
                        : "Supporter"), source);
            }
            for (String source : HUNTERS) {
                for (String receiver : PARTICIPANTS) {
                    addMirror(source, null, receiver);
                }
            }
        }

        private void addDevice(String name, Long group) throws Exception {
            devices.put(name, (long) device(name));
            execute("UPDATE tc_devices SET groupid = ? WHERE id = ?", group, devices.get(name));
        }

        void addGroup(String name, String purpose, String member) throws Exception {
            groups.put(name, (long) group());
            rows.put(name, resources.addGroup(session, groups.get(name), purpose,
                    member == null ? null : members.get(member)).id());
        }

        /** The copy of somebody for a role ("Anna>hunter") or for one participant ("Hugo>Anna"). */
        void addMirror(String source, String role, String receiver) throws Exception {
            String name = source + ">" + (role != null ? role : receiver);
            addDevice(name, groups.get(role == null ? "huntersFor" + receiver
                    : role.equals("hunter") ? ROLES.get(source) + "ToHunter" : null));
            rows.put(name, resources.addMirror(session, devices.get(name), members.get(source), role,
                    receiver == null ? null : members.get(receiver)).id());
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
