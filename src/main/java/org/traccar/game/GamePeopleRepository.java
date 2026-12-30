package org.traccar.game;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** The rows of people ({@code tc_game_people}) with their Traccar accounts, and of invitations. */
final class GamePeopleRepository {

    /** A person; {@code id} is the ID of the account. */
    record Person(long id, String name, boolean blocked, boolean administrator, Instant createdAt,
                  Instant signInsFrom) {
    }

    /** An invitation, or a password code of {@code userId}. */
    record Invitation(long id, String kind, Long userId, String personName, int uses, int maxUses, Instant expiresAt,
                      Instant revokedAt, Instant createdAt, Long createdBy) {
    }

    private static final String PEOPLE = "SELECT p.userid, u.name, u.disabled, u.administrator, p.createdat,"
            + " p.signinsfrom FROM tc_game_people p JOIN tc_users u ON u.id = p.userid";

    private static final String INVITATIONS = "SELECT i.id, i.kind, i.userid, u.name, i.uses, i.maxuses, i.expiresat,"
            + " i.revokedat, i.createdat, i.createdby FROM tc_game_invitations i"
            + " LEFT JOIN tc_users u ON u.id = i.userid";

    /** What Traccar Tool gave the accounts it created: how the map and the reports look at first. */
    private static final String ATTRIBUTES = "{\"activeMapStyles\":"
            + "\"locationIqStreets,openFreeMap,googleRoad,googleSatellite\",\"positionItems\":\"speed,deviceTime\","
            + "\"mapCluster\":false,\"speedUnit\":\"kmh\"}";

    private GamePeopleRepository() {
    }

    private static Person person(ResultSet rows) throws SQLException {
        return new Person(rows.getLong("userid"), rows.getString("name"), rows.getBoolean("disabled"),
                rows.getBoolean("administrator"), GameTime.get(rows, "createdat"), GameTime.get(rows, "signinsfrom"));
    }

    private static Invitation invitation(ResultSet rows) throws SQLException {
        return new Invitation(rows.getLong("id"), rows.getString("kind"), GameTransaction.longOrNull(rows, "userid"),
                rows.getString("name"), rows.getInt("uses"), rows.getInt("maxuses"),
                GameTime.get(rows, "expiresat"), GameTime.get(rows, "revokedat"), GameTime.get(rows, "createdat"),
                GameTransaction.longOrNull(rows, "createdby"));
    }

    // People ------------------------------------------------------------------------------------------------

    static List<Person> list(GameTransaction transaction) throws SQLException {
        return transaction.list(PEOPLE + " ORDER BY LOWER(u.name), p.userid", GamePeopleRepository::person);
    }

    /**
     * Locks a person with the account, before any invitation row. Who changes a person or makes one a member holds
     * this lock, so a person cannot be deleted or blocked in between.
     */
    static Optional<Person> lock(GameTransaction transaction, long userId) throws SQLException {
        return transaction.first(PEOPLE + " WHERE p.userid = ? FOR UPDATE", GamePeopleRepository::person, userId);
    }

    static Map<Long, Long> signInsFrom(GameTransaction transaction) throws SQLException {
        Map<Long, Long> result = new HashMap<>();
        transaction.list("SELECT userid, signinsfrom FROM tc_game_people", rows -> result.put(
                rows.getLong("userid"), GameTime.get(rows, "signinsfrom").toEpochMilli()));
        return result;
    }

    /** The sessions in which each account is an active member, by account. */
    static Map<Long, List<GamePeopleService.Session>> sessions(GameTransaction transaction) throws SQLException {
        Map<Long, List<GamePeopleService.Session>> result = new HashMap<>();
        transaction.list("SELECT m.userid, s.id, s.name, s.phase, m.role, m.number FROM tc_game_session_members m"
                + " JOIN tc_game_sessions s ON s.id = m.gamesessionid"
                + " WHERE m.state = 'active' AND m.userid IS NOT NULL ORDER BY s.name, s.id",
                rows -> result.computeIfAbsent(rows.getLong("userid"), ignored -> new ArrayList<>())
                        .add(new GamePeopleService.Session(rows.getLong("id"), rows.getString("name"),
                                rows.getString("phase"), rows.getString("role"), rows.getInt("number"))));
        return result;
    }

    /** Whether somebody, person or not, signs in with this name. Compares as {@code LoginService} does. */
    static boolean nameTaken(GameTransaction transaction, String name, long except) throws SQLException {
        String lower = name.toLowerCase(Locale.ROOT);
        return transaction.exists("SELECT id FROM tc_users WHERE (LOWER(email) = ? OR LOWER(login) = ?) AND id <> ?",
                lower, lower, except);
    }

    /** Inserts the account of a person: one that may look at the map and change nothing in Traccar. */
    static long insertAccount(GameTransaction transaction, String name, String hash, String salt)
            throws SQLException {
        return transaction.insert("INSERT INTO tc_users (name, email, hashedpassword, salt, administrator, readonly,"
                + " devicereadonly, fixedemail, disabled, temporary, devicelimit, userlimit, attributes)"
                + " VALUES (?, ?, ?, ?, FALSE, TRUE, TRUE, TRUE, FALSE, FALSE, 0, 0, ?)",
                name, name, hash, salt, ATTRIBUTES);
    }

    static void insert(GameTransaction transaction, long userId, Long createdBy) throws SQLException {
        transaction.update("INSERT INTO tc_game_people (userid, createdat, createdby, signinsfrom)"
                + " VALUES (?, ?, ?, ?)", userId, transaction.now(), createdBy, transaction.now());
    }

    static void rename(GameTransaction transaction, long userId, String name) throws SQLException {
        transaction.update("UPDATE tc_users SET name = ?, email = ? WHERE id = ?", name, name, userId);
    }

    static void setPassword(GameTransaction transaction, long userId, String hash, String salt)
            throws SQLException {
        transaction.update("UPDATE tc_users SET hashedpassword = ?, salt = ? WHERE id = ?", hash, salt, userId);
    }

    static void setBlocked(GameTransaction transaction, long userId, boolean blocked) throws SQLException {
        transaction.update("UPDATE tc_users SET disabled = ? WHERE id = ?", blocked, userId);
    }

    /** Ends all sign-ins of a locked person and returns the new value, which is always a later one. */
    static Instant endSignIns(GameTransaction transaction, Person person) throws SQLException {
        Instant next = person.signInsFrom().plusMillis(1);
        Instant from = transaction.now().isAfter(next) ? transaction.now() : next;
        transaction.update("UPDATE tc_game_people SET signinsfrom = ? WHERE userid = ?", from, person.id());
        return from;
    }

    /** Deletes the account; its person row, invitations and links go with it. */
    static void delete(GameTransaction transaction, long userId) throws SQLException {
        transaction.update("DELETE FROM tc_users WHERE id = ?", userId);
    }

    // Invitations -------------------------------------------------------------------------------------------

    static List<Invitation> invitations(GameTransaction transaction) throws SQLException {
        return transaction.list(INVITATIONS + " ORDER BY i.id DESC", GamePeopleRepository::invitation);
    }

    static Optional<Invitation> invitation(GameTransaction transaction, String codeHash) throws SQLException {
        return transaction.first(INVITATIONS + " WHERE i.codehash = ?", GamePeopleRepository::invitation, codeHash);
    }

    /** Locks an invitation and answers its uses and whether it was revoked, as they are now. */
    static Optional<Invitation> lock(GameTransaction transaction, Invitation invitation) throws SQLException {
        return transaction.first("SELECT uses, revokedat FROM tc_game_invitations WHERE id = ? FOR UPDATE",
                rows -> new Invitation(invitation.id(), invitation.kind(), invitation.userId(),
                        invitation.personName(), rows.getInt("uses"), invitation.maxUses(), invitation.expiresAt(),
                        GameTime.get(rows, "revokedat"), invitation.createdAt(), invitation.createdBy()),
                invitation.id());
    }

    static long insertInvitation(GameTransaction transaction, String codeHash, String kind, Long userId, int maxUses,
                                 Instant expiresAt, Long createdBy) throws SQLException {
        return transaction.insert("INSERT INTO tc_game_invitations (codehash, kind, userid, uses, maxuses, expiresat,"
                + " createdat, createdby) VALUES (?, ?, ?, 0, ?, ?, ?, ?)", codeHash, kind, userId, maxUses,
                expiresAt, transaction.now(), createdBy);
    }

    static void use(GameTransaction transaction, long id) throws SQLException {
        transaction.update("UPDATE tc_game_invitations SET uses = uses + 1 WHERE id = ?", id);
    }

    /** Revokes an invitation; one that was revoked before keeps its time. False when there is none. */
    static boolean revoke(GameTransaction transaction, long id) throws SQLException {
        return transaction.update("UPDATE tc_game_invitations SET revokedat = COALESCE(revokedat, ?) WHERE id = ?",
                transaction.now(), id) > 0;
    }

    /** Revokes the password codes of a person that can still be used. */
    static void revokePasswordCodes(GameTransaction transaction, long userId) throws SQLException {
        transaction.update("UPDATE tc_game_invitations SET revokedat = ? WHERE userid = ? AND uses = 0"
                + " AND revokedat IS NULL", transaction.now(), userId);
    }

    static boolean registrationOpen(GameTransaction transaction) throws SQLException {
        return transaction.exists("SELECT id FROM tc_servers WHERE registration = TRUE");
    }

}
