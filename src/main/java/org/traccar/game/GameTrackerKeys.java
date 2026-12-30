/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.traccar.storage.StorageException;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * The keys that phones and the simulation upload positions of a member with, in place of a device ID. A key is a
 * secret: it is shown once, stored as SHA-256 and written to no log.
 *
 * <p>A key counts for what was recorded from its start ({@link #start}) until it ended, between the first opening and
 * the closing of the session, and since the newest reset of its game, whenever that arrives. Everything else is
 * discarded, but answered like an accepted upload, because a phone would otherwise repeat it forever.
 *
 * <p>A member has one current key. It ends when the member gets another one or is retired, and a phone's key also when
 * somebody else plays the member, whose phone has yet to report. A deletion of the session removes the keys with its
 * first step. Closing leaves them, so that a reopened session goes on without a new start of the phones.
 */
@Singleton
public class GameTrackerKeys implements GameBindingHook {

    public static final String PREFIX = "mhk_";
    public static final String PHONE = "phone";
    public static final String SIMULATION = "simulation";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int KEY_BYTES = 32;

    /**
     * The tracker a key uploads to, and the times it counts for; a missing end, and the newest reset of a game that was
     * never reset, are null.
     */
    public record Tracker(long deviceId, String uniqueId, Instant openedAt, Instant closedAt, Instant resetAt,
                          Instant validFrom, Instant validUntil) {

        /**
         * Whether a position recorded at this time counts; the limits themselves do. Phones send whole seconds, so the
         * second in which the session opened, the game was reset or the key started counts from its beginning.
         */
        public boolean covers(Instant fixTime) {
            return openedAt != null && !fixTime.isBefore(openedAt.truncatedTo(ChronoUnit.SECONDS))
                    && (resetAt == null || !fixTime.isBefore(resetAt.truncatedTo(ChronoUnit.SECONDS)))
                    && !fixTime.isBefore(validFrom.truncatedTo(ChronoUnit.SECONDS))
                    && (closedAt == null || !fixTime.isAfter(closedAt))
                    && (validUntil == null || !fixTime.isAfter(validUntil));
        }
    }

    private final DataSource dataSource;

    @Inject
    public GameTrackerKeys(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Whether a device ID has the form of a key, also of an unknown or malformed one. */
    public static boolean isKey(String uniqueId) {
        return uniqueId.startsWith(PREFIX);
    }

    static String hash(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    /** The tracker of a key, current or ended. It is read for every upload, because a key can end at any moment. */
    public Optional<Tracker> find(String key) throws StorageException {
        try (var connection = dataSource.getConnection();
                var query = connection.prepareStatement("SELECT d.id, d.uniqueid, s.openedat, s.closedat, k.validfrom,"
                        + " k.validuntil, (SELECT MAX(r.createdat) FROM tc_game_resets r"
                        + " WHERE r.gamesessionid = s.id) AS resetat FROM tc_game_tracker_keys k"
                        + " JOIN tc_game_sessions s ON s.id = k.gamesessionid"
                        + " JOIN tc_game_session_members m ON m.id = k.memberid"
                        + " JOIN tc_devices d ON d.id = m.trackerid WHERE k.keyhash = ?")) {
            query.setString(1, hash(key));
            try (var rows = query.executeQuery()) {
                return rows.next() ? Optional.of(new Tracker(rows.getLong("id"), rows.getString("uniqueid"),
                        GameTime.get(rows, "openedat"), GameTime.get(rows, "closedat"),
                        GameTime.get(rows, "resetat"), GameTime.get(rows, "validfrom"),
                        GameTime.get(rows, "validuntil"))) : Optional.empty();
            }
        } catch (SQLException error) {
            throw new StorageException(error);
        }
    }

    /** Makes the member's new current key, of a phone or, without a phone, of the simulation, and returns it. */
    static String create(GameTransaction transaction, long memberId, String phoneId) throws SQLException {
        Instant start = start(transaction, memberId, phoneId);
        end(transaction, memberId, false);
        byte[] secret = new byte[KEY_BYTES];
        RANDOM.nextBytes(secret);
        String key = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        transaction.insert("INSERT INTO tc_game_tracker_keys (gamesessionid, memberid, keyhash, kind, phoneid,"
                + " validfrom, activememberid) VALUES (?, ?, ?, ?, ?, ?, ?)", transaction.session(), memberId,
                hash(key), phoneId == null ? SIMULATION : PHONE, phoneId, start, memberId);
        return key;
    }

    /**
     * From when a new key of a member counts. A phone uploads what it has stored with its newest key, so a key that
     * replaces one of the same phone starts with that one. The member's first key starts with the member, because the
     * clocks of phones differ. After any other key it starts now, so that nothing is taken from two sources.
     */
    private static Instant start(GameTransaction transaction, long memberId, String phoneId) throws SQLException {
        if (phoneId != null) {
            Optional<Instant> same = transaction.first("SELECT validfrom FROM tc_game_tracker_keys"
                    + " WHERE activememberid = ? AND phoneid = ?", rows -> GameTime.get(rows, "validfrom"), memberId,
                    phoneId);
            if (same.isPresent()) {
                return same.get();
            }
        }
        boolean replaces = transaction.exists("SELECT 1 FROM tc_game_tracker_keys WHERE gamesessionid = ?"
                + " AND memberid = ?", transaction.session(), memberId);
        return replaces ? transaction.now() : memberSince(transaction, memberId).orElse(transaction.now());
    }

    /**
     * Since when the member is played by who plays it now, or exists if nobody ever played it. Empty when somebody
     * played it before and nobody does now.
     */
    private static Optional<Instant> memberSince(GameTransaction transaction, long memberId) throws SQLException {
        Optional<Instant> bound = transaction.first("SELECT a.boundat, s.openedat FROM tc_game_member_accounts a"
                + " JOIN tc_game_sessions s ON s.id = a.gamesessionid WHERE a.gamesessionid = ? AND a.memberid = ?"
                + " AND a.unboundat IS NULL", rows -> {
                    Instant since = GameTime.get(rows, "boundat");
                    // A phone may still hold what it recorded as another member, also in the second of the change.
                    return since.equals(GameTime.get(rows, "openedat")) ? since
                            : since.plusSeconds(1).minusMillis(1).truncatedTo(ChronoUnit.SECONDS);
                }, transaction.session(), memberId);
        if (bound.isPresent()) {
            return bound;
        }
        return transaction.first("SELECT createdat FROM tc_game_session_members m WHERE id = ? AND NOT EXISTS"
                + " (SELECT 1 FROM tc_game_member_accounts a WHERE a.memberid = m.id)",
                rows -> GameTime.get(rows, "createdat"), memberId);
    }

    /** Ends the member's current key, or only one of a phone. */
    private static void end(GameTransaction transaction, long memberId, boolean onlyPhone) throws SQLException {
        // Read first: MySQL locks the gap where a missing row would be, and so the keys of other sessions.
        Optional<Long> key = transaction.first("SELECT id FROM tc_game_tracker_keys WHERE activememberid = ?"
                + (onlyPhone ? " AND kind = '" + PHONE + "'" : ""), rows -> rows.getLong(1), memberId);
        if (key.isPresent()) {
            transaction.update("UPDATE tc_game_tracker_keys SET validuntil = ?, activememberid = NULL WHERE id = ?",
                    transaction.now(), key.get());
        }
    }

    @Override
    public void bindingChanged(GameTransaction transaction, GameMember before, GameMember after) throws Exception {
        if (!after.active()) {
            end(transaction, after.id(), false);
        } else if (!Objects.equals(before.userId(), after.userId())) {
            end(transaction, after.id(), true);
        }
        // Read first, for the same reason as in end().
        if (!Objects.equals(before.userId(), after.userId())
                && transaction.exists("SELECT 1 FROM tc_game_app_status WHERE memberid = ?", after.id())) {
            transaction.update("DELETE FROM tc_game_app_status WHERE memberid = ?", after.id());
        }
    }

}
