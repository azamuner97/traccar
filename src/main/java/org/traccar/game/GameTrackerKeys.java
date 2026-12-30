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
 * <p>A key counts for what was recorded while it was the member's current key and between the first opening and the
 * closing of the session, whenever that arrives. Everything else is discarded, but answered like an accepted upload,
 * because a phone would otherwise repeat it forever.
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

    /** The tracker a key uploads to, and the times it counts for; a missing end is null. */
    public record Tracker(long deviceId, String uniqueId, Instant openedAt, Instant closedAt, Instant validFrom,
                          Instant validUntil) {

        /**
         * Whether a position recorded at this time counts; the limits themselves do. Phones send whole seconds, so the
         * second in which the session opened or the key was made counts from its start.
         */
        public boolean covers(Instant fixTime) {
            return openedAt != null && !fixTime.isBefore(openedAt.truncatedTo(ChronoUnit.SECONDS))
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
                        + " k.validuntil FROM tc_game_tracker_keys k"
                        + " JOIN tc_game_sessions s ON s.id = k.gamesessionid"
                        + " JOIN tc_game_session_members m ON m.id = k.memberid"
                        + " JOIN tc_devices d ON d.id = m.trackerid WHERE k.keyhash = ?")) {
            query.setString(1, hash(key));
            try (var rows = query.executeQuery()) {
                return rows.next() ? Optional.of(new Tracker(rows.getLong("id"), rows.getString("uniqueid"),
                        GameTime.get(rows, "openedat"), GameTime.get(rows, "closedat"),
                        GameTime.get(rows, "validfrom"), GameTime.get(rows, "validuntil"))) : Optional.empty();
            }
        } catch (SQLException error) {
            throw new StorageException(error);
        }
    }

    /** Makes the member's new current key, of a phone or, without a phone, of the simulation, and returns it. */
    static String create(GameTransaction transaction, long memberId, String phoneId) throws SQLException {
        end(transaction, memberId, false);
        byte[] secret = new byte[KEY_BYTES];
        RANDOM.nextBytes(secret);
        String key = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        transaction.insert("INSERT INTO tc_game_tracker_keys (gamesessionid, memberid, keyhash, kind, phoneid,"
                + " validfrom, activememberid) VALUES (?, ?, ?, ?, ?, ?, ?)", transaction.session(), memberId,
                hash(key), phoneId == null ? SIMULATION : PHONE, phoneId, transaction.now(), memberId);
        return key;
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
