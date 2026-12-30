package org.traccar.game;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The rules of game data model 2 that the database itself enforces (changelog-game.xml). Every rule is
 * checked on H2 ({@link GameSchemaH2Test}) and, when a test server is configured, on MySQL
 * ({@link GameSchemaMySqlTest}), because the two engines differ on CHECK constraints.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class GameSchemaTest {

    private static final Instant T0 = Instant.parse("2026-01-15T12:00:00Z");
    private static final List<String> ACTIVE_TABLES = List.of(
            "tc_game_sessions", "tc_game_session_settings", "tc_game_session_checkpoints", "tc_game_session_logs",
            "tc_game_controller_history",
            "tc_game_session_members", "tc_game_mirrors", "tc_game_session_groups", "tc_game_playing_fields",
            "tc_game_tracker_keys", "tc_game_app_status", "tc_game_resets",
            "tc_game_timetables", "tc_game_timetable_entries",
            "tc_game_timetable_slots", "tc_game_timetable_participants", "tc_game_timetable_changes",
            "tc_game_requests",
            "tc_game_jokers", "tc_game_joker_pools", "tc_game_joker_reservations", "tc_game_joker_ledger",
            "tc_game_member_state", "tc_game_catches", "tc_game_speedhunts", "tc_game_fake_ping_plans",
            "tc_game_speedhunt_pings", "tc_game_live_uploads", "tc_game_relays", "tc_game_breaks",
            "tc_game_notification_state",
            "tc_game_notifications", "tc_game_proximity_state", "tc_game_proximity_grants",
            "tc_game_proximity_circles", "tc_game_proximity_circle_members", "tc_game_deliveries",
            "tc_game_push_outbox", "tc_game_controller", "tc_game_monitoring_members", "tc_game_hunter_proximity",
            "tc_game_run_periods", "tc_game_transport_entries", "tc_game_transport_violations",
            "tc_game_push_languages", "tc_game_people", "tc_game_invitations");

    private DataSource source;

    /** A new, empty database with the master changelog applied. */
    protected abstract DataSource database() throws Exception;

    /** A new database without any changelog. */
    protected abstract DataSource emptyDatabase() throws Exception;

    @BeforeAll
    void createDatabase() throws Exception {
        source = database();
    }

    // Helpers -----------------------------------------------------------------------------------------------

    private static void bind(PreparedStatement statement, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            if (params[i] instanceof Instant instant) {
                GameTime.set(statement, i + 1, instant);
            } else {
                statement.setObject(i + 1, params[i]);
            }
        }
    }

    private static long insert(Connection connection, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(statement, params);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0;
            }
        }
    }

    private static int execute(Connection connection, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            return statement.executeUpdate();
        }
    }

    private static long number(Connection connection, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next(), sql);
                long value = rows.getLong(1);
                return rows.wasNull() ? -1 : value;
            }
        }
    }

    private static boolean constraintViolation(SQLException e) {
        String state = e.getSQLState();
        // SQLState class 23 covers unique, foreign key and (H2) check violations; MySQL reports a violated
        // CHECK constraint as error 3819.
        return state != null && state.startsWith("23") || e.getErrorCode() == 3819;
    }

    private static void rejected(Connection connection, String sql, Object... params) {
        SQLException e = assertThrows(SQLException.class, () -> execute(connection, sql, params), sql);
        assertTrue(constraintViolation(e), () -> "Expected a constraint violation, got: " + e);
    }

    private static int user(Connection connection) throws SQLException {
        String name = "user-" + UUID.randomUUID();
        return (int) insert(connection, "INSERT INTO tc_users (name, email) VALUES (?, ?)", name, name);
    }

    private static int device(Connection connection) throws SQLException {
        String name = "device-" + UUID.randomUUID();
        return (int) insert(connection, "INSERT INTO tc_devices (name, uniqueid) VALUES (?, ?)", name, name);
    }

    private static long session(Connection connection) throws SQLException {
        return insert(connection, "INSERT INTO tc_game_sessions (name, schemaversion, revision, createdat, updatedat)"
                + " VALUES (?, 1, 0, ?, ?)", "session-" + UUID.randomUUID(), T0, T0);
    }

    private static long member(Connection connection, long session, String role, int number, Integer user,
                               Integer tracker) throws SQLException {
        return insert(connection, "INSERT INTO tc_game_session_members"
                + " (gamesessionid, role, number, displayname, userid, trackerid, state, createdat)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'active', ?)",
                session, role, number, role + " " + number, user, tracker, T0);
    }

    private static long player(Connection connection, long session, int number) throws SQLException {
        return member(connection, session, "player", number, null, null);
    }

    private static final String CATCH = "INSERT INTO tc_game_catches"
            + " (gamesessionid, memberid, caughtat, releasedat, activememberid) VALUES (?, ?, ?, ?, ?)";
    private static final String RUN = "INSERT INTO tc_game_speedhunts (gamesessionid, targetmemberid, startedat,"
            + " endedat, outcome, activememberid) VALUES (?, ?, ?, ?, ?, ?)";
    private static final String PING = "INSERT INTO tc_game_speedhunt_pings"
            + " (gamesessionid, runid, number, mode, source, sentat, fakeplanid) VALUES (?, ?, ?, ?, ?, ?, ?)";
    private static final String RESERVATION = "INSERT INTO tc_game_joker_reservations"
            + " (gamesessionid, memberid, type, durationseconds, status, overallocated, createdat, updatedat)"
            + " VALUES (?, ?, ?, ?, 'reserved', FALSE, ?, ?)";
    private static final String SLOT = "INSERT INTO tc_game_timetable_slots"
            + " (gamesessionid, scheduledat, state, activeat) VALUES (?, ?, ?, ?)";
    private static final String ENTRY = "INSERT INTO tc_game_timetable_entries"
            + " (gamesessionid, slotid, memberid, content, status) VALUES (?, ?, ?, '', ?)";
    private static final String PARTICIPANT = "INSERT INTO tc_game_timetable_participants"
            + " (gamesessionid, memberid, ordinal) VALUES (?, ?, ?)";
    private static final String FAKE_PLAN = "INSERT INTO tc_game_fake_ping_plans (reservationid, gamesessionid,"
            + " memberid, latitude, longitude, timetableentryid, pingnumber, boundrunid, openentryid, unboundmemberid)"
            + " VALUES (?, ?, ?, 47.0, 8.0, ?, ?, ?, ?, ?)";
    private static final String BREAK = "INSERT INTO tc_game_breaks (gamesessionid, memberid, state, plannedstart,"
            + " startedat, deadline, endedat, plannedby, activememberid, durationseconds)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 600)";
    private static final String JOKER = "INSERT INTO tc_game_jokers"
            + " (gamesessionid, memberid, type, durationseconds, granted, used, updatedat) VALUES (?, ?, ?, ?, 1, 0, ?)";
    private static final String LEDGER = "INSERT INTO tc_game_joker_ledger"
            + " (gamesessionid, memberid, type, durationseconds, kind, quantity, occurredat)"
            + " VALUES (?, ?, ?, ?, 'grant', 1, ?)";
    private static final String HUNTER_PROXIMITY = "INSERT INTO tc_game_hunter_proximity (gamesessionid, memberid,"
            + " state, startedat, deadline, durationseconds, endedat, endreason, activememberid)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String MIRROR = "INSERT INTO tc_game_mirrors"
            + " (gamesessionid, deviceid, sourcememberid, destinationrole, destinationmemberid, state)"
            + " VALUES (?, ?, ?, ?, ?, 'active')";
    private static final String LIVE = "INSERT INTO tc_game_live_uploads (gamesessionid, purpose, sourcememberid,"
            + " recipientmemberid, pingid, tohunters, toplayers, tosupporters, intervalseconds, startedat, state)"
            + " VALUES (?, ?, ?, ?, ?, TRUE, FALSE, FALSE, 10, ?, 'active')";

    /** A reserved joker; timed types (break, hunter proximity) last 600 s. */
    private long reservation(Connection connection, long session, Long member, String type) throws SQLException {
        return insert(connection, RESERVATION, session, member, type, timed(type) ? 600 : 0, T0, T0);
    }

    private static boolean timed(String type) {
        return type.equals("break") || type.equals("hunterProximity");
    }

    // Structure ---------------------------------------------------------------------------------------------

    @Test
    void createsTheModel2Tables() throws Exception {
        try (Connection connection = source.getConnection()) {
            for (String table : ACTIVE_TABLES) {
                assertTrue(number(connection, "SELECT COUNT(*) FROM " + table) >= 0, table);
            }
        }
    }

    @Test
    void timestampsKeepTheUtcWallClockInAnyJvmZone() throws Exception {
        TimeZone previous = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        try (Connection connection = source.getConnection()) {
            Instant value = Instant.parse("2026-01-15T12:34:56.789987Z");
            long session = insert(connection, "INSERT INTO tc_game_sessions"
                    + " (name, schemaversion, revision, createdat, updatedat) VALUES (?, 1, 0, ?, ?)",
                    "time-" + UUID.randomUUID(), value, value);
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT createdat FROM tc_game_sessions WHERE id = ?")) {
                query.setLong(1, session);
                try (ResultSet rows = query.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(Instant.parse("2026-01-15T12:34:56.789Z"), GameTime.get(rows, "createdat"));
                    assertTrue(rows.getString("createdat").startsWith("2026-01-15 12:34:56.789"),
                            rows.getString("createdat"));
                }
            }
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    // Members -----------------------------------------------------------------------------------------------

    @Test
    void referencesNeverCrossSessions() throws Exception {
        try (Connection connection = source.getConnection()) {
            long first = session(connection);
            long second = session(connection);
            long member = player(connection, first, 1);
            rejected(connection, CATCH, second, member, T0, null, member);
            rejected(connection, MIRROR, second, null, member, "hunter", null);
            insert(connection, CATCH, first, member, T0, null, member);
        }
    }

    @Test
    void memberNumbersAreUniqueAndNeverReused() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 3);
            execute(connection, "UPDATE tc_game_session_members SET state = 'retired', retiredat = ? WHERE id = ?",
                    T0, member);
            rejected(connection, "INSERT INTO tc_game_session_members"
                    + " (gamesessionid, role, number, displayname, state, createdat)"
                    + " VALUES (?, 'player', 3, 'New player 3', 'active', ?)", session, T0);
            long supporter = member(connection, session, "supporter", 3, null, null);
            rejected(connection, "UPDATE tc_game_session_members SET state = 'retired' WHERE id = ?", supporter);
            rejected(connection, "INSERT INTO tc_game_session_members"
                    + " (gamesessionid, role, number, displayname, state, createdat)"
                    + " VALUES (?, 'referee', 1, 'Referee', 'active', ?)", session, T0);
            rejected(connection, "INSERT INTO tc_game_session_members"
                    + " (gamesessionid, role, number, displayname, state, createdat)"
                    + " VALUES (?, 'player', 0, 'Player 0', 'active', ?)", session, T0);
        }
    }

    @Test
    void spectatorsAreNumberedLikeEverybodyElse() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            rejected(connection, "INSERT INTO tc_game_session_members"
                    + " (gamesessionid, role, number, displayname, state, createdat)"
                    + " VALUES (?, 'spectator', 0, 'Spectator', 'active', ?)", session, T0);
            member(connection, session, "spectator", 1, null, null);
            member(connection, session, "spectator", 2, null, null);
            rejected(connection, "INSERT INTO tc_game_session_members"
                    + " (gamesessionid, role, number, displayname, state, createdat)"
                    + " VALUES (?, 'spectator', 1, 'Spectator', 'active', ?)", session, T0);
        }
    }

    @Test
    void anAccountPlaysOneMemberAndATrackerBelongsToOnePerSession() throws Exception {
        try (Connection connection = source.getConnection()) {
            long first = session(connection);
            long second = session(connection);
            int account = user(connection);
            int tracker = device(connection);
            member(connection, first, "player", 1, account, tracker);
            rejected(connection, "INSERT INTO tc_game_session_members"
                    + " (gamesessionid, role, number, displayname, userid, state, createdat)"
                    + " VALUES (?, 'player', 2, 'Player 2', ?, 'active', ?)", first, account, T0);
            rejected(connection, "INSERT INTO tc_game_session_members"
                    + " (gamesessionid, role, number, displayname, trackerid, state, createdat)"
                    + " VALUES (?, 'player', 2, 'Player 2', ?, 'active', ?)", first, tracker, T0);
            long elsewhere = member(connection, second, "player", 1, account, tracker);
            // Planned in both sessions, it plays in one.
            execute(connection, "UPDATE tc_game_session_members SET openuserid = userid WHERE gamesessionid = ?",
                    first);
            rejected(connection, "UPDATE tc_game_session_members SET openuserid = userid WHERE id = ?", elsewhere);
        }
    }

    @Test
    void deletingTraccarAccountsOrTrackersKeepsTheMember() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            int account = user(connection);
            int tracker = device(connection);
            long member = member(connection, session, "player", 1, account, tracker);
            execute(connection, "UPDATE tc_game_session_members SET openuserid = userid WHERE id = ?", member);
            execute(connection, "INSERT INTO tc_game_member_accounts (gamesessionid, memberid, userid, accountname,"
                    + " boundat) VALUES (?, ?, ?, 'Alice', ?)", session, member, account, T0);
            execute(connection, "DELETE FROM tc_users WHERE id = ?", account);
            execute(connection, "DELETE FROM tc_devices WHERE id = ?", tracker);
            assertEquals(-1, number(connection, "SELECT userid FROM tc_game_session_members WHERE id = ?", member));
            assertEquals(-1, number(connection, "SELECT openuserid FROM tc_game_session_members WHERE id = ?", member));
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_member_accounts WHERE memberid = ?"
                    + " AND userid IS NULL AND accountname = 'Alice'", member));
            assertEquals(-1, number(connection, "SELECT trackerid FROM tc_game_session_members WHERE id = ?", member));
        }
    }

    @Test
    void mirrorsHaveExactlyOneDestination() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long source = player(connection, session, 1);
            long hunter = member(connection, session, "hunter", 1, null, null);
            rejected(connection, MIRROR, session, null, source, null, null);
            rejected(connection, MIRROR, session, null, source, "hunter", hunter);
            rejected(connection, MIRROR, session, null, source, "spectator", null);
            insert(connection, MIRROR, session, device(connection), source, "hunter", null);
            insert(connection, MIRROR, session, device(connection), hunter, null, source);
            rejected(connection, MIRROR, session, device(connection), source, "hunter", null);
        }
    }

    // Game state --------------------------------------------------------------------------------------------

    @Test
    void aMemberHasOneOpenCatch() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 1);
            long other = player(connection, session, 2);
            long caught = insert(connection, CATCH, session, member, T0, null, member);
            rejected(connection, CATCH, session, member, T0.plusSeconds(60), null, member);
            rejected(connection, CATCH, session, other, T0, null, member);
            rejected(connection, CATCH, session, other, T0, null, null);
            rejected(connection, "UPDATE tc_game_catches SET releasedat = ? WHERE id = ?", T0.plusSeconds(60), caught);
            execute(connection, "UPDATE tc_game_catches SET releasedat = ?, activememberid = NULL WHERE id = ?",
                    T0.plusSeconds(60), caught);
            insert(connection, CATCH, session, member, T0.plusSeconds(120), null, member);
            rejected(connection, CATCH, session, other, T0, T0.minusSeconds(1), null);
        }
    }

    @Test
    void aTargetHasOneRunningSpeedhuntWithUniquePingNumbers() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long target = player(connection, session, 1);
            long run = insert(connection, RUN, session, target, T0, null, null, target);
            rejected(connection, RUN, session, target, T0, null, null, target);
            rejected(connection, RUN, session, target, T0, T0, null, null);
            insert(connection, PING, session, run, 1, "static", "real", T0, null);
            rejected(connection, PING, session, run, 1, "live", "real", T0, null);
            rejected(connection, PING, session, run, 0, "static", "real", T0, null);
            rejected(connection, PING, session, run, 2, "static", "jokerFake", T0, null);
            rejected(connection, PING, session, run, 2, "radio", "real", T0, null);
            execute(connection, "UPDATE tc_game_speedhunts SET endedat = ?, outcome = 'completed',"
                    + " activememberid = NULL WHERE id = ?", T0.plusSeconds(60), run);
            insert(connection, RUN, session, target, T0.plusSeconds(120), null, null, target);
        }
    }

    @Test
    void aMemberHasOneActiveBreakWithAConsistentLifecycle() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 1);
            Instant end = T0.plusSeconds(600);
            insert(connection, BREAK, session, member, "active", null, T0, end, null, "participant", member);
            rejected(connection, BREAK, session, member, "active", null, T0, end, null, "participant", member);
            insert(connection, BREAK, session, member, "planned", end, null, null, null, "operator", null);
            rejected(connection, BREAK, session, member, "planned", null, null, null, null, "operator", null);
            rejected(connection, BREAK, session, member, "ended", null, T0, null, end, "participant", null);
            rejected(connection, BREAK, session, member, "paused", end, null, null, null, "participant", null);
            rejected(connection, BREAK, session, member, "planned", end, null, null, null, "hunter", null);
            insert(connection, BREAK, session, member, "cancelled", end, null, null, T0, "participant", null);
        }
    }

    @Test
    void fakePlansTargetOnePingAndHoldItAlone() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 1);
            long slot = insert(connection, SLOT, session, T0, "scheduled", T0);
            long entry = insert(connection, ENTRY, session, slot, member, "scheduled");
            long first = reservation(connection, session, member, "fakePing");
            long second = reservation(connection, session, member, "fakePing");
            long third = reservation(connection, session, member, "fakePing");
            rejected(connection, FAKE_PLAN, first, session, member, entry, 1, null, null, null);
            rejected(connection, FAKE_PLAN, first, session, member, null, null, null, null, null);
            rejected(connection, FAKE_PLAN, first, session, member, null, 0, null, null, null);
            insert(connection, FAKE_PLAN, first, session, member, entry, null, null, entry, null);
            rejected(connection, FAKE_PLAN, second, session, member, entry, null, null, entry, null);
            insert(connection, FAKE_PLAN, second, session, member, null, 2, null, null, member);
            rejected(connection, FAKE_PLAN, third, session, member, null, 1, null, null, member);
            long run = insert(connection, RUN, session, member, T0, null, null, member);
            rejected(connection, "UPDATE tc_game_fake_ping_plans SET boundrunid = ? WHERE reservationid = ?",
                    run, second);
            execute(connection, "UPDATE tc_game_fake_ping_plans SET boundrunid = ?, unboundmemberid = NULL"
                    + " WHERE reservationid = ?", run, second);
            insert(connection, FAKE_PLAN, third, session, member, null, 1, null, null, member);
            insert(connection, PING, session, run, 2, "static", "jokerFake", T0, second);
            rejected(connection, PING, session, run, 3, "static", "real", T0, second);
        }
    }

    @Test
    void timetableSlotsHaveOneLiveTimeAndCellsOnePerMember() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long other = session(connection);
            long anna = player(connection, session, 1);
            long ben = player(connection, session, 2);
            long stranger = player(connection, other, 1);
            long slot = insert(connection, SLOT, session, T0, "scheduled", T0);
            // One live slot per time; removed slots keep their time but no marker.
            rejected(connection, SLOT, session, T0, "claimed", T0);
            rejected(connection, SLOT, session, T0.plusSeconds(60), "scheduled", T0.plusSeconds(30));
            rejected(connection, SLOT, session, T0.plusSeconds(60), "scheduled", null);
            rejected(connection, SLOT, session, T0.plusSeconds(60), "removed", T0.plusSeconds(60));
            rejected(connection, SLOT, session, T0.plusSeconds(60), "paused", T0.plusSeconds(60));
            insert(connection, SLOT, session, T0, "removed", null);
            insert(connection, SLOT, session, T0, "removed", null);
            insert(connection, SLOT, other, T0, "scheduled", T0);
            for (String state : List.of("claimed", "done")) {
                insert(connection, SLOT, session, T0.plusSeconds(state.length()), state, T0.plusSeconds(state.length()));
            }
            // One cell per member and slot, of this session's members; a known status.
            long entry = insert(connection, ENTRY, session, slot, anna, "scheduled");
            rejected(connection, ENTRY, session, slot, anna, "sent");
            rejected(connection, ENTRY, session, slot, ben, "done");
            rejected(connection, ENTRY, session, slot, stranger, "scheduled");
            for (String status : List.of("sent", "skipped", "failed", "cancelled", "scheduled")) {
                execute(connection, "UPDATE tc_game_timetable_entries SET status = ? WHERE id = ?", status, entry);
            }
            insert(connection, ENTRY, session, slot, ben, "cancelled");
            // Columns: one per member, of this session, at a non-negative position.
            insert(connection, PARTICIPANT, session, anna, 0);
            rejected(connection, PARTICIPANT, session, anna, 1);
            rejected(connection, PARTICIPANT, session, ben, -1);
            rejected(connection, PARTICIPANT, session, stranger, 1);
            insert(connection, PARTICIPANT, session, ben, 1);
            insert(connection, "INSERT INTO tc_game_timetable_changes (gamesessionid, changeid, requesthash, result,"
                    + " createdat) VALUES (?, 'change-1', 'hash', '{}', ?)", session, T0);
            rejected(connection, "INSERT INTO tc_game_timetable_changes (gamesessionid, changeid, requesthash, result,"
                    + " createdat) VALUES (?, 'change-1', 'other', '{}', ?)", session, T0);
        }
    }

    @Test
    void poolJokersBelongToTheSessionAndMemberJokersToAMember() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 1);
            reservation(connection, session, null, "speedhunt");
            reservation(connection, session, member, "break");
            reservation(connection, session, member, "hunterProximity");
            rejected(connection, RESERVATION, session, member, "speedhunt", 0, T0, T0);
            rejected(connection, RESERVATION, session, null, "break", 600, T0, T0);
            rejected(connection, RESERVATION, session, null, "hunterProximity", 600, T0, T0);
            rejected(connection, JOKER, session, member, "speedhunt", 0, T0);
            rejected(connection, "INSERT INTO tc_game_jokers (gamesessionid, memberid, type, durationseconds, granted,"
                    + " used, updatedat) VALUES (?, ?, 'break', 600, -1, 0, ?)", session, member, T0);
            insert(connection, "INSERT INTO tc_game_joker_pools (gamesessionid, type, granted, used, updatedat)"
                    + " VALUES (?, 'speedhunt', 3, 0, ?)", session, T0);
            rejected(connection, "INSERT INTO tc_game_joker_pools (gamesessionid, type, granted, used, updatedat)"
                    + " VALUES (?, 'speedhunt', 1, 0, ?)", session, T0);
            rejected(connection, "INSERT INTO tc_game_joker_pools (gamesessionid, type, granted, used, updatedat)"
                    + " VALUES (?, 'break', 1, 0, ?)", session, T0);
            rejected(connection, "INSERT INTO tc_game_joker_ledger"
                    + " (gamesessionid, memberid, type, kind, quantity, occurredat)"
                    + " VALUES (?, ?, 'speedhunt', 'grant', 1, ?)", session, member, T0);
        }
    }

    @Test
    void timedJokersHaveADurationPerInventoryAndUntimedOnesNone() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 1);
            // One inventory per type and duration.
            insert(connection, JOKER, session, member, "break", 600, T0);
            insert(connection, JOKER, session, member, "break", 1200, T0);
            rejected(connection, JOKER, session, member, "break", 600, T0);
            insert(connection, JOKER, session, member, "hunterProximity", 900, T0);
            insert(connection, JOKER, session, member, "hunterPositions", 0, T0);
            insert(connection, JOKER, session, member, "fakePing", 0, T0);
            insert(connection, JOKER, session, member, "groupHunterPing", 0, T0);
            insert(connection, RESERVATION, session, member, "groupHunterPing", 0, T0, T0);
            insert(connection, LEDGER, session, member, "groupHunterPing", 0, T0);
            // Timed types last 1 s to 24 h, untimed ones store 0.
            for (String table : List.of("jokers", "reservations", "ledger")) {
                String sql = switch (table) {
                    case "jokers" -> JOKER;
                    case "reservations" -> RESERVATION;
                    default -> LEDGER;
                };
                Object[][] invalid = {
                    {"break", 0}, {"break", 86401}, {"hunterProximity", 0}, {"hunterPositions", 600},
                    {"fakePing", 1}, {"groupHunterPing", 600}, {"unknown", 0}};
                for (Object[] value : invalid) {
                    if (table.equals("reservations")) {
                        rejected(connection, sql, session, member, value[0], value[1], T0, T0);
                    } else {
                        rejected(connection, sql, session, member, value[0], value[1], T0);
                    }
                }
            }
            insert(connection, LEDGER, session, member, "hunterProximity", 86400, T0);
            insert(connection, LEDGER, session, member, "fakePing", 0, T0);
            rejected(connection, LEDGER, session, null, "hunterProximity", 900, T0);
            // A break keeps its joker's duration: 1 s to 24 h.
            for (int seconds : new int[] {0, 86401}) {
                rejected(connection, "INSERT INTO tc_game_breaks (gamesessionid, memberid, state, plannedstart,"
                        + " durationseconds, plannedby) VALUES (?, ?, 'planned', ?, ?, 'operator')", session, member,
                        T0, seconds);
            }
            insert(connection, "INSERT INTO tc_game_breaks (gamesessionid, memberid, state, plannedstart,"
                    + " durationseconds, plannedby) VALUES (?, ?, 'planned', ?, 1, 'operator')", session, member, T0);
        }
    }

    @Test
    void aMemberHasOneActiveHunterProximityJokerWithAConsistentLifecycle() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long other = session(connection);
            long member = player(connection, session, 1);
            Instant end = T0.plusSeconds(900);
            insert(connection, HUNTER_PROXIMITY, session, member, "active", T0, end, 900, null, null, member);
            rejected(connection, HUNTER_PROXIMITY, session, member, "active", T0, end, 900, null, null, member);
            rejected(connection, HUNTER_PROXIMITY, other, member, "active", T0, end, 900, null, null, null);
            for (String reason : List.of("deadline", "stopped", "caught", "retired")) {
                insert(connection, HUNTER_PROXIMITY, session, member, "ended", T0, end, 900, end, reason, null);
            }
            // Ended rows say when and why and hold no marker; active ones neither.
            rejected(connection, HUNTER_PROXIMITY, session, member, "ended", T0, end, 900, end, "refunded", null);
            rejected(connection, HUNTER_PROXIMITY, session, member, "ended", T0, end, 900, end, null, null);
            rejected(connection, HUNTER_PROXIMITY, session, member, "ended", T0, end, 900, null, "stopped", null);
            rejected(connection, HUNTER_PROXIMITY, session, member, "ended", T0, end, 900, end, "stopped", member);
            rejected(connection, HUNTER_PROXIMITY, session, member, "paused", T0, end, 900, null, null, null);
            // Its duration is 1 s to 24 h, and the deadline lies after the start.
            rejected(connection, HUNTER_PROXIMITY, session, member, "ended", T0, end, 0, end, "deadline", null);
            rejected(connection, HUNTER_PROXIMITY, session, member, "ended", T0, end, 86401, end, "deadline", null);
            rejected(connection, HUNTER_PROXIMITY, session, member, "ended", T0, T0, 900, end, "deadline", null);
        }
    }

    @Test
    void theLogColumnsTellTheServersRowsFromTheToolsInAnOldLog() throws Exception {
        DataSource database = emptyDatabase();
        GameSchemaFixture.gameBefore(database, "tc_game_session_logs-source");
        String old = "INSERT INTO tc_game_session_logs (gamesessionid, category, occurredat, message, data)"
                + " VALUES (?, ?, ?, ?, ?)";
        long session;
        long event;
        long line;
        try (Connection connection = database.getConnection()) {
            session = session(connection);
            event = insert(connection, old, session, "game", T0, "Game started", "{\"type\":\"gameStarted\"}");
            line = insert(connection, old, session, "upload", T0, "A line", null);
            insert(connection, old, session, "upload", T0, "A line", null);
        }
        GameSchemaFixture.apply(database, GameSchemaFixture.MASTER);
        try (Connection connection = database.getConnection()) {
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_session_logs WHERE id = ?"
                    + " AND source = 'server' AND entrykey IS NULL", event));
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_session_logs WHERE id = ?"
                    + " AND source = 'tool' AND entrykey IS NULL", line));
            // Rows without a key never collide; a key is unique within its session.
            assertEquals(3, number(connection, "SELECT COUNT(*) FROM tc_game_session_logs WHERE gamesessionid = ?",
                    session));
            String keyed = "INSERT INTO tc_game_session_logs (gamesessionid, source, entrykey, category, occurredat,"
                    + " message, data) VALUES (?, ?, ?, 'field', ?, 'x', '{}')";
            insert(connection, keyed, session, "tool", "a:1", T0);
            insert(connection, keyed, session, "tool", "A:1", T0);
            rejected(connection, keyed, session, "tool", "a:1", T0);
            rejected(connection, keyed, session, "other", "a:2", T0);
            insert(connection, keyed, session(connection), "tool", "a:1", T0);
        }
    }

    @Test
    void existingSessionsBecomePreparedAndKeepTheirMembers() throws Exception {
        DataSource database = emptyDatabase();
        GameSchemaFixture.gameBefore(database, "tc_game_sessions-phase");
        long session;
        long member;
        int account;
        try (Connection connection = database.getConnection()) {
            session = session(connection);
            account = user(connection);
            member = member(connection, session, "spectator", 1, account, null);
        }
        GameSchemaFixture.apply(database, GameSchemaFixture.MASTER);
        try (Connection connection = database.getConnection()) {
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_sessions WHERE id = ?"
                    + " AND phase = 'prepared' AND openedat IS NULL AND closedat IS NULL", session));
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_session_members WHERE id = ?"
                    + " AND userid = ? AND openuserid IS NULL", member, account));
            // The times and the phase say the same.
            String phase = "UPDATE tc_game_sessions SET phase = ?, openedat = ?, closedat = ? WHERE id = ?";
            rejected(connection, phase, "open", null, null, session);
            rejected(connection, phase, "closed", T0, null, session);
            rejected(connection, phase, "open", T0, T0, session);
            rejected(connection, phase, "later", T0, null, session);
            execute(connection, phase, "open", T0, null, session);
            execute(connection, phase, "closed", T0, T0, session);
            String access = "INSERT INTO tc_game_session_access (gamesessionid, viewerrole, targetrole)"
                    + " VALUES (?, ?, ?)";
            execute(connection, access, session, "player", "hunter");
            rejected(connection, access, session, "player", "hunter");
            rejected(connection, access, session, "hunter", "hunter");
            rejected(connection, access, session, "spectator", "hunter");
        }
    }

    @Test
    void theDurationChangesetsResetBreakJokersAndKeepTheOtherJokers() throws Exception {
        // hunter-proximity-joker-plan.md, 9: break jokers had no duration, so they are reset; open break requests
        // are cancelled, every break row goes, references to break reservations are cleared.
        DataSource database = emptyDatabase();
        GameSchemaFixture.gameBefore(database, "tc_game_jokers-durationseconds");
        long session;
        long anna;
        long carl;
        long open;
        long done;
        long positions;
        long relay;
        long fake;
        String request = "INSERT INTO tc_game_requests (gamesessionid, type, requestermemberid, requesterrole,"
                + " targetmemberid, parameters, status, createdat, updatedat) VALUES (?, ?, ?, 'player', ?, ?, ?, ?, ?)";
        String reservation = "INSERT INTO tc_game_joker_reservations (gamesessionid, memberid, type, requestid,"
                + " status, overallocated, createdat, updatedat) VALUES (?, ?, ?, ?, ?, FALSE, ?, ?)";
        String ledger = "INSERT INTO tc_game_joker_ledger (gamesessionid, memberid, type, kind, quantity, requestid,"
                + " reservationid, occurredat) VALUES (?, ?, ?, ?, 1, ?, ?, ?)";
        try (Connection connection = database.getConnection()) {
            session = session(connection);
            anna = player(connection, session, 1);
            long ben = player(connection, session, 2);
            carl = player(connection, session, 3);
            for (long member : List.of(anna, ben, carl)) {
                execute(connection, "INSERT INTO tc_game_jokers (gamesessionid, memberid, type, granted, used,"
                        + " updatedat) VALUES (?, ?, 'break', 3, 1, ?)", session, member, T0);
            }
            execute(connection, "INSERT INTO tc_game_jokers (gamesessionid, memberid, type, granted, used,"
                    + " updatedat) VALUES (?, ?, 'hunterPositions', 2, 0, ?)", session, anna, T0);
            // Anna: a planned break (an operator's, no request).
            long planned = insert(connection, reservation, session, anna, "break", null, "reserved", T0, T0);
            execute(connection, ledger, session, anna, "break", "reserve", null, planned, T0);
            execute(connection, "INSERT INTO tc_game_breaks (gamesessionid, memberid, state, plannedstart, plannedby,"
                    + " reservationid) VALUES (?, ?, 'planned', ?, 'operator', ?)", session, anna, T0, planned);
            // Ben: an active break of a succeeded request, and an ended one.
            done = insert(connection, request, session, "jokerBreak", ben, ben, "{}", "succeeded", T0, T0);
            long used = insert(connection, reservation, session, ben, "break", done, "consumed", T0, T0);
            execute(connection, ledger, session, ben, "break", "use", done, used, T0);
            execute(connection, "INSERT INTO tc_game_breaks (gamesessionid, memberid, state, startedat, deadline,"
                    + " plannedby, requestid, reservationid, activememberid)"
                    + " VALUES (?, ?, 'active', ?, ?, 'participant', ?, ?, ?)", session, ben, T0,
                    T0.plusSeconds(600), done, used, ben);
            execute(connection, "INSERT INTO tc_game_breaks (gamesessionid, memberid, state, startedat, deadline,"
                    + " endedat, plannedby) VALUES (?, ?, 'ended', ?, ?, ?, 'operator')", session, ben,
                    T0.minusSeconds(3600), T0.minusSeconds(3000), T0.minusSeconds(3000));
            // Carl: an open break request holding a joker; a reference to it from a relay.
            open = insert(connection, request, session, "jokerBreak", carl, carl, "{}", "pending", T0, T0);
            long held = insert(connection, reservation, session, carl, "break", open, "reserved", T0, T0);
            execute(connection, ledger, session, carl, "break", "reserve", open, held, T0);
            relay = insert(connection, "INSERT INTO tc_game_relays (gamesessionid, recipientmemberid, deliveredat,"
                    + " hunters, reservationid) VALUES (?, ?, ?, 1, ?)", session, carl, T0, held);
            // Other jokers stay: an open hunter positions request and a fake reservation.
            positions = insert(connection, request, session, "jokerHunterPositions", anna, anna, "{}", "pending", T0,
                    T0);
            fake = insert(connection, reservation, session, anna, "hunterPositions", positions, "reserved", T0, T0);
            execute(connection, ledger, session, anna, "hunterPositions", "grant", null, null, T0);
            execute(connection, ledger, session, anna, "hunterPositions", "reserve", positions, fake, T0);
        }
        GameSchemaFixture.apply(database, GameSchemaFixture.MASTER);
        try (Connection connection = database.getConnection()) {
            for (String table : List.of("tc_game_jokers", "tc_game_joker_reservations", "tc_game_joker_ledger")) {
                assertEquals(0, number(connection, "SELECT COUNT(*) FROM " + table + " WHERE type = 'break'"),
                        table);
            }
            assertEquals(0, number(connection, "SELECT COUNT(*) FROM tc_game_breaks"));
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_requests WHERE id = ?"
                    + " AND status = 'cancelled' AND message = 'Break jokers now have durations; grant them again'"
                    + " AND completedat IS NOT NULL", open));
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_requests WHERE id = ?"
                    + " AND status = 'succeeded'", done));
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_requests WHERE id = ?"
                    + " AND status = 'pending'", positions));
            assertEquals(-1, number(connection, "SELECT reservationid FROM tc_game_relays WHERE id = ?", relay));
            // Other jokers stay, untimed.
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_jokers WHERE memberid = ?"
                    + " AND type = 'hunterPositions' AND granted = 2 AND durationseconds = 0", anna));
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_joker_reservations WHERE id = ?"
                    + " AND status = 'reserved' AND durationseconds = 0", fake));
            assertEquals(2, number(connection, "SELECT COUNT(*) FROM tc_game_joker_ledger WHERE memberid = ?"
                    + " AND durationseconds = 0", anna));
            assertEquals(3, number(connection, "SELECT COUNT(*) FROM tc_game_session_members WHERE gamesessionid = ?",
                    session));
            // The duration rules hold from now on.
            rejected(connection, JOKER, session, carl, "break", 0, T0);
            insert(connection, JOKER, session, carl, "break", 1200, T0);
            insert(connection, HUNTER_PROXIMITY, session, anna, "active", T0, T0.plusSeconds(900), 900, null, null,
                    anna);
        }
    }

    private static final String TRANSPORT = "INSERT INTO tc_game_transport_entries (gamesessionid, memberid, type,"
            + " enteredat, leftat, stations, clientkey, createdby, revision, openmemberid)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)";
    private static final String VIOLATION = "INSERT INTO tc_game_transport_violations (gamesessionid, memberid, type,"
            + " entryid, scope, unit, used, allowed, cause, decision, state, liveuploadid, occurredat)"
            + " VALUES (?, ?, 'building', ?, ?, ?, 10, 5, ?, ?, ?, ?, ?)";

    @Test
    void aMemberHasOneOpenTransportEntryWithAConsistentLifecycle() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long anna = player(connection, session, 1);
            long carl = member(connection, session, "supporter", 1, null, null);
            Instant later = T0.plusMillis(1);
            long open = insert(connection, TRANSPORT, session, anna, "taxi", T0, null, null, "a", "member", anna);
            rejected(connection, TRANSPORT, session, anna, "taxi", T0, null, null, "b", "member", anna);
            // An open entry holds its member's marker, a finished one none.
            rejected(connection, TRANSPORT, session, carl, "taxi", T0, null, null, "b", "member", null);
            rejected(connection, TRANSPORT, session, carl, "taxi", T0, null, null, "b", "member", anna);
            rejected(connection, TRANSPORT, session, carl, "taxi", T0, later, null, "b", "member", carl);
            rejected(connection, TRANSPORT, session, carl, "taxi", T0, T0, null, "b", "member", null);
            // One key per session, exactly as sent; stations for public transport only.
            rejected(connection, TRANSPORT, session, carl, "taxi", T0, later, null, "a", "member", null);
            insert(connection, TRANSPORT, session, carl, "taxi", T0, later, null, "A", "operator", null);
            rejected(connection, TRANSPORT, session, carl, "taxi", T0, later, 1, "c", "member", null);
            rejected(connection, TRANSPORT, session, carl, "publicTransport", T0, later, 1000, "c", "member", null);
            insert(connection, TRANSPORT, session, carl, "publicTransport", T0, later, 999, "c", "member", null);
            rejected(connection, TRANSPORT, session, carl, "boat", T0, later, null, "d", "member", null);
            rejected(connection, TRANSPORT, session, carl, "taxi", T0, later, null, "d", "tool", null);
            long other = session(connection);
            rejected(connection, TRANSPORT, other, anna, "taxi", T0, later, null, "a", "member", null);

            // The live ping of a penalty belongs to its member, and a violation to the entry's session.
            long live = insert(connection, LIVE, session, "penalty", anna, null, null, T0);
            rejected(connection, LIVE, session, "penalty", null, anna, null, T0);
            insert(connection, VIOLATION, session, anna, open, "visit", "minutes", "time", "automatic", "penalized",
                    live, T0);
            insert(connection, VIOLATION, session, anna, null, "game", "rides", "settings", "operator", "waiting",
                    null, T0);
            rejected(connection, VIOLATION, session, anna, open, "day", "minutes", "time", "operator", "waiting",
                    null, T0);
            rejected(connection, VIOLATION, session, anna, open, "game", "unlimited", "time", "operator", "waiting",
                    null, T0);
            rejected(connection, VIOLATION, session, anna, open, "game", "minutes", "joker", "operator", "waiting",
                    null, T0);
            rejected(connection, VIOLATION, session, anna, open, "game", "minutes", "time", "nobody", "waiting",
                    null, T0);
            rejected(connection, VIOLATION, session, anna, open, "game", "minutes", "time", "operator", "open",
                    null, T0);
            rejected(connection, "DELETE FROM tc_game_transport_entries WHERE id = ?", open);
        }
    }

    @Test
    void theGameRunsForwardInTime() throws Exception {
        try (Connection connection = source.getConnection()) {
            String period = "INSERT INTO tc_game_run_periods (gamesessionid, startedat, stoppedat) VALUES (?, ?, ?)";
            long session = session(connection);
            insert(connection, period, session, T0, T0);
            insert(connection, period, session, T0, null);
            rejected(connection, period, session, T0, T0.minusMillis(1));
        }
    }

    /** They belong to a member and are untimed, and there is no reservation of one. */
    @Test
    void limitJokersAreGrantedToMembersOnly() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long anna = player(connection, session, 1);
            for (String type : GameTransport.TYPES) {
                insert(connection, JOKER, session, anna, type, 0, T0);
                insert(connection, LEDGER, session, anna, type, 0, T0);
                rejected(connection, LEDGER, session, null, type, 0, T0);
                rejected(connection, RESERVATION, session, anna, type, 0, T0, T0);
            }
            rejected(connection, JOKER, session, anna, "boat", 0, T0);
        }
    }

    @Test
    void liveUploadsMatchTheirPurpose() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 1);
            insert(connection, LIVE, session, "speedhuntPing", member, null, null, T0);
            insert(connection, LIVE, session, "hunterRelay", null, member, null, T0);
            rejected(connection, LIVE, session, "hunterRelay", member, null, null, T0);
            rejected(connection, LIVE, session, "manual", null, null, null, T0);
            long run = insert(connection, RUN, session, member, T0, null, null, member);
            long ping = insert(connection, PING, session, run, 1, "live", "real", T0, null);
            insert(connection, LIVE, session, "speedhuntPing", member, null, ping, T0);
            rejected(connection, LIVE, session, "geofenceAuto", member, null, ping, T0);
        }
    }

    @Test
    void manualAndGeofenceLiveUploadsNameExactlyOneAudience() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 1);
            String live = "INSERT INTO tc_game_live_uploads (gamesessionid, purpose, sourcememberid, tohunters,"
                    + " toplayers, tosupporters, intervalseconds, startedat, state)"
                    + " VALUES (?, ?, ?, ?, ?, ?, 10, ?, 'active')";
            insert(connection, live, session, "manual", member, false, true, false, T0);
            insert(connection, live, session, "manual", member, false, false, true, T0);
            insert(connection, live, session, "geofenceAuto", member, true, false, false, T0);
            rejected(connection, live, session, "manual", member, true, true, false, T0);
            rejected(connection, live, session, "manual", member, true, true, true, T0);
            rejected(connection, live, session, "geofenceAuto", member, false, true, true, T0);
            rejected(connection, live, session, "geofenceAuto", member, false, false, false, T0);
            // A live speedhunt ping reaches several audiences.
            insert(connection, live, session, "speedhuntPing", member, true, true, true, T0);
        }
    }

    /** Which real and planned times a state has, and one use per role. */
    @Test
    void playingFieldsHaveTheTimesOfTheirState() throws Exception {
        try (Connection connection = source.getConnection()) {
            String field = "INSERT INTO tc_game_playing_fields (gamesessionid, geofenceid, geofencename, playeruse,"
                    + " state, showat, activeat, shownat, activatedat, appliessince, remindedat, revision)"
                    + " VALUES (?, ?, 'Zone', ?, ?, ?, ?, ?, ?, ?, ?, 1)";
            String geofences = "INSERT INTO tc_geofences (name, area) VALUES ('Zone', 'POLYGON ((1 1, 1 2, 2 2, 1 1))')";
            Instant later = T0.plusSeconds(60);
            long session = session(connection);
            long geofence = insert(connection, geofences);
            insert(connection, field, session, geofence, "applies", "hidden", T0, later, null, null, null, null);
            // One session at most uses a geofence.
            rejected(connection, field, session(connection), geofence, null, "hidden", null, null, null,
                    null, null, null);
            insert(connection, field, session, null, "sees", "shown", null, later, T0, null, null, T0);
            insert(connection, field, session, null, null, "active", null, null, T0, later, later, null);
            rejected(connection, field, session, null, "both", "hidden", null, null, null, null, null, null);
            rejected(connection, field, session, null, null, "planned", null, null, null, null, null, null);
            rejected(connection, field, session, null, null, "hidden", later, T0, null, null, null, null);
            rejected(connection, field, session, null, null, "hidden", null, null, T0, null, null, null);
            rejected(connection, field, session, null, null, "shown", null, null, null, null, null, null);
            rejected(connection, field, session, null, null, "shown", T0, null, T0, null, null, null);
            rejected(connection, field, session, null, null, "shown", null, null, T0, null, null, T0);
            rejected(connection, field, session, null, null, "active", null, null, null, T0, T0, null);
            rejected(connection, field, session, null, null, "active", null, null, T0, null, null, null);
            rejected(connection, field, session, null, null, "active", null, later, T0, T0, T0, null);
            rejected(connection, field, session, null, null, "active", null, null, T0, T0, null, null);
            rejected(connection, field, session, null, null, "shown", null, null, T0, null, T0, null);

            // Deleting the geofence in Traccar leaves the row, which the server then cleans up.
            execute(connection, "DELETE FROM tc_geofences WHERE id = ?", geofence);
            assertEquals(3, number(connection, "SELECT COUNT(*) FROM tc_game_playing_fields WHERE gamesessionid = ?"
                    + " AND geofenceid IS NULL", session));
            rejected(connection, "DELETE FROM tc_game_sessions WHERE id = ?", session);
        }
    }

    // Access and deletion -----------------------------------------------------------------------------------

    @Test
    void proximityGrantsGoWithTheirAccountOrTracker() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            int account = user(connection);
            int tracker = device(connection);
            long recipient = member(connection, session, "player", 1, account, null);
            long target = member(connection, session, "player", 2, null, tracker);
            String grant = "INSERT INTO tc_game_proximity_grants (gamesessionid, recipientmemberid, targetmemberid,"
                    + " episodeid, userid, deviceid, expiresat) VALUES (?, ?, ?, 'episode', ?, ?, ?)";
            insert(connection, grant, session, recipient, target, account, tracker, T0);
            rejected(connection, grant, session, recipient, target, account, tracker, T0);
            execute(connection, "DELETE FROM tc_users WHERE id = ?", account);
            assertEquals(0, number(connection,
                    "SELECT COUNT(*) FROM tc_game_proximity_grants WHERE gamesessionid = ?", session));
        }
    }

    @Test
    void proximityGrantsCarryAKnownPhase() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            int account = user(connection);
            int tracker = device(connection);
            long first = member(connection, session, "player", 1, account, tracker);
            long second = member(connection, session, "player", 2, null, null);
            String grant = "INSERT INTO tc_game_proximity_grants (gamesessionid, recipientmemberid, targetmemberid,"
                    + " episodeid, userid, deviceid, expiresat, phase, deadline, remainingseconds)"
                    + " VALUES (?, ?, ?, 'episode', ?, ?, ?, ?, ?, ?)";
            rejected(connection, grant, session, first, second, account, tracker, T0, "near", null, null);
            insert(connection, grant, session, first, second, account, tracker, T0, "paused", null, 30);
            // A grant written without a phase is close.
            insert(connection, "INSERT INTO tc_game_proximity_grants (gamesessionid, recipientmemberid,"
                    + " targetmemberid, episodeid, userid, deviceid, expiresat) VALUES (?, ?, ?, 'episode', ?, ?, ?)",
                    session, second, first, account, tracker, T0);
            assertEquals(1, number(connection, "SELECT COUNT(*) FROM tc_game_proximity_grants"
                    + " WHERE gamesessionid = ? AND phase = 'close' AND deadline IS NULL", session));
            assertEquals(30, number(connection, "SELECT remainingseconds FROM tc_game_proximity_grants"
                    + " WHERE gamesessionid = ? AND phase = 'paused'", session));
        }
    }

    @Test
    void monitoringRowsSayWhyAndBelongToAMemberOfTheirSession() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long other = session(connection);
            long outside = player(connection, session, 1);
            long stale = player(connection, session, 2);
            long member = player(connection, session, 3);
            String row = "INSERT INTO tc_game_monitoring_members (gamesessionid, memberid, outsidesince, liveat,"
                    + " location, lastfixat, expiresat) VALUES (?, ?, ?, ?, ?, ?, ?)";
            insert(connection, row, session, outside, T0, T0.plusSeconds(300), null, null, T0);
            insert(connection, row, session, stale, null, null, "stale", T0.minusSeconds(600), T0);
            // One row per member.
            rejected(connection, row, session, outside, null, null, "missing", null, T0);
            // Something to say: outside, a stale or missing location (or a hunters-inside count, below).
            rejected(connection, row, session, member, null, null, null, null, T0);
            rejected(connection, row, session, member, null, null, "late", null, T0);
            // The live ping follows the exit.
            rejected(connection, row, session, member, T0, T0.minusSeconds(1), null, null, T0);
            rejected(connection, row, session, member, null, T0, "missing", null, T0);
            // A fix time belongs to a stale or missing location.
            rejected(connection, row, session, member, T0, null, null, T0, T0);
            rejected(connection, row, session, member, T0, null, null, null, null);
            rejected(connection, row, other, member, T0, null, null, null, T0);
            insert(connection, row, session, member, T0, T0, "missing", null, T0);
            assertEquals(3, number(connection, "SELECT COUNT(*) FROM tc_game_monitoring_members"
                    + " WHERE gamesessionid = ?", session));
        }
    }

    @Test
    void monitoringRowsCountHuntersInsideWithTheirStartTime() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long none = player(connection, session, 1);
            long zero = player(connection, session, 2);
            long two = player(connection, session, 3);
            long member = player(connection, session, 4);
            String row = "INSERT INTO tc_game_monitoring_members (gamesessionid, memberid, outsidesince, location,"
                    + " expiresat, huntersinside, huntersinsidesince, huntersoutdated) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
            // A count alone is something to say (a watched holder inside the playing field), 0 included.
            insert(connection, row, session, none, T0, null, T0, null, null, null);
            insert(connection, row, session, zero, null, null, T0, 0, null, false);
            insert(connection, row, session, two, null, "stale", T0, 2, T0.minusSeconds(10), true);
            // Since when exactly while hunters are inside; 0 to 1000 of them.
            rejected(connection, row, session, member, null, null, T0, 1, null, false);
            rejected(connection, row, session, member, null, null, T0, 0, T0, false);
            rejected(connection, row, session, member, T0, null, T0, null, T0, null);
            rejected(connection, row, session, member, null, null, T0, -1, null, false);
            rejected(connection, row, session, member, null, null, T0, 1001, T0, false);
            // Still something to say.
            rejected(connection, row, session, member, null, null, T0, null, null, null);
            // Whether a hunter's location is old exactly with a count.
            rejected(connection, row, session, member, null, null, T0, 0, null, null);
            rejected(connection, row, session, member, null, "stale", T0, null, null, false);
            insert(connection, row, session, member, null, null, T0, 1000, T0, false);
            assertEquals(4, number(connection, "SELECT COUNT(*) FROM tc_game_monitoring_members"
                    + " WHERE gamesessionid = ?", session));
        }
    }

    @Test
    void sessionsAreDeletedChildrenFirst() throws Exception {
        try (Connection connection = source.getConnection()) {
            long session = session(connection);
            long member = player(connection, session, 1);
            int owner = user(connection);
            insert(connection, "INSERT INTO tc_drawings (ownerid, gamesessionid, type, geometry, color)"
                    + " VALUES (?, ?, 'line', 'LINESTRING (0 0, 1 1)', '#000000')", owner, session);
            rejected(connection, "DELETE FROM tc_game_sessions WHERE id = ?", session);
            execute(connection, "DELETE FROM tc_game_session_members WHERE id = ?", member);
            execute(connection, "DELETE FROM tc_game_sessions WHERE id = ?", session);
            assertEquals(0, number(connection, "SELECT COUNT(*) FROM tc_drawings WHERE ownerid = ?", owner));
        }
    }

    /** Links and share links from before the server derived them go with the upgrade, all others stay. */
    @Test
    void theUpgradeRemovesOldAccessToSessionsThatAreNotOpen() throws Exception {
        DataSource database = emptyDatabase();
        GameSchemaFixture.gameBefore(database, "tc_users-game-shares-delete");
        try (Connection connection = database.getConnection()) {
            long prepared = session(connection);
            long open = session(connection);
            execute(connection, "UPDATE tc_game_sessions SET phase = 'open', openedat = ? WHERE id = ?", T0, open);
            for (long session : List.of(prepared, open)) {
                String key = session == prepared ? "prepared" : "open";
                int tracker = device(connection);
                int copy = device(connection);
                int elsewhere = device(connection);
                long group = insert(connection, "INSERT INTO tc_groups (name) VALUES ('Players')");
                long field = insert(connection, "INSERT INTO tc_geofences (name, area) VALUES ('Field', 'CIRCLE')");
                int player = user(connection);
                int operator = user(connection);
                execute(connection, "UPDATE tc_users SET administrator = TRUE WHERE id = ?", operator);
                long member = member(connection, session, "player", 1, player, tracker);
                member(connection, session, "spectator", 1, operator, null);
                insert(connection, "INSERT INTO tc_game_mirrors (gamesessionid, deviceid, sourcememberid,"
                        + " destinationrole, state) VALUES (?, ?, ?, 'hunter', 'active')", session, copy, member);
                insert(connection, "INSERT INTO tc_game_session_groups (gamesessionid, groupid, purpose, state)"
                        + " VALUES (?, ?, 'player', 'active')", session, group);
                insert(connection, "INSERT INTO tc_game_playing_fields (gamesessionid, geofenceid, geofencename,"
                        + " state, revision) VALUES (?, ?, 'Field', 'hidden', 1)", session, field);
                for (int account : List.of(player, operator, user(connection))) {
                    for (int device : List.of(tracker, copy, elsewhere)) {
                        execute(connection, "INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", account,
                                device);
                    }
                    execute(connection, "INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)", account, group);
                    execute(connection, "INSERT INTO tc_user_geofence (userid, geofenceid) VALUES (?, ?)", account,
                            field);
                }
                for (long device : List.of(tracker, copy, elsewhere)) {
                    execute(connection, "INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)",
                            share(connection, key), device);
                }
                execute(connection, "INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)",
                        share(connection, key), group);
            }
        }
        GameSchemaFixture.apply(database, GameSchemaFixture.MASTER);
        try (Connection connection = database.getConnection()) {
            // Of each session the share of the device elsewhere stays.
            assertEquals(2, number(connection, "SELECT COUNT(*) FROM tc_users WHERE temporary = TRUE"));
            String links = "SELECT (SELECT COUNT(*) FROM tc_user_device l WHERE l.userid = m.userid) * 100"
                    + " + (SELECT COUNT(*) FROM tc_user_group l WHERE l.userid = m.userid) * 10"
                    + " + (SELECT COUNT(*) FROM tc_user_geofence l WHERE l.userid = m.userid)"
                    + " FROM tc_game_session_members m JOIN tc_game_sessions s ON s.id = m.gamesessionid"
                    + " WHERE s.phase = ? AND m.role = ?";
            assertEquals(100, number(connection, links, "prepared", "player"));
            assertEquals(311, number(connection, links, "prepared", "spectator"));
            assertEquals(311, number(connection, links, "open", "player"));
            // Two operators and two accounts outside the game keep all, one player keeps one device and one all.
            assertEquals(4 * 3 + 1 + 3 + 2, number(connection, "SELECT COUNT(*) FROM tc_user_device"));
        }
    }

    /** Device lists and passwords of the Tool go with the upgrade, their sessions stay and can be deleted. */
    @Test
    void theUpgradeDropsDeviceListsAndCredentials() throws Exception {
        DataSource database = emptyDatabase();
        GameSchemaFixture.gameBefore(database, "tc_game_device_lists-drop");
        List<String> dropped = List.of("tc_game_device_lists", "tc_game_session_credentials");
        long session;
        try (Connection connection = database.getConnection()) {
            session = session(connection);
            execute(connection, "INSERT INTO tc_game_device_lists (gamesessionid, revision, data, updatedat)"
                    + " VALUES (?, 1, '{}', ?)", session, T0);
            execute(connection, "INSERT INTO tc_game_session_credentials (gamesessionid, revision, ciphertext)"
                    + " VALUES (?, 1, 'x')", session);
        }
        GameSchemaFixture.apply(database, GameSchemaFixture.MASTER);
        try (Connection connection = database.getConnection()) {
            for (String table : dropped) {
                assertThrows(SQLException.class, () -> number(connection, "SELECT COUNT(*) FROM " + table), table);
            }
            assertEquals(1, execute(connection, "DELETE FROM tc_game_sessions WHERE id = ?", session));
        }
    }

    private static long share(Connection connection, String key) throws SQLException {
        return insert(connection, "INSERT INTO tc_users (name, email, hashedpassword, salt, temporary)"
                + " VALUES ('Share', ?, '', '', TRUE)", key + java.util.UUID.randomUUID());
    }

}
