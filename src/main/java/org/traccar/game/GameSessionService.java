/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Game sessions of data model 2: identity, the aggregate revision, and versioned settings.
 *
 * <p>The settings revision guards configuration edits; the session name is set at creation and never changes. The
 * aggregate revision advances with every committed change of the session and is for operators only (plan §2.4).
 */
@Singleton
public class GameSessionService {

    public static final int MAX_SETTINGS_LENGTH = 8 * 1024 * 1024;

    /** The game-session API version; a Tool that expects another version stops at connection to this server. */
    public static final int API_VERSION = 26;
    /** The operators' WebSocket invalidation of the session list. */
    public static final String SESSIONS_INVALIDATION = "game-sessions";

    public record Settings(int schemaVersion, long revision, JsonNode settings, Instant updatedAt) {
    }

    /** {@code phase} with its times is the one of {@link GamePhaseService}. */
    public record Session(long id, String name, int schemaVersion, long revision, Instant createdAt,
                          Instant updatedAt, String phase, Instant openedAt, Instant closedAt, Settings settings) {
    }

    /** A listed session; {@code gameState} is {@code running} or {@code stopped}. */
    public record Summary(long id, String name, int schemaVersion, long revision, long settingsRevision,
                          Instant createdAt, Instant updatedAt, String phase, Instant openedAt, Instant closedAt,
                          String gameState) {
    }

    private final GameTransactions transactions;
    private final ObjectMapper objectMapper;
    private final GamePublisher publisher;

    @Inject
    public GameSessionService(GameTransactions transactions, ObjectMapper objectMapper, GamePublisher publisher) {
        this.transactions = transactions;
        this.objectMapper = objectMapper;
        this.publisher = publisher;
    }

    public GameSessionService(GameTransactions transactions, ObjectMapper objectMapper) {
        this(transactions, objectMapper, GamePublisher.NONE);
    }

    /** A session name: also the spectator login, so no path separators. */
    public static String name(String value) {
        GameErrors.text(value, 128, "game session name");
        if (value.contains("/") || value.contains("\\")) {
            throw GameErrors.invalid("Invalid game session name");
        }
        return value;
    }

    private static int schemaVersion(int value) {
        if (value < 1) {
            throw GameErrors.invalid("Invalid schema version");
        }
        return value;
    }

    private String serialize(JsonNode settings) throws JsonProcessingException {
        if (settings == null || !settings.isObject()) {
            throw GameErrors.invalid("Settings must be a JSON object");
        }
        GameSettings.validate(settings);
        String serialized = objectMapper.writeValueAsString(settings);
        if (serialized.length() > MAX_SETTINGS_LENGTH) {
            throw GameErrors.invalid("Settings exceed the size limit");
        }
        return serialized;
    }

    private static Session session(ObjectMapper objectMapper, GameSessionRepository.Row row)
            throws JsonProcessingException {
        return new Session(row.id(), row.name(), row.schemaVersion(), row.revision(), row.createdAt(),
                row.updatedAt(), row.phase(), row.openedAt(), row.closedAt(),
                new Settings(row.settingsSchemaVersion(), row.settingsRevision(),
                        objectMapper.readTree(row.settings()), row.settingsUpdatedAt()));
    }

    /** A session with its settings, inside a transaction; 404 when it does not exist. */
    static Session read(GameTransaction transaction, ObjectMapper objectMapper, long id) throws Exception {
        return session(objectMapper, GameSessionRepository.find(transaction, id)
                .orElseThrow(() -> GameErrors.notFound("Game session not found")));
    }

    private Session read(GameTransaction transaction, long id) throws Exception {
        return read(transaction, objectMapper, id);
    }

    private static void nameFree(GameTransaction transaction, String name, long except) throws Exception {
        if (GameSessionRepository.named(transaction, name, except).isPresent()) {
            throw GameErrors.conflict("A game session with this name already exists");
        }
    }

    public List<Summary> list() throws Exception {
        return transactions.read(transaction -> {
            List<Summary> result = new ArrayList<>();
            Long running = GameExecutionService.runningSession(transaction).orElse(null);
            for (GameSessionRepository.Row row : GameSessionRepository.list(transaction)) {
                result.add(new Summary(row.id(), row.name(), row.schemaVersion(), row.revision(),
                        row.settingsRevision(), row.createdAt(), row.updatedAt(), row.phase(), row.openedAt(),
                        row.closedAt(),
                        Long.valueOf(row.id()).equals(running) ? GameExecutionService.RUNNING
                                : GameExecutionService.STOPPED));
            }
            return result;
        });
    }

    public Session get(long id) throws Exception {
        return transactions.read(transaction -> read(transaction, id));
    }

    /** Creates a prepared session with a unique name, at revision 1, with its settings at revision 1. */
    public Session create(String name, int schemaVersion, int settingsSchemaVersion, JsonNode settings)
            throws Exception {
        String validName = name(name);
        schemaVersion(schemaVersion);
        schemaVersion(settingsSchemaVersion);
        String serialized = serialize(settings);
        return transactions.write(transaction -> {
            nameFree(transaction, validName, 0);
            long id = GameSessionRepository.insert(transaction, validName, schemaVersion, settingsSchemaVersion,
                    serialized);
            transaction.afterCommit(() -> publisher.operators(SESSIONS_INVALIDATION));
            return read(transaction, id);
        });
    }

    /**
     * Replaces the settings based on the revision they were loaded with. A retry of the update that already
     * succeeded answers the current state. Clearing the alert radius answers 409 while a member holds, has reserved
     * or has on a hunter proximity joker. Changing what a transport or building limit counts is refused while the
     * limit is in use ({@link GameTransport.Refused}).
     */
    public Session updateSettings(long id, long expectedRevision, int schemaVersion, JsonNode settings)
            throws Exception {
        schemaVersion(schemaVersion);
        String serialized = serialize(settings);
        return transactions.write(transaction -> {
            transaction.lockSession(id);
            Session current = read(transaction, id);
            long revision = current.settings().revision();
            if (expectedRevision != revision) {
                if (expectedRevision + 1 == revision && current.settings().schemaVersion() == schemaVersion
                        && current.settings().settings().equals(settings)) {
                    return current;
                }
                throw GameErrors.conflict("Settings revision conflict: current revision is " + revision);
            }
            if (GameSettings.of(settings).hunterProximityRadiusMeters() == null
                    && GameJokerService.hunterProximityInUse(transaction, id)) {
                throw GameErrors.conflict(GameJokerService.RADIUS_IN_USE);
            }
            GameTransport.Settings previous = GameSettings.of(current.settings().settings()).transport();
            GameTransport.Settings transport = GameSettings.of(settings).transport();
            GameTransportService.checkSettings(transaction, id, previous, transport);
            GameSessionRepository.updateSettings(transaction, id, revision + 1, schemaVersion, serialized);
            if (GameChangeEvents.started(transaction, id)) {
                GameChangeEvents.settingsChanged(transaction, publisher, id, current.settings().settings(), settings);
            }
            GameTransportService.settingsChanged(transaction, publisher, id, previous, transport);
            GameSettings before = GameSettings.of(current.settings().settings());
            GameSettings now = GameSettings.of(settings);
            GameSetupDevices.speedLimits(transaction, publisher, now);
            if (GameMember.TRACKED.stream().anyMatch(role -> !now.drawings(role).equals(before.drawings(role)))) {
                Set<Long> accounts = GameMemberAccounts.playing(transaction, id);
                if (!accounts.isEmpty()) {
                    transaction.afterCommit(() -> publisher.accounts(accounts, GamePublisher.DRAWINGS));
                }
            }
            transaction.bumpSession();
            // The settings hold the limits and rules that members' status shows.
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(id, GamePublisher.STATUS, null)));
            return read(transaction, id);
        });
    }

    /**
     * Deletes a session with every game record of it, its trackers, copies and groups, and their positions and
     * events, for a few seconds: returns how many devices are left, and 0 when the session is gone. Repeat it until
     * then. Accounts stay, and so do the geofences of its playing fields, hidden and without links to its members, so
     * another session can use them. The members of an open session lose their access at once.
     */
    public int delete(long id) throws Exception {
        return delete(id, GameSessionDeletion.Limits.DEFAULT);
    }

    int delete(long id, GameSessionDeletion.Limits limits) throws Exception {
        return new GameSessionDeletion(transactions, publisher, id, limits).run();
    }

}
