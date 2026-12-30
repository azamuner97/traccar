/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import jakarta.ws.rs.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.Server;
import org.traccar.model.User;
import org.traccar.notification.NotificationMessage;
import org.traccar.notification.NotificatorManager;
import org.traccar.notificators.Notificator;
import org.traccar.notificators.PhoneNotificator;
import org.traccar.session.ConnectionManager;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sends the pushes that effects deliveries and the server's own notices ({@link GameNotices}, without a delivery)
 * queue (tc_game_push_outbox), after their commit, one attempt per recipient. A row is marked {@code attempting}
 * before the attempt and {@code sent} or {@code failed} after it. After a restart, rows never attempted are sent;
 * rows whose attempt outcome is unknown become {@code uncertain} and are never retried, because a repeated push could
 * reach the recipient twice. A repeated delivery ID never queues its pushes again ({@link GameEffectsService}). A push
 * that failed or became uncertain has a {@code push} event in the transaction that records it.
 *
 * <p>The push service takes about half a second for each push, so several accounts get theirs at the same time, and an
 * alert to everybody does not reach the last phone much later than the first. An account's own pushes go out one
 * after the other, in order.
 *
 * <p>The phone app shows a push that arrives while it is open as a bar of its own, below the banner with the same
 * text. The open app therefore reports the alerts it shows ({@link #shown}), and an alert's push waits a moment for
 * that report and leaves the reporting phone out. Without a report the push goes to every phone, so none is lost.
 */
@Singleton
public class GamePushOutbox {

    public static final String QUEUED = "queued";
    public static final String ATTEMPTING = "attempting";
    public static final String SENT = "sent";
    public static final String FAILED = "failed";
    public static final String UNCERTAIN = "uncertain";
    /** Outcomes of pushes that were never queued; they have no outbox row. */
    public static final String SKIPPED = "skipped";
    public static final String REJECTED = "rejected";

    /** Stored instead of a name for a push to be sent with the notificator the server is configured to use. */
    private static final String CONFIGURED = "";

    private static final Logger LOGGER = LoggerFactory.getLogger(GamePushOutbox.class);

    /** How long a push waits for an open app to report its alert ({@link #shown}). */
    private static final Duration WAIT = Duration.ofSeconds(3);
    /** How many accounts get a push at the same time. */
    private static final int SENDERS = 8;

    /** Delivers pushes to an account's phones. */
    @FunctionalInterface
    public interface Sender {
        /**
         * Delivers one push to the account's phones except those whose push token is in {@code shownOn}, to each in
         * the language of its app ({@link GamePushLanguages}); answers how many it left out and throws when the
         * notificator reports a failure. Without a {@code notificator} the configured one sends it.
         */
        int send(long userId, String notificator, GameText subject, GameText message, Set<String> shownOn)
                throws Exception;

        /** Whether an app of the account may be open: one is connected. */
        default boolean connected(long userId) {
            return false;
        }
    }

    private record ShownAlert(long userId, String alertId) {
    }

    private record Row(long id, long gameSessionId, Long recipientMemberId, String recipientLabel, Long userId,
                       String notificator, GameText subject, GameText message, String alertId) {
    }

    private static final String ROWS = "SELECT id, gamesessionid, recipientmemberid, recipientlabel, userid,"
            + " notificator, subject, message, subjectde, messagede, alertid FROM tc_game_push_outbox";

    private final GameTransactions transactions;
    private final Sender sender;
    private final Provider<GamePublisher> publisher;
    private final Duration wait;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "game-push-outbox-2");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService senders = Executors.newFixedThreadPool(SENDERS, runnable -> {
        Thread thread = new Thread(runnable, "game-push-sender");
        thread.setDaemon(true);
        return thread;
    });
    /** The last push handed to the senders for each account that still has one there. */
    private final Map<Long, CompletableFuture<Void>> last = new ConcurrentHashMap<>();
    /** The phones (push tokens) on whose screen an alert was, for as long as its push may still wait. */
    private final Cache<ShownAlert, Set<String>> shown = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(1)).maximumSize(10_000).build();

    /** The publisher comes from a provider, because the server's publisher dispatches this outbox. */
    @Inject
    public GamePushOutbox(GameTransactions transactions, Sender sender, Provider<GamePublisher> publisher) {
        this(transactions, sender, publisher, WAIT);
    }

    GamePushOutbox(
            GameTransactions transactions, Sender sender, Provider<GamePublisher> publisher, Duration wait) {
        this.transactions = transactions;
        this.sender = sender;
        this.publisher = publisher;
        this.wait = wait;
    }

    private static Row row(ResultSet rows) throws SQLException {
        return new Row(rows.getLong("id"), rows.getLong("gamesessionid"),
                GameTransaction.longOrNull(rows, "recipientmemberid"), rows.getString("recipientlabel"),
                GameTransaction.longOrNull(rows, "userid"),
                CONFIGURED.equals(rows.getString("notificator")) ? null : rows.getString("notificator"),
                new GameText(rows.getString("subject"), rows.getString("subjectde")),
                new GameText(rows.getString("message"), rows.getString("messagede")), rows.getString("alertid"));
    }

    /**
     * The sender of the server, refusing deleted or disabled accounts; {@code configured} is the notificator of pushes
     * that name none.
     */
    public static Sender traccarSender(Storage storage, NotificatorManager notificators,
                                       ConnectionManager connections, GamePushLanguages languages,
                                       String configured) {
        return new Sender() {
            @Override
            public int send(long userId, String notificator, GameText subject, GameText message, Set<String> shownOn)
                    throws Exception {
                User user = storage.getObject(User.class, new Request(
                        new Columns.All(), new Condition.Equals("id", userId)));
                if (user == null || user.getTemporary() || user.getDisabled()) {
                    throw new IllegalStateException("The recipient account no longer exists or is disabled");
                }
                Server server = storage.getObject(Server.class, new Request(new Columns.All()));
                Notificator target = target(notificators, notificator == null ? configured : notificator);
                if (target instanceof PhoneNotificator phones) {
                    return toPhones(phones, user, languages.german(server, user), subject, message, shownOn);
                }
                boolean german = GameText.isGerman(GamePushLanguages.stored(server, user));
                target.sendAsync(user, notification(subject, message, german), null, null).get();
                return 0;
            }

            @Override
            public boolean connected(long userId) {
                return connections.connected(userId);
            }
        };
    }

    private static Notificator target(NotificatorManager notificators, String name) {
        try {
            return notificators.getNotificator(name);
        } catch (RuntimeException error) {
            LOGGER.warn("Game pushes cannot use the notificator {}: {}", name, error.getMessage());
            throw new IllegalStateException("The notificator " + name + " is not available; check notificator.types"
                    + " and its settings");
        }
    }

    private static NotificationMessage notification(GameText subject, GameText message, boolean german) {
        return new NotificationMessage(subject.in(german), message.in(german), message.in(german), true);
    }

    /**
     * Sends to the account's phones, one message per language, one after the other: each may remove dead push tokens
     * from the account. A failure in one language does not keep the other phones from their push.
     */
    private static int toPhones(PhoneNotificator phones, User user, Set<String> germanPhones, GameText subject,
                                GameText message, Set<String> shownOn) throws Exception {
        List<String> tokens = GamePushLanguages.tokens(user);
        Exception failure = null;
        for (boolean german : new boolean[] {false, true}) {
            Set<String> others = new HashSet<>(shownOn);
            tokens.stream().filter(token -> germanPhones.contains(token) != german).forEach(others::add);
            if (others.containsAll(tokens)) {
                continue;
            }
            try {
                phones.sendExcept(user, notification(subject, message, german), others).get();
            } catch (ExecutionException error) {
                failure = error;
            }
        }
        if (failure != null) {
            throw failure;
        }
        return (int) tokens.stream().filter(shownOn::contains).count();
    }

    /**
     * Queues a push to the account that plays a member, in the caller's transaction, and returns its ID; the caller
     * sends it after the commit ({@link GamePublisher#pushes}). {@code deliveryRowId} is the delivery that
     * contains it, null for a notice of the server; without a {@code notificator} the configured one sends it.
     */
    static long queue(GameTransaction transaction, long sessionId, Long deliveryRowId, GameMember recipient,
                      String notificator, GameText subject, GameText message, String alertId) throws SQLException {
        return transaction.insert("INSERT INTO tc_game_push_outbox (deliveryrowid, gamesessionid, recipientmemberid,"
                + " userid, recipientlabel, notificator, subject, message, subjectde, messagede, alertid, status,"
                + " createdat) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", deliveryRowId, sessionId,
                recipient.id(), recipient.openUserId(), recipient.displayName(),
                notificator == null ? CONFIGURED : notificator, subject.english(), message.english(),
                subject.german(), message.german(), alertId, QUEUED, transaction.now());
    }

    /**
     * An app shows this alert on the phone with this push token: a push of the alert that still waits leaves that
     * phone out, because the phone app would show the same text a second time. The account's other phones get it.
     */
    public void shown(long userId, String alertId, String token) {
        shown.asMap().computeIfAbsent(new ShownAlert(userId, alertId), key -> ConcurrentHashMap.newKeySet())
                .add(token);
    }

    /**
     * Sends the given queued pushes in the background, those of one account in order. An alert's push to an account
     * with a connected app waits {@link #WAIT}, so that an open app can report the alert first; every other push goes
     * at once.
     */
    public void dispatch(List<Long> ids) {
        if (!ids.isEmpty()) {
            executor.execute(() -> ids.forEach(this::dispatch));
        }
    }

    private void dispatch(long id) {
        Long userId = null;
        boolean mayBeShown = false;
        try {
            Row row = transactions.read(transaction ->
                    transaction.first(ROWS + " WHERE id = ?", GamePushOutbox::row, id)).orElse(null);
            if (row != null && row.userId() != null) {
                userId = row.userId();
                mayBeShown = row.alertId() != null && sender.connected(userId);
            }
        } catch (Exception error) {
            LOGGER.warn("Game push {} could not be read; it does not wait", id, error);
        }
        Long account = userId;
        if (mayBeShown) {
            executor.schedule(() -> handOver(id, account), wait.toMillis(), TimeUnit.MILLISECONDS);
        } else {
            handOver(id, account);
        }
    }

    /** Has a sender attempt the push, after the pushes of the same account that were handed over before it. */
    private void handOver(long id, Long userId) {
        if (userId == null) {
            senders.execute(() -> attempt(id));
            return;
        }
        // Also after an attempt that broke off with an error, or the account would get no push any more.
        CompletableFuture<Void> next = last.compute(userId, (account, previous) ->
                (previous == null ? CompletableFuture.<Void>completedFuture(null) : previous)
                        .handleAsync((done, error) -> {
                            attempt(id);
                            return null;
                        }, senders));
        next.whenComplete((done, error) -> {
            last.remove(userId, next);
            if (error != null) {
                LOGGER.warn("Game push {} broke off", id, error);
            }
        });
    }

    /** Sends every queued push in the background, those of one account in order. */
    public void dispatchQueued() {
        executor.execute(() -> queued().forEach(row -> handOver(row.id(), row.userId())));
    }

    /** Sends every queued push on the calling thread, one after the other; returns how many were attempted. */
    public int sendQueued() {
        int attempted = 0;
        for (Row row : queued()) {
            if (attempt(row.id())) {
                attempted += 1;
            }
        }
        return attempted;
    }

    private List<Row> queued() {
        try {
            return transactions.read(transaction -> transaction.list(
                    ROWS + " WHERE status = ? ORDER BY id", GamePushOutbox::row, QUEUED));
        } catch (Exception error) {
            LOGGER.warn("Game push outbox scan failed", error);
            return List.of();
        }
    }

    /** Marks pushes interrupted by a restart as uncertain; they are never retried. */
    public int markInterrupted() throws Exception {
        List<Row> interrupted = transactions.read(transaction -> transaction.list(
                ROWS + " WHERE status = ? ORDER BY id", GamePushOutbox::row, ATTEMPTING));
        int marked = 0;
        for (Row row : interrupted) {
            if (finish(row, UNCERTAIN, "The server stopped during the attempt; the push may or may not have arrived")) {
                marked++;
            }
        }
        return marked;
    }

    /** Claims a queued row for one attempt; null when another attempt claimed it or it is no longer queued. */
    private Row claim(long id) throws Exception {
        return transactions.write(transaction -> {
            Row row = transaction.first(ROWS + " WHERE id = ? AND status = ? FOR UPDATE", GamePushOutbox::row, id,
                    QUEUED).orElse(null);
            if (row != null) {
                transaction.update("UPDATE tc_game_push_outbox SET status = ?, attemptedat = ? WHERE id = ?",
                        ATTEMPTING, transaction.now(), id);
            }
            return row;
        });
    }

    /**
     * Records the outcome of an attempt, one that did not succeed with its event; false when the row is no longer
     * being attempted. The event needs the session lock, which comes before the row's.
     */
    private boolean finish(Row row, String status, String detail) throws Exception {
        try {
            return transactions.write(transaction -> {
                boolean event = !SENT.equals(status);
                if (event) {
                    transaction.lockSession(row.gameSessionId());
                }
                boolean changed = transaction.update("UPDATE tc_game_push_outbox SET status = ?, detail = ?,"
                        + " completedat = ? WHERE id = ? AND status = ?", status,
                        GameJokerRepository.clip(detail, 512), transaction.now(), row.id(), ATTEMPTING) == 1;
                if (changed && event) {
                    GameChangeEvents.push(transaction, publisher.get(), row.gameSessionId(), status,
                            row.recipientMemberId(), row.recipientLabel(), row.subject().english(),
                            row.message().english(), detail);
                }
                return changed;
            });
        } catch (NotFoundException deletedMeanwhile) {
            // The session was deleted with its pushes.
            return false;
        }
    }

    /** One attempt of one row; returns whether it was attempted. */
    boolean attempt(long id) {
        Row row;
        try {
            row = claim(id);
        } catch (Exception error) {
            LOGGER.warn("Game push {} could not be claimed", id, error);
            return false;
        }
        if (row == null) {
            return false;
        }
        String status = SENT;
        String detail = null;
        try {
            if (row.userId() == null) {
                throw new IllegalStateException("The recipient account was deleted");
            }
            Set<String> shownOn = row.alertId() == null ? null
                    : shown.getIfPresent(new ShownAlert(row.userId(), row.alertId()));
            int skipped = sender.send(row.userId(), row.notificator(), row.subject(), row.message(),
                    shownOn == null ? Set.of() : Set.copyOf(shownOn));
            if (skipped > 0) {
                detail = "Not pushed to " + skipped + " phone(s) whose open app already showed the alert";
            }
        } catch (Exception error) {
            Throwable cause = error.getCause() != null ? error.getCause() : error;
            status = FAILED;
            detail = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        }
        try {
            finish(row, status, detail);
        } catch (Exception error) {
            LOGGER.warn("Game push {} outcome could not be recorded", id, error);
        }
        return true;
    }

}
