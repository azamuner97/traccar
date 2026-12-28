/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.google.common.hash.Hashing;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.traccar.model.Server;
import org.traccar.model.User;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The language in which each phone gets its game pushes: the one its app shows. The app takes a language stored with
 * the account, else the server's, else the one chosen on its login page (or the browser's). The server knows the first
 * two; the third only the phone knows, so its app reports the language it shows (tc_game_push_languages, one row per
 * account and push token, which is stored as a hash). A phone that never reported one gets English pushes.
 */
@Singleton
public class GamePushLanguages {

    private static final String LANGUAGE = "language";

    private final GameTransactions transactions;

    @Inject
    public GamePushLanguages(GameTransactions transactions) {
        this.transactions = transactions;
    }

    /** The push tokens of an account's phones. */
    static List<String> tokens(User user) {
        String tokens = user.getString("notificationTokens");
        return tokens == null ? List.of()
                : Arrays.stream(tokens.split("[, ]")).filter(token -> !token.isEmpty()).distinct().toList();
    }

    private static String hash(String token) {
        return Hashing.sha256().hashString(token, StandardCharsets.UTF_8).toString();
    }

    /**
     * The app on the phone with this push token shows {@code language}. False, without storing anything, unless the
     * phone is registered for the account. Rows of phones that are no longer registered are deleted.
     */
    public boolean report(User user, String token, String language) throws Exception {
        List<String> registered = tokens(user);
        if (!registered.contains(token)) {
            return false;
        }
        Set<String> current = new HashSet<>(registered.stream().map(GamePushLanguages::hash).toList());
        String phone = hash(token);
        transactions.write(transaction -> {
            for (String stored : transaction.list("SELECT tokenhash FROM tc_game_push_languages WHERE userid = ?",
                    rows -> rows.getString(1), user.getId())) {
                if (stored.equals(phone) || !current.contains(stored)) {
                    transaction.update("DELETE FROM tc_game_push_languages WHERE userid = ? AND tokenhash = ?",
                            user.getId(), stored);
                }
            }
            transaction.update("INSERT INTO tc_game_push_languages (userid, tokenhash, language, updatedat)"
                    + " VALUES (?, ?, ?, ?)", user.getId(), phone, language, transaction.now());
            return null;
        });
        return true;
    }

    /** The language that holds on every phone of the account, stored with the account or the server; null without. */
    static String stored(Server server, User user) {
        String own = user.getString(LANGUAGE);
        String common = server == null ? null : server.getString(LANGUAGE);
        return own != null && !own.isBlank() ? own : common != null && !common.isBlank() ? common : null;
    }

    /** Those of the account's push tokens whose phones get German pushes. */
    public Set<String> german(Server server, User user) throws Exception {
        List<String> tokens = tokens(user);
        String stored = stored(server, user);
        if (stored != null) {
            return GameText.isGerman(stored) ? Set.copyOf(tokens) : Set.of();
        }
        Set<String> german = new HashSet<>(transactions.read(transaction -> transaction.list(
                "SELECT tokenhash, language FROM tc_game_push_languages WHERE userid = ?",
                rows -> GameText.isGerman(rows.getString(2)) ? rows.getString(1) : "", user.getId())));
        return Set.copyOf(tokens.stream().filter(token -> german.contains(hash(token))).toList());
    }

}
