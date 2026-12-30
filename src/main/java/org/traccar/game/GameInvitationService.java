package org.traccar.game;

import com.google.common.hash.Hashing;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.apache.commons.codec.binary.Base32;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Invitations and password codes. An invitation lets a limited number of people create their account; a password code
 * lets one person choose a new password. Whoever has a code needs no other sign-in, so a code is 160 random bits, is
 * shown once and is stored only as its SHA-256.
 *
 * <p>Locks: the person first, then the invitation. Redeeming counts under the lock of the invitation, in the
 * transaction that writes the account, so two people never share the last use, and a refused name or password uses
 * nothing up.
 */
@Singleton
public class GameInvitationService {

    public static final String ACCOUNT = "account";
    public static final String PASSWORD = "password";

    static final int PASSWORD_LENGTH = 8;
    static final int MAX_USES = 1000;

    private static final Duration ACCOUNT_VALIDITY = Duration.ofDays(7);
    private static final Duration PASSWORD_VALIDITY = Duration.ofHours(24);
    /** A multiple of 5 bytes, so the code in Base32 has no padding: 32 letters and digits. */
    private static final int CODE_BYTES = 20;

    /** A new invitation or password code, with the code that nobody can read again. */
    public record Created(long id, String code, Instant expiresAt, int maxUses) {
    }

    /**
     * An invitation for the operators. {@code state} is {@code open}, {@code used} (up), {@code expired} or
     * {@code revoked}; a password code names its person.
     */
    public record Invitation(long id, String kind, Long personId, String personName, String state, int uses,
                             int maxUses, Instant createdAt, Instant expiresAt) {
    }

    /** What an open code is for; {@code name} is the person's for a password, else null. */
    public record Check(String kind, String name, Instant expiresAt) {
    }

    /** The account a code created ({@code created}) or changed, and what its new sign-in carries. */
    public record Accepted(long userId, boolean created, long signInsFrom) {
    }

    private final GameTransactions transactions;
    private final GamePeopleService people;
    private final GamePublisher publisher;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public GameInvitationService(GameTransactions transactions, GamePeopleService people, GamePublisher publisher) {
        this.transactions = transactions;
        this.people = people;
        this.publisher = publisher;
    }

    private static String hash(String code) {
        return Hashing.sha256().hashString(code, StandardCharsets.UTF_8).toString();
    }

    private static String state(GamePeopleRepository.Invitation invitation, Instant now) {
        if (invitation.revokedAt() != null) {
            return "revoked";
        }
        if (invitation.uses() >= invitation.maxUses()) {
            return "used";
        }
        return invitation.expiresAt().isAfter(now) ? "open" : "expired";
    }

    // Operators ---------------------------------------------------------------------------------------------

    /** All invitations and password codes, the newest first. */
    public List<Invitation> list() throws Exception {
        return transactions.read(transaction -> GamePeopleRepository.invitations(transaction).stream()
                .map(item -> new Invitation(item.id(), item.kind(), item.userId(), item.personName(),
                        state(item, transaction.now()), item.uses(), item.maxUses(), item.createdAt(),
                        item.expiresAt())).toList());
    }

    private Created create(GameTransaction transaction, String kind, Long userId, int maxUses, Duration validity,
                           Long operator) throws Exception {
        byte[] bytes = new byte[CODE_BYTES];
        random.nextBytes(bytes);
        String code = new Base32().encodeAsString(bytes);
        Instant expiresAt = transaction.now().plus(validity);
        long id = GamePeopleRepository.insertInvitation(transaction, hash(code), kind, userId, maxUses, expiresAt,
                operator);
        transaction.afterCommit(() -> publisher.operators(GamePublisher.PEOPLE));
        return new Created(id, code, expiresAt, maxUses);
    }

    /**
     * Invites up to {@code maxUses} people. Refused while anybody can register with Traccar itself, because accounts
     * would then not come from invitations only.
     */
    public Created invite(Integer maxUses, Long operator) throws Exception {
        if (maxUses == null || maxUses < 1 || maxUses > MAX_USES) {
            throw GameErrors.invalid("maxUses must be between 1 and " + MAX_USES);
        }
        return transactions.write(transaction -> {
            if (GamePeopleRepository.registrationOpen(transaction)) {
                throw GamePeopleErrors.registrationOpen();
            }
            return create(transaction, ACCOUNT, null, maxUses, ACCOUNT_VALIDITY, operator);
        });
    }

    /** A code with which a person chooses a new password. An older one ends. */
    public Created passwordCode(long personId, Long operator) throws Exception {
        return transactions.write(transaction -> {
            if (GamePeopleService.locked(transaction, personId).blocked()) {
                throw GamePeopleErrors.blocked();
            }
            GamePeopleRepository.revokePasswordCodes(transaction, personId);
            return create(transaction, PASSWORD, personId, 1, PASSWORD_VALIDITY, operator);
        });
    }

    /** Ends an invitation or password code; one that has ended stays as it is. */
    public void revoke(long id) throws Exception {
        transactions.write(transaction -> {
            if (!GamePeopleRepository.revoke(transaction, id)) {
                throw GameErrors.notFound("Invitation not found");
            }
            transaction.afterCommit(() -> publisher.operators(GamePublisher.PEOPLE));
            return null;
        });
    }

    // Everybody ---------------------------------------------------------------------------------------------

    /** Finds a code as somebody typed, scanned or pasted it. */
    private static GamePeopleRepository.Invitation find(GameTransaction transaction, String code) throws Exception {
        Optional<GamePeopleRepository.Invitation> found = code == null ? Optional.empty()
                : GamePeopleRepository.invitation(transaction, hash(code.strip().toUpperCase(Locale.ROOT)));
        return found.orElseThrow(GamePeopleErrors::invalid);
    }

    private static void checkOpen(GamePeopleRepository.Invitation invitation, Instant now) {
        switch (state(invitation, now)) {
            case "open" -> { }
            case "used" -> throw GamePeopleErrors.used();
            case "expired" -> throw GamePeopleErrors.expired();
            default -> throw GamePeopleErrors.invalid();
        }
    }

    /** What a code is for, without using it. */
    public Check check(String code) throws Exception {
        return transactions.read(transaction -> {
            var invitation = find(transaction, code);
            checkOpen(invitation, transaction.now());
            return new Check(invitation.kind(), invitation.personName(), invitation.expiresAt());
        });
    }

    /**
     * Uses a code: creates the account {@code name} with this password, or gives the person of a password code the new
     * password ({@code name} is ignored then) and ends all their sign-ins. The caller signs the person in.
     */
    public Accepted accept(String code, String name, String password) throws Exception {
        return transactions.write(transaction -> {
            var found = find(transaction, code);
            // Before the invitation: the lock order of everything that changes a person.
            var person = found.userId() == null ? null
                    : GamePeopleRepository.lock(transaction, found.userId()).orElseThrow(GamePeopleErrors::invalid);
            var invitation = GamePeopleRepository.lock(transaction, found).orElseThrow(GamePeopleErrors::invalid);
            checkOpen(invitation, transaction.now());
            if (person != null && (person.blocked() || person.administrator())) {
                throw GamePeopleErrors.invalid();
            }
            String accountName = person == null ? GamePeopleService.name(name) : person.name();
            if (password == null || password.codePointCount(0, password.length()) < PASSWORD_LENGTH) {
                throw GamePeopleErrors.passwordInvalid();
            }
            var hashed = org.traccar.helper.Hashing.createHash(password);
            GamePeopleRepository.use(transaction, invitation.id());
            if (person != null) {
                GamePeopleRepository.setPassword(transaction, person.id(), hashed.getHash(), hashed.getSalt());
                return new Accepted(person.id(), false, people.endSignIns(transaction, person));
            }
            long id = GamePeopleService.naming(transaction, accountName, 0, work ->
                    GamePeopleRepository.insertAccount(work, accountName, hashed.getHash(), hashed.getSalt()));
            GamePeopleRepository.insert(transaction, id, invitation.createdBy());
            Instant from = transaction.now();
            transaction.afterCommit(() -> people.created(id, from));
            return new Accepted(id, true, from.toEpochMilli());
        });
    }

}
