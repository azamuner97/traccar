package org.traccar.game;

import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 3c of game data model 2: requests, jokers, the speedhunt pool, reservations, the ledger, fake ping plans,
 * planned breaks, the binding hook and mirror-only hunter access. Runs on H2
 * ({@link GameJokerH2Test}) and MySQL ({@link GameJokerMySqlTest}).
 */
public abstract class GameJokerTest extends GameTestBase {

    private static final long EPOCH = 11;
    private static final String SETTINGS = "{\"break_duration_minutes\": 10,"
            + " \"fixed_speedhunt_live_duration_minutes\": 2}";

    private GameRequestService requests;
    private GameJokerService jokers;
    private GameStateFixture state;
    private GameTimetableService timetables;

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher));
    }

    @Override
    protected void createServices() {
        requests = new GameRequestService(transactions, mapper, publisher);
        jokers = new GameJokerService(transactions, publisher);
        state = new GameStateFixture(transactions, mapper, publisher);
        timetables = new GameTimetableService(transactions, mapper, publisher);
    }

    @AfterEach
    void resetClock() {
        clock.set(T0);
    }

    // Helpers -----------------------------------------------------------------------------------------------

    private long running(String settings) throws Exception {
        long session = session(settings);
        lease(session, EPOCH);
        return session;
    }

    private void grant(long session, GameMember member, String type, int quantity) throws Exception {
        jokers.change(session, new GameJokerService.Change(member == null ? null : member.id(), type, quantity,
                null, null), "Operator");
    }

    private GameJokerService.Inventory inventory(GameMember member, String type) throws Exception {
        return jokers.own(member).inventories().stream().filter(item -> item.type().equals(type)).findFirst()
                .orElseThrow();
    }

    private GameJokerService.Inventory pool(long session) throws Exception {
        return jokers.pool(session).inventories().getFirst();
    }

    private GameRequest submit(GameMember member, String type, String parameters) throws Exception {
        return requests.submit(member, new GameRequestService.Submission(type, null, null,
                parameters == null ? null : json(parameters)));
    }

    private GameRequest hunt(GameMember hunter, String type, GameMember target) throws Exception {
        return hunt(hunter, type, target, null);
    }

    private GameRequest hunt(GameMember hunter, String type, GameMember target, String parameters)
            throws Exception {
        Long revision = members.get(target.gameSessionId(), target.id()).stateRevision();
        return requests.submit(hunter, new GameRequestService.Submission(type, target.id(), revision,
                parameters == null ? null : json(parameters)));
    }

    /** Records request outcomes and operations in one transaction, as an effects delivery does. */
    private void deliver(long session, List<GameRequestService.Completion> completions,
                         GameOperation... operations) throws Exception {
        transactions.write(transaction -> {
            transaction.lockSession(session);
            List<GameOperation> list = List.of(operations);
            transaction.lockMemberStates(GameOperations.members(transaction, session, list));
            GameOperations applied = new GameOperations(transaction, session, "Tool", mapper, publisher);
            GameRequestService.complete(transaction, session, completions, applied);
            for (int i = 0; i < list.size(); i++) {
                applied.apply(i, list.get(i));
            }
            transaction.bumpSession();
            GameOperations.publish(transaction, publisher, session, applied);
            return applied;
        });
    }

    private void succeed(long session, long id, GameOperation... operations) throws Exception {
        requests.claim(session, id, EPOCH);
        deliver(session, List.of(new GameRequestService.Completion(id, GameRequest.SUCCEEDED, "Done", "detail")),
                operations);
    }

    private GameStateFixture.Applied apply(long session, GameOperation... operations) throws Exception {
        return state.apply(session, List.of(operations));
    }

    private static GameOperation.PingDelivered ping(GameMember target, int number, String source) {
        return new GameOperation.PingDelivered(target.id(), number, GameState.STATIC, source, null, null, "Operator",
                true);
    }

    private void assertReconciled(long session) throws Exception {
        assertEquals(List.of(), reconcile(session));
    }

    private String message(org.junit.jupiter.api.function.Executable executable) {
        return assertThrows(WebApplicationException.class, executable).getMessage();
    }

    // Inventories and reservations --------------------------------------------------------------------------

    @Test
    void jokersAreGrantedReservedConsumedAndReleased() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "supporter");
        GameMember hunter = bound(session, "hunter");
        publisher.clear();

        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 2);
        assertEquals(Set.of(anna.id()), publisher.topic(GamePublisher.JOKERS).getLast().members());
        assertStatus(409, () -> grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, -3));
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, -1);
        assertEquals(1, inventory(anna, GameJokerRepository.HUNTER_POSITIONS).granted());
        assertStatus(400, () -> grant(session, anna, GameJokerRepository.SPEEDHUNT, 1));
        assertStatus(400, () -> grant(session, null, GameJokerRepository.BREAK, 1));
        assertStatus(400, () -> grant(session, hunter, GameJokerRepository.HUNTER_POSITIONS, 1));
        assertStatus(400, () -> grant(session, anna, "teleport", 1));
        assertStatus(400, () -> grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 0));
        assertStatus(400, () -> grant(session(), anna, GameJokerRepository.HUNTER_POSITIONS, 1));

        var request = submit(anna, GameRequest.HUNTER_POSITIONS, null);
        assertEquals(GameRequest.PENDING, request.status());
        assertTrue(request.approvalRequired());
        var held = inventory(anna, GameJokerRepository.HUNTER_POSITIONS);
        assertEquals(List.of(1, 0, 1, 0), List.of(held.granted(), held.used(), held.reserved(), held.available()));
        assertStatus(409, () -> submit(anna, GameRequest.HUNTER_POSITIONS, null));
        assertEquals("No joker of this type is available", message(() -> submit(ben, GameRequest.HUNTER_POSITIONS,
                null)));
        // A revocation never takes a reserved joker.
        assertStatus(409, () -> grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, -1));

        succeed(session, request.id());
        var used = inventory(anna, GameJokerRepository.HUNTER_POSITIONS);
        assertEquals(List.of(1, 1, 0, 0), List.of(used.granted(), used.used(), used.reserved(), used.available()));

        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);
        long rejected = submit(anna, GameRequest.HUNTER_POSITIONS, null).id();
        requests.decide(session, rejected, "reject", GameText.of("No", null), null);
        long cancelled = submit(anna, GameRequest.HUNTER_POSITIONS, null).id();
        assertStatus(403, () -> requests.cancel(ben, cancelled));
        assertEquals(GameRequest.CANCELLED, requests.cancel(anna, cancelled).status());
        assertStatus(409, () -> requests.cancel(anna, cancelled));
        assertEquals(1, inventory(anna, GameJokerRepository.HUNTER_POSITIONS).available());

        assertEquals(List.of("release", "reserve", "release", "reserve", "grant", "use", "reserve", "revoke",
                "grant"), jokers.ledger(session, 0).stream().map(GameJokerService.LedgerEntry::kind).toList());
        assertReconciled(session);
        // Joker invalidations reach only the owner; nobody else learns when a joker changed.
        assertTrue(publisher.topic(GamePublisher.JOKERS).stream().allMatch(item -> item.members().equals(
                Set.of(anna.id()))));
    }

    private static List<String> texts(GameRequest request) {
        return java.util.Arrays.asList(request.status(), request.message(), request.messageDe());
    }

    /** What a member reads when the server refuses a call. */
    private static GameErrors.Refusal refused(org.junit.jupiter.api.function.Executable executable) {
        return assertInstanceOf(GameErrors.Refusal.class,
                assertThrows(WebApplicationException.class, executable).getResponse().getEntity());
    }

    @Test
    void requestersReadAnswersInBothLanguages() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        GameMember spectator = bound(session, "spectator");
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);
        grant(session, null, GameJokerRepository.SPEEDHUNT, 1);

        long waiting = submit(anna, GameRequest.HUNTER_POSITIONS, null).id();
        assertEquals(java.util.Arrays.asList("pending", null, null), texts(requests.list(anna, 0).getFirst()));
        requests.decide(session, waiting, "await", GameText.of("Waiting", "Wartet"), "Only for the operator");
        assertEquals(List.of("pending", "Waiting", "Wartet"), texts(requests.list(anna, 0).getFirst()));
        requests.decide(session, waiting, "approve", null, null);
        assertEquals(java.util.Arrays.asList("approved", null, null), texts(requests.list(anna, 0).getFirst()));
        requests.decide(session, waiting, "reject", GameText.of("No", "Nein"), null);
        assertEquals(List.of("rejected", "No", "Nein"), texts(requests.list(anna, 0).getFirst()));

        // A text without a German version stays English for everyone.
        long failed = submit(anna, GameRequest.HUNTER_POSITIONS, null).id();
        deliver(session, List.of(new GameRequestService.Completion(failed, GameRequest.FAILED, "Broken", null)));
        assertEquals(java.util.Arrays.asList("failed", "Broken", null), texts(requests.list(anna, 0).getFirst()));
        long sent = submit(anna, GameRequest.HUNTER_POSITIONS, null).id();
        requests.claim(session, sent, EPOCH);
        deliver(session, List.of(new GameRequestService.Completion(sent, GameRequest.SUCCEEDED, "Sent", "Gesendet",
                "detail")));
        assertEquals(List.of("succeeded", "Sent", "Gesendet"), texts(requests.list(anna, 0).getFirst()));

        // What the server itself ends reads in both languages too; hunters get no text in either.
        long hunt = hunt(hunter, GameRequest.STATIC_PING, anna).id();
        requests.decide(session, hunt, "await", GameText.of("Waiting", "Wartet"), null);
        assertEquals(java.util.Arrays.asList("pending", null, null), texts(requests.list(hunter, 0).getFirst()));
        assertEquals(List.of("pending", "Waiting", "Wartet"), texts(requests.list(spectator, 0).getFirst()));
        requests.cancel(hunter, hunt);
        assertEquals(List.of("cancelled", "Cancelled by the requester", "Selbst abgebrochen"),
                texts(requests.list(spectator, 0).getFirst()));
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);
        submit(anna, GameRequest.HUNTER_POSITIONS, null);
        apply(session, new GameOperation.Catch(anna.id(), null));
        assertEquals(List.of("cancelled", "You are out of the game", "Du bist nicht mehr im Spiel"),
                texts(requests.list(anna, 0).getFirst()));
    }

    @Test
    void membersReadRefusalsInBothLanguages() throws Exception {
        long session = running("{\"pings_per_speedhunt\": 3}");
        GameMember anna = bound(session, "player");
        GameMember hunter = bound(session, "hunter");

        assertEquals(new GameErrors.Refusal("No joker of this type is available", "Du hast keinen solchen Joker mehr"),
                refused(() -> submit(anna, GameRequest.HUNTER_POSITIONS, null)));
        assertEquals(new GameErrors.Refusal("No break joker is available", "Du hast keinen Pausen-Joker mehr"),
                refused(() -> submit(anna, GameRequest.BREAK, null)));
        assertEquals("Es ist kein Speedhunt-Joker mehr übrig; frag die Spielleitung nach weiteren",
                refused(() -> hunt(hunter, GameRequest.STATIC_PING, anna)).messageDe());
        assertEquals("Du kannst keine Joker einsetzen",
                refused(() -> submit(hunter, GameRequest.BREAK, null)).messageDe());
        assertEquals("Diese Anfrage gibt es nicht mehr", refused(() -> requests.cancel(anna, 999999)).messageDe());
        assertEquals("Diese Planung gibt es nicht mehr", refused(() -> jokers.cancel(anna, 999999)).messageDe());
        grant(session, anna, GameJokerRepository.FAKE_PING, 1);
        assertEquals("Eine Speedhunt hat 3 Pings; wähl einen davon", refused(() -> submit(anna, GameRequest.FAKE_PING,
                "{\"pingNumber\": 4, \"latitude\": 47, \"longitude\": 8}")).messageDe());
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);
        submit(anna, GameRequest.HUNTER_POSITIONS, null);
        assertEquals("Du hast für diesen Joker schon eine offene Anfrage",
                refused(() -> submit(anna, GameRequest.HUNTER_POSITIONS, null)).messageDe());
    }

    @Test
    void requestsAreAuthorizedFromMembershipAndRefusedWhileNoToolRunsTheGame() throws Exception {
        long session = session(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        GameMember spectator = bound(session, "spectator");
        GameMember foreign = bound(session(), "player");
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);

        assertEquals(GameRequestService.NOT_RUNNING.english(),
                message(() -> submit(anna, GameRequest.HUNTER_POSITIONS, null)));
        lease(session(), EPOCH);
        assertStatus(409, () -> hunt(hunter, GameRequest.STATIC_PING, anna));
        lease(session, EPOCH);

        assertStatus(400, () -> submit(anna, "jokerTeleport", null));
        assertStatus(403, () -> hunt(anna, GameRequest.STATIC_PING, anna));
        assertStatus(403, () -> submit(hunter, GameRequest.HUNTER_POSITIONS, null));
        assertStatus(403, () -> submit(spectator, GameRequest.HUNTER_POSITIONS, null));
        assertStatus(403, () -> hunt(spectator, GameRequest.STATIC_PING, anna));
        assertStatus(400, () -> requests.submit(hunter, new GameRequestService.Submission(GameRequest.STATIC_PING,
                anna.id(), null, null)));
        assertStatus(400, () -> hunt(hunter, GameRequest.STATIC_PING, hunter));
        assertStatus(400, () -> requests.submit(hunter, new GameRequestService.Submission(GameRequest.STATIC_PING,
                foreign.id(), 1L, null)));
        long revision = members.get(session, anna.id()).stateRevision();
        assertEquals(GameRequestService.STALE.english(),
                message(() -> requests.submit(hunter,
                new GameRequestService.Submission(GameRequest.TERMINATE, anna.id(), revision - 1, null))));

        // A member without a tracker uses no jokers.
        GameMember unbound = setup.account(session, plan(session, "player").id(), user());
        assertStatus(403, () -> submit(unbound, GameRequest.HUNTER_POSITIONS, null));
        // A retired member's account takes part in nothing any more.
        GameMember retired = bound(session, "supporter");
        setup.retire(session, retired.id());
        assertStatus(403, () -> submit(retired, GameRequest.HUNTER_POSITIONS, null));

        apply(session, new GameOperation.Catch(anna.id(), null));
        assertEquals("You are out of the game", message(() -> submit(anna, GameRequest.HUNTER_POSITIONS, null)));
        assertEquals("This participant is out of the game", message(() -> hunt(hunter, GameRequest.TERMINATE, anna)));
    }

    @Test
    void requestsMoveThroughDecisionClaimExpiryAndChangeOfControl() throws Exception {
        long session = running("{\"request_approvals\": {\"speedhunt_terminate\": false},"
                + " \"fixed_speedhunt_live_duration_minutes\": 2}");
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "supporter");
        GameMember hunter = bound(session, "hunter");
        GameMember other = bound(session, "hunter");
        GameMember spectator = bound(session, "spectator");
        grant(session, null, GameJokerRepository.SPEEDHUNT, 5);
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);

        var terminate = hunt(hunter, GameRequest.TERMINATE, anna);
        assertFalse(terminate.approvalRequired());
        assertEquals("Player 1", terminate.targetLabel());
        assertNull(terminate.message());
        assertStatus(409, () -> hunt(other, GameRequest.STATIC_PING, anna));
        var ping = hunt(other, GameRequest.STATIC_PING, ben);
        assertTrue(ping.approvalRequired());
        assertEquals(1, pool(session).reserved());
        var joker = submit(anna, GameRequest.HUNTER_POSITIONS, null);

        // Hunters and spectators share speedhunt requests; players see only their own.
        assertEquals(List.of(ping.id(), terminate.id()), requests.list(hunter, 0).stream().map(GameRequest::id)
                .toList());
        assertEquals(List.of(ping.id(), terminate.id()), requests.list(spectator, 0).stream()
                .map(GameRequest::id).toList());
        // Spectators get the requester's role and number to show the name with its group ("Hugo (Tschugger 2)").
        assertEquals(List.of(2, 1), requests.list(spectator, 0).stream().map(GameRequest::requesterNumber).toList());
        assertEquals(other.number(), ping.requesterNumber());
        assertEquals(List.of(joker.id()), requests.list(anna, 0).stream().map(GameRequest::id).toList());
        assertTrue(requests.list(ben, 0).isEmpty());
        assertNull(requests.list(anna, 0).getFirst().detail());

        assertEquals(Boolean.TRUE, requests.decide(session, terminate.id(), "await", GameText.of("Waiting", null), null)
                .approvalRequired());
        assertEquals(GameRequest.APPROVED, requests.decide(session, terminate.id(), "approve", null, null).status());
        assertStatus(409, () -> requests.decide(session, terminate.id(), "await", null, null));
        assertStatus(409, () -> requests.decide(session, terminate.id(), "approve", null, null));
        assertStatus(400, () -> requests.decide(session, terminate.id(), "maybe", null, null));
        assertEquals(GameRequest.EXECUTING, requests.claim(session, terminate.id(), EPOCH).status());
        assertStatus(409, () -> requests.claim(session, terminate.id(), EPOCH));
        assertStatus(409, () -> deliver(session, List.of(new GameRequestService.Completion(terminate.id(),
                GameRequest.REJECTED, null, null))));
        deliver(session, List.of(new GameRequestService.Completion(terminate.id(), GameRequest.SUCCEEDED, null,
                null)));
        deliver(session, List.of(new GameRequestService.Completion(terminate.id(), GameRequest.SUCCEEDED, null,
                null)));
        assertStatus(404, () -> requests.claim(session, -1, EPOCH));

        // Requests never expire: hours later they are still open and can be claimed.
        clock.advance(Duration.ofHours(6));
        assertEquals(List.of(ping.id(), joker.id()), requests.operatorList(session, true, 0).stream()
                .map(GameRequest::id).toList());
        assertEquals(GameRequest.EXECUTING, requests.claim(session, ping.id(), EPOCH).status());

        // A new controller epoch returns a request still executing under an older one to approved, with its
        // joker still reserved; waiting requests stay as they are.
        assertTrue(requests.returnExecuting(EPOCH).isEmpty());
        assertEquals(java.util.Set.of(session), requests.returnExecuting(EPOCH + 1));
        GameRequest returned = requests.operatorList(session, true, 0).stream()
                .filter(item -> item.id() == ping.id()).findFirst().orElseThrow();
        assertEquals(GameRequest.APPROVED, returned.status());
        assertNull(returned.epoch());
        assertEquals(GameRequest.PENDING, requests.operatorList(session, true, 0).stream()
                .filter(item -> item.id() == joker.id()).findFirst().orElseThrow().status());
        assertEquals(1, pool(session).reserved());
        assertTrue(requests.returnExecuting(EPOCH + 1).isEmpty());
        assertEquals(GameRequest.EXECUTING, requests.claim(session, ping.id(), EPOCH + 1).status());
        assertReconciled(session);
    }

    // The hunters' speedhunt pool ---------------------------------------------------------------------------

    @Test
    void speedhuntJokersComeFromTheHuntersPoolAndAreUsedWhenARunStarts() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        publisher.clear();

        assertEquals(GameRequestService.NO_SPEEDHUNT_JOKER.english(),
                message(() -> hunt(hunter, GameRequest.STATIC_PING, anna)));
        grant(session, null, GameJokerRepository.SPEEDHUNT, 1);
        assertEquals(Set.of(hunter.id()), publisher.topic(GamePublisher.JOKERS).getLast().members());
        var request = hunt(hunter, GameRequest.LIVE_PING, anna);
        assertEquals(GameRequestService.NO_SPEEDHUNT_JOKER.english(),
                message(() -> hunt(hunter, GameRequest.STATIC_PING, ben)));
        succeed(session, request.id());
        assertEquals(1, pool(session).reserved());
        assertTrue(jokers.pool(session).reservations().getFirst().armed());

        // The live ping's first upload reached nobody: the armed pool joker returns.
        deliver(session, List.of(), new GameOperation.PingFailed(anna.id(), null));
        assertEquals(List.of(1, 0, 0), List.of(pool(session).granted(), pool(session).used(),
                pool(session).reserved()));

        request = hunt(hunter, GameRequest.STATIC_PING, anna);
        succeed(session, request.id(), ping(anna, 1, GameState.REAL));
        var run = state.runs(session).getFirst().run();
        assertEquals(List.of(1, 1, 0, 0), List.of(pool(session).granted(), pool(session).used(),
                pool(session).reserved(), pool(session).overAllocated()));
        assertNotNull(run.reservationId());
        assertEquals(request.id(), run.requestId());
        // Pings of a running speedhunt need no joker.
        var next = hunt(hunter, GameRequest.STATIC_PING, anna);
        assertEquals(0, pool(session).reserved());
        succeed(session, next.id(), ping(anna, 2, GameState.REAL));
        assertStatus(409, () -> hunt(hunter, GameRequest.LIVE_PING, ben));
        assertReconciled(session);

        long noLive = running("{}");
        GameMember carla = bound(noLive, "player");
        GameMember hugo = bound(noLive, "hunter");
        grant(noLive, null, GameJokerRepository.SPEEDHUNT, 1);
        assertEquals(GameRequestService.LIVE_DURATION_REQUIRED.english(),
                message(() -> hunt(hugo, GameRequest.LIVE_PING, carla)));
    }

    @Test
    void repeatTargetsNeedAcknowledgmentAndApprovalForThatPingType() throws Exception {
        for (String settings : List.of("{\"limit_enforcement\": \"block\"}",
                "{\"limit_enforcement\": \"warn\", \"request_approvals\": {\"speedhunt_static_ping\": false}}")) {
            long session = running(settings);
            GameMember anna = bound(session, "player");
            GameMember hunter = bound(session, "hunter");
            grant(session, null, GameJokerRepository.SPEEDHUNT, 5);
            apply(session, ping(anna, 1, GameState.REAL), new GameOperation.RunEnded(anna.id(),
                    GameState.TERMINATED, null));
            assertEquals(GameRequestService.REPEAT_SPEEDHUNT.english(), message(() -> hunt(hunter,
                    GameRequest.STATIC_PING, anna, "{\"confirmConsecutive\": true}")));
        }
        long session = running("{\"limit_enforcement\": \"warn\"}");
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        grant(session, null, GameJokerRepository.SPEEDHUNT, 5);
        apply(session, ping(anna, 1, GameState.REAL), new GameOperation.RunEnded(anna.id(), GameState.TERMINATED,
                null));
        assertTrue(message(() -> hunt(hunter, GameRequest.STATIC_PING, anna)).contains("confirm"));
        assertStatus(400, () -> hunt(hunter, GameRequest.STATIC_PING, anna, "{\"confirmConsecutive\": \"yes\"}"));
        assertTrue(hunt(hunter, GameRequest.STATIC_PING, anna, "{\"confirmConsecutive\": true}")
                .approvalRequired());
        // Another participant is no repeat.
        assertNotNull(hunt(hunter, GameRequest.STATIC_PING, ben));

        long allowed = running("{\"allow_consecutive_speedhunts\": true}");
        GameMember carla = bound(allowed, "player");
        GameMember hugo = bound(allowed, "hunter");
        grant(allowed, null, GameJokerRepository.SPEEDHUNT, 5);
        apply(allowed, ping(carla, 1, GameState.REAL), new GameOperation.RunEnded(carla.id(), GameState.TERMINATED,
                null));
        assertNotNull(hunt(hugo, GameRequest.STATIC_PING, carla));
    }

    // Breaks ------------------------------------------------------------------------------------------------

    @Test
    void breaksNeedAConfiguredDurationAndNeverRevealASpeedhuntTarget() throws Exception {
        long unset = running("{}");
        GameMember dora = bound(unset, "player");
        assertStatus(409, () -> grant(unset, dora, GameJokerRepository.BREAK, 1));

        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "supporter");
        GameMember carla = bound(session, "player");
        grant(session, anna, GameJokerRepository.BREAK, 2);
        grant(session, ben, GameJokerRepository.BREAK, 2);
        grant(session, carla, GameJokerRepository.BREAK, 1);

        // While any speedhunt runs, the target and everybody else get the same answer.
        long upload = apply(session, new GameOperation.LiveUploadStarted(GameState.SPEEDHUNT_PING, anna.id(), null,
                true, false, false, 30, null, null, null, null, true, null, null)).results().getFirst().id();
        assertEquals(GameRequestService.BREAK_UNAVAILABLE.english(),
                message(() -> submit(anna, GameRequest.BREAK, null)));
        assertEquals(GameRequestService.BREAK_UNAVAILABLE.english(),
                message(() -> submit(ben, GameRequest.BREAK, null)));
        apply(session, new GameOperation.LiveUploadEnded(upload, null), ping(anna, 1, GameState.REAL));
        assertEquals(GameRequestService.BREAK_UNAVAILABLE.english(),
                message(() -> submit(anna, GameRequest.BREAK, null)));
        assertEquals(GameRequestService.BREAK_UNAVAILABLE.english(),
                message(() -> submit(ben, GameRequest.BREAK, null)));
        // A planned break may be requested meanwhile: it waits at its start while a speedhunt runs.
        var planned = submit(ben, GameRequest.BREAK, "{\"startsAt\": \"" + clock.instant().plusSeconds(3600)
                + "\"}");
        assertEquals(GameRequestService.BREAK_OVERLAP.english(),
                message(() -> submit(ben, GameRequest.BREAK,
                "{\"startsAt\": \"" + clock.instant().plusSeconds(3700) + "\"}")));
        apply(session, new GameOperation.RunEnded(anna.id(), GameState.TERMINATED, null));

        // A break that starts now is used with its request's outcome and published with it.
        var now = submit(carla, GameRequest.BREAK, null);
        long revision = memberRevision(carla.id());
        succeed(session, now.id(), new GameOperation.BreakStarted(now.id()));
        assertEquals(revision + 1, memberRevision(carla.id()));
        var active = state.snapshot(session).breaks().stream().filter(GameState.Break::active).findFirst()
                .orElseThrow();
        assertEquals(carla.id(), active.memberId());
        assertEquals(clock.instant().plusSeconds(600), active.deadline());
        assertEquals(1, inventory(carla, GameJokerRepository.BREAK).used());
        grant(session, carla, GameJokerRepository.BREAK, 1);
        assertEquals("You are already on a break", message(() -> submit(carla, GameRequest.BREAK, null)));
        assertStatus(409, () -> deliver(session, List.of(), new GameOperation.BreakStarted(now.id())));
        GameMember hunter = bound(session, "hunter");
        // Anna's speedhunt used one pool joker beyond the allocation.
        grant(session, null, GameJokerRepository.SPEEDHUNT, 2);
        assertEquals("This participant is on a break", message(() -> hunt(hunter, GameRequest.STATIC_PING, carla)));
        // The deadline ends the protection by itself.
        clock.advance(Duration.ofSeconds(601));
        assertNotNull(hunt(hunter, GameRequest.STATIC_PING, carla));
        assertEquals(GameRequest.PENDING, planned.status());
        assertReconciled(session);
    }

    // Notices -----------------------------------------------------------------------------------------------

    /** The texts of the alerts a member sees, without their time. */
    private List<String> told(long session, GameMember member) throws Exception {
        return new GameNotificationService(transactions, publisher).list(session, null, null, 0, member).items()
                .stream().map(item -> item.message().replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d] ", "")).toList();
    }

    private List<String> toldInGerman(long session, GameMember member) throws Exception {
        return new GameNotificationService(transactions, publisher).list(session, null, null, 0, member).items()
                .stream().map(item -> item.messageDe().replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d] ", "")).toList();
    }

    private void huntersGroup(long session, String name) throws Exception {
        long group = insert("INSERT INTO tc_groups (name) VALUES (?)", name);
        execute("INSERT INTO tc_game_session_groups (gamesessionid, groupid, purpose, state)"
                + " VALUES (?, ?, 'hunter', 'active')", session, group);
    }

    @Test
    void grantedJokersAreToldToTheirHolderWithAPush() throws Exception {
        long session = running("{\"break_duration_minutes\": 20, \"hunter_proximity_radius_m\": 150,"
                + " \"hunter_proximity_duration_minutes\": 5}");
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "supporter");
        GameMember hunter = bound(session, "hunter");
        GameMember spectator = bound(session, "spectator");
        publisher.clear();
        grant(session, anna, GameJokerRepository.BREAK, 2);
        assertEquals(1, publisher.pushes.size());
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_push_outbox WHERE id = ? AND userid = ?"
                + " AND subject = 'Jokers' AND deliveryrowid IS NULL", publisher.pushes.getFirst(), anna.userId()));
        assertEquals(Set.of(anna.id()), publisher.topic(GamePublisher.NOTIFICATIONS).getFirst().members());
        change(session, anna, GameJokerRepository.BREAK, 1, 600);
        grant(session, anna, GameJokerRepository.BREAK, 1);
        grant(session, anna, GameJokerRepository.HUNTER_PROXIMITY, 1);
        huntersGroup(session, "Tschugger");
        grant(session, anna, GameJokerRepository.HUNTER_PROXIMITY, 1);
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);
        grant(session, anna, GameJokerRepository.GROUP_HUNTER_PING, 2);
        grant(session, ben, GameJokerRepository.FAKE_PING, 3);
        // The count is of the jokers of the same duration, as in the app.
        assertEquals(List.of("You have 2 more break jokers of 20 min. 2 available.",
                "You have 1 more break joker of 10 min. 1 available.",
                "You have 1 more break joker of 20 min. 3 available.",
                "You have 1 more hunter proximity joker of 5 min. 1 available.",
                "You have 1 more Tschugger proximity joker of 5 min. 2 available.",
                "You have 1 more joker to get the Tschugger positions. 1 available.",
                "You have 2 more group Tschugger ping jokers. 2 available."), told(session, anna));
        assertEquals(List.of("You have 3 more fake ping jokers. 3 available."), told(session, ben));
        assertEquals(List.of("Du hast 2 weitere Pausen-Joker à 20 Minuten. 2 verfügbar.",
                "Du hast 1 weiteren Pausen-Joker à 10 Minuten. 1 verfügbar.",
                "Du hast 1 weiteren Pausen-Joker à 20 Minuten. 3 verfügbar.",
                "Du hast 1 weiteren Joker für eine Nähewarnung vor den Jäger à 5 Minuten. 1 verfügbar.",
                "Du hast 1 weiteren Joker für eine Nähewarnung vor den Tschugger à 5 Minuten. 2 verfügbar.",
                "Du hast 1 weiteren Joker für die Positionen der Tschugger. 1 verfügbar.",
                "Du hast 2 weitere Gruppen-Ping-Joker für die Positionen der Tschugger. 2 verfügbar."),
                toldInGerman(session, anna));
        assertEquals(List.of(), told(session, hunter));
        assertEquals(List.of(), told(session, spectator));
        assertEquals(List.of("jokerGranted"), strings("SELECT DISTINCT type FROM tc_game_notifications"
                + " WHERE gamesessionid = ?", session));

        // Jokers taken back and refused grants are not told.
        publisher.clear();
        grant(session, ben, GameJokerRepository.FAKE_PING, -1);
        assertStatus(409, () -> grant(session, ben, GameJokerRepository.FAKE_PING, -5));
        assertStatus(400, () -> change(session, ben, GameJokerRepository.FAKE_PING, 1, 600));
        assertEquals(List.of(), publisher.pushes);
        assertEquals(1, told(session, ben).size());

        // Without an account there is nobody to tell; the grant counts all the same.
        setup.person(session, ben.id(), null);
        publisher.clear();
        assertEquals(3, change(session, ben, GameJokerRepository.FAKE_PING, 1, null).available());
        assertEquals(List.of(), publisher.pushes);
    }

    @Test
    void newSpeedhuntJokersAreToldToEveryHunterOfThePool() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember first = bound(session, "hunter");
        GameMember second = bound(session, "hunter");
        GameMember retired = bound(session, "hunter");
        GameMember spectator = bound(session, "spectator");
        plan(session, "hunter");
        setup.retire(session, retired.id());
        publisher.clear();
        grant(session, null, GameJokerRepository.SPEEDHUNT, 3);
        // One announcement and one batch of pushes for all of them.
        assertEquals(2, publisher.pushes.size());
        assertEquals(List.of(Set.of(first.id(), second.id())), publisher.topic(GamePublisher.NOTIFICATIONS).stream()
                .map(GamePublisher.Invalidation::members).toList());
        assertNotNull(hunt(first, GameRequest.STATIC_PING, anna));
        grant(session, null, GameJokerRepository.SPEEDHUNT, 1);
        grant(session, null, GameJokerRepository.SPEEDHUNT, -2);
        // The joker held for the open request is not available.
        for (GameMember hunter : List.of(first, second)) {
            assertEquals(List.of("Your group has 3 more speedhunt jokers. 3 available.",
                    "Your group has 1 more speedhunt joker. 3 available."), told(session, hunter));
            assertEquals(List.of("Deine Gruppe hat 3 weitere Speedhunt-Joker. 3 verfügbar.",
                    "Deine Gruppe hat 1 weiteren Speedhunt-Joker. 3 verfügbar."), toldInGerman(session, hunter));
        }
        assertEquals(List.of(), told(session, anna));
        assertEquals(List.of(), told(session, spectator));
        assertEquals(4, number("SELECT COUNT(*) FROM tc_game_push_outbox WHERE gamesessionid = ?"
                + " AND subject = 'Jokers'", session));
    }

    // Durations ---------------------------------------------------------------------------------------------

    private GameJokerService.Inventory change(long session, GameMember member, String type, int quantity,
                                              Integer seconds) throws Exception {
        return jokers.change(session, new GameJokerService.Change(member.id(), type, quantity, seconds, null),
                "Operator");
    }

    private List<GameJokerService.Inventory> inventories(GameMember member, String type) throws Exception {
        return jokers.own(member).inventories().stream().filter(item -> item.type().equals(type)).toList();
    }

    private int resolve(long session, GameMember member, Integer requested, boolean overAllocate) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(session);
            return GameJokerService.resolveDuration(transaction, session, member.id(), GameJokerRepository.BREAK,
                    requested, overAllocate);
        });
    }

    @Test
    void jokerSettingsAreValidatedAndRead() throws Exception {
        // Default durations: blank, or minutes above 0 and at most 24 h; the radius: whole metres, 5 to 5,000.
        long session = session("{\"break_duration_minutes\": 0.5, \"hunter_proximity_duration_minutes\": 1440,"
                + " \"hunter_proximity_radius_m\": 150}");
        var settings = transactions.read(transaction -> GameSettings.read(transaction, session));
        assertEquals(0.5, settings.breakMinutes());
        assertEquals(1440.0, settings.hunterProximityMinutes());
        assertEquals(150, settings.hunterProximityRadiusMeters());
        assertEquals(30, settings.defaultJokerSeconds(GameJokerRepository.BREAK));
        assertEquals(86400, settings.defaultJokerSeconds(GameJokerRepository.HUNTER_PROXIMITY));
        assertNull(settings.defaultJokerSeconds(GameJokerRepository.FAKE_PING));
        assertEquals(1, GameSettings.jokerSeconds(0.001));
        assertEquals(1200, GameSettings.jokerSeconds(20));
        long empty = session("{\"break_duration_minutes\": \"\", \"hunter_proximity_duration_minutes\": null,"
                + " \"hunter_proximity_radius_m\": \"\"}");
        var blank = transactions.read(transaction -> GameSettings.read(transaction, empty));
        assertNull(blank.breakMinutes());
        assertNull(blank.hunterProximityMinutes());
        assertNull(blank.hunterProximityRadiusMeters());
        session("{\"hunter_proximity_radius_m\": 5, \"break_duration_minutes\": 1440}");
        session("{\"hunter_proximity_radius_m\": 5000.0}");
        for (String invalid : List.of("{\"break_duration_minutes\": 0}", "{\"break_duration_minutes\": -5}",
                "{\"break_duration_minutes\": 1441}", "{\"break_duration_minutes\": \"20\"}",
                "{\"hunter_proximity_duration_minutes\": 0}", "{\"hunter_proximity_duration_minutes\": 1440.5}",
                "{\"hunter_proximity_radius_m\": 4}", "{\"hunter_proximity_radius_m\": 5001}",
                "{\"hunter_proximity_radius_m\": 150.5}", "{\"hunter_proximity_radius_m\": \"150\"}",
                "{\"hunter_proximity_radius_m\": true}")) {
            assertStatus(400, () -> session(invalid));
        }
    }

    @Test
    void timedJokersAreGrantedAndRevokedPerDuration() throws Exception {
        long session = running("{\"break_duration_minutes\": 10, \"hunter_proximity_radius_m\": 150}");
        GameMember anna = bound(session, "player");
        // Untimed types have no duration; timed types without any joker show one empty item.
        assertNull(inventory(anna, GameJokerRepository.FAKE_PING).durationSeconds());
        assertEquals(List.of(new GameJokerService.Inventory(anna.id(), GameJokerRepository.BREAK, null, 0, 0, 0, 0,
                0)), inventories(anna, GameJokerRepository.BREAK));
        assertEquals(1, inventories(anna, GameJokerRepository.HUNTER_PROXIMITY).size());

        // A grant without a duration takes the default; another duration is a separate inventory.
        var granted = change(session, anna, GameJokerRepository.BREAK, 2, null);
        assertEquals(Integer.valueOf(600), granted.durationSeconds());
        assertEquals(2, granted.granted());
        assertEquals(1200, change(session, anna, GameJokerRepository.BREAK, 1, 1200).durationSeconds());
        assertEquals(List.of(600, 1200), inventories(anna, GameJokerRepository.BREAK).stream()
                .map(GameJokerService.Inventory::durationSeconds).toList());
        assertEquals(List.of(2, 1), inventories(anna, GameJokerRepository.BREAK).stream()
                .map(GameJokerService.Inventory::available).toList());
        // The operators' overview lists the same items.
        assertEquals(2, jokers.overview(session).inventories().stream().filter(item -> item.memberId() != null
                && item.memberId() == anna.id() && item.type().equals(GameJokerRepository.BREAK)).count());

        // Durations are whole seconds from 1 to 24 h, and only timed types have one.
        assertStatus(400, () -> change(session, anna, GameJokerRepository.BREAK, 1, 0));
        assertStatus(400, () -> change(session, anna, GameJokerRepository.BREAK, 1, 86401));
        assertStatus(400, () -> change(session, anna, GameJokerRepository.FAKE_PING, 1, 600));
        assertStatus(400, () -> jokers.change(session, new GameJokerService.Change(null,
                GameJokerRepository.SPEEDHUNT, 1, 600, null), "Operator"));

        // A revocation needs the duration while unused jokers of several durations are held.
        assertTrue(message(() -> change(session, anna, GameJokerRepository.BREAK, -1, null))
                .startsWith("Choose the duration to revoke"));
        assertEquals(0, change(session, anna, GameJokerRepository.BREAK, -1, 1200).available());
        assertStatus(409, () -> change(session, anna, GameJokerRepository.BREAK, -1, 1200));
        // With one duration left, it is the one revoked.
        assertEquals(1, change(session, anna, GameJokerRepository.BREAK, -1, null).available());
        assertEquals(List.of(600), inventories(anna, GameJokerRepository.BREAK).stream()
                .map(GameJokerService.Inventory::durationSeconds).toList());

        // Hunter proximity jokers need an alert radius, and a duration or its default.
        assertEquals("Set a default hunter proximity duration in the game settings or give a duration",
                message(() -> change(session, anna, GameJokerRepository.HUNTER_PROXIMITY, 1, null)));
        assertEquals(900, change(session, anna, GameJokerRepository.HUNTER_PROXIMITY, 1, 900).durationSeconds());
        long unset = running("{\"hunter_proximity_duration_minutes\": 15}");
        GameMember dora = bound(unset, "player");
        assertEquals("Set an alert radius in the game settings first",
                message(() -> change(unset, dora, GameJokerRepository.HUNTER_PROXIMITY, 1, null)));
        assertEquals("Set a default break duration in the game settings or give a duration",
                message(() -> change(unset, dora, GameJokerRepository.BREAK, 1, null)));
        assertEquals(300, change(unset, dora, GameJokerRepository.BREAK, 1, 300).durationSeconds());

        // Every ledger entry names its duration; the balances still equal the ledger per duration.
        var ledger = jokers.ledger(session, 0);
        assertEquals(List.of(900, 600, 1200, 1200, 600), ledger.stream()
                .map(GameJokerService.LedgerEntry::durationSeconds).toList());
        assertReconciled(session);
        assertReconciled(unset);
    }

    @Test
    void theDurationOfAUseIsResolvedFromTheHeldDurations() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        // None held: only beyond the allocation, with the given duration or the default.
        assertStatus(409, () -> resolve(session, anna, null, false));
        assertStatus(409, () -> resolve(session, anna, 1200, false));
        assertEquals(600, resolve(session, anna, null, true));
        assertEquals(1200, resolve(session, anna, 1200, true));
        assertStatus(400, () -> resolve(session, anna, 86401, true));
        // A single held duration is used when none is given; another needs overAllocate.
        change(session, anna, GameJokerRepository.BREAK, 1, 1200);
        assertEquals(1200, resolve(session, anna, null, false));
        assertEquals(1200, resolve(session, anna, 1200, false));
        assertStatus(409, () -> resolve(session, anna, 600, false));
        assertEquals(600, resolve(session, anna, 600, true));
        // Several: the caller must choose.
        change(session, anna, GameJokerRepository.BREAK, 1, 300);
        assertEquals("Choose a duration: 5 min, 20 min", message(() -> resolve(session, anna, null, false)));
        assertEquals("Choose a duration: 5 min, 20 min", message(() -> resolve(session, anna, null, true)));
        assertEquals(300, resolve(session, anna, 300, false));
        // Beyond the allocation without a default duration there is nothing to choose from.
        execute("UPDATE tc_game_session_settings SET settings = '{}' WHERE gamesessionid = ?", session);
        assertEquals("Set a default break duration in the game settings or give a duration",
                message(() -> resolve(session, ben, null, true)));

        // A break request stores the resolved duration and reserves a joker of it.
        assertTrue(message(() -> submit(anna, GameRequest.BREAK, null)).startsWith("Choose a duration"));
        assertStatus(400, () -> submit(anna, GameRequest.BREAK, "{\"durationSeconds\": 0}"));
        assertStatus(400, () -> submit(anna, GameRequest.BREAK, "{\"durationSeconds\": \"600\"}"));
        assertStatus(409, () -> submit(anna, GameRequest.BREAK, "{\"durationSeconds\": 600}"));
        assertStatus(409, () -> submit(ben, GameRequest.BREAK, null));
        var request = submit(anna, GameRequest.BREAK, "{\"durationSeconds\": 1200}");
        assertEquals(1200, request.parameters().get("durationSeconds").asInt());
        var reservation = jokers.own(anna).reservations().getFirst();
        assertEquals(Integer.valueOf(1200), reservation.durationSeconds());
        assertEquals(List.of(300, 1200), inventories(anna, GameJokerRepository.BREAK).stream()
                .map(GameJokerService.Inventory::durationSeconds).toList());
        assertEquals(List.of(1, 0), inventories(anna, GameJokerRepository.BREAK).stream()
                .map(GameJokerService.Inventory::available).toList());
        // The remaining duration is now the only one: a request without a duration takes it.
        requests.cancel(anna, request.id());
        assertEquals(1200, resolve(session, anna, 1200, false));
        assertReconciled(session);
    }

    @Test
    void breaksLastTheirJokersOwnDuration() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        change(session, anna, GameJokerRepository.BREAK, 1, 600);
        change(session, anna, GameJokerRepository.BREAK, 1, 1200);
        Instant start = clock.instant().plusSeconds(3600);
        // A 20-minute planned break, then a 10-minute one: each overlap check uses each break's own length.
        var twenty = jokers.planBreak(session, anna.id(), start.toString(), 1200, false, "Operator");
        assertEquals(Integer.valueOf(1200), twenty.durationSeconds());
        assertEquals(1200, state.breaks(session).getFirst().durationSeconds());
        assertEquals("This break would overlap another break of this participant", message(() -> jokers.planBreak(
                session, anna.id(), start.plusSeconds(1199).toString(), 600, false, "Operator")));
        assertEquals("This break would overlap another break of this participant", message(() -> jokers.planBreak(
                session, anna.id(), start.minusSeconds(599).toString(), 600, false, "Operator")));
        var ten = jokers.planBreak(session, anna.id(), start.minusSeconds(600).toString(), null, false, "Operator");
        assertEquals(Integer.valueOf(600), ten.durationSeconds());
        assertEquals(List.of(1200, 600), state.breaks(session).stream().map(GameState.Break::durationSeconds)
                .toList());
        // Beyond the allocation, the plan takes the given duration or the default break duration.
        var over = jokers.planBreak(session, ben.id(), null, null, true, "Operator");
        assertEquals(Integer.valueOf(600), over.durationSeconds());
        assertTrue(over.overAllocated());

        // An immediate break of a request lasts its reservation's duration, not the default.
        GameMember carla = bound(session, "player");
        change(session, carla, GameJokerRepository.BREAK, 1, 300);
        var now = submit(carla, GameRequest.BREAK, null);
        assertEquals(300, now.parameters().get("durationSeconds").asInt());
        // Its open request counts with that duration in overlap checks.
        change(session, carla, GameJokerRepository.BREAK, 1, 600);
        assertEquals(GameRequestService.BREAK_OVERLAP.english(),
                message(() -> submit(carla, GameRequest.BREAK,
                "{\"durationSeconds\": 600, \"startsAt\": \"" + clock.instant().plusSeconds(299) + "\"}")));
        succeed(session, now.id(), new GameOperation.BreakStarted(now.id()));
        var active = state.snapshot(session).breaks().stream().filter(GameState.Break::active).findFirst()
                .orElseThrow();
        assertEquals(clock.instant().plusSeconds(300), active.deadline());
        assertEquals(300, active.durationSeconds());
        var later = submit(carla, GameRequest.BREAK, "{\"startsAt\": \"" + clock.instant().plusSeconds(300)
                + "\"}");
        assertEquals(600, later.parameters().get("durationSeconds").asInt());
        assertReconciled(session);
    }

    @Test
    void plannedBreaksAreArmedStartedOrReleasedAndNeverOverlap() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        grant(session, anna, GameJokerRepository.BREAK, 3);
        Instant start = clock.instant().plusSeconds(3600);
        long revision = memberRevision(anna.id());
        publisher.clear();

        var request = submit(anna, GameRequest.BREAK, "{\"startsAt\": \"" + start + "\"}");
        assertEquals(start.toString(), request.parameters().get("startsAt").asText());
        succeed(session, request.id());
        var own = jokers.own(anna).reservations();
        assertEquals(1, own.size());
        assertTrue(own.getFirst().armed());
        assertEquals(GameJokerService.USE_PLANNED_BREAK, own.getFirst().use());
        assertEquals(start, own.getFirst().plannedBreak().startsAt());
        assertEquals(GameState.BY_PARTICIPANT, own.getFirst().plannedBreak().plannedBy());
        // Hunters do not see planned breaks: no revision change, no status announcement.
        assertEquals(revision, memberRevision(anna.id()));
        assertTrue(publisher.topic(GamePublisher.STATUS).isEmpty());

        assertEquals(GameRequestService.BREAK_OVERLAP.english(),
                message(() -> submit(anna, GameRequest.BREAK,
                "{\"startsAt\": \"" + start.plusSeconds(300) + "\"}")));
        assertStatus(409, () -> jokers.planBreak(session, anna.id(), start.minusSeconds(300).toString(), null, false,
                "Operator"));
        // Another owner's reservation answers like a missing one.
        long reservation = own.getFirst().id();
        assertStatus(404, () -> jokers.cancel(ben, reservation));
        assertStatus(404, () -> jokers.cancel(hunter, reservation));
        assertEquals(GameJokerRepository.RELEASED, jokers.cancel(anna, reservation).status());
        assertStatus(409, () -> jokers.cancel(anna, reservation));
        assertEquals(GameState.CANCELLED, state.breaks(session).getFirst().state());

        // An operator plans one beyond the allocation only with a confirmation.
        assertStatus(409, () -> jokers.planBreak(session, ben.id(), null, null, false, "Operator"));
        var operatorPlan = jokers.planBreak(session, ben.id(), start.toString(), null, true, "Operator");
        assertEquals(GameState.BY_OPERATOR, operatorPlan.plannedBreak().plannedBy());
        assertTrue(operatorPlan.overAllocated());
        assertStatus(400, () -> jokers.planBreak(session, hunter.id(), null, null, true, "Operator"));
        // A plan whose start passed starts at once, with its full duration.
        clock.set(start.plusSeconds(5));
        long breakId = operatorPlan.plannedBreak().breakId();
        breakTick(session);
        var started = state.breaks(session).stream().filter(item -> item.id() == breakId).findFirst()
                .orElseThrow();
        assertEquals(start.plusSeconds(605), started.deadline());
        assertEquals(1, inventory(ben, GameJokerRepository.BREAK).overAllocated());
        assertStatus(409, () -> jokers.cancel(ben, operatorPlan.id()));

        // A caught participant's planned break is released.
        var second = submit(anna, GameRequest.BREAK, "{\"startsAt\": \"" + start.plusSeconds(7200) + "\"}");
        succeed(session, second.id());
        apply(session, new GameOperation.Catch(anna.id(), null));
        assertEquals(GameState.CANCELLED, state.breaks(session).getLast().state());
        assertEquals(3, inventory(anna, GameJokerRepository.BREAK).available());
        assertReconciled(session);
    }

    // Timetable fakes ---------------------------------------------------------------------------------------

    @Test
    void timetableFakesAreArmedReleasedAndStayPrivate() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        Instant now = clock.instant();
        List<Long> slots = timetable(timetables, session, List.of(anna, ben),
                row(now.plusSeconds(600), anna, "p", ben, "p"), row(now.plusSeconds(700), anna, "b"),
                row(now.plusSeconds(60), anna, "2H"), row(now.plusSeconds(900), anna, "2P2S2H"));
        long annaPing = entry(timetables, session, slots.get(0), anna.id()).id();
        long benPing = entry(timetables, session, slots.get(0), ben.id()).id();
        long breakCell = entry(timetables, session, slots.get(1), anna.id()).id();
        long tooClose = entry(timetables, session, slots.get(2), anna.id()).id();
        long later = entry(timetables, session, slots.get(3), anna.id()).id();
        grant(session, anna, GameJokerRepository.FAKE_PING, 3);
        grant(session, ben, GameJokerRepository.FAKE_PING, 1);
        // The 2H ping is now within the 15 s cutoff.
        clock.set(now.plusSeconds(46));
        publisher.clear();

        assertStatus(400, () -> submit(anna, GameRequest.FAKE_PING, fake(benPing)));
        assertStatus(400, () -> submit(anna, GameRequest.FAKE_PING, "{\"entryId\": " + annaPing
                + ", \"pingNumber\": 1, \"latitude\": 47, \"longitude\": 8}"));
        assertStatus(400, () -> submit(anna, GameRequest.FAKE_PING, "{\"entryId\": " + annaPing
                + ", \"latitude\": 91, \"longitude\": 8}"));
        assertTrue(message(() -> submit(anna, GameRequest.FAKE_PING, fake(breakCell))).contains("does not reach"));
        assertTrue(message(() -> submit(anna, GameRequest.FAKE_PING, fake(tooClose))).contains("too close"));
        var request = submit(anna, GameRequest.FAKE_PING, fake(annaPing));
        assertEquals(now.plusSeconds(600).toString(), request.parameters().get("scheduledAt").asText());
        assertEquals(List.of(true, false), jokers.own(anna).timetableEntries().stream()
                .map(GameJokerService.FakeEntry::taken).toList());
        succeed(session, request.id());
        var armed = jokers.own(anna).reservations().getFirst();
        assertTrue(armed.armed());
        assertEquals(GameJokerService.USE_TIMETABLE, armed.use());
        assertEquals(47.1, armed.fake().latitude());
        assertEquals(now.plusSeconds(600), armed.fake().scheduledAt());
        assertEquals(armed.id(), entry(timetables, session, slots.get(0), anna.id()).fakeReservationId());
        assertEquals("This ping already has a fake", message(() -> submit(anna, GameRequest.FAKE_PING,
                fake(annaPing))));

        // A cell that no longer reaches the hunters releases its fake; only the owner is told.
        long second = submit(anna, GameRequest.FAKE_PING, fake(later)).id();
        succeed(session, second);
        assertEquals(2, inventory(anna, GameJokerRepository.FAKE_PING).reserved());
        publisher.clear();
        timetables.changes(session, new GameTimetableService.ChangeSet("change-" + UUID.randomUUID(),
                timetables.get(session).revision(), List.of(new GameTimetableService.Change(
                        GameTimetableService.SET_CELL, null, slots.get(3), null, null, anna.id(), "b", null, null))));
        assertEquals(1, inventory(anna, GameJokerRepository.FAKE_PING).reserved());
        assertEquals(Set.of(anna.id()), publisher.topic(GamePublisher.JOKERS).getFirst().members());

        // Hunters never see joker requests or plans, and fakes leave no trace in their views.
        assertTrue(requests.list(hunter, 0).isEmpty());
        assertTrue(publisher.invalidations.stream().noneMatch(item -> GamePublisher.JOKERS.equals(item.topic())
                && item.members() != null && item.members().contains(hunter.id())));
        assertStatus(403, () -> jokers.own(hunter));
        assertReconciled(session);
    }

    @Test
    void aFakeIsNotArmedWhenItsPingChangedMeanwhileAndABreakReleasesFakesInsideIt() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        Instant now = clock.instant();
        List<Long> slots = timetable(timetables, session, List.of(anna), row(now.plusSeconds(300), anna, "p"),
                row(now.plusSeconds(3600), anna, "p"));
        grant(session, anna, GameJokerRepository.FAKE_PING, 2);
        grant(session, anna, GameJokerRepository.BREAK, 1);

        long request = submit(anna, GameRequest.FAKE_PING, fake(entry(timetables, session, slots.get(1),
                anna.id()).id())).id();
        timetables.changes(session, new GameTimetableService.ChangeSet("change-" + UUID.randomUUID(),
                timetables.get(session).revision(), List.of(new GameTimetableService.Change(
                        GameTimetableService.SET_CELL, null, slots.get(1), null, null, anna.id(), "2P", null, null))));
        requests.claim(session, request, EPOCH);
        assertStatus(400, () -> deliver(session, List.of(new GameRequestService.Completion(request,
                GameRequest.SUCCEEDED, null, null))));
        deliver(session, List.of(new GameRequestService.Completion(request, GameRequest.FAILED, "Changed", null)));
        assertEquals(0, inventory(anna, GameJokerRepository.FAKE_PING).reserved());

        long armed = submit(anna, GameRequest.FAKE_PING, fake(entry(timetables, session, slots.get(0),
                anna.id()).id())).id();
        succeed(session, armed);
        var breakRequest = submit(anna, GameRequest.BREAK, null);
        succeed(session, breakRequest.id(), new GameOperation.BreakStarted(breakRequest.id()));
        assertEquals(0, inventory(anna, GameJokerRepository.FAKE_PING).reserved());
        assertEquals(0, inventory(anna, GameJokerRepository.FAKE_PING).used());
        assertTrue(message(() -> submit(anna, GameRequest.FAKE_PING, "{\"pingNumber\": 9, \"latitude\": 1,"
                + " \"longitude\": 2}")).contains("4 pings"));
        assertReconciled(session);
    }

    private static String fake(long entryId) {
        return "{\"entryId\": " + entryId + ", \"latitude\": 47.1, \"longitude\": 8.5}";
    }

    private static String nextSpeedhunt(int number, double latitude) {
        return "{\"pingNumber\": " + number + ", \"latitude\": " + latitude + ", \"longitude\": 8.5}";
    }

    // Speedhunt fakes ---------------------------------------------------------------------------------------

    @Test
    void speedhuntFakesBindToTheNextRunForEveryOwnerAndAreNeverRefunded() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "supporter");
        GameMember carla = bound(session, "player");
        grant(session, anna, GameJokerRepository.FAKE_PING, 2);
        grant(session, ben, GameJokerRepository.FAKE_PING, 2);
        grant(session, carla, GameJokerRepository.FAKE_PING, 1);

        succeed(session, submit(anna, GameRequest.FAKE_PING, nextSpeedhunt(2, 47.3)).id());
        succeed(session, submit(ben, GameRequest.FAKE_PING, nextSpeedhunt(1, 47.4)).id());
        assertEquals("You already have a fake for the next speedhunt", message(() -> submit(anna,
                GameRequest.FAKE_PING, nextSpeedhunt(3, 47.0))));
        assertStatus(409, () -> submit(anna, GameRequest.FAKE_PING, nextSpeedhunt(5, 47.0)));
        assertEquals(GameJokerService.USE_SPEEDHUNT, jokers.own(anna).reservations().getFirst().use());
        long open = submit(carla, GameRequest.FAKE_PING, nextSpeedhunt(1, 47.5)).id();
        publisher.clear();

        // The first ping on Anna binds every armed speedhunt fake to her run; Carla's is still a request.
        var first = apply(session, ping(anna, 1, GameState.REAL));
        assertEquals(List.of(GameOperations.BOUND, GameOperations.BOUND), first.fakes().stream()
                .map(GameOperations.FakeOutcome::status).toList());
        assertEquals(GameState.REAL, first.results().getFirst().source());
        for (GameMember owner : List.of(anna, ben)) {
            var inventory = inventory(owner, GameJokerRepository.FAKE_PING);
            assertEquals(List.of(1, 0), List.of(inventory.used(), inventory.reserved()), owner.label());
            var bound = jokers.own(owner).reservations().getFirst();
            assertTrue(bound.fake().bound());
            assertNull(bound.fake().boundRunId());
            assertStatus(409, () -> jokers.cancel(owner, bound.id()));
        }
        var jokerAnnouncement = publisher.topic(GamePublisher.JOKERS).getFirst().members();
        assertTrue(jokerAnnouncement.containsAll(Set.of(anna.id(), ben.id())));
        assertFalse(jokerAnnouncement.contains(carla.id()));
        long run = state.runs(session).getFirst().run().id();
        assertEquals(List.of(run, run), jokers.overview(session).boundFakes().stream()
                .map(item -> item.fake().boundRunId()).toList());

        // Only the target's own fake applies, at its ping; the source stays operator data.
        var second = apply(session, ping(anna, 2, GameState.REAL));
        assertEquals(GameState.JOKER_FAKE, second.results().getFirst().source());
        assertEquals(GameState.JOKER_FAKE, state.runs(session).getFirst().pings().get(1).source());
        assertNotNull(state.runs(session).getFirst().pings().get(1).fakePlanId());
        // An operator fake on the same ping wins.
        apply(session, new GameOperation.RunEnded(anna.id(), GameState.TERMINATED, null));
        succeed(session, open);
        succeed(session, submit(anna, GameRequest.FAKE_PING, nextSpeedhunt(1, 47.6)).id());
        var operator = apply(session, ping(anna, 1, GameState.OPERATOR_FAKE));
        assertEquals(GameState.OPERATOR_FAKE, operator.results().getFirst().source());
        assertEquals(2, inventory(anna, GameJokerRepository.FAKE_PING).used());
        assertEquals(1, inventory(carla, GameJokerRepository.FAKE_PING).used());
        // A run that ends before the selected ping refunds nothing.
        apply(session, new GameOperation.RunEnded(anna.id(), GameState.COMPLETED, null));
        assertEquals(2, inventory(anna, GameJokerRepository.FAKE_PING).used());
        assertReconciled(session);
    }

    @Test
    void fakesOnARunningSpeedhuntAreUsedWithTheirPingForEveryOwner() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        GameMember carla = bound(session, "supporter");
        grant(session, anna, GameJokerRepository.FAKE_PING, 2);
        grant(session, ben, GameJokerRepository.FAKE_PING, 2);
        grant(session, carla, GameJokerRepository.FAKE_PING, 1);
        apply(session, ping(anna, 1, GameState.REAL));
        var windows = transactions.read(transaction -> GameRequestService.runningWindows(transaction, session));
        assertEquals(1, windows.size());
        assertEquals(2, windows.getFirst().firstPing());
        assertEquals(4, windows.getFirst().lastPing());
        String token = windows.getFirst().runToken();
        assertTrue(token.matches("[a-f0-9]{32}"));

        succeed(session, submit(anna, GameRequest.FAKE_PING, running(token, 3, 47.3)).id());
        succeed(session, submit(ben, GameRequest.FAKE_PING, running(token, 3, 47.4)).id());
        assertEquals("You already have a fake for this speedhunt", message(() -> submit(ben, GameRequest.FAKE_PING,
                running(token, 4, 47.4))));
        assertTrue(message(() -> submit(ben, GameRequest.FAKE_PING, running(token, 1, 47.4)))
                .contains("no longer available"));
        assertTrue(message(() -> submit(ben, GameRequest.FAKE_PING, running("a".repeat(32), 3, 47.4)))
                .contains("no longer available"));
        assertEquals(GameJokerService.USE_RUNNING_SPEEDHUNT, jokers.own(ben).reservations().getFirst().use());

        apply(session, ping(anna, 2, GameState.REAL));
        long late = submit(carla, GameRequest.FAKE_PING, running(token, 4, 47.3)).id();
        var third = apply(session, ping(anna, 3, GameState.REAL));
        assertEquals(GameState.JOKER_FAKE, third.results().getFirst().source());
        assertEquals(List.of(GameJokerRepository.CONSUMED, GameJokerRepository.CONSUMED), third.fakes().stream()
                .map(GameOperations.FakeOutcome::status).toList());
        assertEquals(1, inventory(ben, GameJokerRepository.FAKE_PING).used());
        // A fake request whose ping passed meanwhile is not armed, and its joker returns.
        apply(session, ping(anna, 4, GameState.REAL));
        assertEquals(1, inventory(carla, GameJokerRepository.FAKE_PING).reserved());
        requests.claim(session, late, EPOCH);
        assertStatus(400, () -> deliver(session, List.of(new GameRequestService.Completion(late,
                GameRequest.SUCCEEDED, null, null))));
        deliver(session, List.of(new GameRequestService.Completion(late, GameRequest.FAILED, null, null)));
        assertEquals(0, inventory(carla, GameJokerRepository.FAKE_PING).reserved());
        // The run's end returns armed fakes on pings it did not reach, not fakes for the next speedhunt.
        succeed(session, submit(ben, GameRequest.FAKE_PING, nextSpeedhunt(2, 1)).id());
        assertEquals(1, inventory(ben, GameJokerRepository.FAKE_PING).reserved());
        apply(session, new GameOperation.RunEnded(anna.id(), GameState.COMPLETED, null));
        assertEquals(1, inventory(ben, GameJokerRepository.FAKE_PING).reserved());
        assertReconciled(session);
    }

    private static String running(String token, int number, double latitude) {
        return "{\"runToken\": \"" + token + "\", \"pingNumber\": " + number + ", \"latitude\": " + latitude
                + ", \"longitude\": 8.5}";
    }

    // Catches and bindings ----------------------------------------------------------------------------------

    @Test
    void aCatchEndsOpenRequestsArmedPlansAndTheBreak() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);
        grant(session, anna, GameJokerRepository.FAKE_PING, 2);
        grant(session, anna, GameJokerRepository.BREAK, 2);
        grant(session, null, GameJokerRepository.SPEEDHUNT, 1);

        var breakRequest = submit(anna, GameRequest.BREAK, null);
        succeed(session, breakRequest.id(), new GameOperation.BreakStarted(breakRequest.id()));
        succeed(session, submit(anna, GameRequest.FAKE_PING, nextSpeedhunt(1, 47)).id());
        succeed(session, submit(anna, GameRequest.BREAK, "{\"startsAt\": \""
                + clock.instant().plusSeconds(7200) + "\"}").id());
        var open = submit(anna, GameRequest.HUNTER_POSITIONS, null);
        var hunterRequest = hunt(hunter, GameRequest.TERMINATE, anna);

        apply(session, new GameOperation.Catch(anna.id(), "Hunter"));
        var cancelled = requests.operatorList(session, false, 0).stream().filter(item -> item.id() == open.id())
                .findFirst().orElseThrow();
        assertEquals(GameRequest.CANCELLED, cancelled.status());
        assertEquals("You are out of the game", cancelled.message());
        assertEquals(GameRequest.PENDING, requests.operatorList(session, false, 0).stream()
                .filter(item -> item.id() == hunterRequest.id()).findFirst().orElseThrow().status());
        assertEquals(List.of(GameState.ENDED, GameState.CANCELLED), state.breaks(session).stream()
                .map(GameState.Break::state).toList());
        assertTrue(jokers.own(anna).reservations().isEmpty());
        assertEquals(1, inventory(anna, GameJokerRepository.BREAK).used());
        assertEquals(0, inventory(anna, GameJokerRepository.FAKE_PING).used());
        assertEquals(1, inventory(anna, GameJokerRepository.HUNTER_POSITIONS).available());
        assertReconciled(session);
    }

    @Test
    void aBindingChangeInvalidatesTheMembersRequestsAndArmedPlans() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);
        grant(session, anna, GameJokerRepository.FAKE_PING, 1);
        grant(session, anna, GameJokerRepository.BREAK, 1);
        grant(session, null, GameJokerRepository.SPEEDHUNT, 1);
        succeed(session, submit(anna, GameRequest.FAKE_PING, nextSpeedhunt(1, 47)).id());
        succeed(session, submit(anna, GameRequest.BREAK, "{\"startsAt\": \""
                + clock.instant().plusSeconds(7200) + "\"}").id());
        var open = submit(anna, GameRequest.HUNTER_POSITIONS, null);
        var hunting = hunt(hunter, GameRequest.STATIC_PING, ben);
        requests.claim(session, hunting.id(), EPOCH);
        publisher.clear();

        replacedTracker(session, anna);
        assertEquals(GameRequest.EXPIRED, requests.operatorList(session, false, 0).stream()
                .filter(item -> item.id() == open.id()).findFirst().orElseThrow().status());
        assertTrue(jokers.own(anna).reservations().isEmpty());
        assertEquals(GameState.CANCELLED, state.breaks(session).getFirst().state());
        assertEquals(Set.of(anna.id()), publisher.topic(GamePublisher.JOKERS).getFirst().members());

        // Another person as the hunter fails the hunter's executing request; the pool joker returns.
        setup.person(session, hunter.id(), (long) user());
        var failed = requests.operatorList(session, false, 0).stream().filter(item -> item.id() == hunting.id())
                .findFirst().orElseThrow();
        assertEquals(GameRequest.FAILED, failed.status());
        assertEquals(GamePlanInvalidation.MESSAGE, failed.message());
        assertEquals(0, pool(session).reserved());
        assertReconciled(session);
    }

    // Mirror-only hunter access -----------------------------------------------------------------------------

    /** Sets a session up and puts the group of its real players into another one. */
    private void watched(long session, long group) throws Exception {
        setup.change(session, places -> places);
        execute("UPDATE tc_groups SET groupid = ? WHERE id = (SELECT groupid FROM tc_game_session_groups"
                + " WHERE gamesessionid = ? AND purpose = 'player')", group, session);
    }

    @Test
    void breakAndFakeJokersNeedMirrorOnlyHunterAccess() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        GameMember spectator = bound(session, "spectator");
        int outer = group();
        int inner = group();
        execute("UPDATE tc_groups SET groupid = ? WHERE id = ?", outer, inner);

        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", hunter.userId(), anna.trackerId());
        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", spectator.userId(), anna.trackerId());
        assertStatus(409, () -> grant(session, anna, GameJokerRepository.BREAK, 1));
        assertStatus(409, () -> grant(session, anna, GameJokerRepository.FAKE_PING, 1));
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 1);
        assertStatus(409, () -> jokers.planBreak(session, anna.id(), null, null, true, "Operator"));
        execute("DELETE FROM tc_user_device WHERE userid = ?", hunter.userId());
        grant(session, anna, GameJokerRepository.BREAK, 1);

        var rule = new GameAccessRule(transactions);
        // Group inheritance counts at any depth; access a change does not add never blocks it.
        execute("UPDATE tc_devices SET groupid = ? WHERE id = ?", inner, anna.trackerId());
        assertStatus(422, () -> rule.check(new GameAccessRule.Change(List.of(), List.of(new long[] {
            hunter.userId(), outer}), java.util.Map.of(), java.util.Map.of())));
        rule.check(new GameAccessRule.Change(List.of(), List.of(new long[] {spectator.userId(), outer}),
                java.util.Map.of(), java.util.Map.of()));
        int other = group();
        execute("INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)", hunter.userId(), other);
        assertStatus(422, () -> rule.check(new GameAccessRule.Change(List.of(), List.of(), java.util.Map.of(),
                java.util.Map.of((long) outer, (long) other))));
        assertStatus(422, () -> rule.check(new GameAccessRule.Change(List.of(new long[] {hunter.userId(),
            anna.trackerId()}), List.of(), java.util.Map.of(), java.util.Map.of())));

        // A setup that gives a hunter to somebody who sees a tracker is refused. Links to trackers and groups of the
        // session itself would not matter: the server removes them.
        int watcher = user();
        watched(session, outer);
        execute("INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)", watcher, outer);
        assertStatus(409, () -> setup.person(session, hunter.id(), (long) watcher));
        assertStatus(409, () -> setup.add(session, "hunter", "Watcher", (long) watcher));
        assertEquals(hunter.userId(), members.get(session, hunter.id()).userId());
        // A session without break or fake jokers has no such rule.
        long free = running(SETTINGS);
        GameMember carla = bound(free, "player");
        setup.account(free, plan(free, "hunter").id(), watcher);
        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", watcher, carla.trackerId());
        assertStatus(409, () -> grant(free, carla, GameJokerRepository.FAKE_PING, 1));
    }


    @Test
    void aBreakPlannedBeyondTheAllocationProtectsTheSessionUntilItStarts() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        var rule = new GameAccessRule(transactions);
        var direct = new GameAccessRule.Change(List.of(new long[] {hunter.userId(), anna.trackerId()}), List.of(),
                java.util.Map.of(), java.util.Map.of());
        // No break joker is granted: the session has no rule yet.
        rule.check(direct);

        var plan = jokers.planBreak(session, anna.id(), null, null, true, "Operator");
        assertTrue(plan.overAllocated());
        // The held reservation protects the session: new hunter access to the tracker is refused.
        assertStatus(422, () -> rule.check(direct));
        int watcher = user();
        int outer = group();
        watched(session, outer);
        execute("INSERT INTO tc_user_group (userid, groupid) VALUES (?, ?)", watcher, outer);
        assertStatus(409, () -> setup.add(session, "hunter", "Watcher", (long) watcher));

        // Access granted behind the server's back keeps the break from starting.
        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", hunter.userId(), anna.trackerId());
        // The server's break timer waits with the refusal and starts the break once the access is gone.
        breakTick(session);
        assertEquals(GameState.WAITING, state.breaks(session).getFirst().state());
        var waiting = publisher.events.stream().filter(event -> event.category().equals(GameEvent.BREAK))
                .map(GameEvent::data).toList().getLast();
        assertEquals(GameBreakEvents.REFUSED, waiting.get("reason").asText());
        assertTrue(waiting.get("detail").asText().startsWith("The break cannot start"));
        execute("DELETE FROM tc_user_device WHERE userid = ?", hunter.userId());
        breakTick(session);
        assertEquals(GameState.ACTIVE, state.breaks(session).getFirst().state());
        assertStatus(422, () -> rule.check(direct));
        assertReconciled(session);
    }

    @Test
    void retiringASpeedhuntTargetEndsItsRunAndTheRequestsOnIt() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        GameMember ben = bound(session, "player");
        GameMember hunter = bound(session, "hunter");
        grant(session, null, GameJokerRepository.SPEEDHUNT, 1);
        grant(session, ben, GameJokerRepository.BREAK, 1);
        apply(session, ping(anna, 1, GameState.REAL));
        var onAnna = hunt(hunter, GameRequest.STATIC_PING, anna);
        assertStatus(409, () -> submit(ben, GameRequest.BREAK, null));
        publisher.clear();

        setup.retire(session, anna.id());
        var run = state.runs(session).getFirst().run();
        assertFalse(run.active());
        assertEquals(GameState.TERMINATED, run.outcome());
        assertEquals(GameMemberService.RETIRED, run.reason());
        assertEquals(GameRequest.EXPIRED, requests.operatorList(session, false, 0).stream()
                .filter(item -> item.id() == onAnna.id()).findFirst().orElseThrow().status());
        assertFalse(publisher.topic(GamePublisher.SPEEDHUNT_HISTORY).isEmpty());
        // Nothing waits for the retired target: another participant's break may start again.
        assertEquals(GameRequest.PENDING, submit(ben, GameRequest.BREAK, null).status());
        assertStatus(409, () -> apply(session, new GameOperation.RunEnded(anna.id(), GameState.TERMINATED, "late")));
        assertReconciled(session);
    }

    @Test
    void aFormerAccountNoLongerActsForTheMember() throws Exception {
        long session = running(SETTINGS);
        GameMember anna = bound(session, "player");
        grant(session, anna, GameJokerRepository.HUNTER_POSITIONS, 2);
        grant(session, anna, GameJokerRepository.BREAK, 1);
        var open = submit(anna, GameRequest.HUNTER_POSITIONS, null);
        var plan = submit(anna, GameRequest.BREAK, "{\"startsAt\": \"" + clock.instant().plusSeconds(7200) + "\"}");
        succeed(session, plan.id());
        long reservation = jokers.own(anna).reservations().stream()
                .filter(item -> GameJokerRepository.BREAK.equals(item.type())).findFirst().orElseThrow().id();

        // The account was resolved to Anna before somebody else played the member; its writes then find no membership.
        GameMember former = anna;
        GameMember rebound = setup.person(session, anna.id(), (long) user());
        assertStatus(403, () -> submit(former, GameRequest.HUNTER_POSITIONS, null));
        assertStatus(403, () -> requests.cancel(former, open.id()));
        assertStatus(403, () -> jokers.cancel(former, reservation));
        assertEquals(GameRequest.PENDING, submit(rebound, GameRequest.HUNTER_POSITIONS, null).status());
        assertReconciled(session);
    }
}
