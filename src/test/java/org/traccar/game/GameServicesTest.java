package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The step-2 services of game data model 2 (sessions, members, resource rows, ownership) and their transaction
 * helper, on the real changelogs. Runs on H2 ({@link GameServicesH2Test}) and, when a test server is configured, on
 * MySQL ({@link GameServicesMySqlTest}). The JVM runs in a non-UTC zone, so a leaked time zone conversion shows.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class GameServicesTest {

    private static final Instant T0 = Instant.parse("2026-01-15T12:00:00Z");
    private static final String GRANT = "INSERT INTO tc_game_proximity_grants (gamesessionid, recipientmemberid,"
            + " targetmemberid, episodeid, userid, deviceid, expiresat) VALUES (?, ?, ?, 'episode', ?, ?, ?)";

    private final ObjectMapper mapper = new ObjectMapper();
    private TimeZone zone;
    private DataSource source;
    private GameTransactions transactions;
    private GameSessionService sessions;
    private GameMemberService members;
    private GameSetupFixture setup;
    private GameOwnershipService ownership;

    /** A new database with the master changelog and model 2 applied. */
    protected abstract DataSource database() throws Exception;

    @BeforeAll
    void createServices() throws Exception {
        zone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
        source = database();
        transactions = new GameTransactions(source);
        sessions = new GameSessionService(transactions, mapper);
        members = new GameMemberService(transactions);
        setup = new GameSetupFixture(transactions, members, GamePublisher.NONE);
        ownership = new GameOwnershipService(transactions);
    }

    @AfterAll
    void restoreZone() {
        TimeZone.setDefault(zone);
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

    private long insert(String sql, Object... params) throws SQLException {
        try (Connection connection = source.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(statement, params);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0;
            }
        }
    }

    private int execute(String sql, Object... params) throws SQLException {
        try (Connection connection = source.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            return statement.executeUpdate();
        }
    }

    /** The first column of the first row, or -1 when it is NULL. */
    private long number(String sql, Object... params) throws SQLException {
        try (Connection connection = source.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next(), sql);
                long value = rows.getLong(1);
                return rows.wasNull() ? -1 : value;
            }
        }
    }

    private static int status(Executable executable) {
        WebApplicationException error = assertThrows(WebApplicationException.class, executable);
        return error.getResponse().getStatus();
    }

    private int user() throws SQLException {
        String name = "user-" + UUID.randomUUID();
        return (int) insert("INSERT INTO tc_users (name, email) VALUES (?, ?)", name, name);
    }

    private int device() throws SQLException {
        String name = "device-" + UUID.randomUUID();
        return (int) insert("INSERT INTO tc_devices (name, uniqueid) VALUES (?, ?)", name, name);
    }

    private int group() throws SQLException {
        return (int) insert("INSERT INTO tc_groups (name) VALUES (?)", "group-" + UUID.randomUUID());
    }

    /** Takes a geofence into a session, hidden and without a time. */
    private static final String PLAYING_FIELD = "INSERT INTO tc_game_playing_fields (gamesessionid, geofenceid,"
            + " geofencename, playeruse, state, revision) VALUES (?, ?, ?, 'applies', 'hidden', 1)";

    private int geofence() throws SQLException {
        return (int) insert("INSERT INTO tc_geofences (name, area) VALUES (?, 'CIRCLE (47 8, 100)')",
                "geofence-" + UUID.randomUUID());
    }

    private JsonNode settings(String value) throws Exception {
        return mapper.readTree("{\"value\": \"" + value + "\"}");
    }

    /** An open session without members. */
    private long session() throws Exception {
        long session = sessions.create("session-" + UUID.randomUUID(), 5, 1, settings("initial")).id();
        execute("UPDATE tc_game_sessions SET phase = 'open', openedat = createdat WHERE id = ?", session);
        return session;
    }

    private long revision(long session) throws Exception {
        return sessions.get(session).revision();
    }

    private GameMember plan(long session, String role) throws Exception {
        return setup.plan(session, role, role + " " + UUID.randomUUID().toString().substring(0, 8));
    }

    private long grants(long session) throws SQLException {
        return number("SELECT COUNT(*) FROM tc_game_proximity_grants WHERE gamesessionid = ?", session);
    }

    // Transactions ------------------------------------------------------------------------------------------

    @Test
    void transactionsLockTheSessionThenMemberStatesInAscendingOrder() throws Exception {
        long session = session();
        long other = session();
        long first = plan(session, "player").id();
        long second = plan(session, "supporter").id();
        long hunter = plan(session, "hunter").id();

        assertThrows(IllegalStateException.class, () -> transactions.write(transaction -> {
            return transaction.lockMemberStates(List.of(first));
        }));
        assertThrows(IllegalStateException.class, () -> transactions.write(transaction -> {
            transaction.lockSession(session);
            transaction.lockMemberStates(List.of(second));
            return transaction.lockMemberStates(List.of(first));
        }));
        assertThrows(IllegalStateException.class, () -> transactions.write(transaction -> {
            transaction.lockSession(session);
            return transaction.lockSession(other);
        }));
        assertThrows(IllegalStateException.class, () -> transactions.write(transaction -> {
            transaction.lockSession(session);
            return transaction.bumpMemberState(first);
        }));
        assertThrows(IllegalStateException.class, () -> transactions.read(transaction -> {
            return transaction.lockSession(session);
        }));
        assertEquals(404, status(() -> transactions.write(transaction -> transaction.lockSession(-1))));

        Map<Long, Long> locked = transactions.write(transaction -> {
            transaction.lockSession(session);
            Map<Long, Long> result = transaction.lockMemberStates(List.of(hunter, second, first));
            assertEquals(result, transaction.lockMemberStates(List.of(first, second)));
            return result;
        });
        assertEquals(Map.of(first, 1L, second, 1L), locked);
    }

    @Test
    void revisionsAdvanceOncePerTransaction() throws Exception {
        long session = session();
        long player = plan(session, "player").id();
        long hunter = plan(session, "hunter").id();
        long before = revision(session);

        transactions.write(transaction -> {
            transaction.lockSession(session);
            transaction.lockMemberStates(List.of(player, hunter));
            assertEquals(2L, transaction.bumpMemberState(player));
            assertEquals(2L, transaction.bumpMemberState(player));
            assertNull(transaction.bumpMemberState(hunter));
            assertEquals(before + 1, transaction.bumpSession());
            assertEquals(before + 1, transaction.bumpSession());
            return null;
        });

        assertEquals(before + 1, revision(session));
        assertEquals(2L, members.get(session, player).stateRevision());
        assertNull(members.get(session, hunter).stateRevision());
    }

    @Test
    void constraintViolationsRollBackAnswer409AndPublishNothing() throws Exception {
        long session = session();
        String taken = sessions.get(session).name();
        long before = revision(session);
        List<String> published = new ArrayList<>();

        assertEquals(409, status(() -> transactions.write(transaction -> {
            transaction.lockSession(session);
            transaction.bumpSession();
            transaction.afterCommit(() -> published.add("rolled back"));
            return transaction.insert("INSERT INTO tc_game_sessions (name, schemaversion, revision, createdat,"
                    + " updatedat) VALUES (?, 1, 1, ?, ?)", taken, transaction.now(), transaction.now());
        })));
        assertEquals(before, revision(session));
        assertTrue(published.isEmpty());

        transactions.write(transaction -> {
            transaction.afterCommit(() -> published.add("committed"));
            assertTrue(published.isEmpty());
            return null;
        });
        assertEquals(List.of("committed"), published);
    }

    // Sessions ----------------------------------------------------------------------------------------------

    @Test
    void createsSessionsWithUniqueNamesAndUtcTimestamps() throws Exception {
        String name = "session-" + UUID.randomUUID();
        GameSessionService.Session created = sessions.create(name, 5, 2, settings("a"));
        assertEquals(name, created.name());
        assertEquals(5, created.schemaVersion());
        assertEquals(1, created.revision());
        assertEquals(2, created.settings().schemaVersion());
        assertEquals(1, created.settings().revision());
        assertEquals(settings("a"), created.settings().settings());
        assertTrue(Duration.between(created.createdAt(), Instant.now()).abs().toMinutes() < 1,
                () -> "Stored time shifted: " + created.createdAt());
        assertEquals(created, sessions.get(created.id()));
        assertTrue(sessions.list().stream().anyMatch(summary -> summary.id() == created.id()
                && summary.name().equals(name) && summary.settingsRevision() == 1));

        assertEquals(409, status(() -> sessions.create(name, 5, 1, settings("b"))));
        assertEquals(400, status(() -> sessions.create("a/b", 5, 1, settings("b"))));
        assertEquals(400, status(() -> sessions.create(" ", 5, 1, settings("b"))));
        assertEquals(400, status(() -> sessions.create("valid-" + UUID.randomUUID(), 0, 1, settings("b"))));
        assertEquals(400, status(() -> sessions.create("valid-" + UUID.randomUUID(), 5, 1,
                mapper.readTree("[]"))));
        assertEquals(404, status(() -> sessions.get(-1)));
    }

    @Test
    void updatesSettingsWithTheExpectedRevision() throws Exception {
        long session = session();

        GameSessionService.Session updated = sessions.updateSettings(session, 1, 3, settings("second"));
        assertEquals(2, updated.settings().revision());
        assertEquals(3, updated.settings().schemaVersion());
        assertEquals(settings("second"), updated.settings().settings());
        assertEquals(2, updated.revision());

        assertEquals(updated, sessions.updateSettings(session, 1, 3, settings("second")));
        assertEquals(409, status(() -> sessions.updateSettings(session, 1, 3, settings("third"))));
        assertEquals(409, status(() -> sessions.updateSettings(session, 5, 3, settings("third"))));
        assertEquals(400, status(() -> sessions.updateSettings(session, 2, 3, mapper.readTree("1"))));
        assertEquals(3, sessions.updateSettings(session, 2, 3, settings("third")).settings().revision());
        assertEquals(3, revision(session));
    }

    /** Fills every session-scoped table for a session and returns its controller history row. */
    private long populate(long session) throws Exception {
        int account = user();
        int hunterAccount = user();
        int tracker = device();
        long player = plan(session, "player").id();
        setup.account(session, player, account);
        setup.tracker(session, player, tracker);
        long supporter = plan(session, "supporter").id();
        long hunter = plan(session, "hunter").id();
        setup.account(session, hunter, hunterAccount);
        plan(session, "spectator");
        setup.mirror(session, device(), player, "hunter", null);
        setup.group(session, group(), "player", null);
        insert(PLAYING_FIELD, session, geofence(), "Zone");

        insert("INSERT INTO tc_game_tracker_keys (gamesessionid, memberid, keyhash, kind, validfrom, activememberid)"
                + " VALUES (?, ?, ?, 'simulation', ?, ?)", session, player, UUID.randomUUID().toString(), T0,
                player);
        execute("INSERT INTO tc_game_app_status (memberid, gamesessionid, phoneid, checks, lastcontactat)"
                + " VALUES (?, ?, 'phone', '{}', ?)", player, session, T0);
        execute("INSERT INTO tc_game_session_access (gamesessionid, viewerrole, targetrole)"
                + " VALUES (?, 'player', 'hunter')", session);
        execute("INSERT INTO tc_game_resets (gamesessionid, resetid, positionid, eventid, createdat, finishedat)"
                + " VALUES (?, 'before', 0, 0, ?, ?)", session, T0, T0);
        execute("INSERT INTO tc_game_session_checkpoints (gamesessionid, component, schemaversion, revision, document,"
                + " updatedat) VALUES (?, 'monitoring', 1, 1, '{}', ?)", session, T0);
        execute("INSERT INTO tc_game_session_logs (gamesessionid, category, occurredat, message)"
                + " VALUES (?, 'game', ?, 'message')", session, T0);
        execute("INSERT INTO tc_game_timetables (gamesessionid, revision, enabled, updatedat)"
                + " VALUES (?, 1, TRUE, ?)", session, T0);
        execute("INSERT INTO tc_game_timetable_participants (gamesessionid, memberid, ordinal) VALUES (?, ?, 0)",
                session, player);
        long slot = insert("INSERT INTO tc_game_timetable_slots (gamesessionid, scheduledat, state, activeat)"
                + " VALUES (?, ?, 'scheduled', ?)", session, T0, T0);
        execute("INSERT INTO tc_game_timetable_entries (gamesessionid, slotid, memberid, content, status)"
                + " VALUES (?, ?, ?, '', 'scheduled')", session, slot, player);
        execute("INSERT INTO tc_game_timetable_changes (gamesessionid, changeid, requesthash, result, createdat)"
                + " VALUES (?, 'change-1', 'hash', '{}', ?)", session, T0);
        long request = insert("INSERT INTO tc_game_requests (gamesessionid, type, requestermemberid, requesterrole,"
                + " targetmemberid, parameters, status, createdat, updatedat)"
                + " VALUES (?, 'speedhunt', ?, 'hunter', ?, '{}', 'succeeded', ?, ?)",
                session, hunter, player, T0, T0);
        execute("INSERT INTO tc_game_jokers (gamesessionid, memberid, type, durationseconds, granted, used,"
                + " updatedat) VALUES (?, ?, 'break', 600, 1, 1, ?)", session, supporter, T0);
        execute("INSERT INTO tc_game_joker_pools (gamesessionid, type, granted, used, updatedat)"
                + " VALUES (?, 'speedhunt', 3, 1, ?)", session, T0);
        String reservation = "INSERT INTO tc_game_joker_reservations (gamesessionid, memberid, type, durationseconds,"
                + " requestid, status, overallocated, createdat, updatedat)"
                + " VALUES (?, ?, ?, ?, ?, 'reserved', FALSE, ?, ?)";
        long fake = insert(reservation, session, player, "fakePing", 0, request, T0, T0);
        long pool = insert(reservation, session, null, "speedhunt", 0, request, T0, T0);
        long pause = insert(reservation, session, supporter, "break", 600, null, T0, T0);
        execute("INSERT INTO tc_game_joker_ledger (gamesessionid, memberid, type, kind, quantity, requestid,"
                + " reservationid, occurredat) VALUES (?, NULL, 'speedhunt', 'use', 1, ?, ?, ?)",
                session, request, pool, T0);
        execute("INSERT INTO tc_game_catches (gamesessionid, memberid, caughtat, activememberid) VALUES (?, ?, ?, ?)",
                session, supporter, T0, supporter);
        long run = insert("INSERT INTO tc_game_speedhunts (gamesessionid, targetmemberid, startedat, requestid,"
                + " reservationid, activememberid) VALUES (?, ?, ?, ?, ?, ?)", session, player, T0, request, pool, player);
        execute("INSERT INTO tc_game_fake_ping_plans (reservationid, gamesessionid, memberid, latitude, longitude,"
                + " pingnumber, boundrunid) VALUES (?, ?, ?, 47.0, 8.0, 1, ?)", fake, session, player, run);
        long ping = insert("INSERT INTO tc_game_speedhunt_pings (gamesessionid, runid, number, mode, source, sentat,"
                + " requestid, fakeplanid) VALUES (?, ?, 1, 'live', 'jokerFake', ?, ?, ?)",
                session, run, T0, request, fake);
        long live = insert("INSERT INTO tc_game_live_uploads (gamesessionid, purpose, sourcememberid, pingid, tohunters,"
                + " toplayers, tosupporters, intervalseconds, startedat, state, requestid,"
                + " reservationid) VALUES (?, 'speedhuntPing', ?, ?, TRUE, FALSE, FALSE, 10, ?, 'active', ?, ?)",
                session, player, ping, T0, request, pool);
        execute("INSERT INTO tc_game_sent_positions (gamesessionid, sourcememberid, destinationrole, path,"
                + " liveuploadid, latitude, longitude, fixtime, sentat)"
                + " VALUES (?, ?, 'hunter', 'speedhunt', ?, 47.0, 8.0, ?, ?)", session, player, live, T0, T0);
        execute("INSERT INTO tc_game_run_periods (gamesessionid, startedat, stoppedat) VALUES (?, ?, ?)", session,
                T0.minusSeconds(600), T0);
        long ride = insert("INSERT INTO tc_game_transport_entries (gamesessionid, memberid, type, enteredat,"
                + " clientkey, createdby, revision, openmemberid) VALUES (?, ?, 'taxi', ?, 'tap', 'member', 1, ?)",
                session, player, T0.minusSeconds(60), player);
        execute("INSERT INTO tc_game_transport_violations (gamesessionid, memberid, type, entryid, scope, unit, used,"
                + " allowed, cause, decision, state, liveuploadid, occurredat)"
                + " VALUES (?, ?, 'taxi', ?, 'game', 'rides', 1, 0, 'enter', 'automatic', 'penalized', ?, ?)",
                session, player, ride, live, T0);
        execute("INSERT INTO tc_game_relays (gamesessionid, recipientmemberid, deliveredat, hunters, requestid,"
                + " reservationid) VALUES (?, ?, ?, 2, ?, ?)", session, supporter, T0, request, pause);
        execute("INSERT INTO tc_game_breaks (gamesessionid, memberid, state, plannedstart, durationseconds, plannedby,"
                + " reservationid) VALUES (?, ?, 'planned', ?, 600, 'participant', ?)", session, supporter, T0, pause);
        long proximity = insert(reservation, session, player, "hunterProximity", 900, null, T0, T0);
        execute("INSERT INTO tc_game_hunter_proximity (gamesessionid, memberid, state, startedat, deadline,"
                + " durationseconds, reservationid, activememberid) VALUES (?, ?, 'active', ?, ?, 900, ?, ?)",
                session, player, T0, T0.plusSeconds(900), proximity, player);
        execute("INSERT INTO tc_game_notification_state (gamesessionid, generation, revision) VALUES (?, 'g1', 1)",
                session);
        execute("INSERT INTO tc_game_notifications (gamesessionid, generation, alertid, type, audience,"
                + " recipientmemberid, sourcememberid, occurredat, timezone, message, createdat)"
                + " VALUES (?, 'g1', 'a1', 'playerCaught', 'member', ?, ?, ?, 'UTC', 'message', ?)",
                session, hunter, supporter, T0, T0);
        execute("INSERT INTO tc_game_proximity_state (gamesessionid, revision, contenthash, updatedat)"
                + " VALUES (?, 1, 'hash', ?)", session, T0);
        execute(GRANT, session, hunter, player, hunterAccount, tracker, T0);
        execute("INSERT INTO tc_game_proximity_circles (gamesessionid, circleid, latitude, longitude, diametermeters,"
                + " expiresat) VALUES (?, 'c1', 47.0, 8.0, 100, ?)", session, T0);
        execute("INSERT INTO tc_game_proximity_circle_members (gamesessionid, circleid, memberid) VALUES (?, 'c1', ?)",
                session, player);
        execute("INSERT INTO tc_game_monitoring_members (gamesessionid, memberid, outsidesince, expiresat)"
                + " VALUES (?, ?, ?, ?)", session, player, T0, T0);
        long delivery = insert("INSERT INTO tc_game_deliveries (gamesessionid, deliveryid, epoch, requesthash,"
                + " outcome, createdat) VALUES (?, ?, 1, 'hash', '{}', ?)", session, UUID.randomUUID().toString(), T0);
        execute("INSERT INTO tc_game_push_outbox (deliveryrowid, gamesessionid, recipientmemberid, userid,"
                + " notificator, subject, message, status, createdat)"
                + " VALUES (?, ?, ?, ?, 'traccar', 'subject', 'message', 'queued', ?)",
                delivery, session, player, account, T0);
        execute("INSERT INTO tc_drawings (ownerid, gamesessionid, type, geometry, color)"
                + " VALUES (?, ?, 'line', 'LINESTRING (0 0, 1 1)', '#000000')", account, session);
        execute("INSERT INTO tc_game_session_state (gamesessionid, state, changedat) VALUES (?, 'stopped', ?)",
                session, T0);
        return insert("INSERT INTO tc_game_controller_history (epoch, event, gamesessionid, occurredat)"
                + " VALUES (1, 'gameStopped', ?, ?)", session, T0);
    }

    private long rows(String table, long session) throws SQLException {
        return number("SELECT COUNT(*) FROM " + table + " WHERE gamesessionid = ?", session);
    }

    @Test
    void deletesEveryRowOfAFullyPopulatedSession() throws Exception {
        long deleted = session();
        long kept = session();
        long history = populate(deleted);
        populate(kept);
        for (String table : GameSessionRepository.DELETE_ORDER) {
            assertTrue(rows(table, deleted) > 0, table);
        }
        long users = number("SELECT COUNT(*) FROM tc_users");

        sessions.delete(deleted);

        for (String table : GameSessionRepository.DELETE_ORDER) {
            assertEquals(0, rows(table, deleted), table);
            assertTrue(rows(table, kept) > 0, table);
        }
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_sessions WHERE id = ?", deleted));
        assertEquals(0, rows("tc_drawings", deleted));
        assertEquals(1, rows("tc_drawings", kept));
        assertEquals(-1, number("SELECT gamesessionid FROM tc_game_controller_history WHERE id = ?", history));
        assertEquals(users, number("SELECT COUNT(*) FROM tc_users"));
        assertEquals(404, status(() -> sessions.delete(deleted)));
        assertNotNull(sessions.get(kept));
    }

    /** What a game reset leaves alone: configuration, members, resources, playing fields, the timetable, the log and deliveries. */
    private static final Set<String> RESET_KEEPS = Set.of("tc_game_push_outbox", "tc_game_deliveries",
            "tc_game_member_state", "tc_game_joker_pools", "tc_game_jokers", "tc_game_timetable_entries",
            "tc_game_timetable_slots", "tc_game_timetable_participants", "tc_game_timetable_changes",
            "tc_game_timetables", "tc_game_notification_state", "tc_game_proximity_state", "tc_game_mirrors",
            "tc_game_session_groups", "tc_game_playing_fields", "tc_game_session_members",
            "tc_game_member_accounts", "tc_game_tracker_keys", "tc_game_app_status", "tc_game_resets",
            "tc_game_session_access", "tc_game_session_logs", "tc_game_session_state", "tc_game_session_settings");

    @Test
    void aResetEmptiesTheGameRecordsOfAFullyPopulatedSession() throws Exception {
        long reset = session();
        long other = session();
        populate(reset);
        populate(other);
        execute("INSERT INTO tc_game_joker_ledger (gamesessionid, memberid, type, kind, quantity, occurredat)"
                + " VALUES (?, NULL, 'speedhunt', 'grant', 3, ?)", reset, T0);
        java.util.Map<String, Long> before = new java.util.HashMap<>();
        for (String table : RESET_KEEPS) {
            before.put(table, rows(table, reset));
        }
        GameResetService resets = new GameResetService(transactions,
                new GameProximityService(transactions, GamePublisher.NONE), GamePublisher.NONE);
        String generation = UUID.randomUUID().toString();

        assertEquals(generation, resets.reset(reset, generation, user()).notifications().generation());

        for (String table : GameSessionRepository.DELETE_ORDER) {
            if (table.equals("tc_game_joker_ledger")) {
                assertEquals(1, rows(table, reset));
            } else if (Set.of("tc_game_session_logs", "tc_game_resets").contains(table)) {
                assertEquals(before.get(table) + 1, rows(table, reset));
            } else {
                assertEquals(before.getOrDefault(table, 0L), rows(table, reset), table);
            }
            assertTrue(rows(table, other) > 0, table);
        }
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_joker_ledger WHERE gamesessionid = ? AND kind = 'grant'",
                reset));
        // Granted jokers stay and are unused again; the other session keeps its uses.
        for (String table : List.of("tc_game_jokers", "tc_game_joker_pools")) {
            String sum = "SELECT SUM(%s) FROM " + table + " WHERE gamesessionid = ?";
            assertEquals(0, number(sum.formatted("used"), reset), table);
            assertEquals(number(sum.formatted("granted"), other), number(sum.formatted("granted"), reset), table);
            assertTrue(number(sum.formatted("used"), other) > 0, table);
        }
    }

    /** A new session-scoped table must be sorted into what a reset deletes or keeps. */
    @Test
    void aResetDecidesAboutEverySessionScopedTable() {
        Set<String> decided = new TreeSet<>(GameResetService.RESET_ORDER);
        decided.addAll(RESET_KEEPS);
        // Emptied by the services that own them.
        decided.addAll(Set.of("tc_game_notifications", "tc_game_proximity_circle_members", "tc_game_proximity_circles",
                "tc_game_proximity_grants", "tc_game_monitoring_members"));
        assertEquals(new TreeSet<>(GameSessionRepository.DELETE_ORDER), decided);
    }

    @Test
    void theDeleteOrderCoversEverySessionScopedTable() throws Exception {
        Set<String> scoped = new TreeSet<>();
        try (Connection connection = source.getConnection()) {
            DatabaseMetaData metadata = connection.getMetaData();
            try (ResultSet columns = metadata.getColumns(connection.getCatalog(), connection.getSchema(), "%", "%")) {
                while (columns.next()) {
                    String table = columns.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
                    if (columns.getString("COLUMN_NAME").equalsIgnoreCase("gamesessionid")) {
                        scoped.add(table);
                    }
                }
            }
        }
        // These follow their foreign keys: drawings cascade, the controller history clears the reference.
        scoped.removeAll(Set.of("tc_drawings", "tc_game_controller_history"));
        assertEquals(scoped, new TreeSet<>(GameSessionRepository.DELETE_ORDER));
        assertEquals(GameSessionRepository.DELETE_ORDER.size(),
                new HashSet<>(GameSessionRepository.DELETE_ORDER).size());
    }

    // Members -----------------------------------------------------------------------------------------------

    @Test
    void anotherPersonOrTrackerRevokesGrantsAndAdvancesRevisions() throws Exception {
        long session = session();
        GameMember first = setup.add(session, "player", "First", (long) user());
        GameMember second = setup.add(session, "supporter", "Second", (long) user());
        GameMember hunter = setup.add(session, "hunter", "Hunter", (long) user());
        execute("INSERT INTO tc_game_proximity_state (gamesessionid, revision, contenthash, updatedat)"
                + " VALUES (?, 5, 'hash', ?)", session, T0);
        execute(GRANT, session, first.id(), second.id(), first.userId(), second.trackerId(), T0);
        execute(GRANT, session, second.id(), first.id(), second.userId(), first.trackerId(), T0);
        execute(GRANT, session, hunter.id(), second.id(), hunter.userId(), second.trackerId(), T0);
        long sessionBefore = revision(session);
        long firstBefore = members.get(session, first.id()).stateRevision();
        long secondBefore = members.get(session, second.id()).stateRevision();

        // A tracker that was deleted in Traccar is made again.
        execute("DELETE FROM tc_devices WHERE id = ?", first.trackerId());
        setup.change(session, places -> places);
        GameMember rebound = members.get(session, first.id());
        assertNotNull(rebound.trackerId());
        assertNotEquals(first.trackerId(), rebound.trackerId());
        assertEquals(firstBefore + 1, rebound.stateRevision());
        assertEquals(secondBefore, members.get(session, second.id()).stateRevision());
        assertEquals(sessionBefore + 1, revision(session));
        assertEquals(1, grants(session));
        assertEquals(6, number("SELECT revision FROM tc_game_proximity_state WHERE gamesessionid = ?", session));

        setup.change(session, places -> places);
        assertEquals(rebound, members.get(session, first.id()));

        GameMember unbound = setup.person(session, first.id(), null);
        assertNull(unbound.userId());
        assertEquals(firstBefore + 2, unbound.stateRevision());
        assertEquals(1, grants(session));
        assertEquals(6, number("SELECT revision FROM tc_game_proximity_state WHERE gamesessionid = ?", session));

        GameMember hunterRebound = setup.person(session, hunter.id(), (long) user());
        assertNull(hunterRebound.stateRevision());
        assertEquals(0, grants(session));
        assertEquals(7, number("SELECT revision FROM tc_game_proximity_state WHERE gamesessionid = ?", session));
    }

    @Test
    void changesOfPeopleTellTheSessionAndBothAccountsAfterCommit() throws Exception {
        var publisher = new GameTestBase.RecordingPublisher();
        var published = new GameSetupFixture(transactions, new GameMemberService(transactions, Set.of(), publisher),
                publisher);
        var settings = new GameSessionService(transactions, mapper, publisher);
        long session = session();
        int oldAccount = user();
        int newAccount = user();
        GameMember player = published.add(session, "player", "Player", (long) oldAccount);
        GameMember supporter = published.add(session, "supporter", "Supporter", (long) user());
        long supporterAccount = supporter.userId();
        execute(GRANT, session, supporter.id(), player.id(), supporterAccount, player.trackerId(),
                T0.plusSeconds(3600));
        publisher.clear();

        // Another person: the session's members, the account it had and the one it has now read their status again;
        // the revoked grant's recipient has its device access recomputed.
        published.person(session, player.id(), (long) newAccount);
        assertEquals(List.of(new GamePublisher.Invalidation(session, GamePublisher.STATUS, null)),
                publisher.topic(GamePublisher.STATUS));
        assertEquals(Collections.nCopies(2, Set.of((long) oldAccount, (long) newAccount)), publisher.accounts);
        assertEquals(List.of(GamePublisher.STATUS, GamePublisher.DRAWINGS), publisher.accountTopics);
        assertEquals(List.of(Set.of(supporterAccount)), publisher.proximityAccess);
        assertEquals(1, publisher.topic(GamePublisher.PROXIMITY).size());

        // A refused change publishes nothing.
        publisher.clear();
        assertThrows(GameSetup.Rejected.class, () -> published.person(session, player.id(), supporterAccount));
        assertTrue(publisher.invalidations.isEmpty());
        assertTrue(publisher.accounts.isEmpty());

        // Retiring tells the account it no longer takes part; settings change everybody's status.
        published.retire(session, player.id());
        assertEquals(Collections.nCopies(2, Set.of((long) newAccount)), publisher.accounts);
        publisher.clear();
        settings.updateSettings(session, 1, 1, mapper.readTree("{\"game_settings\": {}}"));
        assertEquals(List.of(new GamePublisher.Invalidation(session, GamePublisher.STATUS, null)),
                publisher.topic(GamePublisher.STATUS));

        // Deleting the session tells its remaining accounts.
        publisher.clear();
        settings.delete(session);
        assertEquals(Collections.nCopies(2, Set.of(supporterAccount)), publisher.accounts);
        // It is closed before its trackers go.
        assertEquals(Collections.nCopies(2, GameSessionService.SESSIONS_INVALIDATION), publisher.operatorTopics);
    }

    @Test
    void bindingHooksRunInsideTheTransactionOfTheSetup() throws Exception {
        long session = session();
        int account = user();
        GameMember player = setup.add(session, "player", "Player", (long) account);
        GameMember target = setup.add(session, "player", "Target", null);
        execute(GRANT, session, player.id(), target.id(), account, target.trackerId(), T0);
        long before = revision(session);
        Long state = members.get(session, player.id()).stateRevision();

        List<String> seen = new ArrayList<>();
        var recording = new GameSetupFixture(transactions, new GameMemberService(transactions,
                Set.of((transaction, old, current) -> {
                    seen.add(old.userId() + " -> " + current.userId() + " " + current.state());
                    assertEquals(0, transaction.first("SELECT COUNT(*) FROM tc_game_proximity_grants"
                            + " WHERE gamesessionid = ?", rows -> rows.getLong(1), session).orElseThrow());
                })), GamePublisher.NONE);
        var failing = new GameSetupFixture(transactions, new GameMemberService(transactions,
                Set.of((transaction, old, current) -> {
                    throw new IllegalStateException("Hook failed");
                })), GamePublisher.NONE);

        assertThrows(IllegalStateException.class, () -> failing.person(session, player.id(), null));
        assertEquals(Long.valueOf(account), members.get(session, player.id()).userId());
        assertEquals(1, grants(session));
        assertEquals(before, revision(session));
        assertEquals(state, members.get(session, player.id()).stateRevision());

        recording.person(session, player.id(), null);
        assertEquals(List.of(account + " -> null active"), seen);
        recording.retire(session, target.id());
        assertEquals(List.of(account + " -> null active", "null -> null retired"), seen);
        assertEquals(before + 2, revision(session));
    }

    @Test
    void retiringClearsTheAccountAndKeepsTheMemberWithItsTracker() throws Exception {
        long session = session();
        int account = user();
        GameMember player = setup.add(session, "player", "Player", (long) account);
        GameMember other = setup.add(session, "player", "Other", null);
        execute(GRANT, session, other.id(), player.id(), user(), player.trackerId(), T0);
        long before = revision(session);
        long state = members.get(session, player.id()).stateRevision();

        GameMember retired = setup.retire(session, player.id());
        assertEquals(GameMember.RETIRED, retired.state());
        assertNotNull(retired.retiredAt());
        assertNull(retired.userId());
        assertEquals(player.trackerId(), retired.trackerId());
        assertNull(retired.activeTrackerId());
        assertEquals(state + 1, retired.stateRevision());
        assertEquals(0, grants(session));
        assertEquals(before + 1, revision(session));

        // The account is free for another member; the retired one stays as it is.
        assertEquals(Long.valueOf(account), setup.person(session, other.id(), (long) account).userId());
        assertEquals(retired, members.get(session, player.id()));
        assertThrows(GameSetup.Rejected.class, () -> setup.change(session, places -> {
            places.add(new GameSetup.Place(player.id(), "player", player.number(), "Player", null));
            return places;
        }));
    }

    @Test
    void looksUpMembershipByAccount() throws Exception {
        long session = session();
        int account = user();
        int tracker = device();
        plan(session, "hunter");
        GameMember hunter = setup.plan(session, "hunter", "Hunter Two");
        setup.account(session, hunter.id(), account);
        setup.tracker(session, hunter.id(), tracker);

        assertEquals(new GameMemberService.Membership(session, hunter.id(), "hunter", 2, (long) tracker, "Hunter Two"),
                members.membership(account));
        int stranger = user();
        assertTrue(members.find(stranger).isEmpty());
        assertThrows(ForbiddenException.class, () -> members.membership(stranger));

        setup.retire(session, hunter.id());
        assertTrue(members.find(account).isEmpty());
    }

    // Ownership ---------------------------------------------------------------------------------------------

    @Test
    void ownershipCoversBindingsAndResourceRowsIncludingRetiringOnes() throws Exception {
        long first = session();
        long second = session();
        int account = user();
        int tracker = device();
        int mirrorDevice = device();
        int ownedGroup = group();
        int ownedGeofence = geofence();
        GameMember player = plan(first, "player");
        GameMember elsewhere = plan(second, "player");
        setup.account(first, player.id(), account);
        setup.tracker(first, player.id(), tracker);
        setup.tracker(second, elsewhere.id(), tracker);
        GameResource.Mirror mirror = setup.mirror(first, mirrorDevice, player.id(), "hunter", null);
        GameResource.Group group = setup.group(first, ownedGroup, "player", null);
        insert(PLAYING_FIELD, first, ownedGeofence, "Zone");
        setup.retiring(GameResource.Kind.GROUP, first, group.id());
        setup.retiring(GameResource.Kind.MIRROR, first, mirror.id());
        int unrelated = device();

        GameOwnershipService.Owned owned = ownership.owned();
        assertTrue(owned.any());
        assertTrue(owned.devices().containsAll(Set.of((long) tracker, (long) mirrorDevice)));
        assertFalse(owned.devices().contains((long) unrelated));
        assertTrue(owned.users().contains((long) account));
        assertTrue(owned.groups().contains((long) ownedGroup));
        assertFalse(owned.geofences().contains((long) ownedGeofence));

        // A hidden field is anybody's to edit until a time is planned for it.
        for (String planned : List.of("showat = NULL, activeat = ?", "showat = ?, activeat = NULL",
                "showat = NULL, activeat = NULL, state = 'shown', shownat = ?",
                "state = 'active', activatedat = ?, appliessince = shownat")) {
            execute("UPDATE tc_game_playing_fields SET " + planned + " WHERE geofenceid = ?", T0, ownedGeofence);
            assertTrue(ownership.owned().geofences().contains((long) ownedGeofence), planned);
        }

        execute("DELETE FROM tc_game_session_groups WHERE id = ?", group.id());
        setup.retire(first, player.id());
        owned = ownership.owned();
        assertFalse(owned.groups().contains((long) ownedGroup));
        assertFalse(owned.users().contains((long) account));
        assertTrue(owned.devices().contains((long) tracker));
        assertTrue(owned.devices().contains((long) mirrorDevice));

        // The retired member keeps the tracker, so it stays owned until its session is deleted.
        setup.untracked(second, elsewhere.id());
        assertTrue(ownership.owned().devices().contains((long) tracker));
        sessions.delete(first);
        execute("DELETE FROM tc_geofences WHERE id = ?", ownedGeofence);
        owned = ownership.owned();
        assertFalse(owned.devices().contains((long) tracker));
        assertFalse(owned.geofences().contains((long) ownedGeofence));
    }

}
