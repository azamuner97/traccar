/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Resets the game of a stopped session, in one transaction, so the same session can be played again from the start.
 *
 * <p>It deletes what the game produced ({@link #RESET_ORDER}): catches, speedhunts with their pings, breaks, hunter
 * proximity jokers in use, rides and building visits with their violations, the times the game ran, the log of
 * sent pings, live uploads, relays, requests, joker reservations with their fake ping plans, monitoring checkpoints
 * and the notification history (a new generation starts); published proximity content is cleared with its next
 * revision. Granted jokers stay and count as unused: the used quantities return to 0 and the ledger keeps only its
 * grants and revocations, so every balance still equals its ledger. The limit jokers of transport and buildings are
 * never booked as used: they extend the limits of the next game.
 *
 * <p>It keeps the session's configuration, members, resources, playing fields, the timetable (executed rows stay
 * executed), the log, which gets a {@code gameReset} event, and the applied effects deliveries, so a late retry of a
 * delivery from before the reset answers its stored outcome instead of being applied to the new game.
 */
@Singleton
public class GameResetService {

    /** The tables a reset empties, dependent rows first (a part of {@link GameSessionRepository#DELETE_ORDER}). */
    static final List<String> RESET_ORDER = List.of(
            "tc_game_relays",
            "tc_game_transport_violations",
            "tc_game_transport_entries",
            "tc_game_run_periods",
            "tc_game_sent_positions",
            "tc_game_live_uploads",
            "tc_game_speedhunt_pings",
            "tc_game_fake_ping_plans",
            "tc_game_speedhunts",
            "tc_game_breaks",
            "tc_game_hunter_proximity",
            "tc_game_catches",
            "tc_game_joker_ledger",
            "tc_game_joker_reservations",
            "tc_game_requests",
            "tc_game_session_checkpoints");

    public static final String RUNNING = "The game of this session is running; stop it before resetting it";
    public static final String CLOSED = "This session is closed, and a reset would delete what its review shows;"
            + " open it before resetting it";

    private final GameTransactions transactions;
    private final GameProximityService proximity;
    private final GamePublisher publisher;

    @Inject
    public GameResetService(GameTransactions transactions, GameProximityService proximity, GamePublisher publisher) {
        this.transactions = transactions;
        this.proximity = proximity;
        this.publisher = publisher;
    }

    /**
     * Resets the session's game; 409 while it runs and in a closed session. {@code resetId} becomes the new
     * notification generation: a repeated reset with the current one changes nothing and answers the current state.
     */
    public GameNotificationService.State reset(long sessionId, String resetId, long userId) throws Exception {
        GameNotificationService.generation(resetId);
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameNotificationService.State notifications = GameNotificationService.initialize(transaction, sessionId);
            if (resetId.equals(notifications.generation())) {
                return notifications;
            }
            if (GameExecutionService.running(transaction, sessionId)) {
                throw GameErrors.conflict(RUNNING);
            }
            if (GamePhaseService.CLOSED.equals(GamePhaseService.phase(transaction, sessionId))) {
                throw GameErrors.conflict(CLOSED);
            }
            List<Long> members = GameMemberRepository.memberIds(transaction, sessionId);
            transaction.lockMemberStates(members);

            int usedJokers = resetJokers(transaction, "tc_game_jokers", sessionId)
                    + resetJokers(transaction, "tc_game_joker_pools", sessionId);
            boolean transport = GameTransportService.inUse(transaction, sessionId);
            Map<String, Integer> deleted = new HashMap<>();
            for (String table : RESET_ORDER) {
                deleted.put(table, table.equals("tc_game_joker_ledger")
                        ? transaction.update("DELETE FROM tc_game_joker_ledger WHERE gamesessionid = ?"
                                + " AND kind NOT IN (?, ?)", sessionId, GameJokerRepository.GRANT,
                                GameJokerRepository.REVOKE)
                        : transaction.update("DELETE FROM " + table + " WHERE gamesessionid = ?", sessionId));
            }
            // A request a hunter prepared before the reset names an outdated member state.
            for (long member : members) {
                transaction.bumpMemberState(member);
            }
            proximity.clear(transaction, sessionId);
            GameNotificationService.State result = GameNotificationService.replace(transaction, publisher, sessionId,
                    notifications, resetId);

            String changedBy = GameEventData.name(GameExecutionService.operatorLabel(transaction,
                    GameControllerService.row(transaction, false), userId));
            ObjectNode data = JsonNodeFactory.instance.objectNode();
            data.put("type", "gameReset");
            data.put("changedBy", changedBy);
            data.put("catches", deleted.get("tc_game_catches"));
            data.put("speedhunts", deleted.get("tc_game_speedhunts"));
            data.put("breaks", deleted.get("tc_game_breaks"));
            data.put("usedJokers", usedJokers);
            GameLogService.event(transaction, publisher, sessionId, GameEvent.GAME,
                    "Game state reset by " + changedBy, data);

            transaction.bumpSession();
            for (String topic : List.of(GamePublisher.STATUS, GamePublisher.SPEEDHUNT_HISTORY, GamePublisher.REQUESTS,
                    GamePublisher.JOKERS, GamePublisher.TIMETABLE)) {
                transaction.afterCommit(() -> publisher.invalidate(
                        new GamePublisher.Invalidation(sessionId, topic, null)));
            }
            Set<Long> participants = new TreeSet<>(GameMemberRepository.withRole(transaction, sessionId,
                    GameMember.PLAYER));
            participants.addAll(GameMemberRepository.withRole(transaction, sessionId, GameMember.SUPPORTER));
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.SENT, participants)));
            if (transport) {
                GameTransportService.announceAll(transaction, publisher, sessionId);
            }
            return result;
        });
    }

    /** Makes every granted joker of an inventory table unused; returns how many were used. */
    private static int resetJokers(GameTransaction transaction, String table, long sessionId) throws SQLException {
        int used = transaction.first("SELECT SUM(used) FROM " + table + " WHERE gamesessionid = ?",
                rows -> rows.getInt(1), sessionId).orElse(0);
        transaction.update("UPDATE " + table + " SET used = 0, updatedat = ? WHERE gamesessionid = ? AND used <> 0",
                transaction.now(), sessionId);
        return used;
    }

}
