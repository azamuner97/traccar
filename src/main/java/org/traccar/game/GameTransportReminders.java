/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;

/**
 * The server's reminders about rides and building visits, checked every second by {@link GameTransportRunner} while the
 * game runs, for people who are still in it:
 * <ul>
 * <li>{@value #TIME_ALMOST_UP}: {@value #WARNING_SECONDS} s before the time of an open entry is up, and again only when
 * the limit was extended to more than that in between. Not for an entry that had less than this when it began.</li>
 * <li>{@value #STATIONS_MISSING}: once per ride on public transport, {@value #STATIONS_SECONDS} s after it was left
 * without a number of stations, while stations are limited for the person.</li>
 * <li>{@value #OPEN_LONG}: after {@code open_reminder_minutes} of an open entry and then at the same interval. The
 * interval counts the time in which the game ran, like a limit in minutes: a stop of the game pauses it, so a start
 * brings no burst of reminders.</li>
 * </ul>
 * What was sent is noted on the entry ({@code endwarnedat}, {@code stationsremindedat}, {@code openremindedat}), so a
 * restart of the server repeats nothing, and after time without a check each reminder comes at most once. The notes are
 * not shown to anyone: setting them changes no revision.
 */
final class GameTransportReminders {

    /** The kinds of a reminder, as the {@code reminded} event names them. */
    static final String TIME_ALMOST_UP = "timeAlmostUp";
    static final String STATIONS_MISSING = "stationsMissing";
    static final String OPEN_LONG = "openLong";

    static final int WARNING_SECONDS = 120;
    static final int STATIONS_SECONDS = 300;

    private static final long WARNING = WARNING_SECONDS * 1000L;

    /**
     * What is to do for an entry now. {@code minutesLeft} is above 0 when its time is almost up; {@code rearm}: it was
     * warned, but has more time again, so the next warning can come.
     */
    record Due(long minutesLeft, boolean rearm, boolean stationsMissing, boolean openLong) {

        boolean any() {
            return minutesLeft > 0 || rearm || stationsMissing || openLong;
        }
    }

    private GameTransportReminders() {
    }

    /** When a finished ride without stations may be asked about: left at this time or earlier. */
    static Instant stationsLeftBy(Instant now) {
        return now.minusSeconds(STATIONS_SECONDS);
    }

    /** What is due for an entry of a person who is in the game, while it runs; reads nothing. */
    static Due due(GameTransportCounter counter, GameTransport.Entry entry) {
        long minutesLeft = 0;
        boolean rearm = false;
        boolean openLong = false;
        if (entry.open()) {
            GameTransportCounter.EntryUsage usage = counter.usage(entry.memberId(), entry.type()).entry(entry.id());
            if (usage.timeLimitAt() != null) {
                long left = Duration.between(counter.now(), usage.timeLimitAt()).toMillis();
                if (left > WARNING) {
                    rearm = entry.endWarnedAt() != null;
                } else if (left > 0 && entry.endWarnedAt() == null
                        // Counted time so far and what is left is what the entry had when it began. With less than
                        // the warning's time, the warning would have been due before the person entered.
                        && usage.countedMillis() + left >= WARNING) {
                    minutesLeft = Math.ceilDiv(left, 60_000L);
                }
            }
            Integer interval = counter.settings().openReminderMinutes();
            if (interval != null) {
                Instant since = entry.openRemindedAt() == null || entry.openRemindedAt().isBefore(entry.enteredAt())
                        ? entry.enteredAt() : entry.openRemindedAt();
                long ran = counter.countedMillis(entry.with(entry.type(), since, null, entry.stations()));
                openLong = ran >= interval * 60_000L;
            }
        }
        return new Due(minutesLeft, rearm, stationsMissing(counter, entry), openLong);
    }

    private static boolean stationsMissing(GameTransportCounter counter, GameTransport.Entry entry) {
        if (entry.open() || entry.stations() != null || entry.stationsRemindedAt() != null
                || !GameTransport.PUBLIC_TRANSPORT.equals(entry.type())
                || entry.leftAt().isAfter(stationsLeftBy(counter.now()))
                || !GameTransport.STATIONS.equals(counter.settings().rules(entry.type()).unit())) {
            return false;
        }
        return counter.usage(entry.memberId(), entry.type()).limit() != null;
    }

    /**
     * Sends what is due for an entry of a member who is in the game, and notes it on the entry. The game runs, and the
     * session and the member's state are locked.
     */
    static void check(GameTransaction transaction, GamePublisher publisher, long sessionId, GameMember member,
                      GameTransport.Entry entry) throws SQLException {
        GameTransportCounter counter = GameTransportRepository.counter(transaction, sessionId, member);
        Due due = due(counter, entry);
        if (!due.any()) {
            return;
        }
        Instant now = transaction.now();
        GameTransportRepository.reminded(transaction, sessionId, entry.id(),
                due.rearm() ? null : due.minutesLeft() > 0 ? now : entry.endWarnedAt(),
                due.stationsMissing() ? now : entry.stationsRemindedAt(),
                due.openLong() ? now : entry.openRemindedAt());
        GameTransport.EntryView view = counter.view(entry.id());
        if (due.minutesLeft() > 0) {
            GameNotices.timeAlmostUp(transaction, publisher, sessionId, member.id(), entry.type(), due.minutesLeft());
            GameTransportEvents.reminded(transaction, publisher, sessionId, view, TIME_ALMOST_UP, null);
        }
        if (due.stationsMissing()) {
            GameNotices.stationsMissing(transaction, publisher, sessionId, member.id(), entry.enteredAt());
            GameTransportEvents.reminded(transaction, publisher, sessionId, view, STATIONS_MISSING, null);
        }
        if (due.openLong()) {
            GameNotices.stillOpen(transaction, publisher, sessionId, member.id(), entry.type(), entry.enteredAt());
            GameTransportEvents.reminded(transaction, publisher, sessionId, view, OPEN_LONG,
                    entry.openRemindedAt() == null);
        }
    }

}
