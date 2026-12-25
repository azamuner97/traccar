/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Notices the server writes by itself, without a delivery of the Tool (plan 5.10): each is an alert in the session's
 * current notification generation and a push to the recipient's phones. Both are stored in the transaction of what
 * they report, so neither gets lost or is repeated: the push has no delivery, waits in the outbox, is attempted once
 * after the commit (or after a restart, if it had not been attempted) and skips a phone that shows the alert.
 *
 * <p>They look like the Tool's notices: the text starts with the time in the session's time zone, group names come
 * from the session, and only active members with an account receive one.
 */
final class GameNotices {

    /** What a push notification is titled. */
    static final String LIVE_TRACKING = "Live tracking";
    static final String TRANSPORT = "Transport and buildings";
    static final String JOKERS = "Jokers";

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    private GameNotices() {
    }

    // Sending -----------------------------------------------------------------------------------------------

    private static ZoneId zone(GameTransaction transaction, long sessionId) throws SQLException {
        return ZoneId.of(GameSettings.read(transaction, sessionId).timeZone());
    }

    /** A time as texts for people show it: "15:40" in the session's time zone. */
    static String clock(GameTransaction transaction, long sessionId, Instant time) throws SQLException {
        return CLOCK.format(time.atZone(zone(transaction, sessionId)));
    }

    /**
     * Sends one text about {@code sourceId} (null: about each recipient themselves) to each recipient, as an alert with
     * a push. Must run in a transaction that holds the session lock, before the source or a recipient is retired in it.
     */
    private static void send(GameTransaction transaction, GamePublisher publisher, long sessionId, String type,
                             List<GameMember> recipients, Long sourceId, String subject, String text)
            throws SQLException {
        String generation = GameNotificationService.initialize(transaction, sessionId).generation();
        ZoneId zone = zone(transaction, sessionId);
        Instant now = transaction.now();
        String message = "[" + STAMP.format(now.atZone(zone)) + "] " + text;
        Set<Long> told = new HashSet<>();
        List<Long> pushes = new ArrayList<>();
        for (GameMember recipient : recipients) {
            if (!recipient.active() || recipient.userId() == null) {
                continue;
            }
            String id = UUID.randomUUID().toString();
            long source = sourceId == null ? recipient.id() : sourceId;
            GameNotificationService.create(transaction, sessionId, generation, new GameNotificationService.Alert(id,
                    type, recipient.id() == source ? GameNotificationService.USER
                            : GameNotificationService.liveRecipientAudience(recipient.role()), now.toString(),
                    zone.getId(), message, recipient.id(), source));
            told.add(recipient.id());
            pushes.add(GamePushOutbox.queue(transaction, sessionId, null, recipient, null, subject, message, id));
        }
        if (!told.isEmpty()) {
            transaction.afterCommit(() -> publisher.invalidate(
                    new GamePublisher.Invalidation(sessionId, GamePublisher.NOTIFICATIONS, told)));
            transaction.afterCommit(() -> publisher.pushes(pushes));
        }
    }

    /** Tells a player or supporter something about themselves. */
    static void person(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                       String type, String subject, String text) throws SQLException {
        send(transaction, publisher, sessionId, type, GameMemberRepository.find(transaction, sessionId, memberId)
                .stream().toList(), memberId, subject, text);
    }

    // Penalties ---------------------------------------------------------------------------------------------

    /**
     * Tells a person that a penalty started: "Public transport: 10 of 9 stations. A live ping to Tschugger started. It
     * ends when you leave." During a {@code pause} (null without one) also whether it hides them.
     */
    static void penaltyStarted(GameTransaction transaction, GamePublisher publisher, long sessionId,
                               GameTransport.Violation violation, GameState.LiveUpload upload,
                               GameState.Break pause, boolean breakProtects) throws SQLException {
        String hunters = GameMemberRepository.hunters(transaction, sessionId, "the hunters");
        String text = title(violation.type()) + ": " + GameTransport.exceededText(violation.unit(),
                violation.scope(), violation.used(), violation.allowed()) + ". A live ping to " + hunters
                + " started. " + (upload.deadline() == null ? "It ends when you leave."
                        : "It ends at " + clock(transaction, sessionId, upload.deadline()) + ".");
        if (pause != null) {
            text += breakProtects ? " Your break hides you from it until "
                    + clock(transaction, sessionId, pause.deadline()) + "." : " Your break does not hide you from it.";
        }
        person(transaction, publisher, sessionId, violation.memberId(),
                GameNotificationService.TRANSPORT_PENALTY_STARTED, LIVE_TRACKING, text);
    }

    /** Tells a person that their last penalty ended; {@code tracked}: live tracking still shows them to the hunters. */
    static void penaltyEnded(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                             boolean tracked) throws SQLException {
        String hunters = GameMemberRepository.hunters(transaction, sessionId, "the hunters");
        person(transaction, publisher, sessionId, memberId, GameNotificationService.TRANSPORT_PENALTY_ENDED,
                LIVE_TRACKING, "The live ping to " + hunters + " has ended."
                        + (tracked ? " Another live ping to " + hunters + " still runs." : ""));
    }

    /**
     * Tells the hunters and spectators that a person's penalty reaches the hunters ({@code reason}: its reason), or
     * without a reason that it ended. They learn neither numbers nor what ended it.
     */
    static void penaltyLivePing(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                                String reason) throws SQLException {
        List<GameMember> members = GameMemberRepository.list(transaction, sessionId);
        String name = name(transaction, sessionId, members, memberId);
        send(transaction, publisher, sessionId, reason == null ? GameNotificationService.LIVE_PING_ENDED
                : GameNotificationService.LIVE_PING_RECEIVED, members.stream()
                        .filter(member -> GameMember.HUNTER.equals(member.role())
                                || GameMember.SPECTATOR.equals(member.role())).toList(), memberId, LIVE_TRACKING,
                reason == null ? "The penalty live ping from " + name + " has ended."
                        : "Live ping from " + name + ": " + reason + ".");
    }

    /** A person's name, with their group and number when another active member has the same one, as the Tool does. */
    private static String name(GameTransaction transaction, long sessionId, List<GameMember> members, long memberId)
            throws SQLException {
        GameMember person = members.stream().filter(member -> member.id() == memberId).findFirst().orElseThrow();
        boolean shared = members.stream().anyMatch(member -> member.active() && member.id() != memberId
                && plain(member).equals(plain(person)));
        return !shared ? person.displayName() : person.displayName() + " ("
                + GameMemberRepository.groupLabel(GameMemberRepository.groupNames(transaction, sessionId), person)
                + ")";
    }

    private static String plain(GameMember member) {
        return member.displayName().strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    // Reminders ---------------------------------------------------------------------------------------------

    private static void reminder(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                                 String text) throws SQLException {
        person(transaction, publisher, sessionId, memberId, GameNotificationService.TRANSPORT_REMINDER, TRANSPORT,
                text);
    }

    /** "Building: 2 minutes left." */
    static void timeAlmostUp(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                             String type, long minutes) throws SQLException {
        reminder(transaction, publisher, sessionId, memberId,
                title(type) + ": " + GameTransport.amount(GameTransport.MINUTES, minutes) + " left.");
    }

    /** Asks for the number of stations of the ride entered at {@code enteredAt}. */
    static void stationsMissing(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                                Instant enteredAt) throws SQLException {
        reminder(transaction, publisher, sessionId, memberId, "Please enter the number of stations of your ride at "
                + clock(transaction, sessionId, enteredAt) + ".");
    }

    /** "You have been in a building since 14:02. Did you forget to leave?" */
    static void stillOpen(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                          String type, Instant enteredAt) throws SQLException {
        String where = switch (type) {
            case GameTransport.BUILDING -> "in a building";
            case GameTransport.PUBLIC_TRANSPORT -> "on public transport";
            case GameTransport.TAXI -> "in a taxi";
            default -> GameTransport.label(type);
        };
        reminder(transaction, publisher, sessionId, memberId, "You have been " + where + " since "
                + clock(transaction, sessionId, enteredAt) + ". Did you forget to leave?");
    }

    // Jokers ------------------------------------------------------------------------------------------------

    private static String title(String type) {
        String label = GameTransport.label(type);
        return label.substring(0, 1).toUpperCase(Locale.ROOT) + label.substring(1);
    }

    /**
     * Tells a person that they got {@code quantity} limit jokers: "You have 3 more stations. 4 of 9 used." Rides and
     * minutes name what they are for.
     */
    static void jokerGranted(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                             int quantity, GameTransport.JokerRow row) throws SQLException {
        String label = GameTransport.label(row.type());
        String text = "You have " + quantity + " more " + switch (row.unit()) {
            case GameTransport.STATIONS -> quantity == 1 ? "station" : "stations";
            case GameTransport.RIDES -> label + (quantity == 1 ? " ride" : " rides");
            default -> (quantity == 1 ? "minute" : "minutes")
                    + (GameTransport.BUILDING.equals(row.type()) ? " in buildings" : " for " + label);
        } + ". " + row.used() + " of " + row.allowed() + " used.";
        person(transaction, publisher, sessionId, memberId, GameNotificationService.TRANSPORT_JOKER_GRANTED,
                TRANSPORT, text);
    }

    /**
     * Tells the holder of {@code quantity} new jokers: "You have 2 more break jokers of 20 min. 3 available."; without
     * a {@code memberId} every hunter about the pool they share: "Your group has 1 more speedhunt joker. 4 available."
     * {@code available} counts the unused jokers of this type and duration, the new ones included.
     */
    static void jokersGranted(GameTransaction transaction, GamePublisher publisher, long sessionId, Long memberId,
                              String type, int durationSeconds, int quantity, int available) throws SQLException {
        List<GameMember> holders = memberId != null
                ? GameMemberRepository.find(transaction, sessionId, memberId).stream().toList()
                : GameMemberRepository.list(transaction, sessionId).stream()
                        .filter(member -> GameMember.HUNTER.equals(member.role())).toList();
        send(transaction, publisher, sessionId, GameNotificationService.JOKER_GRANTED, holders, null, JOKERS,
                (memberId == null ? "Your group has " : "You have ") + quantity + " more "
                        + GameJokerEvents.noun(transaction, sessionId, type, durationSeconds, quantity) + ". "
                        + available + " available.");
    }

}
