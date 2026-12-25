/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;

/**
 * The {@code joker} execution events, with {@code data.type}:
 * <ul>
 * <li>{@code granted} and {@code revoked}: an operator changed the {@code quantity} a member holds, or the hunters'
 * pool ({@code pool} true). A limit joker of transport and buildings names the {@code unit} of its quantity.</li>
 * <li>{@code planned}: a member's break or fake ping joker is reserved for a later use, {@code use} {@code break}
 * ({@code startsAt}), {@code timetable} ({@code scheduledAt} and {@code entryId}) or {@code speedhunt}
 * ({@code pingNumber}).</li>
 * <li>{@code returned}: a planned joker, or a pool joker held for a speedhunt, was released unused. A joker of a
 * request that never succeeded is not planned; the {@code request} event reports its end.</li>
 * <li>{@code used}: a joker was used and no other event reports it. The start of a planned break, a hunter proximity
 * joker, a sent relay, a started speedhunt and a ping with a joker fake report their own.</li>
 * </ul>
 */
public final class GameJokerEvents {

    public static final String GRANTED = "granted";
    public static final String REVOKED = "revoked";
    public static final String PLANNED = "planned";
    public static final String RETURNED = "returned";
    public static final String USED = "used";

    /** What a planned, returned or used joker is for. */
    public static final String USE_BREAK = "break";
    public static final String USE_TIMETABLE = "timetable";
    public static final String USE_SPEEDHUNT = "speedhunt";

    private GameJokerEvents() {
    }

    /** "one break joker of 10 min", "2 fake ping jokers", inside a sentence. */
    private static String joker(GameTransaction transaction, long sessionId, String type, int durationSeconds,
                                int quantity) throws SQLException {
        return (quantity == 1 ? "one " : quantity + " ") + noun(transaction, sessionId, type, durationSeconds,
                quantity);
    }

    /** "break joker of 10 min", or "fake ping jokers" for a {@code quantity} of several, inside a sentence. */
    static String noun(GameTransaction transaction, long sessionId, String type, int durationSeconds,
                       int quantity) throws SQLException {
        String noun = quantity == 1 ? "joker" : "jokers";
        String text = switch (type) {
            case GameJokerRepository.HUNTER_POSITIONS -> noun + " to get the "
                    + GameMemberRepository.hunters(transaction, sessionId, "hunter") + " positions";
            case GameJokerRepository.GROUP_HUNTER_PING -> "group "
                    + GameMemberRepository.hunters(transaction, sessionId, "hunter") + " ping " + noun;
            case GameJokerRepository.FAKE_PING -> "fake ping " + noun;
            case GameJokerRepository.BREAK -> "break " + noun;
            case GameJokerRepository.HUNTER_PROXIMITY ->
                    GameMemberRepository.hunters(transaction, sessionId, "hunter") + " proximity " + noun;
            default -> "speedhunt " + noun;
        };
        return text + (durationSeconds == GameJokerRepository.UNTIMED ? ""
                : " of " + GameBreakEvents.minutes(Instant.EPOCH, Instant.EPOCH.plusSeconds(durationSeconds))
                        + " min");
    }

    /** Adds the holder and the joker; returns the holder for a message. */
    private static String base(GameTransaction transaction, long sessionId, Long memberId, String type,
                               int durationSeconds, GameEventData data) throws SQLException {
        String holder;
        if (memberId == null) {
            data.put("pool", true);
            holder = "the pool of the " + GameMemberRepository.hunters(transaction, sessionId, "hunters");
        } else {
            holder = data.person(transaction, sessionId, memberId);
        }
        data.code("joker", type);
        if (durationSeconds != GameJokerRepository.UNTIMED) {
            data.put("durationSeconds", durationSeconds);
        }
        return holder;
    }

    /** An operator granted ({@code quantity} above 0) or revoked jokers. */
    static void changed(GameTransaction transaction, GamePublisher publisher, long sessionId, Long memberId,
                        String type, int durationSeconds, int quantity, String actor, String reason)
            throws SQLException {
        boolean granted = quantity > 0;
        int count = Math.abs(quantity);
        GameEventData data = new GameEventData(granted ? GRANTED : REVOKED);
        String holder = base(transaction, sessionId, memberId, type, durationSeconds, data);
        data.put("quantity", count).name("actor", actor).text("reason", reason, 512);
        String who = GameEventData.name(actor);
        data.write(transaction, publisher, sessionId, GameEvent.JOKER, (who == null ? "An operator" : who)
                + (granted ? " granted " : " revoked ") + joker(transaction, sessionId, type, durationSeconds, count)
                + (granted ? " to " : " from ") + holder + GameEventData.because(reason));
    }

    /**
     * An operator granted or took back limit jokers of transport and buildings: {@code quantity} is in {@code unit},
     * the unit of the limit.
     */
    static void limitChanged(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                             String type, String unit, int quantity, String actor, String reason)
            throws SQLException {
        boolean granted = quantity > 0;
        int count = Math.abs(quantity);
        GameEventData data = new GameEventData(granted ? GRANTED : REVOKED);
        String holder = base(transaction, sessionId, memberId, type, GameJokerRepository.UNTIMED, data);
        data.put("quantity", count).code("unit", unit).name("actor", actor).text("reason", reason, 512);
        String who = GameEventData.name(actor);
        data.write(transaction, publisher, sessionId, GameEvent.JOKER, (who == null ? "An operator" : who)
                + (granted ? " granted " : " revoked ") + (GameTransport.UNLIMITED.equals(unit) ? String.valueOf(count)
                        : GameTransport.amount(unit, count)) + " of " + GameTransport.label(type)
                + (granted ? " to " : " from ") + holder + GameEventData.because(reason));
    }

    private static String use(GameJokerRepository.Reservation reservation, GameJokerRepository.Plan plan) {
        return switch (reservation.type()) {
            case GameJokerRepository.BREAK -> USE_BREAK;
            case GameJokerRepository.SPEEDHUNT -> USE_SPEEDHUNT;
            case GameJokerRepository.FAKE_PING -> plan == null ? null
                    : plan.timetable() ? USE_TIMETABLE : USE_SPEEDHUNT;
            default -> null;
        };
    }

    /** Adds what every event of a reservation names; returns its holder for a message. */
    private static String base(GameTransaction transaction, GameJokerRepository.Reservation reservation,
                               GameJokerRepository.Plan plan, GameEventData data) throws SQLException {
        String holder = base(transaction, reservation.gameSessionId(), reservation.memberId(), reservation.type(),
                reservation.durationSeconds(), data);
        data.put("reservationId", reservation.id()).put("requestId", reservation.requestId())
                .put("overAllocated", reservation.overAllocated()).code("use", use(reservation, plan));
        return holder;
    }

    private static GameJokerRepository.Plan plan(GameTransaction transaction,
                                                 GameJokerRepository.Reservation reservation) throws SQLException {
        return GameJokerRepository.plan(transaction, reservation.gameSessionId(), reservation.id()).orElse(null);
    }

    /**
     * A member's joker is planned; its planned break or fake ping plan is stored already. A fake for a speedhunt ping
     * names the {@code runId} of the running speedhunt it is for; without one it is for the next speedhunt.
     */
    static void planned(GameTransaction transaction, GamePublisher publisher,
                        GameJokerRepository.Reservation reservation, String actor) throws SQLException {
        long sessionId = reservation.gameSessionId();
        GameJokerRepository.Plan plan = plan(transaction, reservation);
        GameEventData data = new GameEventData(PLANNED);
        String holder = base(transaction, reservation, plan, data);
        String when = "";
        Optional<GameState.Break> pause = GameStateRepository.breakOfReservation(transaction, sessionId,
                reservation.id());
        if (pause.isPresent()) {
            data.put("startsAt", pause.get().plannedStart());
            when = " for a break at " + pause.get().plannedStart();
        } else if (plan != null && plan.timetable()) {
            var entry = GameTimetableRepository.find(transaction, sessionId, plan.timetableEntryId());
            if (entry.isPresent()) {
                data.put("scheduledAt", entry.get().scheduledAt());
                when = " on the timetable ping at " + entry.get().scheduledAt();
            }
            data.put("entryId", plan.timetableEntryId());
        } else if (plan != null) {
            data.put("pingNumber", plan.pingNumber()).put("runId", plan.boundRunId());
            when = " on ping " + plan.pingNumber() + (plan.boundRunId() == null ? " of the next speedhunt"
                    : " of the running speedhunt");
        }
        data.name("actor", actor);
        String who = GameEventData.name(actor);
        data.write(transaction, publisher, sessionId, GameEvent.JOKER, holder + " has "
                + joker(transaction, sessionId, reservation.type(), reservation.durationSeconds(), 1) + " planned"
                + when + (reservation.overAllocated() ? ", beyond the allocation" : "")
                + (who == null ? "" : " (by " + who + ")") + ".");
    }

    private static void settled(GameTransaction transaction, GamePublisher publisher, String type,
                                GameJokerRepository.Reservation reservation, String actor, String reason)
            throws SQLException {
        GameEventData data = new GameEventData(type);
        String holder = base(transaction, reservation, plan(transaction, reservation), data);
        data.name("actor", actor).text("reason", reason, 512);
        boolean used = USED.equals(type);
        data.write(transaction, publisher, reservation.gameSessionId(), GameEvent.JOKER, holder
                + (used ? " used " : " got back ") + joker(transaction, reservation.gameSessionId(),
                        reservation.type(), reservation.durationSeconds(), 1)
                + (used && reservation.overAllocated() ? " beyond the allocation" : "")
                + GameEventData.because(reason));
    }

    /** A planned joker was released unused. */
    static void returned(GameTransaction transaction, GamePublisher publisher,
                         GameJokerRepository.Reservation reservation, String actor, String reason)
            throws SQLException {
        settled(transaction, publisher, RETURNED, reservation, actor, reason);
    }

    /** A joker was used and no other event reports it. */
    static void used(GameTransaction transaction, GamePublisher publisher,
                     GameJokerRepository.Reservation reservation, String actor, String reason) throws SQLException {
        settled(transaction, publisher, USED, reservation, actor, reason);
    }

}
