package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The setup of a session in one call: members, trackers, copies, groups and links. */
abstract class GameSetupTest extends GameCastTestBase {

    private static final Map<String, String> GROUPS = Map.of(
            "player", "Anarchist:innen", "supporter", "Antifas", "hunter", "Tschugger");
    /** What a setup writes, for tests that expect nothing to be written. */
    private static final List<String> TABLES = List.of("tc_game_sessions", "tc_game_session_members",
            "tc_game_member_state", "tc_game_member_accounts", "tc_game_session_access", "tc_game_mirrors",
            "tc_game_session_groups", "tc_devices", "tc_groups", "tc_user_device", "tc_user_group",
            "tc_game_session_logs");

    private GameSetupService setups;
    private GameStatusService statuses;

    @Override
    protected void createServices() throws Exception {
        super.createServices();
        setups = new GameSetupService(transactions, members, publisher);
        statuses = new GameStatusService(transactions);
    }

    @BeforeEach
    void quiet() {
        publisher.clear();
    }

    // Helpers -----------------------------------------------------------------------------------------------

    private long person() throws SQLException {
        long id = user();
        insert("INSERT INTO tc_game_people (userid, createdat, signinsfrom) VALUES (?, ?, ?)", id, clock.instant(),
                clock.instant());
        return id;
    }

    private static GameSetup.Place place(String role, int number, String name, Long person) {
        return new GameSetup.Place(null, role, number, name, person);
    }

    private static List<GameSetup.Place> places(GameSetup.View view) {
        return new ArrayList<>(view.members().stream().map(member -> new GameSetup.Place(member.id(), member.role(),
                member.number(), member.displayName(), member.personId())).toList());
    }

    private static GameSetup.Update update(long revision, List<GameSetup.Place> places, GameSetup.Access... access) {
        return new GameSetup.Update(revision, GROUPS, List.of(access), places);
    }

    private GameSetup.View put(long session, List<GameSetup.Place> places, GameSetup.Access... access)
            throws Exception {
        return setups.update(session, update(setups.get(session).revision(), places, access), false);
    }

    private static GameSetup.Member member(GameSetup.View view, String name) {
        return view.members().stream().filter(item -> item.displayName().equals(name)).findFirst().orElseThrow();
    }

    private static int index(List<GameSetup.Place> places, String name) {
        for (int index = 0; index < places.size(); index++) {
            if (places.get(index).displayName().equals(name)) {
                return index;
            }
        }
        throw new AssertionError(name);
    }

    /** Anna, Ben (a placeholder), Carl, Hugo, Hera (a placeholder) and Sam, set up in a new session. */
    private final class Game {
        final long session;
        final Map<String, Long> people = new HashMap<>();
        GameSetup.View view;

        Game() throws Exception {
            session = prepared("{\"pings_per_speedhunt\": 3}");
            for (String name : List.of("Anna", "Carl", "Hugo", "Sam")) {
                people.put(name, person());
            }
            view = put(session, List.of(place("player", 1, "Anna", people.get("Anna")),
                    place("player", 2, "Ben", null), place("supporter", 1, "Carl", people.get("Carl")),
                    place("hunter", 1, "Hugo", people.get("Hugo")), place("hunter", 2, "Hera", null),
                    place("spectator", 1, "Sam", people.get("Sam"))));
        }

        Game open() throws Exception {
            phases.open(session, operator);
            publisher.clear();
            return this;
        }

        List<GameSetup.Place> places() throws Exception {
            return GameSetupTest.places(setups.get(session));
        }

        /** The places with one of them changed. */
        List<GameSetup.Place> with(String name, GameSetup.Place changed) throws Exception {
            List<GameSetup.Place> result = places();
            result.set(index(result, name), changed);
            return result;
        }

        /** The names of the devices an account sees, directly or through a group. */
        List<String> sees(String name) throws Exception {
            return GameSetupTest.this.sees(people.get(name), session);
        }
    }

    private List<String> sees(long account, long session) throws Exception {
        return strings("SELECT d.name FROM tc_devices d WHERE d.attributes LIKE ? AND (d.id IN (SELECT deviceid"
                + " FROM tc_user_device WHERE userid = ?) OR d.groupid IN (SELECT groupid FROM tc_user_group"
                + " WHERE userid = ?)) ORDER BY d.name, d.id", "%\"traccarToolGameSessionId\":" + session + "%",
                account, account);
    }

    /** Every row that a setup could write, table by table. */
    private Map<String, List<String>> stored() throws Exception {
        Map<String, List<String>> result = new TreeMap<>();
        for (String table : TABLES) {
            try (var connection = source.getConnection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT * FROM " + table)) {
                List<String> list = new ArrayList<>();
                while (rows.next()) {
                    StringBuilder row = new StringBuilder();
                    for (int column = 1; column <= rows.getMetaData().getColumnCount(); column++) {
                        row.append(rows.getString(column)).append('|');
                    }
                    list.add(row.toString());
                }
                list.sort(null);
                result.put(table, list);
            }
        }
        return result;
    }

    private JsonNode attributes(long device) throws Exception {
        return mapper.readTree(text("SELECT attributes FROM tc_devices WHERE id = ?", device));
    }

    private List<String> errors(long session, GameSetup.Update update) throws Exception {
        Map<String, List<String>> before = stored();
        var rejected = assertThrows(GameSetup.Rejected.class, () -> setups.update(session, update, false));
        var rehearsed = assertThrows(GameSetup.Rejected.class, () -> setups.update(session, update, true));
        assertEquals(rejected.errors(), rehearsed.errors());
        assertEquals(before, stored());
        rejected.errors().forEach(error -> assertFalse(error.message().isBlank()));
        return rejected.errors().stream()
                .map(error -> error.index() + " " + error.field() + " " + error.code()).toList();
    }

    private void refused(int status, long session, GameSetup.Update update) throws Exception {
        Map<String, List<String>> before = stored();
        publisher.clear();
        assertStatus(status, () -> setups.update(session, update, true));
        assertStatus(status, () -> setups.update(session, update, false));
        assertEquals(before, stored());
        assertTrue(publisher.invalidations.isEmpty() && publisher.access.isEmpty() && publisher.resources.isEmpty()
                && publisher.events.isEmpty() && publisher.accounts.isEmpty()
                && publisher.operatorTopics.isEmpty());
    }

    // A whole game ------------------------------------------------------------------------------------------

    @Test
    void aWholeGameIsSetUpInOneCall() throws Exception {
        Game game = new Game();
        assertEquals(1, game.view.revision());
        assertEquals("prepared", game.view.phase());
        assertEquals(GROUPS, game.view.groups());
        assertEquals(List.of("create", "create", "create", "create", "create", "create"),
                game.view.changes().stream().map(GameSetup.Change::action).toList());
        assertEquals(List.of(0, 1, 2, 3, 4, 5), game.view.changes().stream().map(GameSetup.Change::index).toList());
        assertEquals(List.of(), game.view.warnings());
        assertNull(member(game.view, "Sam").trackerId());
        assertNull(member(game.view, "Ben").personId());
        assertEquals(text("SELECT name FROM tc_users WHERE id = ?", game.people.get("Anna")),
                member(game.view, "Anna").personName());

        long anna = member(game.view, "Anna").trackerId();
        assertEquals("Anarchist:innen 1 (Anna)", text("SELECT name FROM tc_devices WHERE id = ?", anna));
        assertEquals("person", text("SELECT category FROM tc_devices WHERE id = ?", anna));
        JsonNode attributes = attributes(anna);
        assertEquals("player", attributes.path("traccarToolRole").asText());
        assertEquals(1, attributes.path("traccarToolRoleNumber").asInt());
        assertEquals(game.session, attributes.path("traccarToolGameSessionId").asLong());
        assertEquals(40 * 0.5399568034557235, attributes.path("speedLimit").asDouble(), 1e-9);
        assertFalse(attributes.has("traccarToolMirror"));

        // Three participants to three roles, and two hunters to three participants.
        assertEquals(15, number("SELECT COUNT(*) FROM tc_game_mirrors WHERE gamesessionid = ?", game.session));
        assertEquals(List.of("Anarchist:innen", "Anarchist:innen to Anarchist:innen", "Anarchist:innen to Antifas",
                "Anarchist:innen to Tschugger", "Antifas", "Antifas to Anarchist:innen", "Antifas to Antifas",
                "Antifas to Tschugger", "Tschugger", "Tschugger to Anarchist:innen 1",
                "Tschugger to Anarchist:innen 2", "Tschugger to Antifas 1"),
                strings("SELECT g.name FROM tc_groups g JOIN tc_game_session_groups r ON r.groupid = g.id"
                        + " WHERE r.gamesessionid = ?", game.session).stream().sorted().toList());
        // A copy that hunters see names nobody.
        for (String id : strings("SELECT deviceid FROM tc_game_mirrors WHERE gamesessionid = ?"
                + " AND destinationrole = 'hunter'", game.session)) {
            assertFalse(text("SELECT name FROM tc_devices WHERE id = ?", Long.parseLong(id)).contains("("));
            JsonNode copy = attributes(Long.parseLong(id));
            assertTrue(copy.path("traccarToolMirror").asBoolean());
            assertEquals("hunter", copy.path("traccarToolMirrorAudience").asText());
            assertEquals("Tschugger", copy.path("traccarToolMirrorAudienceLabel").asText());
        }
        assertEquals(new HashSet<>(strings("SELECT uniqueid FROM tc_devices")).size(),
                number("SELECT COUNT(*) FROM tc_devices"));
        // Nobody sees anything before the opening.
        assertEquals(List.of(), game.sees("Anna"));

        game.open();
        assertEquals(List.of("Anarchist:innen 1 (Anna)", "Anarchist:innen 2 (Ben)", "Antifas 1 (Carl)",
                "Tschugger 1", "Tschugger 2"), game.sees("Anna"));
        assertEquals(List.of("Anarchist:innen 1", "Anarchist:innen 2", "Antifas 1", "Tschugger 1 (Hugo)",
                "Tschugger 2 (Hera)"), game.sees("Hugo"));
        assertEquals(List.of("Anarchist:innen 1 (Anna)", "Anarchist:innen 2 (Ben)", "Antifas 1 (Carl)",
                "Tschugger 1 (Hugo)", "Tschugger 2 (Hera)"), game.sees("Sam"));
        assertMarkers();
    }

    @Test
    void theSameSetupAgainChangesNothingButTheRevision() throws Exception {
        Game game = new Game();
        Map<String, List<String>> before = stored();
        GameSetup.View again = put(game.session, game.places());
        assertEquals(2, again.revision());
        assertEquals(List.of(), again.changes());
        assertEquals(game.view.members(), again.members());
        Map<String, List<String>> after = stored();
        before.remove("tc_game_sessions");
        after.remove("tc_game_sessions");
        assertEquals(before, after);
        assertEquals(List.of(), setups.get(game.session).changes());
    }

    @Test
    void withoutSupportersTheirGroupNameCanStayEmpty() throws Exception {
        long session = prepared("{}");
        Map<String, String> groups = new HashMap<>(GROUPS);
        groups.put("supporter", null);
        GameSetup.View view = setups.update(session, new GameSetup.Update(0L, groups, List.of(),
                List.of(place("player", 1, "Anna", null))), false);
        assertNull(view.groups().get("supporter"));
        assertEquals(List.of("noHunter"), view.warnings().stream().map(GameSetup.Warning::code).toList());
        assertEquals(2, number("SELECT COUNT(*) FROM tc_game_mirrors WHERE gamesessionid = ?", session));
        assertEquals(List.of("null groups.supporter missingName"), errors(session, new GameSetup.Update(1L, groups,
                List.of(), List.of(place("player", 2, "Ben", null), place("supporter", 1, "Carl", null)))));
        // The first supporter brings the missing copies of those who are there already.
        put(session, List.of(places(view).getFirst(), place("supporter", 1, "Carl", null)));
        assertEquals(6, number("SELECT COUNT(*) FROM tc_game_mirrors WHERE gamesessionid = ?", session));
    }

    /** As the Tool once made them, member by member: with gaps, and with a tracker that somebody bound by hand. */
    @Test
    void anOlderSessionIsTakenOverAndCompleted() throws Exception {
        Cast cast = cast();
        long own = device();
        setup.tracker(cast.session, cast.members.get("Cleo"), own);
        setup.retiring(GameResource.Kind.MIRROR, cast.session, cast.rows.get("Carl>hunter"));
        execute("DELETE FROM tc_game_session_groups WHERE id = ?", cast.rows.get("playerToHunter"));
        execute("UPDATE tc_game_sessions SET setuprevision = 0 WHERE id = ?", cast.session);
        execute("DELETE FROM tc_devices WHERE id = ?", cast.devices.get("Anna>hunter"));
        execute("DELETE FROM tc_devices WHERE id = ?", cast.devices.get("Ben"));
        execute("UPDATE tc_devices SET attributes = '{\"own\":1}' WHERE id = ?", cast.devices.get("Anna"));
        long mirrors = number("SELECT COUNT(*) FROM tc_game_mirrors WHERE gamesessionid = ?", cast.session);
        GameSetup.View before = setups.get(cast.session);
        assertEquals(own, member(before, "Cleo").trackerId());
        GameSetup.View view = put(cast.session, places(before));
        assertEquals(List.of(), view.changes());
        assertEquals(cast.devices.get("Anna"), member(view, "Anna").trackerId());
        assertEquals(1, attributes(cast.devices.get("Anna")).path("own").asInt());
        assertEquals("player", attributes(cast.devices.get("Anna")).path("traccarToolRole").asText());
        assertTrue(member(view, "Ben").trackerId() > 0);
        assertNotEquals(cast.devices.get("Ben"), member(view, "Ben").trackerId());
        assertEquals(mirrors, number("SELECT COUNT(*) FROM tc_game_mirrors WHERE gamesessionid = ?", cast.session));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_mirrors WHERE gamesessionid = ? AND deviceid IS NULL",
                cast.session));
        assertEquals("Tschugger", text("SELECT name FROM tc_groups WHERE id = ?", cast.groups.get("hunter")));
        // No other session has the tracker bound by hand: it becomes one of this session.
        assertEquals(own, member(view, "Cleo").trackerId());
        assertEquals("supporter", attributes(own).path("traccarToolRole").asText());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_mirrors WHERE gamesessionid = ? AND state <> 'active'",
                cast.session));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_session_groups WHERE gamesessionid = ?"
                + " AND purpose = 'playerToHunter' AND groupid IS NOT NULL", cast.session));
    }

    // Changes -----------------------------------------------------------------------------------------------

    @Test
    void everyKindOfChangeInAnOpenSession() throws Exception {
        Game game = new Game().open();
        long nora = person();
        List<GameSetup.Place> places = game.places();
        GameSetup.Member anna = member(game.view, "Anna");
        GameSetup.Member hugo = member(game.view, "Hugo");
        GameSetup.Member carl = member(game.view, "Carl");
        places.set(index(places, "Anna"), new GameSetup.Place(anna.id(), "player", 1, "Anna B", anna.personId()));
        places.set(index(places, "Hugo"), new GameSetup.Place(hugo.id(), "player", 3, "Hugo", hugo.personId()));
        places.set(index(places, "Hera"), new GameSetup.Place(member(game.view, "Hera").id(), "hunter", 2, "Hera",
                nora));
        places.remove(index(places, "Carl"));
        places.add(place("supporter", 2, "Cleo", null));
        GameSetup.View view = put(game.session, places);

        assertEquals(List.of("retire null Carl", "retire 2 Hugo", "rename 0 Anna B", "create 2 Hugo",
                "person 3 Hera", "create 5 Cleo"), view.changes().stream().map(change -> change.action() + " "
                        + change.index() + " " + change.displayName()).toList());
        assertEquals("Anarchist:innen 1 (Anna B)", text("SELECT name FROM tc_devices WHERE id = ?",
                anna.trackerId()));
        // Another role is another member with another tracker, played by the same person.
        assertNotEquals(hugo.id(), member(view, "Hugo").id());
        assertNotEquals(hugo.trackerId(), member(view, "Hugo").trackerId());
        assertEquals(hugo.personId(), member(view, "Hugo").personId());
        // The retired ones keep their trackers, which nobody sees any more.
        assertEquals(carl.trackerId(), number("SELECT trackerid FROM tc_game_session_members WHERE id = ?",
                carl.id()));
        assertEquals(List.of(), game.sees("Carl"));
        assertEquals(List.of("Anarchist:innen 1 (Anna B)", "Anarchist:innen 2 (Ben)", "Anarchist:innen 3 (Hugo)",
                "Antifas 2 (Cleo)", "Tschugger 2"), game.sees("Hugo"));
        assertEquals(List.of("Anarchist:innen 1", "Anarchist:innen 2", "Anarchist:innen 3", "Antifas 2",
                "Tschugger 2 (Hera)"), sees(nora, game.session));
        assertMarkers();
        places = places(view);
        places.add(place("supporter", 1, "Cora", null));
        assertEquals(List.of("6 number numberUsed"), errors(game.session, update(view.revision(), places)));
        // One message for the links, and everybody whose membership changed is told.
        assertEquals(1, publisher.access.size());
        assertTrue(publisher.accounts.contains(Set.of(game.people.get("Hugo"), game.people.get("Carl"), nora)));
        assertEquals(1, publisher.topic(GamePublisher.STATUS).stream()
                .filter(item -> item.gameSessionId() == game.session).count());
        assertEquals(List.of(GameSessionService.SESSIONS_INVALIDATION), publisher.operatorTopics);
    }

    /** The place of a member with another person and, unless it keeps its number, another number. */
    private static GameSetup.Place played(GameSetup.Member member, int number, Long person) {
        return new GameSetup.Place(member.id(), member.role(), number, member.displayName(), person);
    }

    @Test
    void beforeTheFirstOpeningTwoMembersCanSwapTheirPeople() throws Exception {
        Game game = new Game();
        GameSetup.Member anna = member(game.view, "Anna");
        GameSetup.Member hugo = member(game.view, "Hugo");
        List<GameSetup.Place> places = game.with("Anna", played(anna, 1, hugo.personId()));
        places.set(index(places, "Hugo"), played(hugo, 1, anna.personId()));
        GameSetup.View view = put(game.session, places);
        assertEquals(List.of("person", "person"), view.changes().stream().map(GameSetup.Change::action).toList());
        assertEquals(hugo.personId(), member(view, "Anna").personId());
        assertEquals(anna.trackerId(), member(view, "Anna").trackerId());
        // Also back again, and once more: nobody has played yet.
        put(game.session, places(game.view));
        put(game.session, places);
        game.open();
        assertTrue(game.sees("Anna").contains("Tschugger 1 (Hugo)"));
        assertFalse(game.sees("Hugo").contains("Tschugger 1 (Hugo)"));
        assertMarkers();
    }

    @Test
    void whoHasPlayedSwapsOnlyWithNewNumbers() throws Exception {
        Game game = new Game().open();
        GameSetup.Member anna = member(game.view, "Anna");
        GameSetup.Member hugo = member(game.view, "Hugo");
        execute("UPDATE tc_users SET name = 'Anna A' WHERE id = ?", anna.personId());
        track(anna.trackerId(), 2);
        List<GameSetup.Place> places = game.with("Anna", played(anna, 1, hugo.personId()));
        places.set(index(places, "Hugo"), played(hugo, 1, anna.personId()));
        GameSetup.Update swap = update(1, places);
        assertEquals(List.of("0 number personPlayed", "3 number personPlayed"), errors(game.session, swap));
        var error = assertThrows(GameSetup.Rejected.class, () -> setups.update(game.session, swap, true)).errors()
                .getFirst();
        assertEquals("The player 1 was played before by Anna A (row 4); give this place a new number.",
                error.message());
        assertEquals(List.of("Anna A"), error.people());

        // One new number is not enough: the other person would still see the copies of themselves.
        places.set(index(places, "Anna"), played(anna, 3, hugo.personId()));
        assertEquals(List.of("3 number personPlayed"), errors(game.session, update(1, places)));
        places.set(index(places, "Hugo"), played(hugo, 3, anna.personId()));
        GameSetup.View view = put(game.session, places);
        assertEquals(List.of("retire 0", "retire 3", "create 0", "create 3"), view.changes().stream()
                .map(change -> change.action() + " " + change.index()).toList());
        // Neither sees a device of the places before, whose tracks stay.
        assertEquals(List.of("Anarchist:innen 2", "Anarchist:innen 3", "Antifas 1", "Tschugger 2 (Hera)",
                "Tschugger 3 (Hugo)"), game.sees("Anna"));
        assertEquals(List.of("Anarchist:innen 2 (Ben)", "Anarchist:innen 3 (Anna)", "Antifas 1 (Carl)",
                "Tschugger 2", "Tschugger 3"), game.sees("Hugo"));
        assertEquals(2, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", anna.trackerId()));
        assertMarkers();
    }

    @Test
    void whoHasPlayedAPlaceGetsNoOtherOneWhileItGoesOn() throws Exception {
        Game game = new Game().open();
        GameSetup.Member anna = member(game.view, "Anna");
        GameSetup.Member ben = member(game.view, "Ben");
        long nora = person();
        execute("UPDATE tc_users SET name = 'Nora' WHERE id = ?", nora);
        // At once: her place goes to somebody new or to nobody, and she gets a new place or a placeholder.
        for (Long next : Arrays.asList(nora, null)) {
            List<GameSetup.Place> places = game.with("Anna", played(anna, 1, next));
            places.add(place("hunter", 3, "Anna H", anna.personId()));
            assertEquals(List.of("0 number personPlayed"), errors(game.session, update(1, places)));
            places = game.with("Anna", played(anna, 1, next));
            places.set(index(places, "Ben"), played(ben, 2, anna.personId()));
            assertEquals(List.of("0 number personPlayed"), errors(game.session, update(1, places)));
        }

        // Later: somebody new takes over, which is allowed, and then she comes back.
        put(game.session, game.with("Anna", played(anna, 1, nora)));
        List<GameSetup.Place> back = game.places();
        back.add(place("hunter", 3, "Anna H", anna.personId()));
        assertEquals(List.of("0 number personPlayed"), errors(game.session, update(2, back)));
        phases.close(game.session, operator);
        phases.open(game.session, operator);
        assertEquals(List.of("0 number personPlayed"), errors(game.session, update(2, back)));

        // Everybody who has played it counts, and all are named in one error.
        back.set(0, played(anna, 1, null));
        back.set(index(back, "Ben"), played(ben, 2, nora));
        assertEquals(List.of("0 number personPlayed"), errors(game.session, update(2, back)));
        assertEquals(Set.of("Nora", text("SELECT name FROM tc_users WHERE id = ?", anna.personId())), Set.copyOf(
                assertThrows(GameSetup.Rejected.class, () -> setups.update(game.session, update(2, back), true))
                        .errors().getFirst().people()));

        // Her own place she gets back, while who played it meanwhile leaves.
        put(game.session, game.with("Anna", played(anna, 1, anna.personId())));
        assertEquals(anna.trackerId(), member(setups.get(game.session), "Anna").trackerId());
        List<GameSetup.Place> places = game.places();
        places.set(index(places, "Ben"), played(ben, 2, nora));
        assertEquals(List.of("0 number personPlayed"), errors(game.session, update(3, places)));

        // A new number, or no place at all any more, retires the old one.
        places.set(0, played(anna, 5, anna.personId()));
        put(game.session, places);
        places = game.places();
        places.removeIf(place -> place.number() == 5);
        places.add(place("hunter", 3, "Anna H", anna.personId()));
        put(game.session, places);
        assertMarkers();
    }

    @Test
    void aPlayerBecomesASpectatorWhileSomebodyElseGoesOn() throws Exception {
        Game game = new Game().open();
        GameSetup.Member anna = member(game.view, "Anna");
        track(anna.trackerId(), 2);
        List<GameSetup.Place> places = game.with("Anna", played(anna, 1, person()));
        places.add(place("spectator", 2, "Anna S", anna.personId()));
        GameSetup.View view = put(game.session, places);
        assertEquals(List.of("person 0", "create 6"), view.changes().stream()
                .map(change -> change.action() + " " + change.index()).toList());
        assertEquals(anna.trackerId(), member(view, "Anna").trackerId());
        assertEquals(2, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", anna.trackerId()));
        assertEquals(1, copies(anna.id(), game.people.get("Hugo")));
        assertEquals(0, copies(anna.id(), anna.personId()));
        assertEquals(List.of("Anarchist:innen 1 (Anna)", "Anarchist:innen 2 (Ben)", "Antifas 1 (Carl)",
                "Tschugger 1 (Hugo)", "Tschugger 2 (Hera)"), game.sees("Anna"));

        // Her time as a player still counts when she hunts, or plays, afterwards.
        GameSetup.Member watching = member(view, "Anna S");
        for (String role : GameMember.TRACKED) {
            assertEquals(List.of("0 number personPlayed"), errors(game.session, update(2, game.with("Anna S",
                    new GameSetup.Place(watching.id(), role, 5, "Anna S", anna.personId())))));
        }
        places = game.with("Anna S", new GameSetup.Place(watching.id(), "hunter", 5, "Anna S", anna.personId()));
        places.set(0, played(anna, 3, places.getFirst().personId()));
        put(game.session, places);
        assertEquals(0, copies(anna.id(), anna.personId()));
        assertMarkers();
    }

    @Test
    void aSpectatorPlaysWhileSomebodyElseWatches() throws Exception {
        for (String role : GameMember.TRACKED) {
            Game game = new Game().open();
            GameSetup.Member sam = member(game.view, "Sam");
            List<GameSetup.Place> places = game.with("Sam", played(sam, 1, person()));
            places.add(place(role, 5, "Sam P", sam.personId()));
            GameSetup.View view = put(game.session, places);
            assertEquals(sam.id(), member(view, "Sam").id());
            assertEquals(0, copies(sam.id(), sam.personId()));
            assertEquals(0, copies(member(view, "Sam P").id(), sam.personId()));
            assertMarkers();
        }
    }

    @Test
    void huntersTakeEachOthersPlaces() throws Exception {
        Game game = new Game().open();
        GameSetup.Member hugo = member(game.view, "Hugo");
        GameSetup.Member hera = member(game.view, "Hera");
        long other = person();
        put(game.session, game.with("Hera", played(hera, 2, other)));
        List<GameSetup.Place> places = game.with("Hugo", played(hugo, 1, other));
        places.set(index(places, "Hera"), played(hera, 2, hugo.personId()));
        GameSetup.View view = put(game.session, places);
        assertEquals(List.of("person", "person"), view.changes().stream().map(GameSetup.Change::action).toList());
        for (long person : List.of(hugo.personId(), other)) {
            assertEquals(0, copies(hugo.id(), person) + copies(hera.id(), person));
        }
        assertEquals(1, copies(hugo.id(), game.people.get("Anna")));

        // Players and supporters see copies of hunters.
        for (String role : List.of("player", "supporter")) {
            places = game.with("Hera", played(hera, 2, null));
            places.add(place(role, 5, "Hugo P", hugo.personId()));
            assertEquals(List.of("3 number personPlayed", "4 number personPlayed"),
                    errors(game.session, update(3, places)));
        }
        assertMarkers();
    }

    @Test
    void playersAndSupportersNeedANewNumberForEveryOtherPlaceButASpectators() throws Exception {
        Game game = new Game().open();
        long next = person();
        for (String name : List.of("Anna", "Carl")) {
            GameSetup.Member member = member(game.view, name);
            for (String role : GameMember.TRACKED) {
                List<GameSetup.Place> places = game.with(name, played(member, 1, next));
                places.add(place(role, 5, "New", member.personId()));
                assertEquals(List.of(index(places, name) + " number personPlayed"),
                        errors(game.session, update(1, places)));
            }
        }
    }

    @Test
    void aCaughtPlayerBecomesASupporterWhileTheGameRuns() throws Exception {
        Game game = new Game().open();
        GameSetup.Member anna = member(game.view, "Anna");
        long person = anna.personId();
        long hugo = game.people.get("Hugo");
        track(anna.trackerId(), 2);
        startGame(game.session);
        GameStateFixture state = new GameStateFixture(transactions, mapper, publisher);
        state.apply(game.session, List.of(new GameOperation.Catch(anna.id(), "Hugo")));
        assertEquals(1, copies(anna.id(), hugo));
        clock.advance(java.time.Duration.ofMinutes(10));

        // Only the group is another one; the number is free among the supporters.
        GameSetup.View view = put(game.session, game.with("Anna",
                new GameSetup.Place(anna.id(), "supporter", 2, "Anna", person)));
        assertEquals(List.of("retire 0", "create 0"), view.changes().stream()
                .map(change -> change.action() + " " + change.index()).toList());
        GameSetup.Member supporter = member(view, "Anna");
        assertNotEquals(anna.trackerId(), supporter.trackerId());

        // The old place keeps its track and its catch, and nobody in the game sees it.
        assertEquals("retired", text("SELECT state FROM tc_game_session_members WHERE id = ?", anna.id()));
        assertEquals(anna.trackerId(), number("SELECT trackerid FROM tc_game_session_members WHERE id = ?",
                anna.id()));
        assertEquals(2, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", anna.trackerId()));
        assertEquals(List.of(anna.id()), state.catches(game.session).stream().map(GameState.Catch::memberId)
                .toList());
        assertNull(state.catches(game.session).getFirst().releasedAt());
        for (long account : game.people.values()) {
            assertEquals(0, copies(anna.id(), account));
        }
        assertEquals(List.of("Anarchist:innen 2 (Ben)", "Antifas 1 (Carl)", "Antifas 2 (Anna)", "Tschugger 1",
                "Tschugger 2"), game.sees("Anna"));

        // The supporter is in the game, and hunters get copies of them instead.
        assertEquals(1, copies(supporter.id(), hugo));
        assertEquals(0, copies(supporter.id(), person));
        var hunter = (GameStatus.HunterView) statuses.status(hugo).status();
        assertFalse(hunter.participants().stream().anyMatch(item -> item.memberId() == anna.id()));
        assertFalse(hunter.participants().stream().filter(item -> item.memberId() == supporter.id()).findFirst()
                .orElseThrow().caught());
        assertEquals("supporter", statuses.status(person).role());
        stopGame(game.session);
        assertMarkers();
    }

    /** The names of the people who see a field, and the members whose trackers are linked to it. */
    private void assertField(Game game, long field, List<String> viewers, List<String> inside) throws Exception {
        assertEquals(viewers, game.people.entrySet().stream().filter(entry -> {
            try {
                return number("SELECT COUNT(*) FROM tc_user_geofence WHERE geofenceid = ? AND userid = ?", field,
                        entry.getValue()) == 1;
            } catch (SQLException error) {
                throw new IllegalStateException(error);
            }
        }).map(Map.Entry::getKey).sorted().toList());
        assertEquals(inside, strings("SELECT m.displayname FROM tc_device_geofence l JOIN tc_game_session_members m"
                + " ON m.trackerid = l.deviceid WHERE l.geofenceid = ? ORDER BY m.displayname", field));
    }

    /** A field that players and supporters are to stay in, active when the game opens. */
    private long activeField(Game game) throws Exception {
        long field = polygon("Field " + UUID.randomUUID(), 47);
        new GamePlayingFieldService(transactions, publisher).update(game.session, field,
                new GamePlayingFieldService.Input(0L, List.of("player", "supporter"), List.of(), null,
                        clock.instant().plusSeconds(60).toString(), null, null, null), "Operator");
        clock.advance(java.time.Duration.ofMinutes(5));
        game.open();
        assertField(game, field, List.of("Anna", "Carl", "Sam"), List.of("Anna", "Ben", "Carl"));
        return field;
    }

    @Test
    void peopleWhoSwapHaveThePlayingFieldsOfTheirMembers() throws Exception {
        Game game = new Game();
        long field = activeField(game);
        GameSetup.Member anna = member(game.view, "Anna");
        GameSetup.Member carl = member(game.view, "Carl");
        List<GameSetup.Place> places = game.with("Anna", played(anna, 3, carl.personId()));
        places.set(index(places, "Carl"), played(carl, 2, anna.personId()));
        GameSetup.View view = put(game.session, places);
        assertField(game, field, List.of("Anna", "Carl", "Sam"), List.of("Anna", "Ben", "Carl"));

        // Whoever becomes a hunter loses the field.
        places = game.with("Anna", played(member(view, "Anna"), 4, game.people.get("Hugo")));
        places.set(index(places, "Hugo"), played(member(view, "Hugo"), 3, carl.personId()));
        put(game.session, places);
        assertField(game, field, List.of("Anna", "Hugo", "Sam"), List.of("Anna", "Ben", "Carl"));
        assertMarkers();
    }

    @Test
    void aPersonWhoMovesToAnOlderPlaceholderKeepsThePlayingField() throws Exception {
        Game game = new Game();
        long field = activeField(game);
        GameSetup.Member ben = member(game.view, "Ben");
        GameSetup.Member carl = member(game.view, "Carl");
        assertTrue(ben.id() < carl.id());
        List<GameSetup.Place> places = game.with("Ben", played(ben, 2, carl.personId()));
        places.remove(index(places, "Carl"));
        put(game.session, places);
        assertField(game, field, List.of("Anna", "Carl", "Sam"), List.of("Anna", "Ben"));
        assertMarkers();
    }

    @Test
    void aTrackerThatAnotherSessionUsesStaysAsItIs() throws Exception {
        Game other = new Game().open();
        Game game = new Game();
        long shared = member(other.view, "Anna").trackerId();
        long anna = member(game.view, "Anna").id();
        setup.tracker(game.session, anna, shared);
        String row = "SELECT CONCAT(name, '|', groupid, '|', attributes) FROM tc_devices WHERE id = ?";
        String before = text(row, shared);
        List<String> seen = other.sees("Anna");

        save(game.session, "{\"monitoring_settings\": {\"player_speed_limit_kmh\": 100}}");
        assertEquals(before, text(row, shared));

        GameSetup.Update update = update(setups.get(game.session).revision(), game.places());
        assertNull(member(setups.update(game.session, update, true), "Anna").trackerId());
        long tracker = member(put(game.session, game.places()), "Anna").trackerId();
        assertNotEquals(shared, tracker);
        assertEquals(before, text(row, shared));
        assertEquals(seen, other.sees("Anna"));
        assertEquals(shared, member(setups.get(other.session), "Anna").trackerId());
        assertEquals("Anarchist:innen 1 (Anna)", text("SELECT name FROM tc_devices WHERE id = ?", tracker));
        assertEquals(53.99568034557235, attributes(tracker).path("speedLimit").asDouble(), 1e-9);
        assertEquals(tracker, member(put(game.session, game.places()), "Anna").trackerId());
    }

    @Test
    void aReplacedTrackerIsTakenFromItsPersonInAnOpenSession() throws Exception {
        Game other = new Game();
        Game game = new Game().open();
        long shared = member(game.view, "Anna").trackerId();
        setup.tracker(other.session, member(other.view, "Anna").id(), shared);
        String links = "SELECT COUNT(*) FROM tc_user_device WHERE deviceid = ? AND userid = ?";
        assertEquals(1, number(links, shared, game.people.get("Anna")));
        long tracker = member(put(game.session, game.places()), "Anna").trackerId();
        assertNotEquals(shared, tracker);
        assertEquals(0, number(links, shared, game.people.get("Anna")));
        assertEquals(1, number(links, tracker, game.people.get("Anna")));
    }

    @Test
    void newGroupNamesReachGroupsTrackersAndCopies() throws Exception {
        Game game = new Game();
        Map<String, String> groups = new HashMap<>(GROUPS);
        groups.put("hunter", "tschugger");
        GameSetup.View view = setups.update(game.session, new GameSetup.Update(1L, groups, List.of(), game.places()),
                false);
        assertEquals("tschugger", view.groups().get("hunter"), "A name that differs in its case only is another one");
        assertEquals("tschugger 1 (Hugo)", text("SELECT name FROM tc_devices WHERE id = ?",
                member(view, "Hugo").trackerId()));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_devices d JOIN tc_game_mirrors m ON m.deviceid = d.id"
                + " WHERE m.gamesessionid = ? AND d.attributes LIKE '%LabelTschugger%'", game.session));
        assertEquals(4, strings("SELECT g.name FROM tc_groups g JOIN tc_game_session_groups r ON r.groupid = g.id"
                + " WHERE r.gamesessionid = ? AND r.purpose LIKE 'hunter%'", game.session).stream()
                .filter(name -> name.startsWith("tschugger")).count());
    }

    @Test
    void aSwitchShowsTheRealTrackers() throws Exception {
        Game game = new Game().open();
        var access = new GameSetup.Access("player", "hunter");
        GameSetup.View view = put(game.session, game.places(), access);
        assertEquals(List.of(access), view.realDeviceAccess());
        assertEquals(List.of(), view.changes());
        assertTrue(game.sees("Anna").contains("Tschugger 1 (Hugo)"));
        put(game.session, game.places());
        assertFalse(game.sees("Anna").contains("Tschugger 1 (Hugo)"));
    }

    @Test
    void aLongNameIsCutInTheNameOfTheTrackerOnly() throws Exception {
        long session = prepared("{}");
        String name = "\uD83D\uDE00".repeat(64);
        GameSetup.View view = put(session, List.of(place("player", 1, name, null)));
        assertEquals(name, view.members().getFirst().displayName());
        String device = text("SELECT name FROM tc_devices WHERE id = ?", view.members().getFirst().trackerId());
        assertTrue(device.length() <= 128 && device.startsWith("Anarchist:innen 1 (\uD83D\uDE00")
                && device.endsWith("\uD83D\uDE00)"), device);
    }

    @Test
    void aStartedGameRecordsWhatChanged() throws Exception {
        Game game = new Game().open();
        execute("INSERT INTO tc_game_session_logs (gamesessionid, source, category, occurredat, message, data)"
                + " VALUES (?, 'server', 'game', ?, 'started', '{\"type\":\"gameStarted\"}')", game.session,
                clock.instant());
        List<GameSetup.Place> places = game.with("Anna", new GameSetup.Place(member(game.view, "Anna").id(),
                "player", 1, "Anna B", game.people.get("Anna")));
        places.remove(index(places, "Carl"));
        places.add(place("hunter", 3, "Nora", null));
        put(game.session, places);
        assertEquals(List.of("Carl (Antifas 1) was retired and no longer takes part.", "Anna is now called Anna B.",
                "Nora was added as Tschugger 3."), publisher.events.stream().map(GameEvent::message).toList());
    }

    // Refusals ----------------------------------------------------------------------------------------------

    @Test
    void everyBrokenRuleIsNamedAtOnce() throws Exception {
        Game game = new Game();
        long blocked = person();
        execute("UPDATE tc_users SET disabled = TRUE WHERE id = ?", blocked);
        long administrator = person();
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", administrator);
        long nobody = user();
        long anna = member(game.view, "Anna").id();
        assertEquals(List.of("null members noPlayer", "0 displayName missingName", "1 displayName invalidName",
                "3 displayName duplicateName", "4 number invalidNumber", "5 number numberUsed",
                "7 number duplicateNumber", "8 role invalidRole", "9 id unknownMember", "10 personId personBlocked",
                "11 personId personAdministrator", "12 personId unknownPerson", "14 personId duplicatePerson"),
                errors(game.session, update(1, List.of(
                        place("hunter", 10, " ", null), place("hunter", 11, "x".repeat(129), null),
                        place("hunter", 12, "Nora", null), place("hunter", 13, "nORA ", null),
                        place("hunter", 0, "A", null), place("hunter", 1, "B", null),
                        place("hunter", 14, "C", null), place("hunter", 14, "D", null),
                        place("runner", 1, "E", null),
                        new GameSetup.Place(-5L, "hunter", 15, "F", null),
                        place("hunter", 16, "G", blocked), place("hunter", 17, "H", administrator),
                        place("hunter", 18, "I", nobody), place("hunter", 19, "J", game.people.get("Anna")),
                        place("hunter", 20, "K", game.people.get("Anna"))))));
        assertEquals(List.of("1 id duplicateMember"), errors(game.session, update(1, List.of(
                new GameSetup.Place(anna, "player", 1, "Anna", null),
                new GameSetup.Place(anna, "player", 9, "Bea", null)))));
        assertEquals(List.of("null groups.hunter duplicateName", "null realDeviceAccess invalidAccess"),
                errors(game.session, new GameSetup.Update(1L, Map.of("player", "Same", "supporter", "Antifas",
                        "hunter", "same"), List.of(new GameSetup.Access("hunter", "hunter")), game.places())));
        assertEquals(List.of("null groups.player missingName", "null groups.hunter invalidName"),
                errors(game.session, new GameSetup.Update(1L, Map.of("supporter", "Antifas", "hunter",
                        "x".repeat(51)), List.of(), game.places())));
        assertEquals(List.of("null members tooManyMembers", "null members noPlayer").getFirst(),
                errors(game.session, update(1, java.util.Collections.nCopies(201,
                        place("player", 30, "Z", null)))).getFirst());
    }

    @Test
    void aPersonWhoIsAlreadyInTheSessionStaysWhenBlocked() throws Exception {
        Game game = new Game();
        execute("UPDATE tc_users SET disabled = TRUE WHERE id = ?", game.people.get("Anna"));
        GameSetup.View view = put(game.session, game.places());
        assertEquals(List.of("personBlocked"), view.warnings().stream().map(GameSetup.Warning::code).toList());
        // Also in another place.
        view = put(game.session, game.with("Anna", new GameSetup.Place(member(view, "Anna").id(), "hunter", 7, "Anna",
                game.people.get("Anna"))));
        assertEquals(game.people.get("Anna"), member(view, "Anna").personId());
    }

    @Test
    void conflictsLeaveNothingBehind() throws Exception {
        Game game = new Game();
        refused(409, game.session, update(0, game.places()));
        refused(400, game.session, new GameSetup.Update(1L, GROUPS, List.of(), null));
        assertStatus(404, () -> setups.update(987654321, update(0, List.of()), false));
        assertStatus(404, () -> setups.get(987654321));

        // A member that somebody else changed since the read.
        setup.rename(game.session, member(game.view, "Anna").id(), "Annika");
        refused(409, game.session, update(1, places(game.view)));

        // A person who plays elsewhere, which only matters while both sessions are open.
        Game other = new Game().open();
        List<GameSetup.Place> places = game.places();
        places.add(place("player", 5, "Guest", other.people.get("Hugo")));
        put(game.session, places);
        put(game.session, game.places().stream().filter(place -> !place.displayName().equals("Guest")).toList());
        game.open();
        places = game.places();
        places.add(place("player", 6, "Guest", other.people.get("Hugo")));
        refused(409, game.session, update(setups.get(game.session).revision(), places));

        phases.close(game.session, operator);
        refused(409, game.session, update(setups.get(game.session).revision(), game.places()));
    }

    @Test
    void breakAndFakeJokersKeepTheRealTrackersFromHunters() throws Exception {
        Game game = new Game().open();
        jokers.change(game.session, new GameJokerService.Change(member(game.view, "Anna").id(),
                GameJokerRepository.FAKE_PING, 1, null, "test"), "test");
        refused(409, game.session, update(setups.get(game.session).revision(), game.places(),
                new GameSetup.Access("hunter", "player")));
        put(game.session, game.places(), new GameSetup.Access("player", "hunter"));
    }

    @Test
    void aFailureInTheMiddleLeavesNothingBehind() throws Exception {
        Game game = new Game().open();
        List<GameSetup.Place> places = game.places();
        places.add(place("player", 3, "Nora", person()));
        places.remove(index(places, "Carl"));
        Map<String, List<String>> before = stored();
        publisher.clear();
        // The last hook of the last changed member fails, when every row is written.
        List<Long> seen = new ArrayList<>();
        var failing = new GameSetupService(transactions, new GameMemberService(transactions,
                Set.of((transaction, old, now) -> {
                    seen.add(old.id());
                    if (seen.size() == 2) {
                        throw new SQLException("broken");
                    }
                }), publisher), publisher);
        assertThrows(SQLException.class, () -> failing.update(game.session,
                update(setups.get(game.session).revision(), places), false));
        assertEquals(2, seen.size());
        assertEquals(before, stored());
        assertTrue(publisher.resources.isEmpty() && publisher.access.isEmpty() && publisher.accounts.isEmpty());
    }

    @Test
    void anUnfencedUpdateIsRefusedWhenTheSessionWasOpenedMeanwhile() throws Exception {
        Game game = new Game();
        GameUnfencedWrites.begin(game.session);
        try {
            put(game.session, game.places());
            phases.open(game.session, operator);
            assertStatus(423, () -> put(game.session, game.places()));
        } finally {
            GameUnfencedWrites.end();
        }
    }

    // Dry runs and simultaneous calls -----------------------------------------------------------------------

    @Test
    void aDryRunAnswersWhatTheUpdateDoesAndWritesNothing() throws Exception {
        Game game = new Game().open();
        List<GameSetup.Place> places = game.with("Anna", new GameSetup.Place(member(game.view, "Anna").id(),
                "player", 7, "Anna", game.people.get("Anna")));
        places.set(index(places, "Ben"), new GameSetup.Place(member(game.view, "Ben").id(), "player", 2, "Benno",
                person()));
        places.remove(index(places, "Hera"));
        places.add(place("hunter", 3, "Nora", null));
        GameSetup.Update update = update(1, places, new GameSetup.Access("supporter", "player"));
        Map<String, List<String>> before = stored();
        GameSetup.View dry = setups.update(game.session, update, true);
        assertEquals(before, stored());
        assertTrue(publisher.invalidations.isEmpty() && publisher.access.isEmpty() && publisher.resources.isEmpty()
                && publisher.accounts.isEmpty() && publisher.events.isEmpty()
                && publisher.operatorTopics.isEmpty());
        assertNull(member(dry, "Nora").id());
        assertNull(member(dry, "Nora").trackerId());

        GameSetup.View real = setups.update(game.session, update, false);
        Set<Long> known = new HashSet<>();
        game.view.members().forEach(member -> known.addAll(Arrays.asList(member.id(), member.trackerId())));
        assertEquals(dry, new GameSetup.View(real.revision(), real.phase(), real.groups(), real.realDeviceAccess(),
                real.members().stream().map(member -> new GameSetup.Member(
                        known.contains(member.id()) ? member.id() : null, member.role(), member.number(),
                        member.displayName(), member.personId(), member.personName(),
                        known.contains(member.trackerId()) ? member.trackerId() : null)).toList(),
                real.changes().stream().map(change -> new GameSetup.Change(change.action(), change.index(),
                        known.contains(change.memberId()) ? change.memberId() : null, change.role(), change.number(),
                        change.displayName())).toList(), real.warnings()));
    }

    @Test
    void ofTwoUpdatesAtTheSameTimeOneWins() throws Exception {
        Game game = new Game().open();
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 5; round++) {
                long revision = setups.get(game.session).revision();
                List<Callable<Integer>> calls = new ArrayList<>();
                for (int caller = 0; caller < 2; caller++) {
                    List<GameSetup.Place> places = game.places();
                    places.add(place("player", 10 + round * 2 + caller, "New " + round + " " + caller, person()));
                    calls.add(() -> {
                        try {
                            setups.update(game.session, update(revision, places), false);
                            return 200;
                        } catch (jakarta.ws.rs.WebApplicationException error) {
                            return error.getResponse().getStatus();
                        }
                    });
                }
                List<Integer> answers = new ArrayList<>();
                for (Future<Integer> answer : threads.invokeAll(calls)) {
                    answers.add(answer.get());
                }
                assertEquals(List.of(200, 409), answers.stream().sorted().toList());
                assertEquals(revision + 1, setups.get(game.session).revision());
            }
        }
        assertMarkers();
    }

    @Test
    void twoSessionsTakeTheSamePeopleWithoutBlockingEachOther() throws Exception {
        Game one = new Game().open();
        Game two = new Game().open();
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 5; round++) {
                long first = person();
                long second = person();
                List<Callable<Integer>> calls = new ArrayList<>();
                for (Game game : List.of(one, two)) {
                    List<GameSetup.Place> places = game.places();
                    long revision = setups.get(game.session).revision();
                    boolean order = game == one;
                    places.add(place("player", 10 + 2 * round, "Nora " + UUID.randomUUID(), order ? first : second));
                    places.add(place("player", 11 + 2 * round, "Nils " + UUID.randomUUID(), order ? second : first));
                    calls.add(() -> {
                        try {
                            setups.update(game.session, update(revision, places), false);
                            return 200;
                        } catch (jakarta.ws.rs.WebApplicationException error) {
                            return error.getResponse().getStatus();
                        }
                    });
                }
                List<Integer> answers = new ArrayList<>();
                for (Future<Integer> answer : threads.invokeAll(calls)) {
                    answers.add(answer.get());
                }
                assertEquals(List.of(200, 409), answers.stream().sorted().toList());
            }
        }
        assertMarkers();
    }

    // What follows from the settings ------------------------------------------------------------------------

    private void save(long session, String settings) throws Exception {
        sessions.updateSettings(session, sessions.get(session).settings().revision(), 1, mapper.readTree(settings));
    }

    @Test
    void savedSettingsGiveTheTrackersTheirSpeedLimits() throws Exception {
        Game game = new Game();
        long anna = member(game.view, "Anna").trackerId();
        long hugo = member(game.view, "Hugo").trackerId();
        JsonNode before = attributes(hugo);
        publisher.clear();
        save(game.session, "{\"monitoring_settings\": {\"player_speed_limit_kmh\": 100,"
                + " \"hunter_speed_limit_kmh\": 40}}");
        assertEquals(53.99568034557235, attributes(anna).path("speedLimit").asDouble(), 1e-9);
        // Without a limit of their own, supporters have the one of the players.
        assertEquals(53.99568034557235, attributes(member(game.view, "Carl").trackerId()).path("speedLimit")
                .asDouble(), 1e-9);
        assertEquals(before, attributes(hugo));
        assertEquals(Set.of(anna, member(game.view, "Ben").trackerId(), member(game.view, "Carl").trackerId()),
                publisher.resources.values().iterator().next().devices());
        // A tracker that comes later has it from the start, and saving again changes nothing.
        List<GameSetup.Place> places = game.places();
        places.add(place("player", 3, "Nora", null));
        assertEquals(53.99568034557235, attributes(member(put(game.session, places), "Nora").trackerId())
                .path("speedLimit").asDouble(), 1e-9);
        publisher.clear();
        save(game.session, "{\"monitoring_settings\": {\"player_speed_limit_kmh\": 100}, \"x\": 1,"
                + " \"game_settings\": {}}");
        assertEquals(1, publisher.resources.size(), "Now the hunters have the limit of the players too");
        publisher.clear();
        save(game.session, "{\"monitoring_settings\": {\"player_speed_limit_kmh\": 100}, \"x\": 2}");
        assertTrue(publisher.resources.isEmpty());
    }

    @Test
    void theSettingsOfTheOpenSessionSayWhoDraws() throws Exception {
        Game game = new Game().open();
        var status = new GameStatusService(transactions);
        long anna = game.people.get("Anna");
        assertEquals(new GameStatus.Drawings(false, false), status.status(anna).drawings());
        assertEquals(new GameStatus.Drawings(true, true), status.status(game.people.get("Hugo")).drawings());
        assertEquals(new GameStatus.Drawings(false, false), status.status(game.people.get("Sam")).drawings());
        assertEquals(new org.traccar.helper.model.DrawingUtil.Membership(game.session, "hunter", true, true),
                members.drawingMembership(game.people.get("Hugo")).orElseThrow());
        String hash = status.status(anna).hash();
        publisher.clear();
        save(game.session, "{\"game_settings\": {\"pings_per_speedhunt\": 3, \"drawing_tools_enabled\":"
                + " {\"player\": true, \"hunter\": false, \"spectator\": true}, \"drawing_group_sharing\":"
                + " {\"hunter\": true}}}");
        assertEquals(new GameStatus.Drawings(true, false), status.status(anna).drawings());
        assertEquals(new GameStatus.Drawings(false, false), status.status(game.people.get("Hugo")).drawings());
        assertEquals(new GameStatus.Drawings(false, false), status.status(game.people.get("Sam")).drawings());
        assertNotEquals(hash, status.status(anna).hash());
        assertEquals(List.of(GamePublisher.DRAWINGS), publisher.accountTopics);
        assertEquals(List.of(Set.copyOf(game.people.values())), publisher.accounts);
        phases.close(game.session, operator);
        assertTrue(members.drawingMembership(anna).isEmpty());
    }

    // Deleting a session ------------------------------------------------------------------------------------

    private void track(long device, int positions) throws Exception {
        for (int index = 0; index < positions; index++) {
            insert("INSERT INTO tc_positions (protocol, deviceid, servertime, devicetime, fixtime, valid, latitude,"
                    + " longitude, altitude, speed, course) VALUES ('test', ?, ?, ?, ?, TRUE, 0, 0, 0, 0, 0)", device,
                    clock.instant(), clock.instant(), clock.instant());
        }
        insert("INSERT INTO tc_events (type, eventtime, deviceid) VALUES ('test', ?, ?)", clock.instant(), device);
    }

    @Test
    void aSessionIsDeletedWithEverythingInTraccarStepByStep() throws Exception {
        Game game = new Game();
        Game other = new Game().open();
        List<Long> devices = new ArrayList<>();
        strings("SELECT id FROM tc_devices WHERE attributes LIKE ?", "%\"traccarToolGameSessionId\":" + game.session
                + ",%").forEach(id -> devices.add(Long.parseLong(id)));
        devices.addAll(game.view.members().stream().map(GameSetup.Member::trackerId)
                .filter(id -> id != null && !devices.contains(id)).toList());
        assertEquals(20, devices.size());
        long anna = member(game.view, "Anna").trackerId();
        long shared = member(game.view, "Ben").trackerId();
        execute("UPDATE tc_game_session_members SET trackerid = ? WHERE id = ?", shared,
                member(other.view, "Ben").id());
        track(anna, 7);
        track(shared, 2);
        long foreign = device();
        track(foreign, 2);
        insert("INSERT INTO tc_device_device (deviceid, linkeddeviceid) VALUES (?, ?)", foreign, anna);
        long groups = number("SELECT COUNT(*) FROM tc_groups");
        game.open();

        // Without time, a call does one slice of two rows. The members lose their access with the first one.
        var limits = new GameDeviceHistory.Limits(2, java.time.Duration.ZERO);
        assertEquals(19, sessions.delete(game.session, limits));
        assertEquals("closed", sessions.get(game.session).phase());
        assertEquals(List.of(), game.sees("Anna"));
        assertTrue(publisher.accounts.contains(Set.copyOf(game.people.values())));
        assertMarkers();
        int calls = 1;
        int left = 19;
        for (int now = left; now > 0; calls++) {
            now = sessions.delete(game.session, limits);
            assertTrue(now <= left);
            left = now;
        }
        assertEquals(19 + 3, calls, "Seven positions take three slices more than none");
        assertStatus(404, () -> sessions.delete(game.session));

        assertEquals(List.of(shared), strings("SELECT id FROM tc_devices").stream().map(Long::parseLong)
                .filter(devices::contains).toList());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", anna));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_events WHERE deviceid = ?", anna));
        assertEquals(2, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", shared));
        assertEquals(2, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", foreign));
        assertEquals(groups - 12, number("SELECT COUNT(*) FROM tc_groups"));
        assertEquals(-1, number("SELECT COALESCE(groupid, -1) FROM tc_devices WHERE id = ?", shared));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_users WHERE id = ?", game.people.get("Anna")));
        assertEquals(6, setups.get(other.session).members().size());
    }

    @Test
    void aSmallSessionIsDeletedInOneCallAndTheCachesHearOfIt() throws Exception {
        Game game = new Game();
        publisher.clear();
        assertEquals(0, sessions.delete(game.session));
        assertStatus(404, () -> sessions.get(game.session));
        assertEquals(List.of(GameSessionService.SESSIONS_INVALIDATION, GameSessionService.SESSIONS_INVALIDATION),
                publisher.operatorTopics, "It is closed, then deleted");
        assertFalse(publisher.resources.isEmpty());
    }

    @Test
    void aDeletionWaitsForTheEndOfTheGame() throws Exception {
        Game game = new Game().open();
        execute("INSERT INTO tc_game_session_state (gamesessionid, state, changedat, runningkey)"
                + " VALUES (?, 'running', ?, 1)", game.session, clock.instant());
        Map<String, List<String>> before = stored();
        assertStatus(409, () -> sessions.delete(game.session));
        assertEquals(before, stored());
        execute("DELETE FROM tc_game_session_state WHERE gamesessionid = ?", game.session);
    }

    /** A deletion during which something happens after its first transaction; returns the devices that are left. */
    private int deleteWhile(long session, Callable<?> meanwhile) throws Exception {
        List<Exception> failures = new ArrayList<>();
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        GamePublisher interrupting = (GamePublisher) java.lang.reflect.Proxy.newProxyInstance(
                GamePublisher.class.getClassLoader(), new Class<?>[] {GamePublisher.class}, (proxy, method, args) -> {
                    if (method.getName().equals("operators") && !once.getAndSet(true)) {
                        try {
                            meanwhile.call();
                        } catch (Exception error) {
                            failures.add(error);
                        }
                    }
                    return null;
                });
        try {
            return new GameSessionDeletion(transactions, interrupting, session, GameDeviceHistory.Limits.DEFAULT)
                    .run();
        } finally {
            assertTrue(once.get());
            assertEquals(List.of(), failures);
        }
    }

    @Test
    void aDeletionThatHasBegunLeavesTheSessionClosedForSetups() throws Exception {
        Game game = new Game();
        var limits = new GameDeviceHistory.Limits(5000, java.time.Duration.ZERO);
        assertEquals(19, sessions.delete(game.session, limits));
        assertEquals("closed", sessions.get(game.session).phase());
        refused(409, game.session, update(setups.get(game.session).revision(), game.places()));
        assertEquals(18, sessions.delete(game.session, limits));
        // Opened between two calls, it is closed again by the next one.
        phases.open(game.session, operator);
        put(game.session, game.places());
        assertEquals(19, sessions.delete(game.session, limits));
        assertEquals("closed", sessions.get(game.session).phase());
        assertEquals(0, sessions.delete(game.session));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_devices WHERE attributes LIKE ?",
                "%\"traccarToolGameSessionId\":" + game.session + ",%"));
    }

    @Test
    void anOpeningDuringACallStopsTheDeletion() throws Exception {
        Game game = new Game();
        long devices = number("SELECT COUNT(*) FROM tc_devices");
        assertStatus(409, () -> deleteWhile(game.session, () -> phases.open(game.session, operator)));
        assertEquals("open", sessions.get(game.session).phase());
        assertEquals(devices, number("SELECT COUNT(*) FROM tc_devices"));
    }

    @Test
    void aSessionWithNewDevicesIsNotDeletedYet() throws Exception {
        Game game = new Game();
        assertEquals(6, deleteWhile(game.session, () -> {
            phases.open(game.session, operator);
            List<GameSetup.Place> places = game.places();
            places.add(place("player", 3, "Nora", null));
            put(game.session, places);
            return phases.close(game.session, operator);
        }), "The tracker of Nora, her three copies and those of two hunters for her");
        assertEquals("closed", sessions.get(game.session).phase());
        assertEquals(0, sessions.delete(game.session));
        assertStatus(404, () -> sessions.get(game.session));
    }

    @Test
    void theFirstCallOfADeletionEndsTemporaryAccess() throws Exception {
        Game game = new Game().open();
        long tracker = member(game.view, "Ben").trackerId();
        insert("INSERT INTO tc_game_proximity_grants (gamesessionid, recipientmemberid, targetmemberid, episodeid,"
                + " userid, deviceid, expiresat, phase) VALUES (?, ?, ?, 'e', ?, ?, ?, 'close')", game.session,
                member(game.view, "Anna").id(), member(game.view, "Ben").id(), game.people.get("Anna"), tracker,
                clock.instant().plusSeconds(600));
        assertTrue(sessions.delete(game.session, new GameDeviceHistory.Limits(5000, java.time.Duration.ZERO)) > 0);
        assertEquals(1, number("SELECT COUNT(*) FROM tc_devices WHERE id = ?", tracker));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_proximity_grants WHERE gamesessionid = ?",
                game.session));
        assertEquals(List.of(Set.of(game.people.get("Anna"))), publisher.proximityAccess);
    }

}
