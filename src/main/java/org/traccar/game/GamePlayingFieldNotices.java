/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * What members are told about playing fields while the game runs: one text per role for each field that changed for
 * it, sent to everybody of the role who is not caught, also during a break. Spectators are told nothing.
 *
 * <p>The text follows from what the field was and is to the role, so one save sends a person one text at most: who
 * gets another playing field with the same change hears about that one, not about the one they lost.
 */
final class GamePlayingFieldNotices {

    private final GameTransaction transaction;
    private final GamePublisher publisher;
    private final long sessionId;
    private final List<GameMember> members;

    /** Must be created in a transaction that holds the session lock. */
    GamePlayingFieldNotices(GameTransaction transaction, GamePublisher publisher, List<GameMember> members)
            throws SQLException {
        this.transaction = transaction;
        this.publisher = publisher;
        this.sessionId = transaction.session();
        Set<Long> caught = new HashSet<>();
        GameStateRepository.catches(transaction, sessionId, true).forEach(item -> caught.add(item.memberId()));
        this.members = members.stream().filter(member -> member.active() && !caught.contains(member.id())).toList();
    }

    private void send(String role, GameText text) throws SQLException {
        GameNotices.playingField(transaction, publisher, sessionId,
                members.stream().filter(member -> role.equals(member.role())).toList(), text);
    }

    // What a field is to a role -----------------------------------------------------------------------------

    private enum Use { NONE, ANNOUNCED, ANNOUNCED_TO_OTHERS, APPLIES, APPLIES_TO_OTHERS }

    private static Use use(GamePlayingField field, String role) {
        if (field == null || !field.visibleTo(role)) {
            return Use.NONE;
        }
        boolean own = field.applies().contains(role);
        return field.active() ? own ? Use.APPLIES : Use.APPLIES_TO_OTHERS
                : own ? Use.ANNOUNCED : Use.ANNOUNCED_TO_OTHERS;
    }

    /**
     * Tells each role about a field that was {@code before} (null: not of the session) and is {@code after} (null:
     * deleted). {@code all} are the session's fields after the change.
     */
    void changed(GamePlayingField before, GamePlayingField after, Collection<GamePlayingField> all)
            throws SQLException {
        for (String role : GamePlayingField.ROLES) {
            GameText text = text(before, after, all, role);
            if (text != null) {
                send(role, text);
            }
        }
    }

    private GameText text(GamePlayingField before, GamePlayingField after, Collection<GamePlayingField> all,
                          String role) throws SQLException {
        Use was = use(before, role);
        Use is = use(after, role);
        if (was == Use.APPLIES && is != Use.APPLIES) {
            return all.stream().anyMatch(field -> field.activeFor(role)) ? null
                    : new GameText("Your playing field was removed. You have none at the moment.",
                            "Dein Spielfeld wurde entfernt. Im Moment hast du keines.");
        }
        boolean moved = before != null && after != null && !before.area().equals(after.area());
        boolean changed = moved || before != null && after != null
                && !Objects.equals(before.activeAt(), after.activeAt());
        return switch (is) {
            // An announced field that is active for others now lost this role to a field that has its own message.
            case NONE -> (was == Use.ANNOUNCED || was == Use.ANNOUNCED_TO_OTHERS)
                    && (after == null || !after.active()) ? withdrawn(before) : null;
            case APPLIES -> was != Use.APPLIES ? applies(after) : moved
                    ? new GameText("Your playing field has changed. See the map, and go there if you are outside it.",
                            "Dein Spielfeld hat sich geändert. Schau auf die Karte und geh hin, wenn du ausserhalb"
                                    + " bist.") : null;
            case ANNOUNCED -> was != Use.ANNOUNCED ? announced(after) : changed ? changed(after) : null;
            case ANNOUNCED_TO_OTHERS -> was != Use.ANNOUNCED_TO_OTHERS ? announcedToOthers(after)
                    : changed ? changed(after) : null;
            case APPLIES_TO_OTHERS -> was == Use.NONE ? announcedToOthers(after) : null;
        };
    }

    // Texts -------------------------------------------------------------------------------------------------

    private static String english(GamePlayingField field) {
        return "“" + field.name() + "”";
    }

    private static String german(GamePlayingField field) {
        return "«" + field.name() + "»";
    }

    private GameText from(GamePlayingField field) throws SQLException {
        return GameNotices.moment(transaction, sessionId, field.activeAt());
    }

    private GameText announced(GamePlayingField field) throws SQLException {
        if (field.activeAt() == null) {
            return new GameText("New playing field " + english(field) + " on the map. It does not apply yet.",
                    "Neues Spielfeld " + german(field) + " auf der Karte. Es gilt noch nicht.");
        }
        GameText from = from(field);
        return new GameText("New playing field " + english(field) + " from " + from.english()
                + ". It is dashed on the map.",
                "Neues Spielfeld " + german(field) + " ab " + from.german() + ". Auf der Karte ist es gestrichelt.");
    }

    private GameText announcedToOthers(GamePlayingField field) throws SQLException {
        GameText whose = new GameText(" on the map", " auf der Karte");
        if (!field.applies().isEmpty()) {
            GameText groups = GameNotices.groups(transaction, sessionId, field.applies());
            whose = new GameText(" for " + groups.english(), " für " + groups.german());
        }
        GameText from = field.activeAt() == null ? null : from(field);
        return new GameText("New playing field " + english(field) + whose.english()
                + (from == null ? "" : " from " + from.english()) + ". It does not apply to you.",
                "Neues Spielfeld " + german(field) + whose.german()
                + (from == null ? "" : " ab " + from.german()) + ". Für dich gilt es nicht.");
    }

    private static GameText applies(GamePlayingField field) {
        return new GameText("The playing field " + english(field) + " applies now. Go there if you are outside it.",
                "Das Spielfeld " + german(field) + " gilt jetzt. Geh hin, wenn du ausserhalb bist.");
    }

    private GameText changed(GamePlayingField field) throws SQLException {
        GameText from = field.activeAt() == null ? null : from(field);
        return new GameText("The announced playing field " + english(field) + " has changed. "
                + (from == null ? "It does not apply yet." : "It applies from " + from.english() + "."),
                "Das angekündigte Spielfeld " + german(field) + " hat sich geändert. "
                + (from == null ? "Es gilt noch nicht." : "Es gilt ab " + from.german() + "."));
    }

    private static GameText withdrawn(GamePlayingField field) {
        return new GameText("The announced playing field " + english(field) + " was withdrawn.",
                "Das angekündigte Spielfeld " + german(field) + " wurde zurückgezogen.");
    }

    /** Reminds those a shown field will apply to, with the minutes that are left. */
    void remind(GamePlayingField field) throws SQLException {
        long minutes = Math.max(1, (Duration.between(transaction.now(), field.activeAt()).toMillis() + 59_999)
                / 60_000);
        GameText from = from(field);
        GameText text = new GameText("The playing field " + english(field) + " applies in "
                + GameTransport.amount(GameTransport.MINUTES, minutes) + ", from " + from.english()
                + ". Go there in time.",
                "Das Spielfeld " + german(field) + " gilt in " + minutes + " "
                + GameTransport.germanUnit(GameTransport.MINUTES, minutes) + ", ab " + from.german()
                + ". Geh rechtzeitig hin.");
        for (String role : field.applies()) {
            send(role, text);
        }
    }

}
