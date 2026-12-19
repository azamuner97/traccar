/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Ends the hunter proximity jokers of the running session at their deadline, in {@link TaskGameExecution} after the
 * break runner, whatever the controller lease does: an active joker past its {@code deadline} ends ({@code ended},
 * reason {@code deadline}, at its deadline) with its {@code ended} event, and its holder's and the spectators'
 * status is announced. Deadlines are absolute: a joker whose deadline passed while the game was stopped ends when
 * the game runs again. Readers already treat a passed deadline as ended, so nothing depends on this runner's timing.
 */
@Singleton
public class GameHunterProximityRunner implements GameExecutionRunner<Long> {

    private final GameTransactions transactions;
    private final GamePublisher publisher;

    @Inject
    public GameHunterProximityRunner(GameTransactions transactions, GamePublisher publisher) {
        this.transactions = transactions;
        this.publisher = publisher;
    }

    /** The IDs of the active jokers past their deadline, by deadline. */
    @Override
    public List<Long> due(long sessionId, Instant now) throws Exception {
        return transactions.read(transaction -> {
            if (!GameExecutionService.running(transaction, sessionId)) {
                return List.of();
            }
            List<GameState.HunterProximity> ends = new ArrayList<>();
            for (GameState.HunterProximity row : GameHunterProximityRepository.active(transaction, sessionId)) {
                if (!row.on(now)) {
                    ends.add(row);
                }
            }
            ends.sort(Comparator.comparing(GameState.HunterProximity::deadline)
                    .thenComparingLong(GameState.HunterProximity::id));
            return ends.stream().map(GameState.HunterProximity::id).toList();
        });
    }

    @Override
    public void run(long sessionId, Long id) throws Exception {
        transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            if (!GameExecutionService.running(transaction, sessionId)) {
                return null;
            }
            GameState.HunterProximity row = GameHunterProximityRepository.find(transaction, sessionId, id)
                    .orElse(null);
            if (row == null || row.on(transaction.now()) || !row.active()) {
                return null;
            }
            GameOperations operations = new GameOperations(transaction, sessionId, "Server", null, publisher);
            operations.endHunterProximity(row, GameHunterProximityRepository.DEADLINE);
            transaction.bumpSession();
            GameOperations.publish(transaction, publisher, sessionId, operations);
            return null;
        });
    }

}
