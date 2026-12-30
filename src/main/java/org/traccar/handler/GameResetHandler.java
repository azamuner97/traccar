/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.handler;

import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.game.GameTrackerKeys;
import org.traccar.model.Position;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

/**
 * Takes a stored location back when a reset of its game overtook it ({@link GameTrackerKeys#overtaken}), before
 * events, the last location, caches and clients hear of it.
 */
public class GameResetHandler extends BasePositionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(GameResetHandler.class);

    private final GameTrackerKeys trackerKeys;
    private final Storage storage;

    @Inject
    public GameResetHandler(GameTrackerKeys trackerKeys, Storage storage) {
        this.trackerKeys = trackerKeys;
        this.storage = storage;
    }

    @Override
    public void onPosition(Position position, Callback callback) {
        boolean overtaken = false;
        try {
            overtaken = trackerKeys.overtaken(position.getDeviceId(), position.getFixTime().toInstant());
            if (overtaken) {
                storage.removeObject(Position.class, new Request(new Condition.Equals("id", position.getId())));
            }
        } catch (StorageException error) {
            LOGGER.warn("Failed to check a position against the reset of its game", error);
        }
        callback.processed(overtaken);
    }

}
