/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

/**
 * The Traccar resources a session has: mirrors and groups. The setup of the session creates and renames them
 * ({@link GameSetupDevices}), and they go with it ({@link GameSessionDeletion}).
 */
@Singleton
public class GameResourceService {

    private final GameTransactions transactions;

    @Inject
    public GameResourceService(GameTransactions transactions) {
        this.transactions = transactions;
    }

    public List<GameResource.Mirror> mirrors(long sessionId) throws Exception {
        return transactions.read(transaction -> GameResourceRepository.mirrors(transaction, sessionId));
    }

    public List<GameResource.Group> groups(long sessionId) throws Exception {
        return transactions.read(transaction -> GameResourceRepository.groups(transaction, sessionId));
    }

}
