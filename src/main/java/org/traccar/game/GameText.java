/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.util.function.Function;

/**
 * A text for members in its two languages: an alert, a push, the answer to a request or a refusal. Everyone whose app
 * is not German reads the English one; without a German text German readers get the English one too. Group names are
 * the session's own in both.
 */
public record GameText(String english, String german) {

    /** Picks the version of a phrase in the language that is being written. */
    @FunctionalInterface
    public interface Say {
        String of(String english, String german);
    }

    public GameText {
        if (german == null || german.isBlank()) {
            german = english;
        }
    }

    /** A text a client sent, with its German version if it gave one; null without a text. */
    public static GameText of(String english, String german) {
        return english == null ? null : new GameText(english, german);
    }

    /** Writes a text once per language; {@code text} keeps both versions of every phrase side by side. */
    static GameText write(Function<Say, String> text) {
        return new GameText(text.apply((english, german) -> english), text.apply((english, german) -> german));
    }

    /** Whether an app with this language code ("de", "de_CH") is German. */
    public static boolean isGerman(String language) {
        return language != null && language.matches("(?i)de([-_].*)?");
    }

    public String in(boolean toGerman) {
        return toGerman ? german : english;
    }

}
