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
import java.util.List;

/**
 * Looks after the open rides and building visits of the running session every second, in {@link TaskGameExecution}
 * before the live uploads, whatever the controller lease does: the time of an entry can run out without anybody doing
 * anything, and an automatic penalty that a game stop ended starts again ({@link GameTransportPenalties}). The first
 * live ping of a penalty is sent in the same second.
 *
 * <p>Nothing is replayed: a limit that was exceeded while the server was down is found with the first check after it,
 * with the time at which it happened. {@link #due} reads without a lock, and each entry is checked again in a
 * transaction of its own that locks the session and then the member, like every change of an entry.
 */
@Singleton
public class GameTransportRunner implements GameExecutionRunner<Long> {

    private final GameTransactions transactions;
    private final GamePublisher publisher;

    @Inject
    public GameTransportRunner(GameTransactions transactions, GamePublisher publisher) {
        this.transactions = transactions;
        this.publisher = publisher;
    }

    /** The IDs of the open entries that need something now, ordered by member. */
    @Override
    public List<Long> due(long sessionId, Instant now) throws Exception {
        return transactions.read(transaction -> {
            List<GameTransport.Entry> open = GameTransportRepository.open(transaction, sessionId);
            if (open.isEmpty() || !GameExecutionService.running(transaction, sessionId)) {
                return List.of();
            }
            GameTransportCounter counter = GameTransportRepository.counter(transaction, sessionId);
            List<GameTransport.Violation> violations = GameTransportRepository.violations(transaction, sessionId);
            List<Long> result = new ArrayList<>();
            for (GameTransport.Entry entry : open) {
                if (GameTransportPenalties.due(transaction, sessionId, entry, counter, violations)) {
                    result.add(entry.id());
                }
            }
            return result;
        });
    }

    @Override
    public void run(long sessionId, Long entryId) throws Exception {
        transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            if (!GameExecutionService.running(transaction, sessionId)) {
                return null;
            }
            GameTransport.Entry entry = GameTransportRepository.entry(transaction, sessionId, entryId)
                    .filter(GameTransport.Entry::open).orElse(null);
            if (entry == null) {
                return null;
            }
            transaction.lockMemberStates(List.of(entry.memberId()));
            GameMember member = GameMemberRepository.find(transaction, sessionId, entry.memberId()).orElseThrow();
            if (GameTransportPenalties.check(transaction, publisher, sessionId, member, entry)) {
                transaction.bumpSession();
                GameTransportService.announce(transaction, publisher, sessionId, List.of(member.id()));
            }
            return null;
        });
    }

}
