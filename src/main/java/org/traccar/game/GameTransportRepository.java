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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Rides and building visits (tc_game_transport_entries), exceeded limits (tc_game_transport_violations) and the limit
 * jokers in tc_game_jokers. The marker column {@code openmemberid} allows one open entry per member.
 */
public final class GameTransportRepository {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String ENTRIES = "SELECT id, memberid, type, enteredat, leftat, stations, createdby,"
            + " changedby, changedat, revision, endwarnedat, stationsremindedat, openremindedat"
            + " FROM tc_game_transport_entries";
    private static final String VIOLATIONS = "SELECT v.id, v.memberid, m.displayname, v.type, v.entryid, v.scope,"
            + " v.unit, v.used, v.allowed, v.cause, v.changedetail, v.decision, v.state, v.liveuploadid, v.decidedby,"
            + " v.decidedat, v.occurredat, v.clearedat FROM tc_game_transport_violations v"
            + " JOIN tc_game_session_members m ON m.gamesessionid = v.gamesessionid AND m.id = v.memberid";
    private static final String JOKERS = "SELECT memberid, type, granted FROM tc_game_jokers WHERE gamesessionid = ?"
            + " AND type IN ('" + String.join("', '", GameTransport.TYPES) + "') AND granted > 0";

    private GameTransportRepository() {
    }

    // Entries -----------------------------------------------------------------------------------------------

    private static GameTransport.Entry entry(ResultSet rows) throws SQLException {
        int stations = rows.getInt("stations");
        Integer known = rows.wasNull() ? null : stations;
        return new GameTransport.Entry(rows.getLong("id"), rows.getLong("memberid"), rows.getString("type"),
                GameTime.get(rows, "enteredat"), GameTime.get(rows, "leftat"), known, rows.getString("createdby"),
                rows.getString("changedby"), GameTime.get(rows, "changedat"), rows.getLong("revision"),
                GameTime.get(rows, "endwarnedat"), GameTime.get(rows, "stationsremindedat"),
                GameTime.get(rows, "openremindedat"));
    }

    /** The entries of the current game, in the order they were entered. */
    public static List<GameTransport.Entry> entries(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list(ENTRIES + " WHERE gamesessionid = ? ORDER BY enteredat, id",
                GameTransportRepository::entry, sessionId);
    }

    public static List<GameTransport.Entry> entries(GameTransaction transaction, long sessionId, long memberId)
            throws SQLException {
        return transaction.list(ENTRIES + " WHERE gamesessionid = ? AND memberid = ? ORDER BY enteredat, id",
                GameTransportRepository::entry, sessionId, memberId);
    }

    public static Optional<GameTransport.Entry> entry(GameTransaction transaction, long sessionId, long id)
            throws SQLException {
        return transaction.first(ENTRIES + " WHERE gamesessionid = ? AND id = ?", GameTransportRepository::entry,
                sessionId, id);
    }

    /** The open entries of a session, ordered by member. */
    public static List<GameTransport.Entry> open(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list(ENTRIES + " WHERE gamesessionid = ? AND openmemberid IS NOT NULL ORDER BY memberid",
                GameTransportRepository::entry, sessionId);
    }

    /** A member's open entry. */
    public static Optional<GameTransport.Entry> open(GameTransaction transaction, long sessionId, long memberId)
            throws SQLException {
        return transaction.first(ENTRIES + " WHERE gamesessionid = ? AND openmemberid = ?",
                GameTransportRepository::entry, sessionId, memberId);
    }

    /**
     * The entries that the check every second looks at, ordered by member: the open ones, and finished rides on public
     * transport without stations that nobody was reminded of and that were left at {@code leftBy} or earlier.
     */
    static List<GameTransport.Entry> watched(GameTransaction transaction, long sessionId, Instant leftBy)
            throws SQLException {
        return transaction.list(ENTRIES + " WHERE gamesessionid = ? AND (openmemberid IS NOT NULL OR type = ?"
                + " AND stations IS NULL AND stationsremindedat IS NULL AND leftat <= ?) ORDER BY memberid, id",
                GameTransportRepository::entry, sessionId, GameTransport.PUBLIC_TRANSPORT, leftBy);
    }

    /** The entry a tap or an added entry with this key made. */
    public static Optional<GameTransport.Entry> ofClientKey(GameTransaction transaction, long sessionId, String key)
            throws SQLException {
        return transaction.first(ENTRIES + " WHERE gamesessionid = ? AND clientkey = ?",
                GameTransportRepository::entry, sessionId, key);
    }

    /** Whether the current game has entries, of one type or ({@code type} null) of any. */
    public static boolean hasEntries(GameTransaction transaction, long sessionId, String type) throws SQLException {
        return type == null
                ? transaction.exists("SELECT 1 FROM tc_game_transport_entries WHERE gamesessionid = ?", sessionId)
                : transaction.exists("SELECT 1 FROM tc_game_transport_entries WHERE gamesessionid = ? AND type = ?",
                        sessionId, type);
    }

    /** Stores a new entry at revision 1 and returns it with its ID. */
    static GameTransport.Entry insert(GameTransaction transaction, long sessionId, GameTransport.Entry entry,
                                      String clientKey) throws SQLException {
        long id = transaction.insert("INSERT INTO tc_game_transport_entries (gamesessionid, memberid, type,"
                + " enteredat, leftat, stations, clientkey, createdby, revision, openmemberid)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)", sessionId, entry.memberId(), entry.type(),
                entry.enteredAt(), entry.leftAt(), entry.stations(), clientKey, entry.createdBy(),
                entry.open() ? entry.memberId() : null);
        return entry(transaction, sessionId, id).orElseThrow();
    }

    /**
     * Stores an entry's type, times and stations under its next revision, changed by {@code by}. The notes of its
     * reminders stay, except that of the warning that its time is almost up when the type and so the limit changes.
     */
    static GameTransport.Entry update(GameTransaction transaction, long sessionId, GameTransport.Entry entry,
                                      String by) throws SQLException {
        transaction.update("UPDATE tc_game_transport_entries SET endwarnedat = NULL WHERE gamesessionid = ?"
                + " AND id = ? AND type <> ?", sessionId, entry.id(), entry.type());
        transaction.update("UPDATE tc_game_transport_entries SET type = ?, enteredat = ?, leftat = ?, stations = ?,"
                + " openmemberid = ?, changedby = ?, changedat = ?, revision = revision + 1"
                + " WHERE gamesessionid = ? AND id = ?", entry.type(), entry.enteredAt(), entry.leftAt(),
                entry.stations(), entry.open() ? entry.memberId() : null, by, transaction.now(), sessionId,
                entry.id());
        return entry(transaction, sessionId, entry.id()).orElseThrow();
    }

    /** Notes which reminders an entry had; its revision stays. */
    static void reminded(GameTransaction transaction, long sessionId, long id, Instant endWarnedAt,
                         Instant stationsRemindedAt, Instant openRemindedAt) throws SQLException {
        transaction.update("UPDATE tc_game_transport_entries SET endwarnedat = ?, stationsremindedat = ?,"
                + " openremindedat = ? WHERE gamesessionid = ? AND id = ?", endWarnedAt, stationsRemindedAt,
                openRemindedAt, sessionId, id);
    }

    /**
     * Ends an open entry now, such as at a catch or retirement. An entry that started while this transaction waited
     * for its lock may be later than the transaction's time; it ends right after its start.
     */
    static GameTransport.Entry close(GameTransaction transaction, long sessionId, GameTransport.Entry entry,
                                     String by) throws SQLException {
        return update(transaction, sessionId, entry.with(entry.type(), entry.enteredAt(),
                leaveTime(transaction, entry), entry.stations()), by);
    }

    /** Now, and always after the entry's start. */
    static Instant leaveTime(GameTransaction transaction, GameTransport.Entry entry) {
        Instant earliest = entry.enteredAt().plusMillis(1);
        return transaction.now().isBefore(earliest) ? earliest : transaction.now();
    }

    /** Deletes an entry; its violations stay without it. */
    static void delete(GameTransaction transaction, long sessionId, long id) throws SQLException {
        transaction.update("UPDATE tc_game_transport_violations SET entryid = NULL WHERE gamesessionid = ?"
                + " AND entryid = ?", sessionId, id);
        transaction.update("DELETE FROM tc_game_transport_entries WHERE gamesessionid = ? AND id = ?", sessionId, id);
    }

    // Counting ----------------------------------------------------------------------------------------------

    private static GameTransportCounter counter(GameTransaction transaction, long sessionId, List<GameMember> members,
                                                List<GameTransport.Entry> entries) throws SQLException {
        Map<Long, Map<String, Integer>> jokers = new HashMap<>();
        transaction.list(JOKERS, rows -> jokers.computeIfAbsent(rows.getLong("memberid"), key -> new HashMap<>())
                .put(rows.getString("type"), rows.getInt("granted")), sessionId);
        List<GameTransportCounter.Person> people = new ArrayList<>();
        for (GameMember member : members) {
            people.add(new GameTransportCounter.Person(member.id(), member.role(),
                    jokers.getOrDefault(member.id(), Map.of())));
        }
        return new GameTransportCounter(GameSettings.read(transaction, sessionId).transport(),
                GameRunPeriods.list(transaction, sessionId), people, entries, transaction.now());
    }

    /** The counts of one player or supporter now. */
    public static GameTransportCounter counter(GameTransaction transaction, long sessionId, GameMember member)
            throws SQLException {
        return counter(transaction, sessionId, List.of(member), entries(transaction, sessionId, member.id()));
    }

    /** The counts of the session now: its active players and supporters, and retired ones who have entries. */
    public static GameTransportCounter counter(GameTransaction transaction, long sessionId) throws SQLException {
        List<GameTransport.Entry> entries = entries(transaction, sessionId);
        List<GameMember> members = GameMemberRepository.list(transaction, sessionId).stream()
                .filter(member -> GameMember.hasState(member.role()) && (member.active()
                        || entries.stream().anyMatch(entry -> entry.memberId() == member.id()))).toList();
        return counter(transaction, sessionId, members, entries);
    }

    /** Whether a member who still takes part holds limit jokers of a type. */
    static boolean jokersGranted(GameTransaction transaction, long sessionId, String type) throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_game_jokers j JOIN tc_game_session_members m"
                + " ON m.gamesessionid = j.gamesessionid AND m.id = j.memberid WHERE j.gamesessionid = ?"
                + " AND j.type = ? AND j.granted > 0 AND m.state = ?", sessionId, type, GameMember.ACTIVE);
    }

    // Violations --------------------------------------------------------------------------------------------

    private static JsonNode json(String value) throws SQLException {
        try {
            return value == null ? null : JSON.readTree(value);
        } catch (JsonProcessingException error) {
            throw new SQLException("Unreadable change of a transport violation", error);
        }
    }

    private static String text(JsonNode value) {
        return value == null || value.isNull() ? null : value.toString();
    }

    private static GameTransport.Violation violation(ResultSet rows) throws SQLException {
        return new GameTransport.Violation(rows.getLong("id"), rows.getLong("memberid"),
                rows.getString("displayname"), rows.getString("type"), GameTransaction.longOrNull(rows, "entryid"),
                rows.getString("scope"), rows.getString("unit"), rows.getLong("used"), rows.getLong("allowed"),
                rows.getString("cause"), json(rows.getString("changedetail")), rows.getString("decision"),
                rows.getString("state"), GameTransaction.longOrNull(rows, "liveuploadid"),
                rows.getString("decidedby"), GameTime.get(rows, "decidedat"), GameTime.get(rows, "occurredat"),
                GameTime.get(rows, "clearedat"));
    }

    /** The violations of the current game, in the order they were found. */
    public static List<GameTransport.Violation> violations(GameTransaction transaction, long sessionId)
            throws SQLException {
        return transaction.list(VIOLATIONS + " WHERE v.gamesessionid = ? ORDER BY v.id",
                GameTransportRepository::violation, sessionId);
    }

    /** The violations that name an entry, in the order they were found. */
    public static List<GameTransport.Violation> violationsOf(GameTransaction transaction, long sessionId,
                                                             long entryId) throws SQLException {
        return transaction.list(VIOLATIONS + " WHERE v.gamesessionid = ? AND v.entryid = ? ORDER BY v.id",
                GameTransportRepository::violation, sessionId, entryId);
    }

    public static Optional<GameTransport.Violation> violation(GameTransaction transaction, long sessionId, long id)
            throws SQLException {
        return transaction.first(VIOLATIONS + " WHERE v.gamesessionid = ? AND v.id = ?",
                GameTransportRepository::violation, sessionId, id);
    }

    /**
     * The violation a penalty's live upload belongs to: the newest that names it. A penalty that continues for
     * another violation moves to it; the older one keeps the ID of the live upload it started.
     */
    public static Optional<GameTransport.Violation> violationOf(GameTransaction transaction, long sessionId,
                                                                long uploadId) throws SQLException {
        return transaction.first(VIOLATIONS + " WHERE v.gamesessionid = ? AND v.liveuploadid = ?"
                + " ORDER BY v.id DESC", GameTransportRepository::violation, sessionId, uploadId);
    }

    /** Stores a new violation and returns it with its ID; its {@code id} and {@code memberName} are ignored. */
    static GameTransport.Violation insert(GameTransaction transaction, long sessionId,
                                          GameTransport.Violation violation) throws SQLException {
        long id = transaction.insert("INSERT INTO tc_game_transport_violations (gamesessionid, memberid, type,"
                + " entryid, scope, unit, used, allowed, cause, changedetail, decision, state, liveuploadid,"
                + " decidedby, decidedat, occurredat, clearedat)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", sessionId, violation.memberId(),
                violation.type(), violation.entryId(), violation.scope(), violation.unit(), violation.used(),
                violation.allowed(), violation.cause(), text(violation.changeDetail()), violation.decision(),
                violation.state(), violation.liveUploadId(), violation.decidedBy(), violation.decidedAt(),
                violation.occurredAt(), violation.clearedAt());
        return violation(transaction, sessionId, id).orElseThrow();
    }

    /** Stores everything of a violation that can change: all but its member and type. */
    static GameTransport.Violation update(GameTransaction transaction, long sessionId,
                                          GameTransport.Violation violation) throws SQLException {
        transaction.update("UPDATE tc_game_transport_violations SET entryid = ?, scope = ?, unit = ?, used = ?,"
                + " allowed = ?, cause = ?, changedetail = ?, decision = ?, state = ?, liveuploadid = ?,"
                + " decidedby = ?, decidedat = ?, occurredat = ?, clearedat = ? WHERE gamesessionid = ? AND id = ?",
                violation.entryId(), violation.scope(), violation.unit(), violation.used(), violation.allowed(),
                violation.cause(), text(violation.changeDetail()), violation.decision(), violation.state(),
                violation.liveUploadId(), violation.decidedBy(), violation.decidedAt(), violation.occurredAt(),
                violation.clearedAt(), sessionId, violation.id());
        return violation;
    }

}
