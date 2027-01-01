/*
 * Copyright 2027 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.ForbiddenException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.ObjectOperation;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The phones that get the pushes of an account: their push tokens in its attributes. An app registers its phone here
 * while it has no page, for example in a pocket; a page does the same by changing the user. The notificators take out
 * phones that a push service no longer knows.
 */
@Singleton
public class GamePushPhones {

    private static final Logger LOGGER = LoggerFactory.getLogger(GamePushPhones.class);

    /** Visible characters except the comma, which separates the tokens of an account. */
    private static final String TOKEN = "[!-+\\--~]{1,1024}";
    /** The size of tc_users.attributes. MySQL may cut off what is longer, and nobody could read the user then. */
    private static final int ATTRIBUTES_LENGTH = 4000;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final GameTransactions transactions;
    private final CacheManager cacheManager;
    private final ConnectionManager connectionManager;

    @Inject
    public GamePushPhones(
            GameTransactions transactions, CacheManager cacheManager, ConnectionManager connectionManager) {
        this.transactions = transactions;
        this.cacheManager = cacheManager;
        this.connectionManager = connectionManager;
    }

    /**
     * The phone with this push token gets the pushes of the account, in this language ({@link GamePushLanguages}).
     * The account's other phones and everything else of the user stay as they are.
     */
    public void register(long userId, GameApp.Push phone) throws Exception {
        if (phone.token() == null || !phone.token().matches(TOKEN)) {
            throw GameErrors.invalid("Invalid token");
        }
        if (phone.language() == null || !phone.language().matches(GamePushLanguages.CODE)) {
            throw GameErrors.invalid("Invalid language");
        }
        transactions.write(transaction -> {
            register(transaction, userId, phone);
            return null;
        });
    }

    void register(GameTransaction transaction, long userId, GameApp.Push phone) throws SQLException {
        ObjectNode attributes = locked(transaction, userId);
        if (attributes == null) {
            throw new ForbiddenException("Only an account can register a phone");
        }
        List<String> tokens = tokens(attributes);
        if (!tokens.contains(phone.token())) {
            tokens.add(phone.token());
            store(transaction, userId, attributes, tokens);
        }
        GamePushLanguages.store(transaction, userId, tokens, phone.token(), phone.language());
    }

    /**
     * Takes the phones with these push tokens out of the account: a push service no longer knows them. A failure is
     * only logged, because the push has reached the other phones all the same.
     */
    public void remove(long userId, Collection<String> dead) {
        try {
            transactions.write(transaction -> {
                // As it is now: when a phone gets another token, the new one often comes while a push fails on the old.
                ObjectNode attributes = locked(transaction, userId);
                if (attributes != null) {
                    List<String> tokens = tokens(attributes);
                    if (tokens.removeAll(dead)) {
                        store(transaction, userId, attributes, tokens);
                    }
                }
                return null;
            });
        } catch (Exception error) {
            LOGGER.warn("The phones of an account that get no pushes any more could not be removed", error);
        }
    }

    /**
     * The attributes of the user, null without an account. Locked, because whoever changes the user at the same time
     * would otherwise undo one of the two changes.
     */
    private static ObjectNode locked(GameTransaction transaction, long userId) throws SQLException {
        List<String> stored = transaction.list("SELECT attributes FROM tc_users WHERE id = ? FOR UPDATE",
                rows -> rows.getString(1), userId);
        return stored.isEmpty() ? null : attributes(stored.get(0));
    }

    private static List<String> tokens(ObjectNode attributes) {
        return new ArrayList<>(GamePushLanguages.tokens(attributes.path(GamePushLanguages.TOKENS).asText("")));
    }

    private void store(GameTransaction transaction, long userId, ObjectNode attributes, List<String> tokens)
            throws SQLException {
        if (tokens.isEmpty()) {
            attributes.remove(GamePushLanguages.TOKENS);
        } else {
            attributes.put(GamePushLanguages.TOKENS, String.join(",", tokens));
        }
        String changed = attributes.toString();
        if (changed.length() > ATTRIBUTES_LENGTH) {
            throw GameErrors.conflict("The account has too many phones");
        }
        transaction.update("UPDATE tc_users SET attributes = ? WHERE id = ?", changed, userId);
        transaction.afterCommit(() -> published(userId));
    }

    private static ObjectNode attributes(String json) {
        try {
            return json == null || json.isBlank() ? JSON.createObjectNode() : (ObjectNode) JSON.readTree(json);
        } catch (JsonProcessingException error) {
            // Without the text: it holds the tokens.
            throw new IllegalStateException("The attributes of the account are not readable");
        }
    }

    /** Also to the open pages: they write the whole user, and would take the phone out again with an older copy. */
    private void published(long userId) {
        try {
            cacheManager.invalidateObject(true, User.class, userId, ObjectOperation.UPDATE);
            connectionManager.invalidateObject(true, User.class, userId, ObjectOperation.UPDATE);
        } catch (Exception error) {
            LOGGER.warn("The changed phones of an account could not be published", error);
        }
    }

}
