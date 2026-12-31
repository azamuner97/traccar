/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.traccar.config.Config;
import org.traccar.config.Keys;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The own phone app of the members: what it has to know, the one phone that sends for each member, and whether that
 * phone works. Operators read the phones of a session and get keys to simulate members.
 *
 * <p>An app learns that its configuration changed from {@code game-status}, which its account gets for every change of
 * its session, member and groups, and here for every change of the member's key. Operators get
 * {@link GamePublisher#READY}. A phone that becomes silent is not announced, because nothing happens then.
 */
@Singleton
public class GameAppService {

    /** A report sooner than this after the last contact has no effect. */
    static final Duration STATUS_INTERVAL = Duration.ofSeconds(30);
    /** A phone that sent something this recently is not replaced by the simulation. */
    static final Duration SENDING = Duration.ofMinutes(10);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Boolean>> CHECKS = new TypeReference<>() {
    };

    /** A stored report. */
    private record Stored(GameApp.Phone phone, Instant readyAt, Instant lastContactAt) {
    }

    private final GameTransactions transactions;
    private final GamePublisher publisher;
    private final String positionUrl;

    @Inject
    public GameAppService(GameTransactions transactions, GamePublisher publisher, Config config) {
        this.transactions = transactions;
        this.publisher = publisher;
        String url = config.getString(Keys.GAME_POSITION_URL);
        positionUrl = url == null || url.isBlank() ? null : url.strip();
    }

    // The app -----------------------------------------------------------------------------------------------

    /**
     * What the account's app has to know. A prepared session looks like none. {@code phoneReady} is about the phone
     * that asks, or without {@code phoneId} about any, and {@code otherDeviceReady} about everything else that can
     * send for the member: another phone or the simulation.
     */
    public GameApp.Config config(long userId, String phoneId) throws Exception {
        return transactions.read(transaction -> {
            Optional<GameMember> found = GameMemberRepository.byUser(transaction, userId);
            if (found.isEmpty()) {
                return GameMemberAccounts.closedSession(transaction, userId)
                        .map(last -> config(GamePhaseService.CLOSED, new GameApp.Session(last.id(), last.name()), null,
                                Map.of(), false, false, false))
                        .orElseGet(() -> config(GameApp.NONE, null, null, Map.of(), false, false, false));
            }
            GameMember member = found.get();
            boolean phoneReady = phoneReady(transaction, member, phoneId);
            String name = transaction.first("SELECT name FROM tc_game_sessions WHERE id = ?",
                    rows -> rows.getString(1), member.gameSessionId()).orElseThrow();
            return config(GamePhaseService.OPEN, new GameApp.Session(member.gameSessionId(), name),
                    new GameApp.Member(member.id(), member.role(), member.number(), member.displayName()),
                    GameMemberRepository.groupNames(transaction, member.gameSessionId()), member.trackerId() != null,
                    phoneReady, !phoneReady && anyReady(transaction, member));
        });
    }

    private static boolean anyReady(GameTransaction transaction, GameMember member) throws SQLException {
        return member.trackerId() == null ? phoneReady(transaction, member, null)
                : keyKinds(transaction, member.gameSessionId()).containsKey(member.id());
    }

    private static boolean phoneReady(GameTransaction transaction, GameMember member, String phoneId)
            throws SQLException {
        Optional<String> last = stored(transaction, member).filter(stored -> stored.readyAt() != null)
                .map(stored -> stored.phone().phoneId());
        if (phoneId != null && !last.equals(Optional.of(phoneId))) {
            return false;
        }
        return member.trackerId() == null ? last.isPresent()
                : GameTrackerKeys.PHONE.equals(keyKinds(transaction, member.gameSessionId()).get(member.id()));
    }

    private GameApp.Config config(String phase, GameApp.Session session, GameApp.Member member,
                                  Map<String, String> groups, boolean sends, boolean phoneReady,
                                  boolean otherDeviceReady) {
        String content = json(new GameApp.Config(null, phase, session, member, groups, sends, positionUrl,
                phoneReady, otherDeviceReady));
        return new GameApp.Config(GameTrackerKeys.hash(content).substring(0, 32), phase, session, member, groups,
                sends, positionUrl, phoneReady, otherDeviceReady);
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String optional(String value, int limit, String label) {
        return value == null ? null : GameErrors.text(value, limit, label);
    }

    /** A valid report, with every check. A required one that the app forgot has failed. */
    private static GameApp.Phone valid(GameApp.Phone phone) {
        if (phone.checks() == null) {
            throw GameErrors.invalid("checks is required");
        }
        Map<String, Boolean> checks = new LinkedHashMap<>();
        GameApp.REQUIRED.forEach(check -> checks.put(check, phone.checks().getOrDefault(check, false)));
        GameApp.HINTS.forEach(check -> checks.put(check, phone.checks().get(check)));
        if (!checks.keySet().containsAll(phone.checks().keySet())) {
            throw GameErrors.invalid("Unknown check");
        }
        Integer level = phone.batteryLevel();
        if (level != null && (level < 0 || level > 100)) {
            throw GameErrors.invalid("batteryLevel must be a whole number from 0 to 100");
        }
        return new GameApp.Phone(GameErrors.text(phone.phoneId(), 64, "phoneId"),
                optional(phone.phoneName(), 128, "phoneName"), optional(phone.platform(), 32, "platform"),
                optional(phone.appVersion(), 64, "appVersion"), checks, level);
    }

    private static GameMember member(GameTransaction transaction, long userId) throws SQLException {
        Optional<GameMember> member = GameMemberRepository.byUser(transaction, userId);
        if (member.isEmpty()) {
            throw GameMemberAccounts.noGame(transaction, userId);
        }
        return member.get();
    }

    /** The account's member with its session locked; whoever lost the member meanwhile is refused. */
    private static GameMember lock(GameTransaction transaction, long userId, GameMember resolved) throws SQLException {
        transaction.lockSession(resolved.gameSessionId());
        GameMember member = member(transaction, userId);
        if (member.gameSessionId() != resolved.gameSessionId()) {
            throw GameErrors.conflict("The account changed to another session; try again");
        }
        return member;
    }

    /** Makes this phone the one that sends for the account's member; the key of any other phone ends. */
    public GameApp.Key ready(long userId, GameApp.Phone report) throws Exception {
        GameApp.Phone phone = valid(report);
        GameMember resolved = transactions.read(transaction -> member(transaction, userId));
        return transactions.write(transaction -> {
            GameMember member = lock(transaction, userId, resolved);
            String key = member.trackerId() == null ? null
                    : GameTrackerKeys.create(transaction, member.id(), phone.phoneId());
            store(transaction, member, stored(transaction, member).isPresent(), phone, transaction.now());
            announce(transaction, Set.of(userId));
            return new GameApp.Key(key, key == null ? null : positionUrl);
        });
    }

    /**
     * Stores what the phone of the account's member reports. It has no effect shortly after the last contact, nor from
     * another phone than the one that was made ready.
     */
    public void status(long userId, GameApp.Phone report) throws Exception {
        GameApp.Phone phone = valid(report);
        GameMember resolved = transactions.read(transaction -> {
            GameMember member = member(transaction, userId);
            return ignored(transaction, stored(transaction, member), phone) ? null : member;
        });
        if (resolved == null) {
            return;
        }
        transactions.write(transaction -> {
            GameMember member = lock(transaction, userId, resolved);
            Optional<Stored> before = stored(transaction, member);
            if (!ignored(transaction, before, phone)) {
                store(transaction, member, before.isPresent(), phone, before.map(Stored::readyAt).orElse(null));
                if (before.isEmpty() || !before.get().phone().equals(phone)) {
                    announce(transaction, Set.of());
                }
            }
            return null;
        });
    }

    /** The person signs out on this phone. Nothing changes when another one was made ready, or the simulation runs. */
    public void signedOut(long userId, String phone) throws Exception {
        String phoneId = GameErrors.text(phone, 64, "phoneId");
        GameMember resolved = transactions.read(transaction -> {
            Optional<GameMember> member = GameMemberRepository.byUser(transaction, userId);
            return member.isPresent() && phoneReady(transaction, member.get(), phoneId) ? member.get() : null;
        });
        if (resolved == null) {
            return;
        }
        transactions.write(transaction -> {
            GameMember member = lock(transaction, userId, resolved);
            if (phoneReady(transaction, member, phoneId)) {
                if (member.trackerId() == null) {
                    transaction.update("UPDATE tc_game_app_status SET readyat = NULL WHERE memberid = ?", member.id());
                } else {
                    GameTrackerKeys.end(transaction, member.id(), true);
                }
                announce(transaction, Set.of(userId));
            }
            return null;
        });
    }

    private static boolean ignored(GameTransaction transaction, Optional<Stored> stored, GameApp.Phone phone) {
        return stored.isPresent()
                && (stored.get().lastContactAt().plus(STATUS_INTERVAL).isAfter(transaction.now())
                || stored.get().readyAt() != null && !stored.get().phone().phoneId().equals(phone.phoneId()));
    }

    private void announce(GameTransaction transaction, Set<Long> accounts) {
        transaction.afterCommit(() -> publisher.operators(GamePublisher.READY));
        if (!accounts.isEmpty()) {
            transaction.afterCommit(() -> publisher.accounts(accounts, GamePublisher.STATUS));
        }
    }

    // Reports -----------------------------------------------------------------------------------------------

    private static Optional<Stored> stored(GameTransaction transaction, GameMember member) throws SQLException {
        return Optional.ofNullable(stored(transaction, member.gameSessionId()).get(member.id()));
    }

    private static Map<Long, Stored> stored(GameTransaction transaction, long sessionId) throws SQLException {
        Map<Long, Stored> result = new HashMap<>();
        transaction.list("SELECT * FROM tc_game_app_status WHERE gamesessionid = ?", rows -> result.put(
                rows.getLong("memberid"), new Stored(new GameApp.Phone(rows.getString("phoneid"),
                        rows.getString("phonename"), rows.getString("platform"), rows.getString("appversion"),
                        checks(rows.getString("checks")), rows.getObject("batterylevel", Integer.class)),
                        GameTime.get(rows, "readyat"), GameTime.get(rows, "lastcontactat"))), sessionId);
        return result;
    }

    private static Map<String, Boolean> checks(String json) {
        try {
            return JSON.readValue(json, CHECKS);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void store(GameTransaction transaction, GameMember member, boolean exists, GameApp.Phone phone,
                              Instant readyAt) throws SQLException {
        String sql = exists
                ? "UPDATE tc_game_app_status SET phoneid = ?, phonename = ?, platform = ?, appversion = ?, checks = ?,"
                        + " batterylevel = ?, readyat = ?, lastcontactat = ? WHERE gamesessionid = ? AND memberid = ?"
                : "INSERT INTO tc_game_app_status (phoneid, phonename, platform, appversion, checks, batterylevel,"
                        + " readyat, lastcontactat, gamesessionid, memberid) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        transaction.update(sql, phone.phoneId(), phone.phoneName(), phone.platform(), phone.appVersion(),
                json(phone.checks()), phone.batteryLevel(), readyAt, transaction.now(), member.gameSessionId(),
                member.id());
    }

    /** The kind of each member's current key. */
    private static Map<Long, String> keyKinds(GameTransaction transaction, long sessionId) throws SQLException {
        Map<Long, String> result = new HashMap<>();
        transaction.list("SELECT activememberid, kind FROM tc_game_tracker_keys WHERE gamesessionid = ?"
                + " AND activememberid IS NOT NULL", rows -> result.put(rows.getLong(1), rows.getString(2)),
                sessionId);
        return result;
    }

    // Operators ---------------------------------------------------------------------------------------------

    /** The phones of a session's active members. */
    public List<GameApp.Ready> list(long sessionId) throws Exception {
        return transactions.read(transaction -> {
            boolean open = GamePhaseService.open(transaction, sessionId);
            int enough = GameExecutionService.running(transaction, sessionId) ? GameApp.BATTERY_IN_GAME
                    : GameApp.BATTERY_BEFORE_GAME;
            Duration warning = GameSettings.read(transaction, sessionId).locationWarning();
            Map<Long, Stored> phones = stored(transaction, sessionId);
            Map<Long, String> keys = keyKinds(transaction, sessionId);
            List<GameMember> members = GameMemberRepository.list(transaction, sessionId).stream()
                    .filter(GameMember::active).toList();
            Map<Long, GamePositions.Fix> fixes = GamePositions.latest(transaction, members.stream()
                    .map(GameMember::trackerId).filter(Objects::nonNull).toList());
            List<GameApp.Ready> result = new ArrayList<>();
            for (GameMember member : members) {
                GamePositions.Fix fix = member.trackerId() == null ? null : fixes.get(member.trackerId());
                result.add(ready(member, phones.get(member.id()), keys.get(member.id()),
                        fix == null ? null : fix.fixTime(), open ? transaction.now().minus(warning) : null, enough));
            }
            return result;
        });
    }

    private static List<String> failed(GameApp.Phone phone, List<String> checks) {
        return checks.stream().filter(check -> Boolean.FALSE.equals(phone.checks().get(check))).toList();
    }

    /** What makes the location of a sending phone worse. */
    private static List<String> hints(GameApp.Phone phone, int enoughBattery) {
        List<String> result = new ArrayList<>(failed(phone, GameApp.HINTS));
        if (phone.batteryLevel() != null && phone.batteryLevel() < enoughBattery) {
            result.add(GameApp.BATTERY_LOW);
        }
        return result;
    }

    /** {@code oldest} is the time after which a location must have been recorded, or null when none is expected. */
    private static GameApp.Ready ready(GameMember member, Stored stored, String keyKind, Instant fixTime,
                                       Instant oldest, int enoughBattery) {
        boolean sends = member.trackerId() != null;
        GameApp.Phone phone = stored == null ? null : stored.phone();
        List<String> missing = phone == null ? List.of()
                : failed(phone, sends ? GameApp.REQUIRED : GameApp.ALERT_CHECKS);
        List<String> hints = phone == null || !sends ? List.of() : hints(phone, enoughBattery);
        Instant readyAt = stored == null ? null : stored.readyAt();
        String state;
        if (member.userId() == null) {
            state = GameApp.PLACEHOLDER;
        } else if (readyAt == null) {
            state = GameApp.NEVER;
        } else if (sends && (!GameTrackerKeys.PHONE.equals(keyKind) || oldest != null && readyAt.isBefore(oldest)
                && (fixTime == null || fixTime.isBefore(oldest)))) {
            // Without a key of its own, because the simulation took over, nothing of the phone arrives either.
            state = GameApp.LOST;
        } else {
            state = missing.isEmpty() ? GameApp.READY : GameApp.INCOMPLETE;
        }
        return new GameApp.Ready(member.id(), member.role(), member.number(), member.displayName(), state, missing,
                hints, GameTrackerKeys.SIMULATION.equals(keyKind), phone == null ? null : phone.phoneName(),
                phone == null ? null : phone.platform(), phone == null ? null : phone.appVersion(),
                phone == null ? null : phone.checks(), phone == null ? null : phone.batteryLevel(), readyAt,
                stored == null ? null : stored.lastContactAt(), fixTime);
    }

    /**
     * New keys to simulate these members of an open session with, for all or for none: 409 while a phone of one of them
     * is sending. A phone that is made ready again ends the key.
     */
    public List<GameApp.SimulationKey> simulate(long sessionId, List<Long> memberIds) throws Exception {
        if (memberIds == null || memberIds.isEmpty() || memberIds.stream().anyMatch(Objects::isNull)) {
            throw GameErrors.invalid("memberIds is required");
        }
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            if (!GamePhaseService.open(transaction, sessionId)) {
                throw GameErrors.conflict("Open the session before simulating its members");
            }
            Map<Long, Stored> phones = stored(transaction, sessionId);
            Map<Long, String> keys = keyKinds(transaction, sessionId);
            Instant since = transaction.now().minus(SENDING);
            List<GameMember> members = new ArrayList<>();
            List<GameErrors.SendingMember> sending = new ArrayList<>();
            for (long id : new TreeSet<>(memberIds)) {
                GameMember member = GameMemberRepository.find(transaction, sessionId, id)
                        .orElseThrow(() -> GameErrors.notFound("Game member not found"));
                if (!member.active() || member.trackerId() == null) {
                    throw GameErrors.conflict(GameMemberRepository.groupLabel(transaction, member)
                            + (member.active() ? " has no tracker" : " is retired"));
                }
                Stored phone = phones.get(id);
                if (phone != null && phone.lastContactAt().isAfter(since)
                        || GameTrackerKeys.PHONE.equals(keys.get(id)) && uploadedSince(transaction, member, since)) {
                    sending.add(new GameErrors.SendingMember(id, member.displayName()));
                }
                members.add(member);
            }
            if (!sending.isEmpty()) {
                throw GameErrors.phonesSending(sending);
            }
            List<GameApp.SimulationKey> result = new ArrayList<>();
            Set<Long> accounts = new HashSet<>();
            for (GameMember member : members) {
                result.add(new GameApp.SimulationKey(member.id(),
                        GameTrackerKeys.create(transaction, member.id(), null)));
                if (member.openUserId() != null && GameTrackerKeys.PHONE.equals(keys.get(member.id()))) {
                    accounts.add(member.openUserId());
                }
            }
            announce(transaction, accounts);
            return result;
        });
    }

    /** Whether the member's tracker received an upload after this time, also one with old positions. */
    private static boolean uploadedSince(GameTransaction transaction, GameMember member, Instant since)
            throws SQLException {
        return transaction.first("SELECT lastupdate FROM tc_devices WHERE id = ? AND lastupdate IS NOT NULL",
                rows -> rows.getTimestamp(1).toInstant(), member.trackerId()).filter(since::isBefore).isPresent();
    }

}
