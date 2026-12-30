/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.Device;
import org.traccar.storage.StorageException;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Tells which Traccar devices are mirrors. Only the ping engine writes positions of a mirror, so the tracker
 * protocols refuse it, and its {@code uniqueId}, which contains the real tracker's, is shown to administrators only,
 * as is that of the members' trackers, retired members included.
 *
 * <p>A device is a mirror when a session has a mirror row for it, or when it has the attribute {@link #MARKER}. The
 * Tool creates every mirror with that attribute and adds the row later, so the attribute protects a mirror that has
 * no row.
 *
 * <p>Answers come from the database (one lookup by the device's ID) instead of a cache, so a device that becomes a
 * mirror, or stops being one, is judged correctly from the commit on.
 */
@Singleton
public class GameMirrorDevices {

    /** The device attribute, with the value {@code true}, that marks a mirror. */
    public static final String MARKER = "traccarToolMirror";

    /**
     * SQL condition on {@code tc_devices}: the device has the marker. A quote inside a JSON text is escaped, so the
     * pattern matches a key and never the text of a value.
     */
    private static final String MARKED =
            "REPLACE(COALESCE(attributes, ''), ' ', '') LIKE '%\"" + MARKER + "\":true%'";

    /** Query for the IDs of all mirrors, without nulls. */
    private static final String MIRROR_IDS = "SELECT deviceid FROM tc_game_mirrors WHERE deviceid IS NOT NULL"
            + " UNION SELECT id FROM tc_devices WHERE " + MARKED;

    /** Query for the IDs of all devices whose {@code uniqueId} is a secret, without nulls. */
    public static final String SECRET_IDS = MIRROR_IDS
            + " UNION SELECT trackerid FROM tc_game_session_members WHERE trackerid IS NOT NULL";

    private static final Logger LOGGER = LoggerFactory.getLogger(GameMirrorDevices.class);

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    @Inject
    public GameMirrorDevices(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = objectMapper;
    }

    /** Whether a device object, read with its attributes, has the marker. It can be a mirror without it. */
    public static boolean marked(Device device) {
        return Boolean.TRUE.equals(device.getAttributes().get(MARKER));
    }

    public boolean contains(long deviceId) throws StorageException {
        return exists("SELECT 1 FROM tc_devices WHERE id = ? AND (" + MARKED
                + " OR EXISTS (SELECT 1 FROM tc_game_mirrors WHERE deviceid = tc_devices.id))", deviceId);
    }

    private boolean exists(String sql, long deviceId) throws StorageException {
        try (var connection = dataSource.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setLong(1, deviceId);
            try (var rows = query.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException error) {
            throw new StorageException(error);
        }
    }

    /** Whether a device is a mirror or a member's tracker, so that only administrators may read its uniqueId. */
    public boolean secret(long deviceId) throws StorageException {
        return exists("SELECT 1 FROM tc_devices WHERE id = ? AND (" + MARKED
                + " OR EXISTS (SELECT 1 FROM tc_game_mirrors WHERE deviceid = tc_devices.id)"
                + " OR EXISTS (SELECT 1 FROM tc_game_session_members WHERE trackerid = tc_devices.id))", deviceId);
    }

    /** Like {@link #secret}, for deciding what a member may see: a device that cannot be checked is secret. */
    public boolean hidden(long deviceId) {
        try {
            return secret(deviceId);
        } catch (StorageException error) {
            LOGGER.warn("Game device check failed", error);
            return true;
        }
    }

    /** The device as members see it: a game device comes back as a copy with an empty {@code uniqueId}. */
    public Device memberView(Device device) {
        return marked(device) || hidden(device.getId()) ? withoutUniqueId(device) : device;
    }

    /** {@link #memberView(Device)} for many devices, with one read. */
    public UnaryOperator<Device> memberView() throws StorageException {
        Set<Long> secret = new HashSet<>();
        try (var connection = dataSource.getConnection();
                var query = connection.prepareStatement(SECRET_IDS);
                var rows = query.executeQuery()) {
            while (rows.next()) {
                secret.add(rows.getLong(1));
            }
        } catch (SQLException error) {
            throw new StorageException(error);
        }
        return device -> marked(device) || secret.contains(device.getId()) ? withoutUniqueId(device) : device;
    }

    private Device withoutUniqueId(Device device) {
        Device view = objectMapper.convertValue(device, Device.class);
        view.setUniqueId("");
        return view;
    }

}
