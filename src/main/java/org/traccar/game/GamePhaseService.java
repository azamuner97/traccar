/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The phases of a session, beside its game state: a {@code prepared} session is invisible to its members, an
 * {@code open} one is theirs, with access to the trackers and copies of their role, and a {@code closed} one is
 * withdrawn from them. The game runs only in an open session.
 *
 * <p>Opening and closing change what everybody may see at once, in one transaction. Closing is not an unbinding:
 * members keep their accounts, requests, jokers and plans, and opening again continues where the session was. A
 * person takes part in one open session at a time, but can be planned in many ({@link GameMemberAccounts}).
 */
@Singleton
public class GamePhaseService {

    public static final String PREPARED = "prepared";
    public static final String OPEN = "open";
    public static final String CLOSED = "closed";

    private final GameTransactions transactions;
    private final ObjectMapper objectMapper;
    private final GameProximityService proximity;
    private final GamePublisher publisher;

    @Inject
    public GamePhaseService(GameTransactions transactions, ObjectMapper objectMapper, GameProximityService proximity,
                            GamePublisher publisher) {
        this.transactions = transactions;
        this.objectMapper = objectMapper;
        this.proximity = proximity;
        this.publisher = publisher;
    }

    static String phase(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.first("SELECT phase FROM tc_game_sessions WHERE id = ?", rows -> rows.getString(1),
                sessionId).orElseThrow(() -> GameErrors.notFound("Game session not found"));
    }

    static boolean open(GameTransaction transaction, long sessionId) throws SQLException {
        return OPEN.equals(phase(transaction, sessionId));
    }

    /**
     * Opens a prepared or closed session for its members; an open one stays as it is. 409 while one of its accounts
     * plays in another open session, and when the opening would show hunters the real trackers that break and fake
     * jokers protect ({@link GameAccessRule}). Planned changes of playing fields whose time has passed happen now.
     */
    public GameSessionService.Session open(long sessionId, long userId) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            if (open(transaction, sessionId)) {
                return GameSessionService.read(transaction, objectMapper, sessionId);
            }
            transaction.lockMemberStates(GameMemberRepository.memberIds(transaction, sessionId));
            // The accounts before the member rows, as a deletion of a person locks them.
            List<GameMember> bound = new ArrayList<>();
            for (GameMember member : GameMemberRepository.list(transaction, sessionId).stream()
                    .filter(member -> member.userId() != null)
                    .sorted(Comparator.comparing(GameMember::userId)).toList()) {
                if (GameMemberRepository.lockUser(transaction, member.userId())) {
                    bound.add(member);
                }
            }
            GameMemberAccounts.checkFree(transaction, sessionId, bound.stream().map(GameMember::userId).toList());
            transaction.update("UPDATE tc_game_sessions SET phase = ?, openedat = COALESCE(openedat, ?),"
                    + " closedat = NULL WHERE id = ?", OPEN, transaction.now(), sessionId);
            for (GameMember member : bound) {
                GameMemberAccounts.begin(transaction, sessionId, member.id(), member.userId());
            }
            new GamePlayingFields(transaction, publisher).open();
            GameMemberAccess.sync(transaction, publisher, GameMemberAccess.Former.NONE);
            GameAccessRule.checkDerived(transaction, sessionId, "The session cannot be opened");
            tell(transaction, publisher, bound.stream().map(GameMember::userId).collect(Collectors.toSet()));
            changed(transaction, "sessionOpened", "Session opened by ", userId);
            return GameSessionService.read(transaction, objectMapper, sessionId);
        });
    }

    /** Closes an open session, whose game is stopped; a closed one stays as it is. */
    public GameSessionService.Session close(long sessionId, long userId) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            String phase = phase(transaction, sessionId);
            if (CLOSED.equals(phase)) {
                return GameSessionService.read(transaction, objectMapper, sessionId);
            }
            if (PREPARED.equals(phase)) {
                throw GameErrors.conflict("The session was never opened, so it cannot be closed");
            }
            if (GameExecutionService.running(transaction, sessionId)) {
                throw GameErrors.conflict("The game of this session is running; stop it before closing the session");
            }
            transaction.lockMemberStates(GameMemberRepository.memberIds(transaction, sessionId));
            proximity.clear(transaction, sessionId);
            withdraw(transaction, publisher);
            transaction.update("UPDATE tc_game_sessions SET phase = ?, closedat = ? WHERE id = ?", CLOSED,
                    transaction.now(), sessionId);
            changed(transaction, "sessionClosed", "Session closed by ", userId);
            return GameSessionService.read(transaction, objectMapper, sessionId);
        });
    }

    private void changed(GameTransaction transaction, String type, String text, long userId) throws SQLException {
        String changedBy = GameEventData.name(GameExecutionService.operatorLabel(transaction,
                GameControllerService.row(transaction, false), userId));
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("type", type);
        data.put("changedBy", changedBy);
        GameLogService.event(transaction, publisher, transaction.session(), GameEvent.GAME, text + changedBy, data);
        transaction.bumpSession();
        transaction.afterCommit(() -> publisher.operators(GameSessionService.SESSIONS_INVALIDATION));
    }

    /**
     * Takes the locked session away from everybody who plays in it: their links to its trackers, copies, groups and
     * playing fields go, and they are told, because no member leads to them after the commit.
     */
    static void withdraw(GameTransaction transaction, GamePublisher publisher) throws SQLException {
        Set<Long> accounts = GameMemberAccounts.playing(transaction, transaction.session());
        GameMemberAccounts.endAll(transaction, transaction.session());
        if (!accounts.isEmpty()) {
            GamePlayingFieldLinks.withdraw(transaction, publisher, accounts);
            GameMemberAccess.sync(transaction, publisher, GameMemberAccess.Former.accounts(accounts));
            tell(transaction, publisher, accounts);
        }
    }

    /** After commit, accounts that started or stopped playing load what follows from it again. */
    static void tell(GameTransaction transaction, GamePublisher publisher, Set<Long> accounts) {
        if (!accounts.isEmpty()) {
            transaction.afterCommit(() -> publisher.accounts(accounts, GamePublisher.STATUS));
            transaction.afterCommit(() -> publisher.accounts(accounts, GamePublisher.DRAWINGS));
        }
    }

}
