/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The server's ping engine (plan B3): turns one <em>ping intent</em> into mirror positions and an outcome. It holds
 * the rules of the Tool's {@code TimetableRowProcessor}, {@code OutgoingPositionPolicy},
 * {@code ParticipantPingSender}, {@code PositionUploadService} and {@code HunterRelayService}.
 *
 * <p>Rules, in order ({@link #decide}): past {@code notAfter} nothing is written ({@code skipped}/{@code missed});
 * a retired source or one without a tracker is {@code skipped}/{@code inactive}; a caught source (relay: a caught
 * recipient; group relay: a caught holder) is {@code skipped}/{@code caught}; a source on an active break has the
 * hunters withheld on participant paths ({@code skipped}/{@code break} when nothing is left), except from a penalty
 * whose type's settings say that a break does not protect; players and
 * supporters need another active member in that role, otherwise that audience is dropped ({@code failed}/{@code
 * noRecipient} when nothing is left); every remaining audience needs its mirror ({@code failed}/{@code noMirror});
 * the real audiences need a position ({@code failed}/{@code noPosition}); a fix older than {@code minimumFixTime} is
 * delivered and marked stale. A timetable joker fake gives the hunter mirrors its coordinate and is consumed only
 * when the hunters receive it, otherwise released. Delivered is {@code sent}, or {@code skipped} when audiences were
 * withheld, as in the Tool.
 *
 * <p>Mechanics: a freshness wait happens before the transaction, so no lock is held while waiting. It completes as
 * soon as a fresh fix arrives ({@link GamePositionWaiter}, with the {@code Position} itself) and polls the latest
 * positions every {@value #POLL_MILLIS} ms as a fallback. One transaction per intent then locks the session and the
 * member states its effects touch, writes the positions through {@link GamePositions}, applies
 * {@code onDelivered} or {@code onNotDelivered}, settles the joker fake and lets the caller record the outcome and
 * its event; positions and invalidations are published after commit.
 */
@Singleton
public class GamePingEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(GamePingEngine.class);

    public static final String TIMETABLE = "timetable";
    public static final String MANUAL = "manual";
    public static final String LIVE = "live";
    public static final String GEOFENCE_LIVE = "geofenceLive";
    public static final String SPEEDHUNT = "speedhunt";
    public static final String RELAY = "relay";
    public static final String GROUP_RELAY = "groupRelay";
    /**
     * A penalty for an exceeded limit of transport and buildings, only for the server's own ticks. A break withholds
     * it only if the settings of its type say so ({@link Context#penaltyType}).
     */
    public static final String PENALTY = "penalty";
    /** The paths a Tool can send on. */
    public static final Set<String> PATHS = Set.of(TIMETABLE, MANUAL, LIVE, GEOFENCE_LIVE, SPEEDHUNT, RELAY,
            GROUP_RELAY);

    /** Nobody but the hunters may learn whom a speedhunt targets, and a ping to others would show it. */
    static final String HUNTERS_ONLY = "A speedhunt ping goes to the hunters only";

    public static final String SENT = "sent";
    public static final String SKIPPED = "skipped";
    public static final String FAILED = "failed";

    public static final String INACTIVE = "inactive";
    public static final String CAUGHT = "caught";
    public static final String BREAK = "break";
    public static final String NO_RECIPIENT = "noRecipient";
    public static final String NO_MIRROR = "noMirror";
    public static final String NO_POSITION = "noPosition";
    public static final String MISSED = "missed";

    /** Poll interval of the latest positions while waiting for a fresh fix (fallback of the position hook). */
    public static final long POLL_MILLIS = 200;
    /** Every how many polls a waiting intent's {@link Hooks#wanted} is asked: once per second. */
    static final int WANTED_POLLS = 5;
    public static final int MAX_WAIT_SECONDS = 60;
    public static final int MAX_PINGS = 50;

    // Intent ------------------------------------------------------------------------------------------------

    /** A coordinate sent as a fake to its own audiences (a timetable {@code lat,lon|code}, an operator fake). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Fake(Double latitude, Double longitude, List<String> audiences) {
    }

    /**
     * Send as soon as a fix at or after {@code minimumFixTime} exists; otherwise use the last known position after
     * {@code waitSeconds}. Only the server's timetable waits.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Freshness(String minimumFixTime, Integer waitSeconds) {
    }

    /** Operations, request completions and joker uses applied in the intent's transaction. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Effects(List<GameOperation> operations, List<GameRequestService.Completion> requests,
                          List<GameJokerService.Use> jokers) {

        static final Effects NONE = new Effects(List.of(), List.of(), List.of());

        List<GameOperation> operationList() {
            return operations == null ? List.of() : operations;
        }

        List<GameRequestService.Completion> requestList() {
            return requests == null ? List.of() : requests;
        }

        List<GameJokerService.Use> jokerList() {
            return jokers == null ? List.of() : jokers;
        }

        boolean empty() {
            return operationList().isEmpty() && requestList().isEmpty() && jokerList().isEmpty();
        }
    }

    /**
     * A ping intent: whose position goes to whom. {@code path} is {@code timetable}, {@code manual}, {@code live},
     * {@code geofenceLive}, {@code speedhunt}, {@code relay}, {@code groupRelay} or the server's own {@code penalty}.
     * Participant paths name
     * {@code sourceMemberId}; a relay names {@code recipientMemberId}, who receives every active hunter's position on
     * their per-hunter mirrors. A group relay names the holder of the group hunter ping joker there; the members of
     * the holder's group, or of both groups ({@link GameSettings#groupHunterPingRoles}), who are not caught receive
     * the positions. {@code audiences} receive the real position, {@code fake.audiences} the fake coordinate.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Intent(String path, Long sourceMemberId, Long recipientMemberId, List<String> audiences, Fake fake,
                         Freshness freshness, String notAfter, Effects onDelivered, Effects onNotDelivered) {
    }

    /** Whether the path sends hunters' positions to participants. */
    static boolean relay(String path) {
        return RELAY.equals(path) || GROUP_RELAY.equals(path);
    }

    /** A timetable fake-ping joker armed on the entry: the hunter mirrors get this coordinate. */
    public record JokerFake(long reservationId, double latitude, double longitude) {
    }

    /**
     * What the server adds to an intent it runs itself: the timetable runner its entry's time and fake, the live
     * upload runner the upload that ticks and the type of a penalty.
     */
    public record Context(Instant scheduledAt, JokerFake jokerFake, Long liveUploadId, String penaltyType) {
        static final Context NONE = new Context(null, null);

        public Context(Instant scheduledAt, JokerFake jokerFake) {
            this(scheduledAt, jokerFake, null, null);
        }

        static Context live(long liveUploadId, String penaltyType) {
            return new Context(null, null, liveUploadId, penaltyType);
        }
    }

    /** The intent's transaction calls these: to stop before anything is written, and to record the outcome. */
    public interface Hooks {
        Hooks NONE = new Hooks() {
        };

        /** Inside the transaction before anything is written; false writes nothing and yields no outcome. */
        default boolean proceed(GameTransaction transaction) throws Exception {
            return true;
        }

        /** Inside the same transaction, after positions and effects: record the outcome (entry, event). */
        default void completed(GameTransaction transaction, Outcome outcome) throws Exception {
        }

        /** Whether the intent is still wanted while it waits for a fresh fix; asked about once per second. */
        default boolean wanted() {
            return true;
        }
    }

    // Outcome -----------------------------------------------------------------------------------------------

    /** The real position used: its coordinate, fix time, and whether it was older than {@code minimumFixTime}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PositionOutcome(double latitude, double longitude, String fixTime, boolean stale) {
    }

    /** What became of an armed timetable joker fake: {@code consumed} or {@code released}. */
    public record JokerFakeOutcome(long reservationId, String status, double latitude, double longitude) {
    }

    /** A member a group relay reached, and with how many hunters' positions. */
    public record Recipient(long memberId, int hunters) {
    }

    /**
     * The outcome of one intent: {@code status} ({@code sent}, {@code skipped}, {@code failed}) and {@code reason},
     * the audiences that received a position ({@code delivered}) and the ones a break withheld, the fake delivered
     * with its audiences, the joker fake, the position used, the delay after the scheduled time, the written mirror
     * positions, the relayed hunters, the members a group relay reached ({@code recipients}, only on that path), and
     * what the applied effects did: the results of their operations, the requests they completed and the jokers they
     * used.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Outcome(String path, Long sourceMemberId, Long recipientMemberId, String status, String reason,
                          List<String> delivered, List<String> withheld, Fake fake, JokerFakeOutcome jokerFake,
                          PositionOutcome position, Double delaySeconds, String detail, List<Long> hunters,
                          List<Recipient> recipients, List<GamePositions.Written> positions,
                          List<GameOperations.Result> operations, List<GameEffectsService.RequestOutcome> requests,
                          List<GameJokerService.UseOutcome> jokers) {

        public boolean deliveredAny() {
            return delivered != null && !delivered.isEmpty();
        }
    }

    /** What the chosen effects of an intent did. */
    private record Applied(List<GameOperations.Result> operations, List<GameEffectsService.RequestOutcome> requests,
                           List<GameJokerService.UseOutcome> jokers) {
        static final Applied NONE = new Applied(List.of(), null, null);
    }

    // Policy ------------------------------------------------------------------------------------------------

    /** The state an intent of a participant path is decided on. */
    public record State(boolean pastNotAfter, boolean sourceActive, boolean sourceTracked, boolean sourceCaught,
                        boolean sourceOnBreak, boolean otherPlayers, boolean otherSupporters, Set<String> mirrors,
                        boolean positionKnown, boolean stale, boolean jokerFake) {
    }

    /**
     * The decision: who gets the real position ({@code real}) and who the fake coordinate ({@code fake}), what a
     * break withheld, whether the joker fake reaches the hunters, and whether the position is stale.
     */
    public record Decision(String status, String reason, List<String> real, List<String> fake, List<String> withheld,
                           boolean jokerFakeUsed, boolean stale, String detail) {

        public List<String> delivered() {
            List<String> result = new ArrayList<>();
            for (String audience : TimetableInstruction.AUDIENCES) {
                if (real.contains(audience) || fake.contains(audience)) {
                    result.add(audience);
                }
            }
            return result;
        }

        static Decision none(String status, String reason) {
            return new Decision(status, reason, List.of(), List.of(), List.of(), false, false, null);
        }
    }

    private static List<String> without(List<String> audiences, Set<String> removed) {
        return audiences.stream().filter(audience -> !removed.contains(audience)).toList();
    }

    private static List<String> ordered(List<String> audiences) {
        return TimetableInstruction.AUDIENCES.stream().filter(audiences::contains).toList();
    }

    /** Decides an intent of a participant path (every path that is no relay) on the given state. */
    public static Decision decide(List<String> realAudiences, List<String> fakeAudiences, State state) {
        if (state.pastNotAfter()) {
            return Decision.none(SKIPPED, MISSED);
        }
        if (!state.sourceActive() || !state.sourceTracked()) {
            return Decision.none(SKIPPED, INACTIVE);
        }
        if (state.sourceCaught()) {
            return Decision.none(SKIPPED, CAUGHT);
        }
        List<String> real = ordered(realAudiences);
        List<String> fake = ordered(fakeAudiences);
        List<String> withheld = List.of();
        if (state.sourceOnBreak()) {
            // A break withholds the hunters from the participant's pings, real or fake: the same step the
            // timetable's effects show (GameTimetableEffects).
            GameTimetableEffects.Audiences kept = GameTimetableEffects.withhold(real, fake);
            real = kept.real();
            fake = kept.fake();
            withheld = kept.withheld();
            if (real.isEmpty() && fake.isEmpty()) {
                return new Decision(SKIPPED, BREAK, List.of(), List.of(), withheld, false, false, null);
            }
        }
        Set<String> unreachable = new LinkedHashSet<>();
        if (!state.otherPlayers()) {
            unreachable.add(TimetableInstruction.PLAYERS);
        }
        if (!state.otherSupporters()) {
            unreachable.add(TimetableInstruction.SUPPORTERS);
        }
        real = without(real, unreachable);
        fake = without(fake, unreachable);
        if (real.isEmpty() && fake.isEmpty()) {
            return withheld.isEmpty() ? Decision.none(FAILED, NO_RECIPIENT)
                    : new Decision(SKIPPED, BREAK, List.of(), List.of(), withheld, false, false, null);
        }
        for (String audience : TimetableInstruction.AUDIENCES) {
            if ((real.contains(audience) || fake.contains(audience)) && !state.mirrors().contains(audience)) {
                return new Decision(FAILED, NO_MIRROR, List.of(), List.of(), withheld, false, false,
                        "No " + audience + " mirror of this participant");
            }
        }
        String detail = null;
        if (!real.isEmpty() && !state.positionKnown()) {
            if (fake.isEmpty()) {
                return new Decision(FAILED, NO_POSITION, List.of(), List.of(), withheld, false, false, null);
            }
            detail = "No real position for " + String.join(", ", real);
            real = List.of();
        }
        boolean jokerUsed = state.jokerFake() && real.contains(TimetableInstruction.HUNTERS);
        boolean stale = !real.isEmpty() && state.stale();
        return new Decision(withheld.isEmpty() ? SENT : SKIPPED, withheld.isEmpty() ? null : BREAK, real, fake,
                withheld, jokerUsed, stale, detail);
    }

    // Engine ------------------------------------------------------------------------------------------------

    private final GameTransactions transactions;
    private final ObjectMapper objectMapper;
    private final GamePublisher publisher;
    private final GamePositionWaiter waiter;
    private final GameScheduler scheduler;

    /** A freshness wait that the shared poll checks. */
    private record Polled(long tracker, Instant minimum, Hooks hooks,
                          java.util.function.Consumer<GamePositions.Fix> complete) {
    }

    /** The waits of the shared poll by tracker, and the poll itself; touched on the execution thread only. */
    private final Map<Long, List<Polled>> polled = new LinkedHashMap<>();
    private GameScheduler.Handle poll;
    private long polls;

    @Inject
    public GamePingEngine(GameTransactions transactions, ObjectMapper objectMapper, GamePublisher publisher,
                          GamePositionWaiter waiter, GameScheduler scheduler) {
        this.transactions = transactions;
        this.objectMapper = objectMapper;
        this.publisher = publisher;
        this.waiter = waiter;
        this.scheduler = scheduler;
    }

    private static String audience(String value) {
        if (!TimetableInstruction.AUDIENCES.contains(value)) {
            throw GameErrors.invalid("Invalid ping audience " + value);
        }
        return value;
    }

    /**
     * Checks the shape of an intent before any transaction; the server's {@code own} intents may wait for a fresh fix
     * and be a penalty's tick.
     */
    static void validate(Intent intent, boolean own) {
        if (intent == null || intent.path() == null
                || !PATHS.contains(intent.path()) && !(own && PENALTY.equals(intent.path()))) {
            throw GameErrors.invalid("Invalid ping path");
        }
        boolean relay = relay(intent.path());
        if (relay != (intent.recipientMemberId() != null) || relay == (intent.sourceMemberId() != null)) {
            throw GameErrors.invalid(relay ? "A relay names its recipient" : "A ping names its source member");
        }
        List<String> audiences = intent.audiences() == null ? List.of() : intent.audiences();
        Set<String> seen = new LinkedHashSet<>();
        for (String value : audiences) {
            if (!seen.add(audience(value))) {
                throw GameErrors.invalid("Duplicate ping audience " + value);
            }
        }
        if (relay && (!audiences.isEmpty() || intent.fake() != null)) {
            throw GameErrors.invalid("A relay has no audiences or fake");
        }
        if (intent.fake() != null) {
            GamePositions.checkCoordinates(intent.fake().latitude(), intent.fake().longitude());
            if (intent.fake().audiences() == null || intent.fake().audiences().isEmpty()) {
                throw GameErrors.invalid("A fake names its audiences");
            }
            for (String value : intent.fake().audiences()) {
                if (!seen.add(audience(value))) {
                    throw GameErrors.invalid("An audience receives either the real position or the fake");
                }
            }
        }
        if (!relay && seen.isEmpty()) {
            throw GameErrors.invalid("A ping names its audiences");
        }
        if (SPEEDHUNT.equals(intent.path()) && !seen.equals(Set.of(TimetableInstruction.HUNTERS))) {
            throw GameErrors.invalid(HUNTERS_ONLY);
        }
        if (intent.freshness() != null) {
            if (!own) {
                throw GameErrors.invalid("Only the server's timetable waits for a fresh fix");
            }
            GameTime.parse(intent.freshness().minimumFixTime(), "minimum fix time");
            Integer wait = intent.freshness().waitSeconds();
            if (wait == null || wait < 0 || wait > MAX_WAIT_SECONDS) {
                throw GameErrors.invalid("waitSeconds must be between 0 and " + MAX_WAIT_SECONDS);
            }
        }
        GameTime.parseOptional(intent.notAfter(), "notAfter");
        for (Effects effects : new Effects[] {intent.onDelivered(), intent.onNotDelivered()}) {
            if (effects != null && (effects.operationList().stream().anyMatch(java.util.Objects::isNull)
                    || effects.requestList().stream().anyMatch(java.util.Objects::isNull)
                    || effects.jokerList().stream().anyMatch(java.util.Objects::isNull))) {
                throw GameErrors.invalid("Invalid ping effect");
            }
            if (effects != null && !SPEEDHUNT.equals(intent.path()) && effects.operationList().stream()
                    .anyMatch(GameOperation.PingDelivered.class::isInstance)) {
                // Its source would read it among their own pings, and other groups could receive it.
                throw GameErrors.invalid("Only a ping on the path speedhunt delivers a speedhunt ping");
            }
        }
    }

    /** The members whose state the effects of these intents may touch, to lock before applying any of them. */
    static Set<Long> members(GameTransaction transaction, long sessionId, List<Intent> intents) throws SQLException {
        Set<Long> result = new TreeSet<>();
        for (Intent intent : intents) {
            for (Effects effects : new Effects[] {intent.onDelivered(), intent.onNotDelivered()}) {
                if (effects != null) {
                    result.addAll(GameOperations.members(transaction, sessionId, effects.operationList()));
                }
            }
        }
        return result;
    }

    private static Effects effects(Effects value) {
        return value == null ? Effects.NONE : value;
    }

    private static String role(String audience) {
        return switch (audience) {
            case TimetableInstruction.HUNTERS -> GameMember.HUNTER;
            case TimetableInstruction.PLAYERS -> GameMember.PLAYER;
            default -> GameMember.SUPPORTER;
        };
    }

    private static Long mirrorDevice(GameTransaction transaction, long sessionId, long source, String role,
                                     Long destinationMember) throws SQLException {
        return GameResourceRepository.mirrorByRoute(transaction, sessionId, source, destinationMember == null
                        ? role : null, destinationMember)
                .filter(mirror -> mirror.active() && mirror.deviceId() != null)
                .map(GameResource.Mirror::deviceId).orElse(null);
    }

    private static boolean otherActive(GameTransaction transaction, long sessionId, String role, long except)
            throws SQLException {
        return transaction.exists("SELECT 1 FROM tc_game_session_members WHERE gamesessionid = ? AND role = ?"
                + " AND state = ? AND id <> ?", sessionId, role, GameMember.ACTIVE, except);
    }

    /** The newer of a fix handed over by the wait and the latest stored one. */
    private static GamePositions.Fix newer(GamePositions.Fix supplied, Optional<GamePositions.Fix> stored) {
        if (stored.isEmpty()) {
            return supplied;
        }
        if (supplied == null || supplied.fixTime() == null
                || stored.get().fixTime() != null && stored.get().fixTime().isAfter(supplied.fixTime())) {
            return stored.get();
        }
        return supplied;
    }

    private static Instant minimumFixTime(Intent intent) {
        return intent.freshness() == null ? null
                : GameTime.parse(intent.freshness().minimumFixTime(), "minimum fix time");
    }

    private static Double delay(Context context, Instant now) {
        return context.scheduledAt() == null ? null
                : Math.max(0, Duration.between(context.scheduledAt(), now).toMillis()) / 1000.0;
    }

    /**
     * Applies an intent inside a transaction that holds the session lock and the member locks of its effects:
     * decides, applies {@code onDelivered} or {@code onNotDelivered} (with {@code applied}), writes the positions
     * (collected for publication by the caller) and settles the joker fake. {@code supplied} is a fresh fix handed
     * over by the wait, if any.
     */
    Outcome apply(GameTransaction transaction, long sessionId, Intent intent, Context context,
                  GamePositions.Fix supplied, GameOperations applied, GamePositions.Collector collector)
            throws Exception {
        return relay(intent.path())
                ? relay(transaction, sessionId, intent, context, applied, collector)
                : participant(transaction, sessionId, intent, context, supplied, applied, collector);
    }

    /** Whether the source's break withholds the hunters from an intent on this path now. */
    private static boolean onBreak(GameTransaction transaction, long sessionId, GameMember source, String path,
                                   String penaltyType) throws SQLException {
        return GameStateRepository.activeBreak(transaction, sessionId, source.id())
                .map(item -> item.protects(transaction.now())).orElse(false)
                && (!PENALTY.equals(path) || penaltyType == null || GameSettings.read(transaction, sessionId)
                        .transport().rules(penaltyType).breakProtects());
    }

    /** Reads the state of a participant intent and decides it; {@code fix} is the position to use, if any. */
    private static Decision decide(GameTransaction transaction, long sessionId, GameMember source, Intent intent,
                                   String penaltyType, GamePositions.Fix fix, boolean jokerFake)
            throws SQLException {
        Instant now = transaction.now();
        Instant notAfter = GameTime.parseOptional(intent.notAfter(), "notAfter");
        boolean caught = GameStateRepository.activeCatch(transaction, sessionId, source.id()).isPresent();
        boolean onBreak = onBreak(transaction, sessionId, source, intent.path(), penaltyType);
        Set<String> mirrors = new LinkedHashSet<>();
        for (String audience : TimetableInstruction.AUDIENCES) {
            if (mirrorDevice(transaction, sessionId, source.id(), role(audience), null) != null) {
                mirrors.add(audience);
            }
        }
        Instant minimum = minimumFixTime(intent);
        boolean stale = fix != null && minimum != null && (fix.fixTime() == null || fix.fixTime().isBefore(minimum));
        List<String> real = intent.audiences() == null ? List.of() : intent.audiences();
        List<String> fakeAudiences = intent.fake() == null ? List.of() : intent.fake().audiences();
        return decide(real, fakeAudiences, new State(notAfter != null && now.isAfter(notAfter), source.active(),
                source.trackerId() != null, caught, onBreak,
                otherActive(transaction, sessionId, GameMember.PLAYER, source.id()),
                otherActive(transaction, sessionId, GameMember.SUPPORTER, source.id()), mirrors, fix != null, stale,
                jokerFake));
    }

    private Outcome participant(GameTransaction transaction, long sessionId, Intent intent, Context context,
                                GamePositions.Fix supplied, GameOperations applied,
                                GamePositions.Collector collector) throws Exception {
        Instant now = transaction.now();
        GameMember source = GameMemberRepository.find(transaction, sessionId, intent.sourceMemberId())
                .orElseThrow(() -> GameErrors.invalid("Member " + intent.sourceMemberId()
                        + " not found in this game session"));
        if (!GameMember.hasState(source.role())) {
            throw GameErrors.invalid(
                    GameMemberRepository.groupLabel(transaction, source) + " is not a player or supporter");
        }
        // A fix handed over by the wait counts only from the tracker bound now: a rebind during the wait (SE-6)
        // leaves the old tracker's fix out.
        GamePositions.Fix fix = source.trackerId() == null ? null
                : newer(supplied != null && supplied.deviceId() == source.trackerId() ? supplied : null,
                        GamePositions.latest(transaction, source.trackerId()));
        JokerFake joker = context.jokerFake();
        if (joker != null) {
            // Only a fake that is still armed applies; a cancelled one leaves the real position to the hunters.
            var reservation = GameJokerRepository.reservation(transaction, sessionId, joker.reservationId());
            if (reservation.isEmpty() || !reservation.get().armed()) {
                joker = null;
            }
        }
        Decision decision = decide(transaction, sessionId, source, intent, context.penaltyType(), fix,
                joker != null);

        List<String> delivered = decision.delivered();
        Applied results = effects(transaction, sessionId, applied,
                delivered.isEmpty() ? intent.onNotDelivered() : intent.onDelivered());

        List<GamePositions.Written> written = new ArrayList<>();
        if (!delivered.isEmpty()) {
            Instant fixTime = now.truncatedTo(ChronoUnit.SECONDS);
            // The target's own speedhunt fake belongs to the speedhunt ping, never to another ping beside it.
            GameOperations.AppliedFake speedhuntFake = SPEEDHUNT.equals(intent.path())
                    ? applied.appliedFakes().get(source.id()) : null;
            GameSentPositions.Ping log = new GameSentPositions.Ping(transaction, sessionId, source.id(),
                    context.liveUploadId());
            for (String audience : TimetableInstruction.AUDIENCES) {
                double latitude;
                double longitude;
                String faked = null;
                if (decision.fake().contains(audience)) {
                    latitude = intent.fake().latitude();
                    longitude = intent.fake().longitude();
                    faked = GameSentPositions.OPERATOR;
                } else if (decision.real().contains(audience)) {
                    if (decision.jokerFakeUsed() && TimetableInstruction.HUNTERS.equals(audience)) {
                        latitude = joker.latitude();
                        longitude = joker.longitude();
                        faked = GameSentPositions.JOKER;
                    } else {
                        latitude = fix.latitude();
                        longitude = fix.longitude();
                    }
                    if (speedhuntFake != null) {
                        double[] coordinate = GamePositions.fakeCoordinate(speedhuntFake.latitude(),
                                speedhuntFake.longitude(), speedhuntFake.live());
                        latitude = coordinate[0];
                        longitude = coordinate[1];
                        faked = GameSentPositions.JOKER;
                    }
                } else {
                    continue;
                }
                long device = mirrorDevice(transaction, sessionId, source.id(), role(audience), null);
                written.add(GamePositions.write(transaction, objectMapper, device, latitude, longitude, fixTime,
                        collector));
                log.write(intent.path(), role(audience), null, latitude, longitude,
                        faked == null ? fix.fixTime() : null, faked);
                if (GameSentPositions.visible(intent.path())) {
                    applied.sent(source.id());
                }
            }
        }

        JokerFakeOutcome jokerOutcome = null;
        if (joker != null) {
            var reservation = GameJokerRepository.reservation(transaction, sessionId, joker.reservationId())
                    .orElseThrow();
            String status;
            if (decision.jokerFakeUsed()) {
                GameJokerRepository.consume(transaction, reservation, "Server", "Used on its timetable ping");
                status = GameJokerRepository.CONSUMED;
            } else {
                GameJokerRepository.release(transaction, publisher, reservation, "Server",
                        fakeReleaseDetail(decision, GameMemberRepository.hunters(transaction, sessionId, "hunters")));
                status = GameJokerRepository.RELEASED;
            }
            applied.jokerMembers().add(source.id());
            jokerOutcome = new JokerFakeOutcome(joker.reservationId(), status, joker.latitude(), joker.longitude());
        }

        Fake fake = decision.fake().isEmpty() ? null
                : new Fake(intent.fake().latitude(), intent.fake().longitude(), decision.fake());
        PositionOutcome position = fix == null || decision.real().isEmpty() ? null
                : new PositionOutcome(fix.latitude(), fix.longitude(),
                        fix.fixTime() == null ? null : fix.fixTime().toString(), decision.stale());
        return new Outcome(intent.path(), source.id(), null, decision.status(), decision.reason(), delivered,
                decision.withheld(), fake, jokerOutcome, position, delay(context, now), decision.detail(), null,
                null, written, results.operations(), results.requests(), results.jokers());
    }

    private static String fakeReleaseDetail(Decision decision, String hunters) {
        if (BREAK.equals(decision.reason()) || decision.withheld().contains(TimetableInstruction.HUNTERS)) {
            return "Its timetable ping falls inside a break";
        }
        if (SENT.equals(decision.status()) || SKIPPED.equals(decision.status()) && decision.reason() == null) {
            return "The " + hunters + " did not receive its ping";
        }
        return "Its timetable ping could not be sent";
    }

    /** Who receives a group relay: the active members of the holder's group, or of both groups, who are not caught. */
    private static List<GameMember> groupRecipients(GameTransaction transaction, long sessionId, GameMember holder)
            throws SQLException {
        Set<String> roles = GameSettings.read(transaction, sessionId).groupHunterPingRoles(holder.role());
        List<GameMember> result = new ArrayList<>();
        for (GameMember member : GameMemberRepository.list(transaction, sessionId)) {
            if (member.active() && roles.contains(member.role())
                    && GameStateRepository.activeCatch(transaction, sessionId, member.id()).isEmpty()) {
                result.add(member);
            }
        }
        return result;
    }

    /**
     * Relays every active hunter's latest position to the per-hunter mirrors of the recipient, or of everyone a group
     * relay reaches.
     */
    private Outcome relay(GameTransaction transaction, long sessionId, Intent intent, Context context,
                          GameOperations applied, GamePositions.Collector collector) throws Exception {
        Instant now = transaction.now();
        GameMember recipient = GameMemberRepository.find(transaction, sessionId, intent.recipientMemberId())
                .orElseThrow(() -> GameErrors.invalid("Member " + intent.recipientMemberId()
                        + " not found in this game session"));
        if (!GameMember.hasState(recipient.role())) {
            throw GameErrors.invalid(
                    GameMemberRepository.groupLabel(transaction, recipient) + " is not a player or supporter");
        }
        Instant notAfter = GameTime.parseOptional(intent.notAfter(), "notAfter");
        String status;
        String reason = null;
        String detail = null;
        boolean group = GROUP_RELAY.equals(intent.path());
        Set<Long> relayed = new LinkedHashSet<>();
        Map<Long, Integer> reached = new LinkedHashMap<>();
        List<GamePositions.Written> written = new ArrayList<>();
        Applied results = null;
        if (notAfter != null && now.isAfter(notAfter)) {
            status = SKIPPED;
            reason = MISSED;
        } else if (!recipient.active()) {
            status = SKIPPED;
            reason = INACTIVE;
        } else if (GameStateRepository.activeCatch(transaction, sessionId, recipient.id()).isPresent()) {
            status = SKIPPED;
            reason = CAUGHT;
        } else {
            record Item(long hunter, long recipient, long device, GamePositions.Fix fix) {
            }
            List<GameMember> recipients = group ? groupRecipients(transaction, sessionId, recipient)
                    : List.of(recipient);
            List<Item> items = new ArrayList<>();
            int noPosition = 0;
            int noMirror = 0;
            List<GameMember> hunters = GameMemberRepository.list(transaction, sessionId).stream()
                    .filter(member -> GameMember.HUNTER.equals(member.role()) && member.active()).toList();
            for (GameMember hunter : hunters) {
                Optional<GamePositions.Fix> fix = hunter.trackerId() == null ? Optional.empty()
                        : GamePositions.latest(transaction, hunter.trackerId());
                // A fix without a usable time (a tracker without a clock stores 1970) counts as no position, so
                // one hunter cannot fail the relay of the others (SE-5).
                if (fix.isEmpty() || fix.get().fixTime() == null || fix.get().fixTime().isBefore(GameTime.MIN)) {
                    noPosition++;
                    continue;
                }
                boolean mirrored = true;
                for (GameMember member : recipients) {
                    Long device = mirrorDevice(transaction, sessionId, hunter.id(), null, member.id());
                    if (device == null) {
                        mirrored = false;
                        continue;
                    }
                    items.add(new Item(hunter.id(), member.id(), device, fix.get()));
                }
                if (!mirrored) {
                    noMirror++;
                }
            }
            if (!items.isEmpty()) {
                status = SENT;
                if (noPosition + noMirror > 0) {
                    String name = GameMemberRepository.hunters(transaction, sessionId, "hunter(s)");
                    detail = (noPosition > 0 ? noPosition + " " + name + " without a position" : "")
                            + (noPosition > 0 && noMirror > 0 ? ", " : "")
                            + (noMirror > 0 ? noMirror + " " + name + " without a mirror" : "");
                }
            } else {
                status = FAILED;
                reason = hunters.isEmpty() ? NO_RECIPIENT : noMirror > 0 ? NO_MIRROR : NO_POSITION;
            }
            results = effects(transaction, sessionId, applied,
                    items.isEmpty() ? intent.onNotDelivered() : intent.onDelivered());
            Map<Long, GameSentPositions.Ping> logs = new LinkedHashMap<>();
            for (Item item : items) {
                // A relayed position keeps the hunter's own fix time, so its age stays visible.
                Instant fixTime = item.fix().fixTime() == null ? now : item.fix().fixTime();
                written.add(GamePositions.write(transaction, objectMapper, item.device(), item.fix().latitude(),
                        item.fix().longitude(), GamePositions.fixTime(fixTime.isAfter(now) ? now : fixTime, now),
                        collector));
                logs.computeIfAbsent(item.hunter(), hunter -> new GameSentPositions.Ping(transaction, sessionId,
                        hunter, context.liveUploadId())).write(intent.path(), null, item.recipient(),
                        item.fix().latitude(), item.fix().longitude(), item.fix().fixTime(), null);
                relayed.add(item.hunter());
                reached.merge(item.recipient(), 1, Integer::sum);
            }
        }
        if (results == null) {
            results = effects(transaction, sessionId, applied, intent.onNotDelivered());
        }
        List<Recipient> recipients = !group ? null : reached.entrySet().stream()
                .map(entry -> new Recipient(entry.getKey(), entry.getValue())).toList();
        return new Outcome(intent.path(), null, recipient.id(), status, reason,
                relayed.isEmpty() ? List.of() : List.of(TimetableInstruction.HUNTERS), List.of(), null, null, null,
                delay(context, now), detail, List.copyOf(relayed), recipients, written, results.operations(),
                results.requests(), results.jokers());
    }

    /**
     * Applies the chosen effects, in the order of a delivery: request completions, operations, joker uses. Returns
     * what they did.
     */
    private static Applied effects(GameTransaction transaction, long sessionId, GameOperations applied,
                                   Effects value) throws Exception {
        Effects chosen = effects(value);
        if (chosen.empty()) {
            return Applied.NONE;
        }
        int before = applied.results().size();
        List<GameEffectsService.RequestOutcome> requests = null;
        if (!chosen.requestList().isEmpty()) {
            requests = new ArrayList<>();
            for (GameRequest request : GameRequestService.complete(transaction, sessionId, chosen.requestList(),
                    applied)) {
                requests.add(new GameEffectsService.RequestOutcome(request.id(), request.status()));
            }
        }
        List<GameOperation> operations = chosen.operationList();
        for (int i = 0; i < operations.size(); i++) {
            applied.apply(i, operations.get(i));
        }
        List<GameJokerService.UseOutcome> jokers = null;
        if (!chosen.jokerList().isEmpty()) {
            jokers = new ArrayList<>();
            for (GameJokerService.Use use : chosen.jokerList()) {
                GameJokerService.UseOutcome used = GameJokerService.use(transaction, sessionId, use, applied);
                jokers.add(used);
                applied.jokerMembers().add(used.memberId());
            }
        }
        return new Applied(List.copyOf(applied.results().subList(before, applied.results().size())), requests,
                jokers);
    }

    // Execution ---------------------------------------------------------------------------------------------

    /**
     * Runs an intent on its own: a freshness wait first (without any lock), then one transaction. The future
     * completes with the outcome, or with null when {@link Hooks#proceed} declined it in the transaction.
     */
    public CompletableFuture<Outcome> execute(long sessionId, Intent intent, Context context, Hooks hooks) {
        CompletableFuture<Outcome> result = new CompletableFuture<>();
        try {
            validate(intent, true);
        } catch (RuntimeException error) {
            result.completeExceptionally(error);
            return result;
        }
        if (intent.freshness() == null || relay(intent.path())) {
            scheduler.execute(() -> finish(sessionId, intent, context, hooks, null, result));
            return result;
        }
        scheduler.execute(() -> startWait(sessionId, intent, context, hooks, result));
        return result;
    }

    /** The tracker to wait for, or null when the intent needs no fresh fix (decided without a position). */
    private Long waitTarget(long sessionId, Intent intent, Instant minimum) throws Exception {
        return transactions.read(transaction -> {
            GameMember source = GameMemberRepository.find(transaction, sessionId, intent.sourceMemberId())
                    .orElse(null);
            if (source == null || !GameMember.hasState(source.role()) || source.trackerId() == null) {
                return null;
            }
            Optional<GamePositions.Fix> stored = GamePositions.latest(transaction, source.trackerId());
            if (stored.isPresent() && stored.get().fixTime() != null && !stored.get().fixTime().isBefore(minimum)) {
                return null;
            }
            // Wait only when a fresh fix would be sent: an intent that the rules settle without the real position
            // (caught, a break that leaves only the hunters, nobody to receive it, a coordinate for every
            // audience) is decided at once.
            Decision decision = decide(transaction, sessionId, source, intent, null,
                    new GamePositions.Fix(source.trackerId(), 0, 0, minimum), false);
            return decision.real().isEmpty() ? null : source.trackerId();
        });
    }

    private void startWait(long sessionId, Intent intent, Context context, Hooks hooks,
                           CompletableFuture<Outcome> result) {
        Instant minimum = minimumFixTime(intent);
        Long tracker;
        try {
            tracker = waitTarget(sessionId, intent, minimum);
        } catch (Exception error) {
            result.completeExceptionally(error);
            return;
        }
        long waitMillis = intent.freshness().waitSeconds() * 1000L;
        Instant notAfter = GameTime.parseOptional(intent.notAfter(), "notAfter");
        if (notAfter != null) {
            waitMillis = Math.min(waitMillis, Math.max(0, Duration.between(transactions.now(), notAfter)
                    .toMillis()));
        }
        if (tracker == null || waitMillis <= 0) {
            finish(sessionId, intent, context, hooks, null, result);
            return;
        }
        CompletableFuture<GamePositions.Fix> arrival = waiter.await(tracker, minimum);
        AtomicBoolean done = new AtomicBoolean();
        List<GameScheduler.Handle> handles = new ArrayList<>();
        List<Polled> registered = new ArrayList<>(1);
        Runnable stop = () -> {
            handles.forEach(GameScheduler.Handle::cancel);
            arrival.cancel(false);
            registered.forEach(this::unpoll);
        };
        java.util.function.Consumer<GamePositions.Fix> complete = fix -> {
            if (done.compareAndSet(false, true)) {
                stop.run();
                finish(sessionId, intent, context, hooks, fix, result);
            }
        };
        Polled entry = new Polled(tracker, minimum, hooks, complete);
        registered.add(entry);
        poll(entry);
        arrival.thenAccept(fix -> scheduler.execute(() -> complete.accept(fix)));
        handles.add(scheduler.schedule(() -> complete.accept(null), waitMillis));
    }

    private void poll(Polled entry) {
        polled.computeIfAbsent(entry.tracker(), key -> new ArrayList<>()).add(entry);
        if (poll == null) {
            poll = scheduler.repeat(this::pollAll, POLL_MILLIS, POLL_MILLIS);
        }
    }

    private void unpoll(Polled entry) {
        List<Polled> list = polled.get(entry.tracker());
        if (list != null && list.remove(entry) && list.isEmpty()) {
            polled.remove(entry.tracker());
        }
        if (polled.isEmpty() && poll != null) {
            poll.cancel();
            poll = null;
        }
    }

    /**
     * The fallback poll shared by every freshness wait (SE-3): one read of the latest positions of all awaited
     * trackers, and about once per second whether each waiting intent is still wanted.
     */
    private void pollAll() {
        List<Polled> entries = polled.values().stream().flatMap(List::stream).toList();
        if (entries.isEmpty()) {
            return;
        }
        if (++polls % WANTED_POLLS == 0) {
            for (Polled entry : entries) {
                if (!entry.hooks().wanted()) {
                    entry.complete().accept(null);
                }
            }
        }
        Set<Long> trackers = Set.copyOf(polled.keySet());
        if (trackers.isEmpty()) {
            return;
        }
        Map<Long, GamePositions.Fix> latest;
        try {
            latest = transactions.read(transaction -> GamePositions.latest(transaction, trackers));
        } catch (Exception error) {
            LOGGER.warn("Latest position poll failed", error);
            return;
        }
        for (Polled entry : entries) {
            GamePositions.Fix fix = latest.get(entry.tracker());
            if (fix != null && fix.fixTime() != null && !fix.fixTime().isBefore(entry.minimum())) {
                entry.complete().accept(fix);
            }
        }
    }

    private void finish(long sessionId, Intent intent, Context context, Hooks hooks, GamePositions.Fix fix,
                        CompletableFuture<Outcome> result) {
        try {
            result.complete(run(sessionId, intent, context, hooks, fix));
        } catch (Exception | Error error) {
            result.completeExceptionally(error);
        }
    }

    /** The intent's transaction. */
    Outcome run(long sessionId, Intent intent, Context context, Hooks hooks, GamePositions.Fix fix)
            throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(sessionId);
            if (!hooks.proceed(transaction)) {
                return null;
            }
            transaction.lockMemberStates(members(transaction, sessionId, List.of(intent)));
            GameOperations applied = new GameOperations(transaction, sessionId, "Server", objectMapper, publisher);
            GamePositions.Collector collector = new GamePositions.Collector();
            Outcome outcome = apply(transaction, sessionId, intent, context, fix, applied, collector);
            hooks.completed(transaction, outcome);
            transaction.bumpSession();
            GameOperations.publish(transaction, publisher, sessionId, applied);
            collector.publish(transaction, publisher);
            return outcome;
        });
    }

    /** Ping intents of one effects delivery at most. */
    static void validateAll(List<Intent> intents) {
        if (intents != null) {
            if (intents.size() > MAX_PINGS) {
                throw GameErrors.invalid("Delivery is too large");
            }
            for (Intent intent : intents) {
                validate(intent, false);
            }
        }
    }

}
