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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Resets the game of a stopped session, so the same session can be played again from the start: first its records, in
 * one transaction, and then the positions and events of its trackers and copies.
 *
 * <p>The transaction deletes what the game produced ({@link #RESET_ORDER}): catches, speedhunts with their pings,
 * breaks, hunter proximity jokers in use, rides and building visits with their violations, the times the game ran,
 * the log of sent pings, live uploads, relays, requests, joker reservations with their fake ping plans, monitoring
 * checkpoints and the notification history (a new generation starts); published proximity content is cleared with its
 * next revision. Granted jokers stay and count as unused: the used quantities return to 0 and the ledger keeps only its
 * grants and revocations, so every balance still equals its ledger. The limit jokers of transport and buildings are
 * never booked as used: they extend the limits of the next game.
 *
 * <p>It keeps the session's configuration, members, resources, playing fields, the timetable (executed rows stay
 * executed), the log, which gets a {@code gameReset} event, and the applied effects deliveries, so a late retry of a
 * delivery from before the reset answers its stored outcome instead of being applied to the new game.
 *
 * <p>It also takes the last location from every tracker and copy, so that the new game never uses one of the old game,
 * and fixes which positions and events belong to that ({@code tc_game_resets}). These go afterwards, for a few seconds
 * per call ({@link GameDeviceHistory}). Repeated calls go on with that whatever the session does meanwhile, and what
 * was recorded and stored after the reset stays. A location from before it can still be stored later: it goes with the
 * next call, or at once when the reset is committed by then ({@link GameTrackerKeys#overtaken}). A newer reset takes
 * over what an unfinished one has left.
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

    /**
     * What a call reached: the devices whose history is not deleted yet, so that the call has to be repeated, or with
     * none left the state of the notifications.
     */
    public record Result(int remainingDevices, GameNotificationService.State notifications) {
    }

    /** What is left of a session's resets: the devices, and up to where their history goes. */
    private record Rest(GameDeviceHistory.Until until, List<Long> devices) {
    }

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
     * notification generation. Repeated with the same one, the call only goes on with the history of the devices, and
     * changes nothing once that is deleted.
     */
    public Result reset(long sessionId, String resetId, long userId) throws Exception {
        return reset(sessionId, resetId, userId, GameDeviceHistory.Limits.DEFAULT);
    }

    Result reset(long sessionId, String resetId, long userId, GameDeviceHistory.Limits limits) throws Exception {
        GameNotificationService.generation(resetId);
        long end = System.nanoTime() + limits.time().toNanos();
        Rest rest = transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            GameNotificationService.State notifications = GameNotificationService.initialize(transaction, sessionId);
            if (!resetId.equals(notifications.generation()) && !known(transaction, sessionId, resetId)) {
                resetGame(transaction, sessionId, notifications, resetId, userId);
            }
            return rest(transaction, sessionId);
        });
        Set<Long> done = new HashSet<>();
        int left;
        try {
            left = GameDeviceHistory.work(transactions, rest.devices(), end, (transaction, device) -> {
                transaction.lockSession(sessionId);
                // Deleted or taken over by another session meanwhile, it is no longer this session's to clear.
                if (GameDeviceHistory.contains(transaction, sessionId, device)) {
                    // A location that was being stored during the reset can have become the last one since. Its row
                    // tells when it was recorded, so this comes before the deletion.
                    GameDeviceHistory.forgetLocation(transaction, device, rest.until());
                    if (!GameDeviceHistory.delete(transaction, device, rest.until(), limits.rows())) {
                        return false;
                    }
                    transaction.afterCommit(() -> done.add(device));
                }
                return true;
            });
        } finally {
            if (!done.isEmpty()) {
                publisher.positionsDeleted(done, rest.until().positionId(), rest.until().before(), Set.of());
            }
        }
        return left > 0 ? new Result(left, null)
                : transactions.write(transaction -> finish(transaction, sessionId));
    }

    /** Whether the reset was made before, also if another one followed. */
    private static boolean known(GameTransaction transaction, long sessionId, String resetId) throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_game_resets WHERE gamesessionid = ? AND resetid = ?", sessionId,
                resetId);
    }

    private static List<String> unfinished(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.list("SELECT resetid FROM tc_game_resets WHERE gamesessionid = ? AND finishedat IS NULL",
                rows -> rows.getString(1), sessionId);
    }

    /**
     * What the unfinished resets have left together. The newest one can have the lower position ID, because the one
     * before it has deleted the newest positions already.
     */
    private static Rest rest(GameTransaction transaction, long sessionId) throws SQLException {
        Optional<GameDeviceHistory.Until> until = transaction.first("SELECT MAX(positionid), MAX(eventid),"
                + " MAX(createdat) AS createdat FROM tc_game_resets WHERE gamesessionid = ? AND finishedat IS NULL"
                + " HAVING COUNT(*) > 0", rows -> new GameDeviceHistory.Until(rows.getLong(1), rows.getLong(2),
                GameTrackerKeys.countsFrom(GameTime.get(rows, "createdat"))), sessionId);
        return until.isEmpty() ? new Rest(null, List.of())
                : new Rest(until.get(), GameDeviceHistory.devices(transaction, sessionId, until.get()));
    }

    /** Ends the resets, unless something is left, for example of a newer one. */
    private static Result finish(GameTransaction transaction, long sessionId) throws SQLException {
        transaction.lockSession(sessionId);
        int left = rest(transaction, sessionId).devices().size();
        if (left > 0) {
            return new Result(left, null);
        }
        for (String resetId : unfinished(transaction, sessionId)) {
            transaction.update("UPDATE tc_game_resets SET finishedat = ? WHERE gamesessionid = ? AND resetid = ?",
                    transaction.now(), sessionId, resetId);
        }
        return new Result(0, GameNotificationService.initialize(transaction, sessionId));
    }

    private void resetGame(GameTransaction transaction, long sessionId, GameNotificationService.State notifications,
                           String resetId, long userId) throws Exception {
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
        GameNotificationService.replace(transaction, publisher, sessionId, notifications, resetId);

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
        forgetLocations(transaction, sessionId, resetId);
    }

    /**
     * Fixes what belongs to the old game and takes the last location from every device. Everybody who plays is told
     * the same, whatever they see: a notice only for some could tell people that a copy of them exists.
     */
    private void forgetLocations(GameTransaction transaction, long sessionId, String resetId) throws SQLException {
        GameDeviceHistory.Until until = GameDeviceHistory.Until.now(transaction);
        transaction.update("INSERT INTO tc_game_resets (gamesessionid, resetid, positionid, eventid, createdat)"
                + " VALUES (?, ?, ?, ?, ?)", sessionId, resetId, until.positionId(), until.eventId(),
                transaction.now());
        List<Long> devices = GameDeviceHistory.devices(transaction, sessionId);
        for (long device : devices) {
            GameDeviceHistory.forgetLocation(transaction, device, until);
        }
        Set<Long> accounts = GameMemberAccounts.viewers(transaction, sessionId);
        transaction.afterCommit(() -> publisher.positionsDeleted(devices, until.positionId(), until.before(),
                accounts));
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
