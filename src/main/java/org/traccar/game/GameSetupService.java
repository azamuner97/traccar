/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The setup of a session in one call: the whole list of who plays what, the group names and who sees whose real
 * trackers. The server compares it with what is stored and makes the difference in one transaction: members, their
 * trackers and copies, the groups and the links. Either all of it is done or nothing.
 *
 * <p>A place keeps its member while its role and number stay. Another role or number retires the member and creates a
 * new one, because numbers are never used again and the review needs the old track. Whoever has played a place gets
 * one from which they would see its copies only when it is retired. The list can change while the game runs, but not in
 * a closed session.
 *
 * <p>A dry run does the same work and takes it back, so it answers exactly what the update would, refusals included.
 */
@Singleton
public class GameSetupService {

    /** The refusal of an unfenced update whose session was opened before it locked the session. */
    static final String OPENED = "This session is open now; this change requires the game controller lease";

    private final GameTransactions transactions;
    private final GameMemberService members;
    private final GamePublisher publisher;

    @Inject
    public GameSetupService(GameTransactions transactions, GameMemberService members, GamePublisher publisher) {
        this.transactions = transactions;
        this.members = members;
        this.publisher = publisher;
    }

    private static long revision(GameTransaction transaction, long sessionId) throws SQLException {
        return transaction.first("SELECT setuprevision FROM tc_game_sessions WHERE id = ?", rows -> rows.getLong(1),
                sessionId).orElseThrow(() -> GameErrors.notFound("Game session not found"));
    }

    public GameSetup.View get(long sessionId) throws Exception {
        return transactions.read(transaction -> view(transaction, sessionId, List.of(), List.of()));
    }

    private static GameSetup.View view(GameTransaction transaction, long sessionId, List<GameSetup.Change> changes,
                                       List<GameSetup.Warning> warnings) throws SQLException {
        long revision = revision(transaction, sessionId);
        Map<String, String> stored = GameMemberRepository.groupNames(transaction, sessionId);
        Map<String, String> groups = new LinkedHashMap<>();
        GameMember.TRACKED.forEach(role -> groups.put(role, stored.get(role)));
        List<GameSetup.Access> access = GameSessionAccess.read(transaction, sessionId).stream()
                .map(item -> new GameSetup.Access(item.viewer(), item.target()))
                .sorted(Comparator.comparing(GameSetup.Access::viewer).thenComparing(GameSetup.Access::target))
                .toList();
        List<GameSetup.Member> list = new ArrayList<>();
        for (GameMember member : GameMemberRepository.list(transaction, sessionId)) {
            if (member.active()) {
                list.add(new GameSetup.Member(member.id(), member.role(), member.number(), member.displayName(),
                        member.userId(), member.userId() == null ? null
                                : GameMemberRepository.userLabel(transaction, member.userId()).orElse(null),
                        member.trackerId()));
            }
        }
        return new GameSetup.View(revision, GamePhaseService.phase(transaction, sessionId), groups, access, list,
                changes, warnings);
    }

    /** Makes the session the one of the update; {@link GameSetup.Rejected} when it breaks rules. */
    public GameSetup.View update(long sessionId, GameSetup.Update update, boolean dryRun) throws Exception {
        if (update.expectedRevision() == null || update.groups() == null || update.realDeviceAccess() == null
                || update.members() == null) {
            throw GameErrors.invalid("expectedRevision, groups, realDeviceAccess and members are required");
        }
        if (!dryRun) {
            return transactions.write(transaction -> new Run(transaction, sessionId, update).run());
        }
        return transactions.rehearse(transaction -> {
            Run run = new Run(transaction, sessionId, update);
            return run.withoutNewIds(run.run());
        });
    }

    private static Map<Long, GameMember> byId(Collection<GameMember> members) {
        Map<Long, GameMember> result = new TreeMap<>();
        members.forEach(member -> result.put(member.id(), member));
        return result;
    }

    /** One update inside its transaction. */
    private final class Run {
        private final GameTransaction transaction;
        private final long sessionId;
        private final GameSetup.Update update;
        /** The members as they were, and new ones as they were created: without account and tracker. */
        private final Map<Long, GameMember> before = new TreeMap<>();
        private final Set<Long> created = new HashSet<>();
        private final List<GameSetup.Change> changes = new ArrayList<>();
        private boolean open;
        private boolean started;

        Run(GameTransaction transaction, long sessionId, GameSetup.Update update) {
            this.transaction = transaction;
            this.sessionId = sessionId;
            this.update = update;
        }

        GameSetup.View run() throws Exception {
            transaction.lockSession(sessionId);
            open = GamePhaseService.open(transaction, sessionId);
            if (open && GameUnfencedWrites.marked(sessionId)) {
                throw GameControllerService.locked(OPENED);
            }
            if (GamePhaseService.CLOSED.equals(GamePhaseService.phase(transaction, sessionId))) {
                throw GameErrors.conflict("The session is closed; open it again before changing its setup");
            }
            long revision = revision(transaction, sessionId);
            if (update.expectedRevision() != revision) {
                throw GameErrors.revisionConflict("Setup", revision);
            }
            transaction.lockMemberStates(GameMemberRepository.memberIds(transaction, sessionId));
            before.putAll(byId(GameMemberRepository.list(transaction, sessionId)));
            started = GameChangeEvents.started(transaction, sessionId);
            GameSetupRules.Plan plan = GameSetupRules.check(transaction, update, before.values());

            GameSetupDevices devices = new GameSetupDevices(transaction, names(plan));
            devices.groups();
            Map<Long, GameSetupRules.Target> people = members(plan.targets());
            bind(people);
            devices.devices();
            GameSessionAccess.replace(transaction, sessionId, plan.switches());
            devices.publish(publisher);
            settle();
            transaction.update("UPDATE tc_game_sessions SET setuprevision = setuprevision + 1 WHERE id = ?",
                    sessionId);
            transaction.bumpSession();
            GameMemberService.publishStatus(transaction, publisher, sessionId);
            // Other operators have the session open too, and it can be one that tells its members nothing.
            transaction.afterCommit(() -> publisher.operators(GameSessionService.SESSIONS_INVALIDATION));
            return view(transaction, sessionId, changes, warnings(plan));
        }

        /** The group names; without supporters their group keeps its name, which the retired ones still carry. */
        private Map<String, String> names(GameSetupRules.Plan plan) throws SQLException {
            Map<String, String> result = new TreeMap<>(GameMemberRepository.groupNames(transaction, sessionId));
            result.putAll(plan.groups());
            return result;
        }

        private void change(String action, Integer index, GameMember member) {
            changes.add(new GameSetup.Change(action, index, member.id(), member.role(), member.number(),
                    member.displayName()));
        }

        private GameMember stored(long memberId) throws SQLException {
            return GameMemberRepository.find(transaction, sessionId, memberId).orElseThrow();
        }

        /** Retires, renames and creates members; returns the places to bind, by account in ascending order. */
        private Map<Long, GameSetupRules.Target> members(List<GameSetupRules.Target> targets) throws Exception {
            Map<Long, GameSetupRules.Target> kept = new HashMap<>();
            Map<Long, Integer> places = new HashMap<>();
            for (GameSetupRules.Target target : targets) {
                if (target.current() != null) {
                    kept.put(target.current().id(), target);
                }
                places.put(update.members().get(target.index()).id(), target.index());
            }
            for (GameMember member : List.copyOf(before.values())) {
                if (member.active() && !kept.containsKey(member.id())) {
                    members.end(transaction, member);
                    change("retire", places.get(member.id()), member);
                }
            }
            Map<Long, GameSetupRules.Target> people = new TreeMap<>();
            for (GameSetupRules.Target target : targets) {
                GameMember member = target.current();
                if (member == null) {
                    long id = GameMemberRepository.insert(transaction, sessionId, target.role(), target.number(),
                            target.displayName());
                    member = stored(id);
                    before.put(id, member);
                    created.add(id);
                    change("create", target.index(), member);
                    if (started) {
                        GameChangeEvents.memberAdded(transaction, publisher, member);
                    }
                } else if (!member.displayName().equals(target.displayName())) {
                    GameMemberRepository.setDisplayName(transaction, sessionId, member.id(), target.displayName());
                    change("rename", target.index(), stored(member.id()));
                    if (started) {
                        GameChangeEvents.memberRenamed(transaction, publisher, member);
                    }
                }
                if (Objects.equals(member.userId(), target.personId())) {
                    continue;
                }
                if (!created.contains(member.id())) {
                    change("person", target.index(), stored(member.id()));
                    // Every account is released first, because two members may swap theirs before the first opening.
                    GameMemberAccounts.end(transaction, sessionId, member.id());
                    GameMemberRepository.setUser(transaction, sessionId, member.id(), null);
                    if (started) {
                        GameChangeEvents.memberAccount(transaction, publisher, member, target.personId() != null);
                    }
                }
                if (target.personId() != null) {
                    people.put(target.personId(), new GameSetupRules.Target(target.index(), member, target.role(),
                            target.number(), target.displayName(), target.personId()));
                }
            }
            return people;
        }

        private void bind(Map<Long, GameSetupRules.Target> people) throws SQLException {
            if (open) {
                GameMemberAccounts.checkFree(transaction, sessionId, people.keySet());
            }
            for (var entry : people.entrySet()) {
                long memberId = entry.getValue().current().id();
                GameMemberRepository.setUser(transaction, sessionId, memberId, entry.getKey());
                if (open) {
                    GameMemberAccounts.begin(transaction, sessionId, memberId, entry.getKey());
                }
            }
        }

        /** Derives the links, judges them, and lets every member whose account or tracker changed follow. */
        private void settle() throws Exception {
            Map<Long, GameMember> after = byId(GameMemberRepository.list(transaction, sessionId));
            List<GameMember> changed = new ArrayList<>();
            Set<Long> accounts = new HashSet<>();
            Set<Long> playing = new HashSet<>();
            Set<Long> replaced = new HashSet<>();
            for (GameMember old : before.values()) {
                GameMember now = after.get(old.id());
                boolean account = !Objects.equals(old.userId(), now.userId());
                if (account) {
                    accounts.add(old.userId());
                    playing.add(old.openUserId());
                    playing.add(now.openUserId());
                }
                if (old.trackerId() != null && !old.trackerId().equals(now.trackerId())) {
                    replaced.add(old.trackerId());
                    if (started) {
                        GameChangeEvents.memberTracker(transaction, publisher, old, now.trackerId());
                    }
                }
                if (account || old.active() != now.active() || !Objects.equals(old.trackerId(), now.trackerId())) {
                    changed.add(old);
                }
            }
            accounts.remove(null);
            playing.remove(null);
            GameMemberAccess.sync(transaction, publisher, new GameMemberAccess.Former(accounts, replaced));
            GameAccessRule.checkDerived(transaction, sessionId, "The setup cannot be changed");
            for (GameMember member : changed) {
                members.settle(transaction, member);
            }
            if (!changed.isEmpty()) {
                // A person who left one member for another lost the fields with the first, if that came last.
                GamePlayingFieldLinks.sync(transaction, publisher);
            }
            GamePhaseService.tell(transaction, publisher, playing);
        }

        private List<GameSetup.Warning> warnings(GameSetupRules.Plan plan) throws SQLException {
            List<GameSetup.Warning> result = new ArrayList<>();
            if (plan.targets().stream().noneMatch(target -> GameMember.HUNTER.equals(target.role()))) {
                result.add(new GameSetup.Warning("noHunter", "Nobody plays as " + plan.groups().get(GameMember.HUNTER)
                        + "."));
            }
            List<String> blocked = transaction.list("SELECT u.name FROM tc_game_session_members m JOIN tc_users u"
                    + " ON u.id = m.userid WHERE m.gamesessionid = ? AND u.disabled = TRUE ORDER BY u.name, u.id",
                    rows -> rows.getString(1), sessionId);
            if (!blocked.isEmpty()) {
                result.add(new GameSetup.Warning("personBlocked", "Blocked, so they cannot sign in: "
                        + String.join(", ", blocked) + "."));
            }
            return result;
        }

        /** The answer of a dry run: what does not exist has no ID. */
        GameSetup.View withoutNewIds(GameSetup.View view) {
            List<GameSetup.Member> list = view.members().stream().map(member -> new GameSetup.Member(
                    created.contains(member.id()) ? null : member.id(), member.role(), member.number(),
                    member.displayName(), member.personId(), member.personName(),
                    Objects.equals(member.trackerId(), before.get(member.id()).trackerId()) ? member.trackerId()
                            : null)).toList();
            List<GameSetup.Change> differences = view.changes().stream().map(change -> new GameSetup.Change(
                    change.action(), change.index(), created.contains(change.memberId()) ? null : change.memberId(),
                    change.role(), change.number(), change.displayName())).toList();
            return new GameSetup.View(view.revision(), view.phase(), view.groups(), view.realDeviceAccess(), list,
                    differences, view.warnings());
        }
    }

}
