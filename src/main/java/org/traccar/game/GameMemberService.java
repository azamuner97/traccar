/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.traccar.helper.model.DrawingUtil;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Members of data model 2 (plan §2.2): stable places in a game that people and trackers are bound to. Only the setup
 * of the session changes them ({@link GameSetupService}); this class reads them, and has what follows from a change.
 *
 * <ul>
 * <li>A member's role and number never change: another place is another member, created after the old one is
 * retired. Numbers are never reused in a session, also after retirement. Spectators have no tracker.</li>
 * <li>An account is bound to at most one active member of a session. It can be bound in several sessions, but plays in
 * one open session at a time ({@link GameMemberAccounts}).</li>
 * <li>A retired member keeps its tracker with its track.</li>
 * <li>A changed account or tracker, and a retirement, revoke the member's proximity grants, run the
 * {@link GameBindingHook}s and advance the member state revision ({@link #settle}), in the transaction of the
 * change.</li>
 * </ul>
 */
@Singleton
public class GameMemberService {

    static final Set<String> ROLES = Set.of(
            GameMember.PLAYER, GameMember.SUPPORTER, GameMember.HUNTER, GameMember.SPECTATOR);

    /** The game membership of an account. */
    public record Membership(long gameSessionId, long memberId, String role, int number, Long trackerId,
                             String displayName) {
    }

    private final GameTransactions transactions;
    private final Set<GameBindingHook> hooks;
    private final GamePublisher publisher;

    @Inject
    public GameMemberService(GameTransactions transactions, Set<GameBindingHook> hooks, GamePublisher publisher) {
        this.transactions = transactions;
        this.hooks = hooks;
        this.publisher = publisher;
    }

    public GameMemberService(GameTransactions transactions, Set<GameBindingHook> hooks) {
        this(transactions, hooks, GamePublisher.NONE);
    }

    public GameMemberService(GameTransactions transactions) {
        this(transactions, Set.of());
    }

    /** After commit: the session's members read their status again (roster, labels, revisions). */
    static void publishStatus(GameTransaction transaction, GamePublisher publisher, long sessionId) {
        transaction.afterCommit(() -> publisher.invalidate(
                new GamePublisher.Invalidation(sessionId, GamePublisher.STATUS, null)));
    }

    private static GameMember member(GameTransaction transaction, long sessionId, long memberId) throws Exception {
        return GameMemberRepository.find(transaction, sessionId, memberId)
                .orElseThrow(() -> GameErrors.notFound("Game member not found"));
    }

    // Reads -------------------------------------------------------------------------------------------------

    public List<GameMember> list(long sessionId) throws Exception {
        return transactions.read(transaction -> {
            if (GameSessionRepository.find(transaction, sessionId).isEmpty()) {
                throw GameErrors.notFound("Game session not found");
            }
            return GameMemberRepository.list(transaction, sessionId);
        });
    }

    public GameMember get(long sessionId, long memberId) throws Exception {
        return transactions.read(transaction -> member(transaction, sessionId, memberId));
    }

    /** The membership of an account in the open session it plays in, if any. */
    public Optional<Membership> find(long userId) throws Exception {
        return transactions.read(transaction -> GameMemberRepository.byUser(transaction, userId).map(
                member -> new Membership(member.gameSessionId(), member.id(), member.role(), member.number(),
                        member.trackerId(), member.displayName())));
    }

    /** What an account may do with drawings in the open session it plays in, or empty without one. */
    public Optional<DrawingUtil.Membership> drawingMembership(long userId) throws Exception {
        return transactions.read(transaction -> {
            Optional<GameMember> member = GameMemberRepository.byUser(transaction, userId);
            if (member.isEmpty()) {
                return Optional.empty();
            }
            long sessionId = member.get().gameSessionId();
            String role = member.get().role();
            GameStatus.Drawings drawings = GameSettings.read(transaction, sessionId).drawings(role);
            return Optional.of(new DrawingUtil.Membership(sessionId, role, drawings.edit(), drawings.shared()));
        });
    }

    /** The member an account plays now; 403 when the account takes part in no game. */
    public GameMember caller(long userId) throws Exception {
        return transactions.read(transaction -> GameMemberRepository.byUser(transaction, userId))
                .orElseThrow(() -> GameErrors.forbidden(GameMemberRepository.NO_MEMBER));
    }

    /** The membership of an account; 403 when the account takes part in no game. */
    public Membership membership(long userId) throws Exception {
        return find(userId).orElseThrow(() -> GameErrors.forbidden(GameMemberRepository.NO_MEMBER));
    }

    // Changes of a setup ------------------------------------------------------------------------------------

    /**
     * Applies the consequences of a changed binding to a locked member, after its links were derived again: revokes
     * its proximity grants, runs the hooks, which judge the new links, and advances the member state revision.
     */
    void settle(GameTransaction transaction, GameMember before) throws Exception {
        long sessionId = before.gameSessionId();
        GameMember after = member(transaction, sessionId, before.id());
        Set<Long> recipients = Set.copyOf(transaction.list("SELECT DISTINCT userid FROM tc_game_proximity_grants"
                + " WHERE gamesessionid = ? AND (recipientmemberid = ? OR targetmemberid = ?)",
                rows -> rows.getLong(1), sessionId, before.id(), before.id()));
        if (GameProximityRepository.revokeMember(transaction, sessionId, before.id()) > 0) {
            transaction.afterCommit(() -> publisher.proximityAccess(sessionId, recipients));
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.PROXIMITY, null)));
        }
        for (GameBindingHook hook : hooks) {
            hook.bindingChanged(transaction, before, after);
        }
        transaction.bumpMemberState(before.id());
    }

    /**
     * After an account became an administrator or stopped being one: its links to the devices and groups of every
     * session become those it has now.
     */
    public void administratorChanged(long userId) throws Exception {
        for (long sessionId : transactions.read(transaction -> transaction.list(
                "SELECT id FROM tc_game_sessions ORDER BY id", rows -> rows.getLong(1)))) {
            transactions.write(transaction -> {
                transaction.lockSession(sessionId);
                return GameMemberAccess.sync(transaction, publisher, GameMemberAccess.Former.accounts(Set.of(userId)));
            });
        }
    }

    // Retirement --------------------------------------------------------------------------------------------

    /** Why a retired member's running speedhunt, live uploads and the requests on it ended. */
    static final String RETIRED = "The member was retired";

    /** Retires an active member whose state is locked; its links and {@link #settle} follow. */
    void end(GameTransaction transaction, GameMember member) throws Exception {
        if (GameChangeEvents.started(transaction, member.gameSessionId())) {
            GameChangeEvents.memberRetired(transaction, publisher, member);
        }
        endActivity(transaction, member);
        if (GameMember.hasState(member.role())) {
            GameTimetableService.memberRetired(transaction, publisher, member.gameSessionId(), member.id());
        }
        GameMemberAccounts.end(transaction, member.gameSessionId(), member.id());
        GameMemberRepository.retire(transaction, member.gameSessionId(), member.id());
    }

    /**
     * Ends what a retiring member takes part in, so nothing waits for a member that can no longer act or be acted
     * on: its running speedhunt (terminated, and armed fakes on the pings it did not reach are returned), its active
     * live uploads as their source or relay recipient, its hunter proximity joker ({@code retired}), its open ride or
     * building visit and the open decisions about its penalties, and hunters' open requests on it. Its catch, breaks
     * and history stay; its own requests and plans end through the binding hooks.
     */
    private void endActivity(GameTransaction transaction, GameMember member) throws Exception {
        long sessionId = member.gameSessionId();
        Set<Long> owners = new java.util.HashSet<>();
        boolean history = false;
        var run = GameStateRepository.activeRun(transaction, sessionId, member.id());
        if (run.isPresent()) {
            GameStateRepository.endRun(transaction, sessionId, run.get().id(), GameState.TERMINATED, RETIRED);
            GameChangeEvents.speedhuntEnded(transaction, publisher, sessionId, run.get(), GameState.TERMINATED,
                    RETIRED);
            for (var plan : GameJokerRepository.plans(transaction, sessionId, "p.boundrunid = ? AND "
                    + GameJokerRepository.ARMED, run.get().id())) {
                GameJokerRepository.release(transaction, publisher,
                        GameJokerRepository.reservation(transaction, sessionId, plan.reservationId()).orElseThrow(),
                        "Server", "The speedhunt ended when its target was retired");
                owners.add(plan.memberId());
            }
            history = true;
        }
        GameTransportPenalties.memberOut(transaction, publisher, sessionId, member, "Server");
        GameOperations uploads = new GameOperations(transaction, sessionId, "Server", null, publisher);
        for (GameState.LiveUpload upload : GameStateRepository.activeUploads(transaction, sessionId)) {
            if (Objects.equals(upload.sourceMemberId(), member.id())
                    || Objects.equals(upload.recipientMemberId(), member.id())) {
                // Each ends with its ended event; a retirement neither fails a live ping nor completes a run.
                uploads.endUpload(upload, GameLiveEvents.RETIRED);
                history |= GameState.SPEEDHUNT_PING.equals(upload.purpose());
            }
        }
        // Its hunter proximity joker ends; the joker stays used. Retirement announces every member's status.
        uploads.memberLeft(member.id(), GameHunterProximityRepository.RETIRED);
        owners.addAll(uploads.jokerMembers());
        boolean requests = false;
        boolean pool = false;
        for (GameRequest request : GameRequestRepository.open(transaction, sessionId)) {
            if (request.targetMemberId() == null || request.targetMemberId() != member.id()
                    || Objects.equals(request.requesterMemberId(), member.id())) {
                continue;
            }
            String status = GameRequest.EXECUTING.equals(request.status()) ? GameRequest.FAILED : GameRequest.EXPIRED;
            var settled = GameRequestRepository.finish(transaction, publisher, request, status,
                    new GameText(RETIRED, "Diese Person nimmt nicht mehr am Spiel teil"), null, false);
            owners.addAll(settled.members());
            pool |= settled.pool();
            requests = true;
        }
        if (pool) {
            owners.addAll(GameMemberRepository.hunters(transaction, sessionId));
        }
        if (history) {
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.SPEEDHUNT_HISTORY, null)));
        }
        if (requests) {
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.REQUESTS, null)));
        }
        if (!owners.isEmpty()) {
            Set<Long> recipients = Set.copyOf(owners);
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.JOKERS, recipients)));
        }
    }

}
