package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 4 of game data model 2: the computed member status (role projections), the speedhunt history query and the
 * operator snapshot. Privacy cases: role projections, identical answers for a speedhunt's target
 * and a non-target (also when fakes bind), and no member state revisions or ping sources for players and
 * supporters. The "Now" panel's fields (game-status-panel-plan.md §4.3): own live pings, received live pings and
 * hunter positions, proximity episodes, circles and monitoring rows only for their own member and the spectators,
 * never for hunters, and a hash that lease renewals leave alone. Runs on H2 ({@link GameStatusH2Test}) and MySQL
 * ({@link GameStatusMySqlTest}).
 */
public abstract class GameStatusTest extends GameTestBase {

    private static final long EPOCH = 21;
    private static final String SETTINGS = "{\"pings_per_speedhunt\": 3, \"break_duration_minutes\": 10,"
            + " \"fixed_speedhunt_live_duration_minutes\": 2, \"request_approvals\": {\"speedhunt_live_ping\": false}}";
    /** Fields players and supporters must never receive. */
    private static final Set<String> PRIVATE_FIELDS = Set.of("revision", "stateRevision", "source", "boundRunId",
            "targetMemberId", "trackerId", "liveShares", "lastSpeedhuntMemberId", "participants", "limits",
            "outcome", "reason", "fakePlanId", "requestId");

    private GameStatusService status;
    private GameSnapshotService snapshots;
    private GameRequestService requests;
    private GameJokerService jokers;
    private GameStateFixture state;
    private GameEffectsService effects;
    private GameProximityService proximity;
    private int deliveries;

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher), new GameAccessRule(transactions));
    }

    @Override
    protected void createServices() {
        status = new GameStatusService(transactions);
        snapshots = new GameSnapshotService(transactions, mapper);
        requests = new GameRequestService(transactions, mapper, publisher);
        jokers = new GameJokerService(transactions, publisher);
        state = new GameStateFixture(transactions, mapper, publisher);
        effects = effectsService();
        proximity = new GameProximityService(transactions, publisher);
    }

    @AfterEach
    void resetClock() {
        clock.set(T0);
    }

    // Helpers -----------------------------------------------------------------------------------------------

    /** A running game: two players, two supporters, a hunter and the spectator, all bound. */
    private record Game(long session, GameMember anna, GameMember ben, GameMember carl, GameMember dora,
                        GameMember hunter, GameMember spectator) {
    }

    private Game game() throws Exception {
        long session = session(SETTINGS);
        lease(session, EPOCH);
        return new Game(session, bound(session, "player"), bound(session, "player"), bound(session, "supporter"),
                bound(session, "supporter"), bound(session, "hunter"), bound(session, "spectator"));
    }

    private void grant(long session, GameMember member, String type, int quantity) throws Exception {
        jokers.change(session, new GameJokerService.Change(member == null ? null : member.id(), type, quantity,
                null, null), "Operator");
    }

    private GameStateFixture.Applied apply(long session, GameOperation... operations) throws Exception {
        return state.apply(session, List.of(operations));
    }

    private GameEffectsService.Outcome deliver(long session, List<GameRequestService.Completion> completions,
                                               GameOperation... operations) throws Exception {
        return effects.apply(session, EPOCH, new GameEffectsService.Delivery("delivery-" + ++deliveries,
                List.of(operations), null, null, null, null, completions, null));
    }

    private void succeed(long session, long requestId, GameOperation... operations) throws Exception {
        requests.claim(session, requestId, EPOCH);
        deliver(session, List.of(new GameRequestService.Completion(requestId, GameRequest.SUCCEEDED, "Done",
                "detail")), operations);
    }

    /** Plans and arms a fake of {@code member} on a ping of the next (or a running) speedhunt. */
    private GameRequest fake(long session, GameMember member, int pingNumber, double latitude, String runToken)
            throws Exception {
        String token = runToken == null ? "" : ", \"runToken\": \"" + runToken + "\"";
        GameRequest request = requests.submit(member, new GameRequestService.Submission(GameRequest.FAKE_PING, null,
                null, json("{\"pingNumber\": " + pingNumber + ", \"latitude\": " + latitude + ", \"longitude\": 7"
                        + token + "}")));
        succeed(session, request.id());
        return request;
    }

    private static GameOperation.PingDelivered ping(GameMember target, int number) {
        return new GameOperation.PingDelivered(target.id(), number, GameState.STATIC, GameState.REAL, null, null,
                "Operator", true);
    }

    private GameStatus.Status statusOf(GameMember member) throws Exception {
        return status.status(member.userId());
    }

    /** The JSON a member receives, without the caller's own identity. */
    private JsonNode observable(GameStatus.Status value) {
        var node = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(value);
        node.remove(List.of("memberId", "number", "displayName", "trackerId", "hash"));
        return node;
    }

    /** The hash of what a member receives without their own tracker, which alone may tell two members apart. */
    private static String anonymousHash(GameStatus.Status value) throws Exception {
        assertEquals(value.hash(), hash(value, value.trackerId()));
        return hash(value, null);
    }

    private static String hash(GameStatus.Status value, Long trackerId) throws Exception {
        return GameStatusService.hash(value.role(), trackerId, value.running(), value.timetableRunning(),
                value.groups(), value.drawings(), value.status());
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> result = new HashSet<>();
        if (node.isObject()) {
            for (Iterator<String> names = node.fieldNames(); names.hasNext();) {
                String name = names.next();
                result.add(name);
                result.addAll(fieldNames(node.get(name)));
            }
        } else if (node.isArray()) {
            node.forEach(item -> result.addAll(fieldNames(item)));
        }
        return result;
    }

    private void assertNoPrivateFields(Object value) {
        Set<String> leaked = new HashSet<>(fieldNames(value instanceof GameStatus.Status own ? observable(own)
                : mapper.valueToTree(value)));
        leaked.retainAll(PRIVATE_FIELDS);
        assertEquals(Set.of(), leaked);
    }

    private long breakFor(long session, GameMember member) throws Exception {
        long planned = jokers.planBreak(session, member.id(), null, null, true, "Operator").plannedBreak().breakId();
        // The server starts a planned break at its start.
        breakTick(session);
        return planned;
    }

    // Players and supporters --------------------------------------------------------------------------------

    @Test
    void playersSeeTheRosterAnonymousProgressAndOnlyTheirOwnPlans() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 3);
        grant(session, game.anna(), GameJokerRepository.FAKE_PING, 2);
        grant(session, game.ben(), GameJokerRepository.FAKE_PING, 1);
        fake(session, game.anna(), 2, 1.5, null);
        long plannedBreak = jokers.planBreak(session, game.ben().id(), T0.plus(Duration.ofHours(2)).toString(), 900,
                true, "Operator").plannedBreak().breakId();
        apply(session, new GameOperation.Catch(game.dora().id(), "Operator"));
        GameMember planned = plan(session, "player");

        GameStatus.Status anna = statusOf(game.anna());
        assertEquals(session, anna.gameSessionId());
        assertEquals(game.anna().id(), anna.memberId());
        assertEquals("player", anna.role());
        assertTrue(anna.running());
        assertEquals(T0.toString(), anna.serverTime());
        GameStatus.PlayerView view = (GameStatus.PlayerView) anna.status();
        assertFalse(view.speedhunt().active());
        assertEquals(GameStatus.Break.NONE, view.pause());
        assertNull(view.runningFake());
        // Every active player and supporter with a tracker, players first; a planned member is not in the game yet.
        assertEquals(List.of(game.anna().id(), game.ben().id(), game.carl().id(), game.dora().id()),
                view.participantOverview().stream().map(GameStatus.RosterEntry::memberId).toList());
        assertFalse(view.participantOverview().stream().anyMatch(item -> item.memberId() == planned.id()));
        assertEquals(List.of(false, false, false, true),
                view.participantOverview().stream().map(GameStatus.RosterEntry::caught).toList());
        assertEquals(game.carl().displayName(), view.participantOverview().get(2).name());
        assertEquals(1, view.fakes().size());
        GameStatus.OwnFake own = view.fakes().getFirst();
        assertEquals(GameJokerService.USE_SPEEDHUNT, own.use());
        assertEquals(2, own.pingNumber());
        assertEquals(1.5, own.latitude());
        assertEquals(List.of(), view.plannedBreaks());
        assertNoPrivateFields(anna);

        GameStatus.PlayerView ben = (GameStatus.PlayerView) statusOf(game.ben()).status();
        assertEquals(List.of(), ben.fakes());
        Long reservation = state.breaks(session).stream().filter(item -> item.id() == plannedBreak).findFirst()
                .orElseThrow().reservationId();
        assertEquals(List.of(new GameStatus.PlannedBreak(plannedBreak, reservation,
                T0.plus(Duration.ofHours(2)).toString(), 900, GameState.PLANNED, GameState.BY_OPERATOR)),
                ben.plannedBreaks());
        // Hunters never see a planned break.
        assertFalse(((GameStatus.HunterView) statusOf(game.hunter()).status()).participants().get(1).pause()
                .active());
        assertNoPrivateFields(statusOf(game.ben()));
        assertNoPrivateFields(statusOf(game.carl()));

        // An active break is the owner's; nobody else's projection shows it.
        long breakId = breakFor(session, game.carl());
        GameStatus.PlayerView carl = (GameStatus.PlayerView) statusOf(game.carl()).status();
        assertTrue(carl.pause().active());
        assertEquals(T0.toString(), carl.pause().startedAt());
        assertEquals(T0.plus(Duration.ofMinutes(10)).toString(), carl.pause().endsAt());
        assertEquals(GameStatus.Break.NONE, ((GameStatus.PlayerView) statusOf(game.anna()).status()).pause());
        assertTrue(breakId > 0);
    }

    @Test
    void everyMemberWithATrackerReadsWhichDeviceItIs() throws Exception {
        Game game = game();
        for (GameMember member : List.of(game.anna(), game.carl(), game.hunter())) {
            assertEquals(member.trackerId(), statusOf(member).trackerId());
            assertEquals(member.trackerId(), mapper.valueToTree(statusOf(member)).path("trackerId").asLong());
        }
        assertFalse(mapper.valueToTree(statusOf(game.spectator())).has("trackerId"));
        GameMember untracked = members.bindAccount(game.session(), plan(game.session(), "player").id(), user());
        assertFalse(mapper.valueToTree(statusOf(untracked)).has("trackerId"));
        String before = statusOf(untracked).hash();
        members.bindTracker(game.session(), untracked.id(), device());
        assertNotEquals(before, statusOf(untracked).hash());
    }

    @Test
    void aTargetAndANonTargetGetIdenticalStatusAlsoWhenTheirFakesBind() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 3);
        grant(session, game.anna(), GameJokerRepository.FAKE_PING, 2);
        grant(session, game.ben(), GameJokerRepository.FAKE_PING, 2);
        fake(session, game.anna(), 2, 1.5, null);
        fake(session, game.ben(), 2, 2.5, null);
        publisher.clear();

        // The run on Anna starts: both armed speedhunt fakes bind and are used, whoever the target is; the owners
        // (and the hunters, for their pool) are told in one invalidation.
        apply(session, ping(game.anna(), 1));
        assertEquals(Set.of(game.anna().id(), game.ben().id(), game.hunter().id()),
                publisher.topic(GamePublisher.JOKERS).getLast().members());
        assertNull(publisher.topic(GamePublisher.STATUS).getLast().members());
        GameStatus.Status anna = statusOf(game.anna());
        GameStatus.Status ben = statusOf(game.ben());
        assertEquals(observable(anna), observable(ben));
        assertEquals(anonymousHash(anna), anonymousHash(ben));
        GameStatus.PlayerView view = (GameStatus.PlayerView) anna.status();
        assertEquals(new GameStatus.SpeedhuntProgress(true, 1, 3, List.of(new GameStatus.PingTime(1,
                T0.toString()))), view.speedhunt());
        assertEquals(List.of(), view.fakes());
        GameStatus.RunningFake running = view.runningFake();
        assertEquals(2, running.firstPing());
        assertEquals(3, running.lastPing());
        assertTrue(running.runToken().matches("[0-9a-f]{32}"));

        // Both plan a fake on the running speedhunt's last ping; only the target's own fake applies at ping 2...
        fake(session, game.anna(), 3, 3.5, running.runToken());
        fake(session, game.ben(), 3, 4.5, running.runToken());
        GameStatus.OwnFake planned = ((GameStatus.PlayerView) statusOf(game.anna()).status()).fakes().getFirst();
        assertEquals(GameJokerService.USE_RUNNING_SPEEDHUNT, planned.use());
        assertEquals(running.runToken(), planned.runToken());
        // ...Anna's speedhunt fake applies at ping 2, and both running fakes are used at ping 3.
        clock.advance(Duration.ofMinutes(1));
        apply(session, ping(game.anna(), 2));
        publisher.clear();
        apply(session, ping(game.anna(), 3));
        assertEquals(Set.of(game.anna().id(), game.ben().id()),
                publisher.topic(GamePublisher.JOKERS).getLast().members());
        anna = statusOf(game.anna());
        ben = statusOf(game.ben());
        assertEquals(observable(anna), observable(ben));
        assertEquals(anonymousHash(anna), anonymousHash(ben));
        assertNoPrivateFields(anna);
        assertNull(((GameStatus.PlayerView) anna.status()).runningFake());

        // The history is anonymous and the same for every member; the operators see the joker fake.
        GameStatus.History history = status.speedhuntHistory(game.anna().userId());
        assertEquals(history, status.speedhuntHistory(game.ben().userId()));
        assertEquals(history, status.speedhuntHistory(game.hunter().userId()));
        assertEquals(List.of(1, 2, 3), history.runs().getFirst().pings().stream()
                .map(GameStatus.HistoryPing::number).toList());
        assertNoPrivateFields(history);
        var pings = snapshots.snapshot(session).state().runs().getFirst().pings();
        assertEquals(List.of(GameState.REAL, GameState.JOKER_FAKE, GameState.JOKER_FAKE),
                pings.stream().map(GameState.Ping::source).toList());
        assertEquals(List.of(), reconcile(session));
    }

    @Test
    void theHashFollowsOnlyWhatTheMemberObserves() throws Exception {
        Game game = game();
        long session = game.session();
        String anna = statusOf(game.anna()).hash();
        String ben = statusOf(game.ben()).hash();
        String hunter = statusOf(game.hunter()).hash();
        assertEquals(anna, statusOf(game.anna()).hash());
        assertTrue(anna.matches("[0-9a-f]{32}"));
        clock.advance(Duration.ofMinutes(5));
        assertEquals(anna, statusOf(game.anna()).hash());

        // A private change reaches only its owner's projection.
        grant(session, game.anna(), GameJokerRepository.FAKE_PING, 1);
        assertEquals(anna, statusOf(game.anna()).hash());
        fake(session, game.anna(), 1, 1.0, null);
        assertNotEquals(anna, statusOf(game.anna()).hash());
        assertEquals(ben, statusOf(game.ben()).hash());
        assertEquals(hunter, statusOf(game.hunter()).hash());

        // A catch changes the roster everybody sees.
        apply(session, new GameOperation.Catch(game.carl().id(), "Operator"));
        assertNotEquals(ben, statusOf(game.ben()).hash());
        assertNotEquals(hunter, statusOf(game.hunter()).hash());
    }

    @Test
    void theStatusSaysWhetherTheTimetableRuns() throws Exception {
        // Review WC-1: members tell "due and about to be sent" from "not running" by the toggle and the game state.
        Game game = game();
        long session = game.session();
        var timetables = new GameTimetableService(transactions, mapper, publisher);
        GameStatus.Status off = statusOf(game.anna());
        assertTrue(off.running());
        assertFalse(off.timetableRunning());
        assertEquals(off.timetableRunning(), mapper.valueToTree(off).get("timetableRunning").asBoolean());

        publisher.clear();
        timetables.setExecution(session, true, game.hunter().userId());
        assertFalse(publisher.topic(GamePublisher.STATUS).isEmpty());
        GameStatus.Status on = statusOf(game.anna());
        assertTrue(on.timetableRunning());
        assertNotEquals(off.hash(), on.hash());
        assertTrue(statusOf(game.hunter()).timetableRunning());
        assertTrue(statusOf(game.spectator()).timetableRunning());

        // A stopped game runs no timetable, whatever the toggle says.
        stopGame(session);
        GameStatus.Status stopped = statusOf(game.anna());
        assertFalse(stopped.running());
        assertFalse(stopped.timetableRunning());

        startGame(session);
        publisher.clear();
        timetables.setExecution(session, false, game.hunter().userId());
        assertFalse(publisher.topic(GamePublisher.STATUS).isEmpty());
        assertFalse(statusOf(game.anna()).timetableRunning());
    }

    // Group names ---------------------------------------------------------------------------------------------

    private void sessionGroup(long session, String purpose, String name) throws Exception {
        long group = insert("INSERT INTO tc_groups (name) VALUES (?)", name);
        execute("INSERT INTO tc_game_session_groups (gamesessionid, groupid, purpose, state)"
                + " VALUES (?, ?, ?, 'active')", session, group, purpose);
    }

    @Test
    void membersAreLabelledByTheirGroupNames() throws Exception {
        Game game = game();
        long session = game.session();
        sessionGroup(session, GameMember.PLAYER, " Anarchist:in ");
        sessionGroup(session, GameMember.HUNTER, "Tschugger");
        // A blank group name counts as none: supporters fall back to the role.
        sessionGroup(session, GameMember.SUPPORTER, "  ");

        Map<String, String> groups = Map.of(GameMember.PLAYER, "Anarchist:in", GameMember.HUNTER, "Tschugger");
        for (GameMember member : List.of(game.anna(), game.hunter(), game.spectator())) {
            assertEquals(groups, statusOf(member).groups(), member.role());
        }
        GameStatus.HunterView hunter = (GameStatus.HunterView) statusOf(game.hunter()).status();
        assertEquals(List.of("Anarchist:in 1", "Anarchist:in 2", "Supporter 1", "Supporter 2"),
                hunter.participants().stream().map(GameStatus.Participant::name).toList());

        // Refusals name the member by group and number.
        apply(session, new GameOperation.Catch(game.anna().id(), "Operator"));
        WebApplicationException error = assertThrows(WebApplicationException.class,
                () -> apply(session, new GameOperation.Catch(game.anna().id(), "Operator")));
        assertTrue(error.getMessage().contains("Anarchist:in 1 is already caught"), error.getMessage());

        // A renamed group changes what members observe, so it changes their hash.
        String before = statusOf(game.anna()).hash();
        execute("UPDATE tc_groups SET name = ? WHERE name = ?", "Anarchist:innen", " Anarchist:in ");
        assertEquals("Anarchist:innen", statusOf(game.anna()).groups().get(GameMember.PLAYER));
        assertNotEquals(before, statusOf(game.anna()).hash());
    }

    // Hunters and spectators --------------------------------------------------------------------------------

    @Test
    void huntersSeeEveryParticipantUnderRosterLabelsWithRevisionsAndLiveShares() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 3);
        breakFor(session, game.carl());
        apply(session, ping(game.anna(), 1));
        Instant liveUntil = T0.plus(Duration.ofMinutes(2));
        apply(session, new GameOperation.LiveUploadStarted(GameState.SPEEDHUNT_PING, game.ben().id(), null, true,
                false, false, 10, liveUntil.toString(), null, null, null, true, null, null));
        apply(session, new GameOperation.LiveUploadStarted(GameState.MANUAL, game.dora().id(), null, true, false,
                false, 10, T0.plus(Duration.ofMinutes(30)).toString(), "  Left the zone  ", null, null, null, null,
                null));
        // Carl's geofence live tracking reaches hunters, but Carl is on a break: no live share.
        apply(session, new GameOperation.LiveUploadStarted(GameState.GEOFENCE_AUTO, game.carl().id(), null, true,
                false, false, 10, null, null, null, null, null, null, null));

        GameStatus.Status hunterStatus = statusOf(game.hunter());
        GameStatus.HunterView hunter = (GameStatus.HunterView) hunterStatus.status();
        assertEquals("hunter", hunterStatus.role());
        assertEquals(List.of("Player 1", "Player 2", "Supporter 1", "Supporter 2"), // no groups: the role
                hunter.participants().stream().map(GameStatus.Participant::name).toList());
        GameStatus.Participant anna = hunter.participants().get(0);
        assertEquals(game.anna().id(), anna.memberId());
        assertNull(anna.trackerId());
        assertTrue(anna.speedhunt().running());
        assertFalse(anna.speedhunt().startsRun());
        assertEquals(1, anna.speedhunt().pings());
        assertEquals(memberRevision(game.anna().id()), anna.speedhunt().revision());
        GameStatus.Participant ben = hunter.participants().get(1);
        assertTrue(ben.speedhunt().live());
        assertEquals(liveUntil.toString(), ben.speedhunt().liveUntil());
        assertTrue(ben.speedhunt().startsRun());
        assertTrue(hunter.participants().get(2).pause().active());
        assertEquals(game.anna().id(), hunter.lastSpeedhuntMemberId());
        assertEquals(new GameStatus.Limits(3, 2.0, false, "warn", new GameStatus.RequestApprovals(true, false)),
                hunter.limits());
        assertEquals(List.of(new GameStatus.LiveShare(game.ben().id(), "Player 2", liveUntil.toString(),
                "speedhunt", null, null, null), new GameStatus.LiveShare(game.dora().id(), "Supporter 2",
                T0.plus(Duration.ofMinutes(30)).toString(), "manual", "Left the zone", null, null)),
                hunter.liveShares());
        // The current speedhunt is the latest one while it runs.
        assertEquals(new GameStatus.SpeedhuntProgress(true, 1, 3, List.of(new GameStatus.PingTime(1,
                T0.toString()))), hunter.speedhunt());

        GameStatus.SpectatorView spectator = (GameStatus.SpectatorView) statusOf(game.spectator()).status();
        assertEquals(List.of(game.anna().displayName(), game.ben().displayName(), game.carl().displayName(),
                game.dora().displayName()), spectator.participants().stream().map(GameStatus.Participant::name)
                .toList());
        assertEquals(game.anna().trackerId(), spectator.participants().getFirst().trackerId());
        assertEquals(hunter.limits(), spectator.limits());
        // Spectators see every live share with display names and the audiences it reaches now: Carl's break
        // withholds the hunters, the only audience of his geofence live tracking.
        assertEquals(List.of(new GameStatus.LiveShare(game.ben().id(), game.ben().displayName(),
                liveUntil.toString(), "speedhunt", null, List.of("hunters"), null),
                new GameStatus.LiveShare(game.dora().id(), game.dora().displayName(),
                        T0.plus(Duration.ofMinutes(30)).toString(), "manual", "Left the zone", List.of("hunters"),
                        null)),
                spectator.liveShares());

        // While the game is stopped, progress and live shares are inactive; the roster stays. Losing the lease
        // changes nothing members see.
        execute("UPDATE tc_game_controller SET state = 'expired' WHERE id = 1");
        assertTrue(statusOf(game.ben()).running());
        stopGame(session);
        hunterStatus = statusOf(game.hunter());
        hunter = (GameStatus.HunterView) hunterStatus.status();
        assertFalse(hunterStatus.running());
        assertEquals(GameStatus.SpeedhuntProgress.INACTIVE, hunter.speedhunt());
        assertEquals(List.of(), hunter.liveShares());
        assertTrue(hunter.participants().getFirst().speedhunt().running());
        GameStatus.PlayerView player = (GameStatus.PlayerView) statusOf(game.ben()).status();
        assertFalse(statusOf(game.ben()).running());
        assertEquals(GameStatus.SpeedhuntProgress.INACTIVE, player.speedhunt());
        assertNull(player.runningFake());
    }

    @Test
    void anonymousProgressAndHistoryFollowTheExecutingSession() throws Exception {
        Game game = game();
        long session = game.session();
        long other = session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 3);
        assertEquals(GameStatus.SpeedhuntProgress.INACTIVE, status.speedhunt(session));
        apply(session, ping(game.anna(), 1));
        clock.advance(Duration.ofSeconds(30));
        apply(session, ping(game.anna(), 2));
        GameStatus.SpeedhuntProgress progress = new GameStatus.SpeedhuntProgress(true, 2, 3, null);
        assertEquals(progress, status.speedhunt(session));
        assertEquals(progress, status.speedhunt(null));
        assertEquals(GameStatus.SpeedhuntProgress.INACTIVE, status.speedhunt(other));

        apply(session, new GameOperation.RunEnded(game.anna().id(), GameState.TERMINATED, "Operator ended it"));
        clock.advance(Duration.ofMinutes(1));
        apply(session, ping(game.ben(), 1));
        GameStatus.History history = status.speedhuntHistory(game.spectator().userId());
        assertEquals(session, history.gameSessionId());
        assertEquals(List.of("inProgress", "finished"), history.runs().stream().map(GameStatus.HistoryRun::status)
                .toList());
        GameStatus.HistoryRun first = history.runs().get(1);
        assertEquals(T0.toString(), first.startedAt());
        assertEquals(List.of(T0.toString(), T0.plusSeconds(30).toString()),
                first.pings().stream().map(GameStatus.HistoryPing::sentAt).toList());
        assertEquals(GameState.STATIC, first.pings().getFirst().mode());
        assertNoPrivateFields(history);

        stopGame(session);
        assertEquals(GameStatus.SpeedhuntProgress.INACTIVE, status.speedhunt(null));
        assertStatus(403, () -> status.status(user()));
        assertStatus(403, () -> status.speedhuntHistory(user()));
    }

    // The "Now" panel ---------------------------------------------------------------------------------------

    /** The top-level fields of the hunters' projection, which the "Now" panel leaves unchanged. */
    private static final Set<String> HUNTER_FIELDS = Set.of("speedhunt", "participants", "limits",
            "lastSpeedhuntMemberId", "liveShares");

    private static GameOperation.LiveUploadStarted live(String purpose, GameMember source, boolean hunters,
                                                        boolean players, boolean supporters, Instant deadline,
                                                        String reason) {
        return new GameOperation.LiveUploadStarted(purpose, source.id(), null, hunters, players, supporters, 10,
                deadline == null ? null : deadline.toString(), reason, null, null,
                GameState.SPEEDHUNT_PING.equals(purpose) ? Boolean.TRUE : null, null, null);
    }

    private GameStatus.PlayerView player(GameMember member) throws Exception {
        return (GameStatus.PlayerView) statusOf(member).status();
    }

    private GameStatus.SpectatorView spectator(Game game) throws Exception {
        return (GameStatus.SpectatorView) statusOf(game.spectator()).status();
    }

    private void assertHunterViewUnchanged(Game game) throws Exception {
        JsonNode hunter = mapper.valueToTree(statusOf(game.hunter()).status());
        Set<String> fields = new HashSet<>();
        hunter.fieldNames().forEachRemaining(fields::add);
        assertEquals(HUNTER_FIELDS, fields);
    }

    /** The members the latest {@code game-status} invalidations named; null when one named the whole session. */
    private Set<Long> statusTargets() {
        Set<Long> result = new HashSet<>();
        for (GamePublisher.Invalidation invalidation : publisher.topic(GamePublisher.STATUS)) {
            if (invalidation.members() == null) {
                return null;
            }
            result.addAll(invalidation.members());
        }
        return result;
    }

    private static GameProximityService.GrantInput grant(String episode, GameMember recipient, GameMember target,
                                                         Instant expires, String phase, Instant deadline,
                                                         Integer remaining) {
        return new GameProximityService.GrantInput(episode, recipient.id(), target.id(), expires.toString(), phase,
                deadline == null ? null : deadline.toString(), remaining);
    }

    private static List<GameProximityService.GrantInput> episode(String id, GameMember a, GameMember b,
                                                                 Instant expires, String phase, Instant deadline,
                                                                 Integer remaining) {
        return List.of(grant(id, a, b, expires, phase, deadline, remaining),
                grant(id, b, a, expires, phase, deadline, remaining));
    }

    @Test
    void playersSeeTheirOwnLivePingsAndThoseThatReachTheirRole() throws Exception {
        Game game = game();
        long session = game.session();
        Instant until = T0.plus(Duration.ofMinutes(30));
        publisher.clear();
        // Anna's manual live pings (one stream to the hunters, one to the players) reach hunters, so every member is
        // told; Carl's geofence live ping reaches only supporters, so only Carl, the supporters and the spectator are.
        apply(session, live(GameState.MANUAL, game.anna(), true, false, false, until, "  Left the zone  "),
                live(GameState.MANUAL, game.anna(), false, true, false, until, "  Left the zone  "));
        assertNull(statusTargets());
        publisher.clear();
        long carlLive = apply(session, live(GameState.GEOFENCE_AUTO, game.carl(), false, false, true, null, null))
                .results().getFirst().id();
        assertEquals(Set.of(game.carl().id(), game.dora().id(), game.spectator().id()), statusTargets());

        GameStatus.PlayerView anna = player(game.anna());
        assertEquals(List.of(new GameStatus.OwnLive("manual", List.of("hunters"), until.toString(), "Left the zone",
                null, null, null), new GameStatus.OwnLive("manual", List.of("players"), until.toString(),
                "Left the zone", null, null, null)), anna.live());
        assertEquals(List.of(), anna.receiving());
        GameStatus.PlayerView ben = player(game.ben());
        assertEquals(List.of(), ben.live());
        assertEquals(List.of(new GameStatus.Receiving(game.anna().id(), game.anna().displayName(), "manual",
                until.toString())), ben.receiving());
        assertEquals(List.of(new GameStatus.OwnLive("geofence", List.of("supporters"), null, null, null, null, null)),
                player(game.carl()).live());
        assertEquals(List.of(), player(game.carl()).receiving());
        assertEquals(List.of(new GameStatus.Receiving(game.carl().id(), game.carl().displayName(), "geofence",
                null)), player(game.dora()).receiving());
        assertNull(anna.hunterPositions());
        assertNull(anna.monitoring());
        assertFalse(anna.exposed());
        assertEquals(List.of(), anna.proximity());
        assertHunterViewUnchanged(game);

        // A break withholds the hunters: Anna's players stream still reaches the players, Dora's hunters stream
        // reaches nobody now.
        apply(session, live(GameState.MANUAL, game.dora(), true, false, false, until, null));
        onBreak(session, game.anna(), T0.plus(Duration.ofMinutes(10)));
        onBreak(session, game.dora(), T0.plus(Duration.ofMinutes(10)));
        assertEquals(List.of(List.of("players")), player(game.anna()).live().stream()
                .map(GameStatus.OwnLive::audiences).toList());
        assertEquals(List.of(), player(game.dora()).live());
        assertEquals(1, player(game.ben()).receiving().size());

        // The hash stays while nothing changes; ending Carl's ping tells the same members and changes Dora's.
        String dora = statusOf(game.dora()).hash();
        String hunter = statusOf(game.hunter()).hash();
        clock.advance(Duration.ofMinutes(1));
        assertEquals(dora, statusOf(game.dora()).hash());
        publisher.clear();
        apply(session, new GameOperation.LiveUploadEnded(carlLive, "stopped"));
        assertEquals(Set.of(game.carl().id(), game.dora().id(), game.spectator().id()), statusTargets());
        assertNotEquals(dora, statusOf(game.dora()).hash());
        assertEquals(hunter, statusOf(game.hunter()).hash());
        assertEquals(List.of(), player(game.dora()).receiving());

        // Past its deadline or while the game is stopped, a live ping is not listed.
        clock.set(until);
        assertEquals(List.of(), player(game.anna()).live());
        clock.set(T0.plus(Duration.ofMinutes(1)));
        stopGame(session);
        assertEquals(List.of(), player(game.anna()).live());
        assertEquals(List.of(), player(game.ben()).receiving());
        assertEquals(List.of(), spectator(game).liveShares());
    }

    @Test
    void aSpeedhuntTargetsOwnLivePingIsInNobodysLiveOrReceiving() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 3);
        Instant until = T0.plus(Duration.ofMinutes(2));
        apply(session, live(GameState.SPEEDHUNT_PING, game.carl(), true, false, false, until, null));
        // Ben's manual live ping reaches the supporters: the target and a non-target receive it alike.
        apply(session, live(GameState.MANUAL, game.ben(), false, false, true, null, null));

        GameStatus.Status carl = statusOf(game.carl());
        GameStatus.Status dora = statusOf(game.dora());
        assertEquals(observable(carl), observable(dora));
        assertEquals(anonymousHash(carl), anonymousHash(dora));
        GameStatus.PlayerView view = (GameStatus.PlayerView) carl.status();
        assertTrue(view.speedhunt().active());
        assertEquals(List.of(), view.live());
        assertEquals(List.of(game.ben().id()), view.receiving().stream().map(GameStatus.Receiving::memberId)
                .toList());
        assertEquals(List.of(), player(game.anna()).receiving());
        assertEquals(List.of(), player(game.ben()).receiving());
        assertNoPrivateFields(statusOf(game.anna()));
        // Hunters see the speedhunt on the roster; spectators see the live shares with their audiences, by member.
        assertEquals(List.of(new GameStatus.LiveShare(game.ben().id(), game.ben().displayName(), null, "manual",
                null, List.of("supporters"), null), new GameStatus.LiveShare(game.carl().id(),
                game.carl().displayName(), until.toString(), "speedhunt", null, List.of("hunters"), null)),
                spectator(game).liveShares());
    }

    @Test
    void aParticipantsStreamsAreListedByAudienceWhateverTheirStartOrder() throws Exception {
        Game game = game();
        long session = game.session();
        GameMember anna = game.anna();
        Instant until = T0.plus(Duration.ofMinutes(30));
        // Started supporters, hunters, players: listed hunters, players, supporters; Ben's stream comes after.
        apply(session, live(GameState.MANUAL, game.ben(), false, true, false, null, null));
        long supporters = apply(session, live(GameState.MANUAL, anna, false, false, true, null, null)).results()
                .getFirst().id();
        long hunters = apply(session, live(GameState.MANUAL, anna, true, false, false, until, "Left the zone"))
                .results().getFirst().id();
        apply(session, live(GameState.MANUAL, anna, false, true, false, until, null));

        var own = List.of(new GameStatus.OwnLive("manual", List.of("hunters"), until.toString(), "Left the zone",
                null, null, null),
                new GameStatus.OwnLive("manual", List.of("players"), until.toString(), null, null, null, null),
                new GameStatus.OwnLive("manual", List.of("supporters"), null, null, null, null, null));
        assertEquals(own, player(anna).live());
        assertEquals(List.of(new GameStatus.Receiving(anna.id(), anna.displayName(), "manual", until.toString())),
                player(game.ben()).receiving());
        assertEquals(List.of(new GameStatus.Receiving(anna.id(), anna.displayName(), "manual", null)),
                player(game.carl()).receiving());
        assertEquals(List.of(List.of("hunters"), List.of("players"), List.of("supporters"), List.of("players")),
                spectator(game).liveShares().stream().map(GameStatus.LiveShare::audiences).toList());
        assertEquals(List.of(anna.id(), anna.id(), anna.id(), game.ben().id()), spectator(game).liveShares().stream()
                .map(GameStatus.LiveShare::memberId).toList());
        // Hunters see only the hunters stream.
        GameStatus.HunterView hunter = (GameStatus.HunterView) statusOf(game.hunter()).status();
        assertEquals(List.of(new GameStatus.LiveShare(anna.id(), "Player 1", until.toString(), "manual",
                "Left the zone", null, null)), hunter.liveShares());

        // The supporters stream stopped and started again lists in its place: the same status and hash.
        String hash = statusOf(anna).hash();
        apply(session, new GameOperation.LiveUploadEnded(supporters, "stopped"));
        assertNotEquals(hash, statusOf(anna).hash());
        apply(session, live(GameState.MANUAL, anna, false, false, true, null, null));
        assertEquals(own, player(anna).live());
        assertEquals(hash, statusOf(anna).hash());

        // A changed timer shows to the participant, the receivers and the hunters.
        Instant later = until.plus(Duration.ofMinutes(15));
        String hunterHash = statusOf(game.hunter()).hash();
        apply(session, new GameOperation.LiveUploadChanged(hunters, later.toString(), null));
        assertEquals(new GameStatus.OwnLive("manual", List.of("hunters"), later.toString(), null, null, null, null),
                player(anna).live().getFirst());
        assertNotEquals(hash, statusOf(anna).hash());
        hunter = (GameStatus.HunterView) statusOf(game.hunter()).status();
        assertEquals(later.toString(), hunter.liveShares().getFirst().endsAt());
        assertNull(hunter.liveShares().getFirst().reason());
        assertNotEquals(hunterHash, statusOf(game.hunter()).hash());
    }

    @Test
    void theRecipientSeesItsLiveRelayAndItsLastOneOffRelay() throws Exception {
        Game game = game();
        long session = game.session();
        Instant until = T0.plus(Duration.ofMinutes(20));
        publisher.clear();
        long relay = apply(session, new GameOperation.LiveUploadStarted(GameState.HUNTER_RELAY, null,
                game.anna().id(), false, false, false, 10, until.toString(), null, null, null, null, null, null))
                .results().getFirst().id();
        assertEquals(Set.of(game.anna().id()), statusTargets());
        assertEquals(new GameStatus.HunterPositions(true, until.toString(), false, null),
                player(game.anna()).hunterPositions());
        execute("UPDATE tc_game_live_uploads SET lastsampleat = ? WHERE id = ?", T0, relay);
        assertEquals(new GameStatus.HunterPositions(true, until.toString(), true, null),
                player(game.anna()).hunterPositions());
        assertNull(player(game.ben()).hunterPositions());

        execute("INSERT INTO tc_game_relays (gamesessionid, recipientmemberid, deliveredat, hunters)"
                + " VALUES (?, ?, ?, 1)", session, game.ben().id(), T0.minusSeconds(60));
        execute("INSERT INTO tc_game_relays (gamesessionid, recipientmemberid, deliveredat, hunters)"
                + " VALUES (?, ?, ?, 1)", session, game.ben().id(), T0.minusSeconds(30));
        assertEquals(new GameStatus.HunterPositions(false, null, false, T0.minusSeconds(30).toString()),
                player(game.ben()).hunterPositions());
        assertHunterViewUnchanged(game);
        assertFalse(fieldNames(mapper.valueToTree(spectator(game))).contains("hunterPositions"));

        publisher.clear();
        apply(session, new GameOperation.LiveUploadEnded(relay, "stopped"));
        assertEquals(Set.of(game.anna().id()), statusTargets());
        assertNull(player(game.anna()).hunterPositions());
        stopGame(session);
        assertNull(player(game.ben()).hunterPositions());
    }

    @Test
    void proximityAndMonitoringAreTheirMembersOwnAndTheSpectatorsAndLeaseRenewalsChangeNoHash() throws Exception {
        Game game = game();
        long session = game.session();
        Instant lease = T0.plusSeconds(120);
        Instant circleAt = T0.plusSeconds(90);
        var close = episode("ab", game.anna(), game.ben(), lease, GameProximityService.CLOSE, circleAt, null);
        var circle = List.of(new GameProximityService.CircleInput("c1", 47, 8, 200, lease.toString(),
                List.of(game.carl().id(), game.dora().id())));
        var outside = List.of(new GameProximityService.MemberInput(game.dora().id(), T0.minusSeconds(60).toString(),
                T0.plusSeconds(240).toString(), null, null, lease.toString(), null, null, null),
                new GameProximityService.MemberInput(game.carl().id(), null, null, GameProximityService.STALE,
                        T0.minusSeconds(600).toString(), lease.toString(), null, null, null));
        Set<String> hashes = new HashSet<>();
        for (GameMember member : List.of(game.anna(), game.ben(), game.carl(), game.dora(), game.hunter())) {
            hashes.add(member.id() + ":" + statusOf(member).hash());
        }
        publisher.clear();
        proximity.replace(session, 0, close, circle, outside);
        // Only the participants whose projection changed and the spectator are told, never a hunter.
        assertEquals(Set.of(game.anna().id(), game.ben().id(), game.carl().id(), game.dora().id(),
                game.spectator().id()), statusTargets());

        GameStatus.PlayerView anna = player(game.anna());
        assertEquals(List.of(new GameStatus.ProximityEpisode(game.ben().id(), game.ben().displayName(),
                GameProximityService.CLOSE, circleAt.toString(), null)), anna.proximity());
        assertFalse(anna.exposed());
        assertNull(anna.monitoring());
        assertEquals(List.of(new GameStatus.ProximityEpisode(game.anna().id(), game.anna().displayName(),
                GameProximityService.CLOSE, circleAt.toString(), null)), player(game.ben()).proximity());
        GameStatus.PlayerView dora = player(game.dora());
        assertTrue(dora.exposed());
        assertEquals(List.of(), dora.proximity());
        assertEquals(new GameStatus.Monitoring(T0.minusSeconds(60).toString(), T0.plusSeconds(240).toString(), null,
                null), dora.monitoring());
        assertEquals(new GameStatus.Monitoring(null, null, GameProximityService.STALE,
                T0.minusSeconds(600).toString()), player(game.carl()).monitoring());
        assertNoPrivateFields(statusOf(game.anna()));
        assertNoPrivateFields(statusOf(game.dora()));
        // Hunters get none of it, and their status is unchanged.
        assertHunterViewUnchanged(game);
        assertTrue(hashes.contains(game.hunter().id() + ":" + statusOf(game.hunter()).hash()));
        // The spectators see every episode and monitoring row.
        GameStatus.SpectatorView spectator = spectator(game);
        assertEquals(List.of(new GameStatus.ProximityPair(List.of(game.anna().id(), game.ben().id()),
                GameProximityService.CLOSE, circleAt.toString(), null)), spectator.proximity());
        assertEquals(List.of(game.carl().id(), game.dora().id()), spectator.monitoring().stream()
                .map(GameStatus.MemberMonitoring::memberId).toList());

        // A lease renewal: new expiries, the same projections and hashes.
        Map<Long, String> before = new java.util.HashMap<>();
        for (GameMember member : List.of(game.anna(), game.ben(), game.carl(), game.dora(), game.spectator())) {
            before.put(member.id(), statusOf(member).hash());
        }
        clock.advance(Duration.ofSeconds(30));
        Instant renewed = lease.plusSeconds(30);
        var renewedCircle = List.of(new GameProximityService.CircleInput("c1", 47, 8, 200, renewed.toString(),
                List.of(game.carl().id(), game.dora().id())));
        var renewedRows = outside.stream().map(row -> new GameProximityService.MemberInput(row.memberId(),
                row.outsideSince(), row.liveAt(), row.location(), row.lastFixAt(), renewed.toString(), null, null,
                null))
                .toList();
        publisher.clear();
        proximity.replace(session, 1, episode("ab", game.anna(), game.ben(), renewed, GameProximityService.CLOSE,
                circleAt, null), renewedCircle, renewedRows);
        assertEquals(List.of(), publisher.topic(GamePublisher.STATUS));
        for (var entry : before.entrySet()) {
            GameMember member = members.get(session, entry.getKey());
            assertEquals(entry.getValue(), statusOf(member).hash(), member.label());
        }

        // A phase change changes the pair's and the spectators' hashes only.
        publisher.clear();
        proximity.replace(session, 2, episode("ab", game.anna(), game.ben(), renewed, GameProximityService.PAUSED,
                null, 60), renewedCircle, renewedRows);
        assertEquals(Set.of(game.anna().id(), game.ben().id(), game.spectator().id()), statusTargets());
        assertNotEquals(before.get(game.anna().id()), statusOf(game.anna()).hash());
        assertNotEquals(before.get(game.ben().id()), statusOf(game.ben()).hash());
        assertNotEquals(before.get(game.spectator().id()), statusOf(game.spectator()).hash());
        assertEquals(before.get(game.carl().id()), statusOf(game.carl()).hash());
        assertEquals(before.get(game.dora().id()), statusOf(game.dora()).hash());
        assertEquals(List.of(new GameStatus.ProximityEpisode(game.ben().id(), game.ben().displayName(),
                GameProximityService.PAUSED, null, 60)), player(game.anna()).proximity());

        // A lease the Tool stopped renewing drops out at the next read, before the purge.
        clock.set(renewed);
        assertEquals(List.of(), player(game.anna()).proximity());
        assertEquals(List.of(), spectator(game).proximity());
        proximity.reset(session);
    }

    // Operator snapshot -------------------------------------------------------------------------------------

    @Test
    void theSnapshotHoldsEverythingTheToolLoads() throws Exception {
        Game game = game();
        long session = game.session();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 3);
        grant(session, game.ben(), GameJokerRepository.FAKE_PING, 1);
        fake(session, game.ben(), 2, 2.5, null);
        resources.addMirror(session, device(), game.anna().id(), GameMember.HUNTER, null);
        resources.addGroup(session, group(), "player", null);
        apply(session, ping(game.anna(), 1), new GameOperation.Catch(game.dora().id(), "Operator"));
        GameRequest open = requests.submit(game.hunter(), new GameRequestService.Submission(GameRequest.STATIC_PING,
                game.carl().id(), memberRevision(game.carl().id()), null));
        new GameDocumentService(transactions, mapper, cipher()).putCheckpoint(session, "monitoring", 0, 1,
                json("{\"cursor\": 5}"));
        new GameNotificationService(transactions, publisher).initialize(session);

        GameSnapshotService.Snapshot snapshot = snapshots.snapshot(session);
        assertEquals(session, snapshot.gameSessionId());
        assertEquals(revision(session), snapshot.revision());
        assertEquals(snapshot.revision(), snapshot.session().revision());
        assertTrue(snapshot.game().running());
        assertEquals(GameExecutionService.RUNNING, snapshot.game().state());
        assertEquals(T0, snapshot.readAt());
        assertEquals(json(SETTINGS), snapshot.session().settings().settings().path("game_settings"));
        assertEquals(6, snapshot.members().size());
        assertEquals(1, snapshot.resources().mirrors().size());
        assertEquals(1, snapshot.resources().groups().size());
        assertEquals(List.of(game.dora().id()), snapshot.state().catches().stream()
                .map(GameState.Catch::memberId).toList());
        assertEquals(game.anna().id(), snapshot.state().runs().getFirst().run().targetMemberId());
        assertEquals(memberRevision(game.anna().id()), snapshot.state().memberRevisions().get(game.anna().id()));
        assertEquals(1, snapshot.state().statistics().size());
        assertEquals(List.of(open.id()), snapshot.requests().stream().map(GameRequest::id).toList());
        // Ben's speedhunt fake bound to Anna's run: operator data names the run.
        assertEquals(List.of(), snapshot.fakePlans());
        assertEquals(snapshot.state().runs().getFirst().run().id(),
                snapshot.jokers().boundFakes().getFirst().fake().boundRunId());
        assertEquals(1, snapshot.jokers().reservations().size());
        assertEquals(0, snapshot.timetable().revision());
        assertEquals(List.of(), snapshot.playingFields());
        assertEquals(List.of("monitoring"), snapshot.checkpoints().stream()
                .map(GameDocumentService.Checkpoint::component).toList());
        assertEquals(1, snapshot.notifications().revision());
        assertEquals(0, snapshot.proximity().revision());

        assertStatus(404, () -> snapshots.snapshot(session + 1000));
    }

    @Test
    void aSnapshotSeesNothingThatCommitsWhileItReads() throws Exception {
        Game game = game();
        long session = game.session();
        long before = revision(session);
        var result = transactions.snapshot(transaction -> {
            long revision = GameSessionService.read(transaction, mapper, session).revision();
            int memberCount = GameMemberRepository.list(transaction, session).size();
            // A writer commits meanwhile: a new member (a table read already) and a catch (one read later).
            CompletableFuture.runAsync(() -> {
                try {
                    plan(session, "player");
                    state.apply(session, List.of(new GameOperation.Catch(game.anna().id(), "Operator")));
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            }).get(30, TimeUnit.SECONDS);
            return new long[] {revision, memberCount, GameSessionService.read(transaction, mapper, session).revision(),
                    GameMemberRepository.list(transaction, session).size(),
                    GameStateRepository.catches(transaction, session, false).size()};
        });
        assertEquals(before, result[0]);
        assertEquals(result[0], result[2]);
        assertEquals(result[1], result[3]);
        assertEquals(0, result[4]);
        assertEquals(before + 2, revision(session));
        assertEquals(1, snapshots.snapshot(session).state().catches().size());
    }

}
