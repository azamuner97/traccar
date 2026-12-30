package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Which sign-ins of a person still count. Every sign-in, a token as well as an HTTP session, keeps the person's
 * {@code signinsfrom} from when it was made. A new password and blocking change the value, which ends every sign-in
 * that carries another one, and a token made from a sign-in inherits its value.
 *
 * <p>Comparing the value itself, and not the time of the sign-in, makes the order certain where clocks cannot: a
 * sign-in reads the value ({@link #current()}) before it reads the account, so whoever was let in by the old password
 * carries the old value, even in the millisecond of the change.
 *
 * <p>Every request asks, so the values are kept in memory. One server runs per game database, and
 * {@link GamePeopleService} is the only writer. Accounts that are not people (administrators) have no row and the
 * value {@link #NONE}: their sign-ins are never ended here.
 */
@Singleton
public class GameSignIns {

    /** The value of accounts that are not people, and of tokens from before there were people. */
    public static final long NONE = 0;

    /** Replaced as a whole, so {@link #current()} is a snapshot. */
    private volatile Map<Long, Long> values;

    @Inject
    public GameSignIns(GameTransactions transactions) throws Exception {
        values = Map.copyOf(transactions.read(GamePeopleRepository::signInsFrom));
    }

    /** The values of all people at this moment, by account. */
    public Map<Long, Long> current() {
        return values;
    }

    /** The value a sign-in made now carries. A sign-in that checks a password reads {@link #current()} first. */
    public long current(long userId) {
        return values.getOrDefault(userId, NONE);
    }

    /** Whether a sign-in with this value still counts. */
    public boolean valid(long userId, long value) {
        return current(userId) == value;
    }

    /** Whether the account is a person. */
    public boolean person(long userId) {
        return values.containsKey(userId);
    }

    /** After the commit that wrote {@code from}. Commits can report out of order; a person's value only grows. */
    synchronized void changed(long userId, Instant from) {
        Map<Long, Long> next = new HashMap<>(values);
        next.merge(userId, from.toEpochMilli(), Math::max);
        values = Map.copyOf(next);
    }

    /** After the commit that deleted the person. */
    synchronized void removed(long userId) {
        Map<Long, Long> next = new HashMap<>(values);
        next.remove(userId);
        values = Map.copyOf(next);
    }

}
