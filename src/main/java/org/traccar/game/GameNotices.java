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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Notices the server writes by itself, without a delivery of the Tool (plan 5.10): each is an alert in the session's
 * current notification generation and a push to the recipient's phones. Both are stored in the transaction of what
 * they report, so neither gets lost or is repeated: the push has no delivery, waits in the outbox, is attempted once
 * after the commit (or after a restart, if it had not been attempted) and skips a phone that shows the alert.
 *
 * <p>They look like the Tool's notices: the text starts with the time in the session's time zone, group names come
 * from the session, only active members with an account receive one, and each is written in English and German
 * ({@link GameText}), with the words the web app uses.
 */
final class GameNotices {

    /** What a push notification is titled. */
    static final GameText LIVE_TRACKING = new GameText("Live tracking", "Live-Tracking");
    static final GameText TRANSPORT = new GameText("Transport and buildings", "Fahrten und Gebäude");
    static final GameText JOKERS = new GameText("Jokers", "Joker");
    static final GameText PLAYING_FIELD = new GameText("Playing field", "Spielfeld");

    /** What a role without a group is called in German. */
    private static final Map<String, String> GERMAN_ROLES = Map.of(
            GameMember.PLAYER, "Spieler", GameMember.SUPPORTER, "Unterstützer", GameMember.HUNTER, "Jäger");

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter GERMAN_DAY = DateTimeFormatter.ofPattern("d.M., HH:mm", Locale.ROOT);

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

    /** A time that may be on another day: "18:00" today, otherwise "29 Dec, 18:00". */
    static GameText moment(GameTransaction transaction, long sessionId, Instant time) throws SQLException {
        ZoneId zone = zone(transaction, sessionId);
        var local = time.atZone(zone);
        return local.toLocalDate().equals(transaction.now().atZone(zone).toLocalDate())
                ? new GameText(CLOCK.format(local), null)
                : new GameText(DAY.format(local), GERMAN_DAY.format(local));
    }

    /**
     * Sends one text about {@code sourceId} (null: about each recipient themselves) to each recipient, as an alert with
     * a push. Must run in a transaction that holds the session lock, before the source or a recipient is retired in it.
     */
    private static void send(GameTransaction transaction, GamePublisher publisher, long sessionId, String type,
                             List<GameMember> recipients, Long sourceId, GameText subject, GameText text)
            throws SQLException {
        String generation = GameNotificationService.initialize(transaction, sessionId).generation();
        ZoneId zone = zone(transaction, sessionId);
        Instant now = transaction.now();
        String stamp = "[" + STAMP.format(now.atZone(zone)) + "] ";
        GameText message = new GameText(stamp + text.english(), stamp + text.german());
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
                    zone.getId(), message.english(), message.german(), recipient.id(), source));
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
                       String type, GameText subject, GameText text) throws SQLException {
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
        GameText hunters = hunters(transaction, sessionId);
        GameText exceeded = GameTransport.exceeded(violation.unit(), violation.scope(), violation.used(),
                violation.allowed());
        String deadline = upload.deadline() == null ? null : clock(transaction, sessionId, upload.deadline());
        String breakEnd = pause == null ? null : clock(transaction, sessionId, pause.deadline());
        boolean building = GameTransport.BUILDING.equals(violation.type());
        GameText text = GameText.write(say -> {
            String result = say.of(title(violation.type()) + ": " + exceeded.english() + ". A live ping to "
                            + hunters.english() + " started. ",
                    GameTransport.germanLabel(violation.type()) + ": " + exceeded.german() + ". Ein Live-Ping an "
                            + hunters.german() + " hat begonnen. ")
                    + (deadline == null
                            ? say.of("It ends when you leave.",
                                    "Er endet, sobald du " + (building ? "rausgehst." : "aussteigst."))
                            : say.of("It ends at ", "Er endet um ") + deadline + ".");
            if (pause == null) {
                return result;
            }
            return result + (breakProtects
                    ? say.of(" Your break hides you from it until ", " Deine Pause schützt dich davor bis ") + breakEnd
                            + "."
                    : say.of(" Your break does not hide you from it.", " Deine Pause schützt dich nicht davor."));
        });
        person(transaction, publisher, sessionId, violation.memberId(),
                GameNotificationService.TRANSPORT_PENALTY_STARTED, LIVE_TRACKING, text);
    }

    /** Tells a person that their last penalty ended; {@code tracked}: live tracking still shows them to the hunters. */
    static void penaltyEnded(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                             boolean tracked) throws SQLException {
        GameText hunters = hunters(transaction, sessionId);
        person(transaction, publisher, sessionId, memberId, GameNotificationService.TRANSPORT_PENALTY_ENDED,
                LIVE_TRACKING, new GameText("The live ping to " + hunters.english() + " has ended."
                        + (tracked ? " Another live ping to " + hunters.english() + " still runs." : ""),
                        "Der Live-Ping an " + hunters.german() + " ist beendet."
                        + (tracked ? " Ein anderer Live-Ping an " + hunters.german() + " läuft noch." : "")));
    }

    /**
     * Tells the hunters and spectators that a person's penalty reaches the hunters ({@code reason}: its reason), or
     * without a reason that it ended. They learn neither numbers nor what ended it.
     */
    static void penaltyLivePing(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                                String reason) throws SQLException {
        List<GameMember> members = GameMemberRepository.list(transaction, sessionId);
        GameText name = name(transaction, sessionId, members, memberId);
        send(transaction, publisher, sessionId, reason == null ? GameNotificationService.LIVE_PING_ENDED
                : GameNotificationService.LIVE_PING_RECEIVED, members.stream()
                        .filter(member -> GameMember.HUNTER.equals(member.role())
                                || GameMember.SPECTATOR.equals(member.role())).toList(), memberId, LIVE_TRACKING,
                reason == null ? new GameText("The penalty live ping from " + name.english() + " has ended.",
                                "Der Live-Ping von " + name.german() + " wegen einer Strafe ist beendet.")
                        : new GameText("Live ping from " + name.english() + ": " + reason + ".",
                                "Live-Ping von " + name.german() + ": " + GameTransportPenalties.germanReason(reason)
                                        + "."));
    }

    /** The hunters as a live ping reaches them: "Tschugger" and "die Tschugger", or the role word without a group. */
    private static GameText hunters(GameTransaction transaction, long sessionId) throws SQLException {
        return new GameText(GameMemberRepository.hunters(transaction, sessionId, "the hunters"),
                "die " + GameMemberRepository.hunters(transaction, sessionId, "Jäger"));
    }

    /** A person's name, with their group and number when another active member has the same one, as the Tool does. */
    private static GameText name(GameTransaction transaction, long sessionId, List<GameMember> members, long memberId)
            throws SQLException {
        GameMember person = members.stream().filter(member -> member.id() == memberId).findFirst().orElseThrow();
        boolean shared = members.stream().anyMatch(member -> member.active() && member.id() != memberId
                && plain(member).equals(plain(person)));
        if (!shared) {
            return new GameText(person.displayName(), person.displayName());
        }
        Map<String, String> groups = GameMemberRepository.groupNames(transaction, sessionId);
        Map<String, String> german = new HashMap<>(GERMAN_ROLES);
        german.putAll(groups);
        return new GameText(person.displayName() + " (" + GameMemberRepository.groupLabel(groups, person) + ")",
                person.displayName() + " (" + GameMemberRepository.groupLabel(german, person) + ")");
    }

    private static String plain(GameMember member) {
        return member.displayName().strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    // Reminders ---------------------------------------------------------------------------------------------

    private static void reminder(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                                 GameText text) throws SQLException {
        person(transaction, publisher, sessionId, memberId, GameNotificationService.TRANSPORT_REMINDER, TRANSPORT,
                text);
    }

    /** "Building: 2 minutes left." */
    static void timeAlmostUp(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                             String type, long minutes) throws SQLException {
        reminder(transaction, publisher, sessionId, memberId,
                new GameText(title(type) + ": " + GameTransport.amount(GameTransport.MINUTES, minutes) + " left.",
                        GameTransport.germanLabel(type) + ": noch " + minutes + " "
                                + GameTransport.germanUnit(GameTransport.MINUTES, minutes) + "."));
    }

    /** Asks for the number of stations of the ride entered at {@code enteredAt}. */
    static void stationsMissing(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                                Instant enteredAt) throws SQLException {
        String time = clock(transaction, sessionId, enteredAt);
        reminder(transaction, publisher, sessionId, memberId, new GameText(
                "Please enter the number of stations of your ride at " + time + ".",
                "Bitte trag die Stationen deiner Fahrt um " + time + " nach."));
    }

    /** "You have been in a building since 14:02. Did you forget to leave?" */
    static void stillOpen(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                          String type, Instant enteredAt) throws SQLException {
        GameText where = switch (type) {
            case GameTransport.BUILDING -> new GameText("in a building", "in einem Gebäude");
            case GameTransport.PUBLIC_TRANSPORT -> new GameText("on public transport", "mit dem ÖV unterwegs");
            case GameTransport.TAXI -> new GameText("in a taxi", "im Taxi unterwegs");
            default -> new GameText(GameTransport.label(type), "per Autostopp unterwegs");
        };
        String since = clock(transaction, sessionId, enteredAt);
        reminder(transaction, publisher, sessionId, memberId, new GameText(
                "You have been " + where.english() + " since " + since + ". Did you forget to leave?",
                "Du bist seit " + since + " " + where.german() + ". Hast du vergessen, dich auszutragen?"));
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
        String english = "You have " + quantity + " more " + switch (row.unit()) {
            case GameTransport.STATIONS -> quantity == 1 ? "station" : "stations";
            case GameTransport.RIDES -> label + (quantity == 1 ? " ride" : " rides");
            default -> (quantity == 1 ? "minute" : "minutes")
                    + (GameTransport.BUILDING.equals(row.type()) ? " in buildings" : " for " + label);
        } + ". " + row.used() + " of " + row.allowed() + " used.";
        String unit = GameTransport.germanUnit(row.unit(), quantity);
        String german = "Du hast " + quantity + " weitere " + switch (row.unit()) {
            case GameTransport.STATIONS -> unit;
            case GameTransport.RIDES -> GameTransport.germanLabel(row.type()) + "-" + unit;
            default -> unit + switch (row.type()) {
                case GameTransport.BUILDING -> " in Gebäuden";
                case GameTransport.PUBLIC_TRANSPORT -> " für den ÖV";
                default -> " für " + GameTransport.germanLabel(row.type());
            };
        } + ". " + row.used() + " von " + row.allowed() + " verbraucht.";
        person(transaction, publisher, sessionId, memberId, GameNotificationService.TRANSPORT_JOKER_GRANTED,
                TRANSPORT, new GameText(english, german));
    }

    /** "Pausen-Joker à 20 Minuten": what a holder gets, as {@link GameJokerEvents#noun} says it in English. */
    private static String germanJoker(GameTransaction transaction, long sessionId, String type, int durationSeconds)
            throws SQLException {
        String hunters = GameMemberRepository.hunters(transaction, sessionId, "Jäger");
        String joker = switch (type) {
            case GameJokerRepository.HUNTER_POSITIONS -> "Joker für die Positionen der " + hunters;
            case GameJokerRepository.GROUP_HUNTER_PING -> "Gruppen-Ping-Joker für die Positionen der " + hunters;
            case GameJokerRepository.FAKE_PING -> "Fake-Ping-Joker";
            case GameJokerRepository.BREAK -> "Pausen-Joker";
            case GameJokerRepository.HUNTER_PROXIMITY -> "Joker für eine Nähewarnung vor den " + hunters;
            default -> "Speedhunt-Joker";
        };
        if (durationSeconds == GameJokerRepository.UNTIMED) {
            return joker;
        }
        String minutes = GameBreakEvents.minutes(Instant.EPOCH, Instant.EPOCH.plusSeconds(durationSeconds));
        return joker + " à " + minutes.replace('.', ',') + (minutes.equals("1") ? " Minute" : " Minuten");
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
                new GameText((memberId == null ? "Your group has " : "You have ") + quantity + " more "
                        + GameJokerEvents.noun(transaction, sessionId, type, durationSeconds, quantity) + ". "
                        + available + " available.",
                        (memberId == null ? "Deine Gruppe hat " : "Du hast ") + quantity
                        + (quantity == 1 ? " weiteren " : " weitere ")
                        + germanJoker(transaction, sessionId, type, durationSeconds) + ". " + available
                        + " verfügbar."));
    }

    // Playing fields ----------------------------------------------------------------------------------------

    /** Tells members something about the playing field they see. */
    static void playingField(GameTransaction transaction, GamePublisher publisher, long sessionId,
                             List<GameMember> recipients, GameText text) throws SQLException {
        send(transaction, publisher, sessionId, GameNotificationService.PLAYING_FIELD_CHANGED, recipients, null,
                PLAYING_FIELD, text);
    }

    /** The groups of some roles inside a sentence, with their article in German: "für" and then this text. */
    static GameText groups(GameTransaction transaction, long sessionId, List<String> roles) throws SQLException {
        Map<String, String> names = GameMemberRepository.groupNames(transaction, sessionId);
        return new GameText(GameEventData.list(roles.stream()
                        .map(role -> names.getOrDefault(role, role + "s")).toList()),
                "die " + String.join(" und ", roles.stream()
                        .map(role -> names.getOrDefault(role, GERMAN_ROLES.get(role))).toList()));
    }

}
