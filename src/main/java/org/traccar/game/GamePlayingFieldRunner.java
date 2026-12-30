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
import java.util.Collection;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Shows and activates playing fields at their planned times, reminds people of the next one, and cleans up after a
 * geofence that was deleted in Traccar. {@link TaskGameExecution} runs it every second for every open session, whether
 * or not its game runs, so the fields are right before a game starts; only messages need a running game. In a session
 * that is not open nothing happens by itself: what fell due meanwhile takes effect when it opens.
 *
 * <p>Everything that is due in a session happens in one transaction, so two groups can change their fields in the
 * same moment.
 */
@Singleton
public class GamePlayingFieldRunner {

    private final GameTransactions transactions;
    private final GamePublisher publisher;

    @Inject
    public GamePlayingFieldRunner(GameTransactions transactions, GamePublisher publisher) {
        this.transactions = transactions;
        this.publisher = publisher;
    }

    /** The sessions in which something is due. */
    public Collection<Long> due(Instant now) throws Exception {
        return transactions.read(transaction -> {
            TreeSet<Long> sessions = new TreeSet<>(GamePlayingFieldRepository.due(transaction, now));
            Optional<Long> running = GameExecutionService.runningSession(transaction);
            if (running.isPresent() && GamePlayingFieldRepository.list(transaction, running.get()).stream()
                    .anyMatch(field -> field.reminderDue(now))) {
                sessions.add(running.get());
            }
            return sessions;
        });
    }

    /** Makes every change that is due in a session. */
    public void run(long sessionId) throws Exception {
        transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            if (!GamePhaseService.open(transaction, sessionId)) {
                return null;
            }
            GamePlayingFields fields = new GamePlayingFields(transaction, publisher);
            fields.apply();
            fields.finish(new GamePlayingFieldEvents.Cause(true, null));
            return null;
        });
    }

}
