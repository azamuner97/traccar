package org.traccar.game;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.ObjectOperation;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * People: the permanent accounts of those who play. A person is an ordinary Traccar user without rights in Traccar,
 * created by an invitation ({@link GameInvitationService}) and never an administrator. The name is the one they sign
 * in with; a session can show another one. Only operators change people, and no controller lease is needed.
 *
 * <p>Changes go through the database in one transaction, so Traccar's caches, the open connections and
 * {@link GameSignIns} hear of them after the commit.
 */
@Singleton
public class GamePeopleService {

    private static final Logger LOGGER = LoggerFactory.getLogger(GamePeopleService.class);

    /** The width of the columns {@code name} and {@code email} of Traccar's users. */
    static final int NAME_LENGTH = 128;

    /**
     * What makes a name impossible to read or to type again: control, format and unassigned characters, line
     * separators, spaces other than the ordinary one, and letters and marks that Unicode displays as nothing.
     */
    private static final Pattern UNREADABLE = Pattern.compile("[\\p{C}\\p{Zl}\\p{Zp}[\\p{Zs}&&[^ ]]"
            + "\\u034F\\u115F\\u1160\\u17B4\\u17B5\\u180B-\\u180F\\u2800\\u3164\\uFE00-\\uFE0F\\uFFA0"
            + "\\x{E0100}-\\x{E01EF}]|  ");

    /** The properties of a person's account that {@link #ownsChange} guards, and the ID. */
    public static final String[] OWNED = {"id", "name", "email", "login", "disabled", "administrator", "userLimit",
        "readonly", "deviceReadonly", "fixedEmail"};

    /** A session in which the person is an active member. */
    public record Session(long id, String name, String phase, String role, int number) {
    }

    /** {@code id} is the ID of the Traccar account. */
    public record Person(long id, String name, boolean blocked, Instant createdAt, List<Session> sessions) {
    }

    private final GameTransactions transactions;
    private final GameSignIns signIns;
    private final CacheManager cacheManager;
    private final ConnectionManager connectionManager;
    private final GamePublisher publisher;

    @Inject
    public GamePeopleService(GameTransactions transactions, GameSignIns signIns, CacheManager cacheManager,
                             ConnectionManager connectionManager, GamePublisher publisher) {
        this.transactions = transactions;
        this.signIns = signIns;
        this.cacheManager = cacheManager;
        this.connectionManager = connectionManager;
        this.publisher = publisher;
    }

    // Rules -------------------------------------------------------------------------------------------------

    /** A name as it is stored, without spaces around it; refused when it is empty, too long or not readable. */
    static String name(String value) {
        String name = value == null ? "" : value.strip();
        if (name.isEmpty() || name.length() > NAME_LENGTH || UNREADABLE.matcher(name).find()) {
            throw GamePeopleErrors.nameInvalid();
        }
        return name;
    }

    /** Runs a write of a name that must be free. The unique key decides between two who take one at once. */
    static <T> T naming(GameTransaction transaction, String name, long except, GameTransactions.Work<T> work)
            throws Exception {
        if (GamePeopleRepository.nameTaken(transaction, name, except)) {
            throw GamePeopleErrors.nameTaken();
        }
        try {
            return work.run(transaction);
        } catch (SQLException error) {
            if (GameErrors.constraintViolation(error)) {
                throw GamePeopleErrors.nameTaken();
            }
            throw error;
        }
    }

    /**
     * Whether an account may be a member of a session: a person who is neither blocked nor an administrator. Locks
     * the person until the transaction ends, so nobody blocks or deletes them meanwhile. Ask for several people in
     * ascending order of their IDs, and after locking the session.
     */
    public static boolean mayBeMember(GameTransaction transaction, long userId) throws SQLException {
        return GamePeopleRepository.lock(transaction, userId)
                .filter(person -> !person.blocked() && !person.administrator()).isPresent();
    }

    /**
     * Whether an edit in Traccar's own user settings touches what only this service may change: the name, the
     * password, blocking and the rights of a person. Everything else, such as map settings and push tokens, stays
     * free.
     */
    public static boolean ownsChange(User before, User after) {
        return after.getHashedPassword() != null
                || !Objects.equals(before.getName(), after.getName())
                || !Objects.equals(before.getEmail(), after.getEmail())
                || !Objects.equals(before.getLogin(), after.getLogin())
                || before.getDisabled() != after.getDisabled()
                || before.getAdministrator() != after.getAdministrator()
                || before.getUserLimit() != after.getUserLimit()
                || before.getReadonly() != after.getReadonly()
                || before.getDeviceReadonly() != after.getDeviceReadonly()
                || before.getFixedEmail() != after.getFixedEmail();
    }

    // Reads -------------------------------------------------------------------------------------------------

    public List<Person> list() throws Exception {
        return transactions.read(transaction -> {
            Map<Long, List<Session>> sessions = GamePeopleRepository.sessions(transaction);
            return GamePeopleRepository.list(transaction).stream().map(person -> view(person, sessions)).toList();
        });
    }

    private static Person view(GamePeopleRepository.Person person, Map<Long, List<Session>> sessions) {
        return new Person(person.id(), person.name(), person.blocked(), person.createdAt(),
                sessions.getOrDefault(person.id(), List.of()));
    }

    // Changes -----------------------------------------------------------------------------------------------

    /** A change of one locked person. */
    @FunctionalInterface
    private interface Change {
        void apply(GameTransaction transaction, GamePeopleRepository.Person person) throws Exception;
    }

    static GamePeopleRepository.Person locked(GameTransaction transaction, long id) throws SQLException {
        return GamePeopleRepository.lock(transaction, id)
                .orElseThrow(() -> GameErrors.notFound("Person not found"));
    }

    private Person change(long id, Change change) throws Exception {
        return transactions.write(transaction -> {
            change.apply(transaction, locked(transaction, id));
            return view(locked(transaction, id), GamePeopleRepository.sessions(transaction));
        });
    }

    /** Renames the person, for signing in and for display. Sign-ins and the names in sessions stay. */
    public Person rename(long id, String value) throws Exception {
        String name = name(value);
        return change(id, (transaction, person) -> {
            naming(transaction, name, id, work -> {
                GamePeopleRepository.rename(work, id, name);
                return null;
            });
            transaction.afterCommit(() -> published(id, ObjectOperation.UPDATE));
        });
    }

    /** Ends all sign-ins at once and refuses new ones, also by a password code. Push tokens and sessions stay. */
    public Person block(long id) throws Exception {
        return change(id, (transaction, person) -> {
            GamePeopleRepository.setBlocked(transaction, id, true);
            GamePeopleRepository.revokePasswordCodes(transaction, id);
            endSignIns(transaction, person);
        });
    }

    /** Lets the person sign in again; the sign-ins that blocking ended stay ended. */
    public Person unblock(long id) throws Exception {
        return change(id, (transaction, person) -> {
            GamePeopleRepository.setBlocked(transaction, id, false);
            transaction.afterCommit(() -> published(id, ObjectOperation.UPDATE));
        });
    }

    /** Deletes a person who is in no prepared or open session. A closed session keeps the name (its history). */
    public void delete(long id) throws Exception {
        transactions.write(transaction -> {
            locked(transaction, id);
            List<String> sessions = GamePeopleRepository.sessions(transaction).getOrDefault(id, List.of()).stream()
                    .filter(session -> !GamePhaseService.CLOSED.equals(session.phase())).map(Session::name).toList();
            if (!sessions.isEmpty()) {
                throw GamePeopleErrors.inSessions(sessions);
            }
            GamePeopleRepository.delete(transaction, id);
            transaction.afterCommit(() -> {
                signIns.removed(id);
                published(id, ObjectOperation.DELETE);
            });
            return null;
        });
    }

    /** Ends all sign-ins of a locked person when the transaction commits, and returns the value of new ones. */
    long endSignIns(GameTransaction transaction, GamePeopleRepository.Person person) throws SQLException {
        Instant from = GamePeopleRepository.endSignIns(transaction, person);
        transaction.afterCommit(() -> {
            signIns.changed(person.id(), from);
            published(person.id(), ObjectOperation.UPDATE);
        });
        return from.toEpochMilli();
    }

    /** After the commit that created a person. */
    void created(long id, Instant signInsFrom) {
        signIns.changed(id, signInsFrom);
        published(id, ObjectOperation.ADD);
    }

    /** Tells the caches, the account's open connections and the operators, as an edit of the user would. */
    private void published(long id, ObjectOperation operation) {
        try {
            // First, so that nothing the rest does can keep an ended sign-in connected.
            connectionManager.closeEndedSignIns(id);
            cacheManager.invalidateObject(true, User.class, id, operation);
            if (operation != ObjectOperation.ADD) {
                connectionManager.invalidateObject(true, User.class, id, operation);
            }
        } catch (Exception error) {
            LOGGER.warn("A changed person could not be published", error);
        }
        publisher.operators(GamePublisher.PEOPLE);
    }

}
