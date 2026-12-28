package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.traccar.schedule.TaskGameExecution;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The hunter proximity joker on the server (hunter-proximity-joker-plan.md §4.4, §5): starts by request
 * ({@code hunterProximityStarted}) and by an operator, also beyond the allocation; one on per member, an expired row
 * that does not block a new start; the end at the deadline by {@link GameHunterProximityRunner}, with a catch, a
 * retirement and an operator's stop (no refund); the refusal while the game is stopped; {@code watching} and
 * {@code pausedReason}; that holders and spectators see it and hunters never do (status and invalidations); and the
 * hunter proximity alert types. Runs on H2 ({@link GameHunterProximityH2Test}) and MySQL
 * ({@link GameHunterProximityMySqlTest}).
 */
public abstract class GameHunterProximityTest extends GameTestBase {

    private static final long EPOCH = 51;
    private static final String SETTINGS = "{\"hunter_proximity_duration_minutes\": 15,"
            + " \"hunter_proximity_radius_m\": 150}";
    private static final ObjectMapper JSON = new ObjectMapper();

    private GameJokerService jokers;
    private GameRequestService requests;
    private GameEffectsService effects;
    private GameStatusService status;
    private GameNotificationService notifications;

    @Override
    protected Set<GameBindingHook> hooks() {
        return Set.of(new GamePlanInvalidation(publisher), new GameAccessRule(transactions));
    }

    @Override
    protected void createServices() throws Exception {
        jokers = new GameJokerService(transactions, publisher);
        requests = new GameRequestService(transactions, mapper, publisher);
        effects = effectsService();
        status = new GameStatusService(transactions);
        notifications = new GameNotificationService(transactions, publisher);
    }

    @AfterEach
    void reset() throws Exception {
        scheduler.shutdown();
        execute("UPDATE tc_game_session_state SET state = 'stopped', runningkey = NULL WHERE runningkey = 1");
        publisher.clear();
    }

    // Fixture -----------------------------------------------------------------------------------------------

    /** Anna (player, two 15-minute jokers), Ben (player, none), Sue (supporter), a hunter and the spectator. */
    private record Game(long session, GameMember anna, GameMember ben, GameMember sue, GameMember hunter,
                        GameMember spectator) {
    }

    private Game game() throws Exception {
        long session = session(SETTINGS);
        GameMember anna = bound(session, GameMember.PLAYER);
        GameMember ben = bound(session, GameMember.PLAYER);
        GameMember sue = bound(session, GameMember.SUPPORTER);
        GameMember hunter = bound(session, GameMember.HUNTER);
        GameMember spectator = bound(session, GameMember.SPECTATOR);
        jokers.change(session, new GameJokerService.Change(anna.id(), GameJokerRepository.HUNTER_PROXIMITY, 2, null,
                null), "Operator");
        lease(session, EPOCH);
        publisher.clear();
        return new Game(session, anna, ben, sue, hunter, spectator);
    }

    private GameEffectsService.Outcome tool(Game game, List<GameRequestService.Completion> completions,
                                            GameOperation... operations) throws Exception {
        return effects.apply(game.session(), EPOCH, new GameEffectsService.Delivery("delivery-" + UUID.randomUUID(),
                List.of(operations), null, null, null, null, completions, null));
    }

    private GameRequest submit(GameMember member, String parameters) throws Exception {
        return requests.submit(member, new GameRequestService.Submission(GameRequest.HUNTER_PROXIMITY, null, null,
                parameters == null ? null : json(parameters)));
    }

    /** A request approved and carried out by the Tool with its start: the joker's ID. */
    private long byRequest(Game game, GameMember member) throws Exception {
        GameRequest request = submit(member, null);
        requests.claim(game.session(), request.id(), EPOCH);
        return tool(game, List.of(new GameRequestService.Completion(request.id(), GameRequest.SUCCEEDED, null,
                null)), new GameOperation.HunterProximityStarted(request.id())).operations().getFirst().id();
    }

    private GameState.HunterProximity row(Game game, long id) throws Exception {
        return transactions.read(transaction -> GameHunterProximityRepository.find(transaction, game.session(), id)
                .orElseThrow());
    }

    private GameJokerService.Inventory inventory(GameMember member, int durationSeconds) throws Exception {
        return jokers.own(member).inventories().stream()
                .filter(item -> item.type().equals(GameJokerRepository.HUNTER_PROXIMITY)
                        && Integer.valueOf(durationSeconds).equals(item.durationSeconds()))
                .findFirst().orElseThrow();
    }

    private List<JsonNode> events(long id) {
        return publisher.events.stream().filter(event -> event.category().equals(GameEvent.HUNTER_PROXIMITY)
                && event.data().path("hunterProximityId").asLong() == id).map(GameEvent::data).toList();
    }

    private GameStatus.HunterProximity own(GameMember member) throws Exception {
        return ((GameStatus.PlayerView) status.status(member.userId()).status()).hunterProximity();
    }

    /** The members told about status changes; fails on an invalidation for every member (hunters included). */
    private Set<Long> statusRecipients() {
        Set<Long> result = new java.util.TreeSet<>();
        for (GamePublisher.Invalidation invalidation : publisher.topic(GamePublisher.STATUS)) {
            assertNotNull(invalidation.members(), "a status invalidation reaches the hunters");
            result.addAll(invalidation.members());
        }
        return result;
    }

    private void noLease() throws Exception {
        execute("UPDATE tc_game_controller SET expiresat = ? WHERE id = 1", clock.instant().minusSeconds(1));
    }

    /** The member's monitoring row reporting {@code location}; none for null. */
    private void monitoring(Game game, GameMember member, String location) throws Exception {
        execute("DELETE FROM tc_game_monitoring_members WHERE gamesessionid = ? AND memberid = ?", game.session(),
                member.id());
        if (location == null) {
            return;
        }
        execute("INSERT INTO tc_game_monitoring_members (gamesessionid, memberid, location, lastfixat, expiresat)"
                + " VALUES (?, ?, ?, ?, ?)", game.session(), member.id(), location, clock.instant(),
                clock.instant().plusSeconds(600));
    }

    // Starts ------------------------------------------------------------------------------------------------

    @Test
    void aRequestStartsTheJokerForItsDurationAndOnlyTheHolderAndSpectatorsAreTold() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        long revision = memberRevision(anna.id());
        GameRequest request = submit(anna, null);
        assertEquals(900, request.parameters().get("durationSeconds").asInt());
        assertEquals(1, inventory(anna, 900).reserved());
        requests.claim(game.session(), request.id(), EPOCH);
        publisher.clear();
        GameEffectsService.Outcome outcome = tool(game, List.of(new GameRequestService.Completion(request.id(),
                GameRequest.SUCCEEDED, null, null)), new GameOperation.HunterProximityStarted(request.id()));
        GameOperations.Result result = outcome.operations().getFirst();
        assertEquals("hunterProximityStarted", result.operation());
        assertEquals(GameState.ACTIVE, result.status());
        GameState.HunterProximity row = row(game, result.id());
        assertEquals(GameState.ACTIVE, row.state());
        assertEquals(T0, row.startedAt());
        assertEquals(T0.plusSeconds(900), row.deadline());
        assertEquals(request.id(), row.requestId());
        assertNotNull(row.reservationId());
        assertEquals(1, inventory(anna, 900).used());
        assertEquals(1, inventory(anna, 900).available());
        // Hunters observe nothing: no member revision, no status or joker invalidation for them.
        assertEquals(revision, memberRevision(anna.id()));
        assertEquals(Set.of(anna.id(), game.spectator().id()), statusRecipients());
        assertEquals(List.of(Set.of(anna.id())), publisher.topic(GamePublisher.JOKERS).stream()
                .map(GamePublisher.Invalidation::members).toList());
        JsonNode event = events(row.id()).getFirst();
        assertEquals(GameHunterProximityEvents.STARTED, event.get("type").asText());
        assertEquals(anna.id(), event.get("memberId").asLong());
        assertEquals(anna.displayName(), event.get("displayName").asText());
        assertEquals(anna.trackerId(), event.get("trackerId").asLong());
        assertEquals(T0.toString(), event.get("startedAt").asText());
        assertEquals(T0.plusSeconds(900).toString(), event.get("deadline").asText());
        assertEquals(900, event.get("durationSeconds").asInt());
        assertEquals(request.id(), event.get("requestId").asLong());
        assertEquals(row.reservationId(), event.get("reservationId").asLong());
        assertFalse(event.get("overAllocated").asBoolean());
        // The holder's and the operators' views.
        GameJokerService.OwnHunterProximity own = jokers.own(anna).hunterProximity();
        assertEquals(row.id(), own.id());
        assertEquals(T0.plusSeconds(900), own.deadline());
        GameJokerService.HunterProximity overview = jokers.overview(game.session()).hunterProximity().getFirst();
        assertEquals(request.id(), overview.requestId());
        assertEquals(GameState.ACTIVE, overview.state());
        assertNull(jokers.own(game.ben()).hunterProximity());
        // A second start of the same request, in a later delivery, is refused.
        assertStatus(400, () -> tool(game, null, new GameOperation.HunterProximityStarted(request.id())));
        assertEquals(List.of(), reconcile(game.session()));
    }

    @Test
    void aRequestStartsItsJokerInTheDeliveryThatCompletesIt() throws Exception {
        Game game = game();
        GameRequest request = submit(game.anna(), null);
        requests.claim(game.session(), request.id(), EPOCH);
        List<GameRequestService.Completion> success = List.of(new GameRequestService.Completion(request.id(),
                GameRequest.SUCCEEDED, null, null));
        // A success without the start is refused: the joker would be used without starting.
        assertStatus(400, () -> tool(game, success));
        // A start in a delivery that does not complete the request is refused too.
        assertStatus(400, () -> tool(game, null, new GameOperation.HunterProximityStarted(request.id())));
        assertEquals(GameRequest.EXECUTING, requests.list(game.anna(), 0).getFirst().status());
        assertEquals(1, inventory(game.anna(), 900).reserved());
        assertEquals(List.of(), jokers.overview(game.session()).hunterProximity());
        // Together they start it; a duplicate start in the same delivery answers 409.
        assertStatus(409, () -> tool(game, success, new GameOperation.HunterProximityStarted(request.id()),
                new GameOperation.HunterProximityStarted(request.id())));
        tool(game, success, new GameOperation.HunterProximityStarted(request.id()));
        assertEquals(1, inventory(game.anna(), 900).used());
        assertEquals(GameState.ACTIVE, jokers.overview(game.session()).hunterProximity().getFirst().state());
        assertEquals(List.of(), reconcile(game.session()));
    }

    @Test
    void aMemberWithoutATrackerGetsNoJoker() throws Exception {
        Game game = game();
        GameMember sue = members.unbindTracker(game.session(), game.sue().id());
        assertNull(sue.trackerId());
        jokers.change(game.session(), new GameJokerService.Change(sue.id(), GameJokerRepository.HUNTER_PROXIMITY, 1,
                null, null), "Operator");
        // Requests: every joker request of a member without a tracker is refused before its type is looked at.
        assertStatus(403, () -> submit(sue, null));
        assertStatus(409, () -> jokers.startHunterProximity(game.session(), sue.id(), null, false, "Operator"));
        assertStatus(409, () -> jokers.startHunterProximity(game.session(), sue.id(), null, true, "Operator"));
        assertEquals(1, inventory(sue, 900).available(), "nothing was used or reserved");
    }

    /** Writes the settings document {@code gameSettings} at the session's current settings revision. */
    private void settings(Game game, String gameSettings) throws Exception {
        GameSessionService.Settings current = sessions.get(game.session()).settings();
        sessions.updateSettings(game.session(), current.revision(), current.schemaVersion(),
                json("{\"game_settings\": " + gameSettings + "}"));
    }

    @Test
    void theRadiusCannotBeClearedWhileJokersAreHeldReservedOrOn() throws Exception {
        Game game = game();
        String cleared = "{\"hunter_proximity_duration_minutes\": 15, \"hunter_proximity_radius_m\": \"\"}";
        // Anna holds two available jokers: neither a blank nor a missing radius is accepted.
        assertEquals(GameJokerService.RADIUS_IN_USE, assertThrows(jakarta.ws.rs.WebApplicationException.class,
                () -> settings(game, cleared)).getMessage());
        assertStatus(409, () -> settings(game, "{}"));
        // Another radius is fine.
        settings(game, "{\"hunter_proximity_duration_minutes\": 15, \"hunter_proximity_radius_m\": 200}");
        // One reserved by a request and one on.
        submit(game.anna(), null);
        long on = jokers.startHunterProximity(game.session(), game.anna().id(), null, false, "Operator").id();
        assertEquals(200, own(game.anna()).radiusMeters());
        assertStatus(409, () -> settings(game, cleared));
        execute("UPDATE tc_game_joker_reservations SET status = 'released' WHERE gamesessionid = ? AND status ="
                + " 'reserved'", game.session());
        assertStatus(409, () -> settings(game, cleared));
        jokers.stopHunterProximity(game.session(), on, "Operator");
        assertStatus(409, () -> settings(game, cleared));
        // Revoked: nothing is held, reserved or on any more.
        jokers.change(game.session(), new GameJokerService.Change(game.anna().id(),
                GameJokerRepository.HUNTER_PROXIMITY, -1, 900, null), "Operator");
        settings(game, cleared);
        assertNull(GameSettings.of(sessions.get(game.session()).settings().settings()).hunterProximityRadiusMeters());
    }

    @Test
    void anOperatorStartsTheJokerAlsoBeyondTheAllocation() throws Exception {
        Game game = game();
        GameMember ben = game.ben();
        assertStatus(409, () -> jokers.startHunterProximity(game.session(), ben.id(), null, false, "Operator"));
        GameJokerService.HunterProximity started = jokers.startHunterProximity(game.session(), ben.id(), null, true,
                "Operator");
        assertEquals(900, started.durationSeconds());
        assertTrue(started.overAllocated());
        assertNull(started.requestId());
        assertEquals(T0.plusSeconds(900), started.deadline());
        assertEquals(1, inventory(ben, 900).overAllocated());
        assertTrue(events(started.id()).getFirst().get("overAllocated").asBoolean());
        jokers.stopHunterProximity(game.session(), started.id(), "Operator");
        // Beyond the allocation, any duration from 1 s to 24 h.
        GameJokerService.HunterProximity custom = jokers.startHunterProximity(game.session(), ben.id(), 300, true,
                "Operator");
        assertEquals(T0.plusSeconds(300), custom.deadline());
        assertStatus(400, () -> jokers.startHunterProximity(game.session(), game.sue().id(), 0, true, "Operator"));
        assertStatus(400, () -> jokers.startHunterProximity(game.session(), game.hunter().id(), null, true,
                "Operator"));
        // Within the allocation: Anna's 15-minute joker.
        GameJokerService.HunterProximity anna = jokers.startHunterProximity(game.session(), game.anna().id(), null,
                false, "Operator");
        assertFalse(anna.overAllocated());
        assertEquals(1, inventory(game.anna(), 900).used());
        assertEquals(List.of(), reconcile(game.session()));
    }

    @Test
    void oneJokerIsOnPerMemberAndAnExpiredRowDoesNotBlockTheNext() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        long first = byRequest(game, anna);
        assertStatus(409, () -> submit(anna, null));
        assertEquals(GameRequestService.HUNTER_PROXIMITY_ON.english(), assertThrows(
                jakarta.ws.rs.WebApplicationException.class, () -> submit(anna, null)).getMessage());
        assertStatus(409, () -> jokers.startHunterProximity(game.session(), anna.id(), null, true, "Operator"));

        // No runner runs: the row is past its deadline but still marked active.
        clock.advance(Duration.ofSeconds(900));
        assertEquals(GameState.ACTIVE, row(game, first).state());
        assertNull(jokers.own(anna).hunterProximity());
        assertFalse(own(anna).active());
        GameJokerService.HunterProximity shown = jokers.overview(game.session()).hunterProximity().getFirst();
        assertEquals(GameState.ENDED, shown.state());
        assertEquals(GameHunterProximityRepository.DEADLINE, shown.endReason());
        assertEquals(T0.plusSeconds(900), shown.endedAt());
        // A stop of an expired joker answers 409.
        assertStatus(409, () -> jokers.stopHunterProximity(game.session(), first, "Operator"));

        publisher.clear();
        long second = byRequest(game, anna);
        GameState.HunterProximity ended = row(game, first);
        assertEquals(GameState.ENDED, ended.state());
        assertEquals(GameHunterProximityRepository.DEADLINE, ended.endReason());
        assertEquals(T0.plusSeconds(900), ended.endedAt());
        assertEquals(List.of("ended"), events(first).stream().map(data -> data.get("type").asText()).toList());
        assertEquals(GameState.ACTIVE, row(game, second).state());
        assertEquals(2, jokers.overview(game.session()).hunterProximity().size());
        assertEquals(second, jokers.overview(game.session()).hunterProximity().getFirst().id(), "newest first");
        // Ended jokers leave the overview after an hour.
        jokers.stopHunterProximity(game.session(), second, "Operator");
        clock.advance(Duration.ofMinutes(61));
        assertEquals(List.of(), jokers.overview(game.session()).hunterProximity());
    }

    // Ends --------------------------------------------------------------------------------------------------

    @Test
    void theRunnerEndsTheJokerAtItsDeadlineWithoutTheLease() throws Exception {
        Game game = game();
        long id = byRequest(game, game.anna());
        noLease();
        new TaskGameExecution(transactions, scheduler, List.of(new GameHunterProximityRunner(transactions,
                publisher))).schedule(null);
        publisher.clear();
        scheduler.advance(Duration.ofSeconds(899));
        assertEquals(GameState.ACTIVE, row(game, id).state());
        scheduler.advance(Duration.ofSeconds(1));
        GameState.HunterProximity ended = row(game, id);
        assertEquals(GameState.ENDED, ended.state());
        assertEquals(GameHunterProximityRepository.DEADLINE, ended.endReason());
        assertEquals(T0.plusSeconds(900), ended.endedAt());
        JsonNode event = events(id).getFirst();
        assertEquals(GameHunterProximityEvents.ENDED, event.get("type").asText());
        assertEquals(GameHunterProximityRepository.DEADLINE, event.get("endReason").asText());
        assertEquals(Set.of(game.anna().id(), game.spectator().id()), statusRecipients());
        scheduler.advance(Duration.ofSeconds(5));
        assertEquals(1, events(id).size(), "ended once");
        // The used joker stays used.
        assertEquals(1, inventory(game.anna(), 900).used());
    }

    @Test
    void aCatchAndARetirementEndTheJoker() throws Exception {
        Game game = game();
        long annas = byRequest(game, game.anna());
        GameJokerService.HunterProximity bens = jokers.startHunterProximity(game.session(), game.ben().id(), null,
                true, "Operator");
        tool(game, null, new GameOperation.Catch(game.anna().id(), "Hunter"));
        assertEquals(GameHunterProximityRepository.CAUGHT, row(game, annas).endReason());
        assertEquals(GameHunterProximityRepository.CAUGHT, events(annas).getLast().get("endReason").asText());
        // A caught member starts none.
        assertStatus(409, () -> jokers.startHunterProximity(game.session(), game.anna().id(), null, true,
                "Operator"));
        members.retire(game.session(), game.ben().id());
        GameState.HunterProximity retired = row(game, bens.id());
        assertEquals(GameState.ENDED, retired.state());
        assertEquals(GameHunterProximityRepository.RETIRED, retired.endReason());
        assertEquals(GameHunterProximityRepository.RETIRED, events(bens.id()).getLast().get("endReason").asText());
        assertEquals(List.of(), reconcile(game.session()));
    }

    @Test
    void anOperatorStopsTheJokerWithoutARefund() throws Exception {
        Game game = game();
        long id = byRequest(game, game.anna());
        clock.advance(Duration.ofSeconds(60));
        publisher.clear();
        GameJokerService.HunterProximity stopped = jokers.stopHunterProximity(game.session(), id, "Operator");
        assertEquals(GameState.ENDED, stopped.state());
        assertEquals(GameHunterProximityRepository.STOPPED, stopped.endReason());
        assertEquals(T0.plusSeconds(60), stopped.endedAt());
        assertEquals(1, inventory(game.anna(), 900).used());
        assertEquals(1, inventory(game.anna(), 900).available());
        assertEquals(Set.of(game.anna().id(), game.spectator().id()), statusRecipients());
        assertEquals(GameHunterProximityRepository.STOPPED, events(id).getLast().get("endReason").asText());
        assertStatus(409, () -> jokers.stopHunterProximity(game.session(), id, "Operator"));
        assertStatus(404, () -> jokers.stopHunterProximity(game.session(), id + 1000, "Operator"));
        assertFalse(own(game.anna()).active());
    }

    @Test
    void anOperatorChangesTheLengthFromItsStartAndTheRunnerEndsItAtTheNewDeadline() throws Exception {
        Game game = game();
        long id = byRequest(game, game.anna());
        new TaskGameExecution(transactions, scheduler, List.of(new GameHunterProximityRunner(transactions,
                publisher))).schedule(null);
        scheduler.advance(Duration.ofSeconds(60));
        publisher.clear();
        GameJokerService.HunterProximity longer = jokers.changeHunterProximityDuration(game.session(), id, 1800,
                "Operator");
        assertEquals(GameState.ACTIVE, longer.state());
        assertEquals(T0.plusSeconds(1800), longer.deadline());
        assertEquals(1800, longer.durationSeconds());
        // The holder and the spectators are told, never the hunters; the accounting stays.
        assertEquals(Set.of(game.anna().id(), game.spectator().id()), statusRecipients());
        assertEquals(T0.plusSeconds(1800).toString(), own(game.anna()).endsAt());
        assertEquals(1, inventory(game.anna(), 900).used());
        assertEquals(1, inventory(game.anna(), 900).available());
        JsonNode event = events(id).getLast();
        assertEquals(GameHunterProximityEvents.DURATION_CHANGED, event.get("type").asText());
        assertEquals(1800, event.get("durationSeconds").asInt());
        assertEquals(900, event.get("previousDurationSeconds").asInt());
        assertEquals(T0.plusSeconds(1800).toString(), event.get("deadline").asText());
        assertEquals(T0.plusSeconds(900).toString(), event.get("previousDeadline").asText());
        assertEquals("Operator", event.get("actor").asText());
        scheduler.advance(Duration.ofSeconds(900));
        assertEquals(GameState.ACTIVE, row(game, id).state(), "the old deadline passed without an end");
        // Shorter: never into the past (stop it instead); then it ends at the new deadline.
        assertStatus(409, () -> jokers.changeHunterProximityDuration(game.session(), id, 960, "Operator"));
        assertStatus(400, () -> jokers.changeHunterProximityDuration(game.session(), id, 0, "Operator"));
        assertStatus(400, () -> jokers.changeHunterProximityDuration(game.session(), id, null, "Operator"));
        assertStatus(404, () -> jokers.changeHunterProximityDuration(game.session(), id + 1000, 1200,
                "Operator"));
        jokers.changeHunterProximityDuration(game.session(), id, 1200, "Operator");
        scheduler.advance(Duration.ofSeconds(239));
        assertEquals(GameState.ACTIVE, row(game, id).state());
        scheduler.advance(Duration.ofSeconds(1));
        GameState.HunterProximity ended = row(game, id);
        assertEquals(GameState.ENDED, ended.state());
        assertEquals(GameHunterProximityRepository.DEADLINE, ended.endReason());
        assertEquals(T0.plusSeconds(1200), ended.endedAt());
        assertStatus(409, () -> jokers.changeHunterProximityDuration(game.session(), id, 3600, "Operator"));
        assertEquals(1, inventory(game.anna(), 900).used());
        assertEquals(List.of(), reconcile(game.session()));
    }

    @Test
    void noJokerStartsWhileTheGameIsStopped() throws Exception {
        Game game = game();
        GameRequest request = submit(game.anna(), null);
        requests.claim(game.session(), request.id(), EPOCH);
        stopGame(game.session());
        assertEquals(GameExecutionService.NOT_RUNNING, assertThrows(jakarta.ws.rs.WebApplicationException.class,
                () -> tool(game, List.of(new GameRequestService.Completion(request.id(), GameRequest.SUCCEEDED, null,
                        null)), new GameOperation.HunterProximityStarted(request.id()))).getMessage());
        assertStatus(409, () -> jokers.startHunterProximity(game.session(), game.anna().id(), null, true,
                "Operator"));
        assertStatus(409, () -> submit(game.sue(), null));
        assertEquals(List.of(), jokers.overview(game.session()).hunterProximity());
    }

    @Test
    void requestsNeedAnAvailableJokerOfTheirDuration() throws Exception {
        Game game = game();
        // Ben holds none: a request never goes beyond the allocation.
        assertStatus(409, () -> submit(game.ben(), null));
        jokers.change(game.session(), new GameJokerService.Change(game.anna().id(),
                GameJokerRepository.HUNTER_PROXIMITY, 1, 600, null), "Operator");
        assertStatus(409, () -> submit(game.anna(), null));
        assertStatus(409, () -> submit(game.anna(), "{\"durationSeconds\": 1200}"));
        assertStatus(400, () -> submit(game.anna(), "{\"durationSeconds\": 0}"));
        assertEquals(600, submit(game.anna(), "{\"durationSeconds\": 600}").parameters().get("durationSeconds")
                .asInt());
        assertStatus(403, () -> submit(game.hunter(), null));
    }

    // Status ------------------------------------------------------------------------------------------------

    @Test
    void watchingPausesForAStoppedGameAMissingControllerAndAMissingLocation() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        GameStatus.HunterProximity none = own(anna);
        assertEquals("{\"active\":false}", JSON.writeValueAsString(none));
        assertEquals(List.of(), ((GameStatus.SpectatorView) status.status(game.spectator().userId()).status())
                .hunterProximity());

        byRequest(game, anna);
        GameStatus.HunterProximity on = own(anna);
        assertTrue(on.active());
        assertEquals(T0.toString(), on.startedAt());
        assertEquals(T0.plusSeconds(900).toString(), on.endsAt());
        assertEquals(150, on.radiusMeters());
        assertTrue(on.watching());
        assertNull(on.pausedReason());
        assertFalse(JSON.writeValueAsString(on).contains("pausedReason"));
        GameStatus.MemberHunterProximity watched = ((GameStatus.SpectatorView) status.status(
                game.spectator().userId()).status()).hunterProximity().getFirst();
        assertEquals(anna.id(), watched.memberId());
        assertTrue(watched.watching());
        assertEquals(150, watched.radiusMeters());

        // An old location keeps being watched; only a missing one pauses.
        monitoring(game, anna, GameProximityService.STALE);
        assertTrue(own(anna).watching());
        assertNull(own(anna).pausedReason());
        assertEquals("own", own(anna).outdated());
        monitoring(game, anna, GameProximityService.MISSING);
        assertEquals("ownGps", own(anna).pausedReason());
        assertFalse(own(anna).watching());
        assertNull(own(anna).outdated());
        monitoring(game, anna, null);
        assertTrue(own(anna).watching());
        assertNull(own(anna).outdated());
        monitoring(game, anna, GameProximityService.MISSING);
        noLease();
        assertEquals("noController", own(anna).pausedReason());
        assertFalse(((GameStatus.SpectatorView) status.status(game.spectator().userId()).status())
                .hunterProximity().getFirst().watching());
        stopGame(game.session());
        assertEquals("gameStopped", own(anna).pausedReason());
        assertTrue(own(anna).active(), "the deadline is absolute");
        // A Tool's monitoring row that expired no longer pauses it.
        lease(game.session(), EPOCH);
        clock.advance(Duration.ofSeconds(601));
        assertTrue(own(anna).watching());
        clock.advance(Duration.ofSeconds(300));
        assertFalse(own(anna).active());
    }

    @Test
    void huntersNeverSeeTheJoker() throws Exception {
        Game game = game();
        GameStatus.Status before = status.status(game.hunter().userId());
        byRequest(game, game.anna());
        GameStatus.Status after = status.status(game.hunter().userId());
        assertEquals(before.hash(), after.hash());
        assertFalse(JSON.writeValueAsString(after).contains("hunterProximity"));
        assertFalse(JSON.writeValueAsString(jokers.pool(game.session())).contains("hunterProximity"));
        // Other players see nothing either.
        assertFalse(own(game.ben()).active());
    }

    @Test
    void everyChangeOfControlReachesTheHoldersAndSpectators() throws Exception {
        Game game = game();
        byRequest(game, game.anna());
        Set<Long> told = Set.of(game.anna().id(), game.spectator().id());
        GameControllerService controller = new GameControllerService(transactions, 30, 5, null, publisher);
        // The lease that survived a restart ends.
        publisher.clear();
        assertTrue(controller.endAfterRestart());
        assertEquals(told, statusRecipients());
        assertEquals("noController", own(game.anna()).pausedReason());
        // Acquired.
        int tool = user();
        publisher.clear();
        long epoch = controller.acquire(tool, "instance-" + UUID.randomUUID(), "Tool").lease().epoch();
        assertEquals(told, statusRecipients());
        assertTrue(own(game.anna()).watching());
        // Its expiry recorded.
        noLease();
        publisher.clear();
        assertTrue(controller.recordExpiry());
        assertEquals(told, statusRecipients());
        // Acquired again and released.
        epoch = controller.acquire(tool, "instance-" + UUID.randomUUID(), "Tool").lease().epoch();
        publisher.clear();
        controller.release(tool, epoch);
        assertEquals(told, statusRecipients());
        assertEquals("noController", own(game.anna()).pausedReason());
        // Without a joker on, nobody is told.
        jokers.stopHunterProximity(game.session(), jokers.overview(game.session()).hunterProximity().getFirst().id(),
                "Operator");
        controller.acquire(tool, "instance-" + UUID.randomUUID(), "Tool");
        publisher.clear();
        noLease();
        assertTrue(controller.recordExpiry());
        assertEquals(Set.of(), statusRecipients());
    }

    // Hunters inside (§15.2) -------------------------------------------------------------------------------------

    /** A monitoring row of {@code member} until {@code expires} that counts the hunters inside, and nothing else. */
    private static GameProximityService.MemberInput inside(GameMember member, Instant expires, Integer count,
                                                           Instant since) {
        return row(member, null, expires, count, since, count == null ? null : false);
    }

    /** A watched holder's row: the location state, the count and whether a hunter's location is old. */
    private static GameProximityService.MemberInput row(GameMember member, String location, Instant expires,
                                                        Integer count, Instant since, Boolean huntersOutdated) {
        return new GameProximityService.MemberInput(member.id(), null, null, location, null, expires.toString(),
                count, since == null ? null : since.toString(), huntersOutdated);
    }

    /** Publishes the monitoring rows as the Tool's next proximity revision. */
    private void publish(Game game, GameProximityService.MemberInput... rows) throws Exception {
        GameProximityService proximity = new GameProximityService(transactions, publisher);
        proximity.replace(game.session(), proximity.snapshot(game.session()).revision(), List.of(), List.of(),
                List.of(rows));
    }

    private GameStatus.SpectatorView spectator(Game game) throws Exception {
        return (GameStatus.SpectatorView) status.status(game.spectator().userId()).status();
    }

    @Test
    void monitoringRowsCountHuntersInsideWithTheirRules() throws Exception {
        Game game = game();
        Instant lease = T0.plusSeconds(120);
        Instant since = T0.minusSeconds(10);
        for (var invalid : List.of(inside(game.anna(), lease, -1, null), inside(game.anna(), lease, 1001, since),
                inside(game.anna(), lease, 2, null), inside(game.anna(), lease, 0, since),
                inside(game.anna(), lease, null, since))) {
            assertStatus(400, () -> publish(game, invalid));
        }
        assertStatus(400, () -> publish(game, new GameProximityService.MemberInput(game.anna().id(), null, null, null,
                null, lease.toString(), 1, "2026-01-15T12:59:00+01:00", false)));
        // huntersOutdated belongs to a count: required with one, refused without.
        for (var invalid : List.of(row(game.anna(), null, lease, 0, null, null),
                row(game.anna(), null, lease, 2, since, null),
                row(game.anna(), GameProximityService.STALE, lease, null, null, false),
                row(game.anna(), GameProximityService.STALE, lease, null, null, true))) {
            assertStatus(400, () -> publish(game, invalid));
        }
        // Neither outside nor a location state, but a count: a watched holder inside the playing field.
        publish(game, inside(game.anna(), lease, 0, null), inside(game.ben(), lease, 1000, since),
                new GameProximityService.MemberInput(game.sue().id(), T0.toString(), null, null, null,
                        lease.toString(), null, null, null));
        var rows = new GameProximityService(transactions, publisher).snapshot(game.session()).members();
        assertEquals(List.of(0, 1000), rows.stream().filter(row -> row.huntersInside() != null)
                .map(GameProximityService.Member::huntersInside).toList());
        assertEquals(since, rows.stream().filter(row -> row.memberId() == game.ben().id()).findFirst().orElseThrow()
                .huntersInsideSince());
        assertEquals(java.util.Arrays.asList(false, false, null),
                rows.stream().map(GameProximityService.Member::huntersOutdated).toList());
        // The flag is part of the content: the same rows change nothing, a changed flag is a new revision.
        GameProximityService proximity = new GameProximityService(transactions, publisher);
        long revision = proximity.snapshot(game.session()).revision();
        var same = List.of(inside(game.ben(), lease, 1, since));
        var flagged = List.of(row(game.ben(), null, lease, 1, since, true));
        assertEquals(revision + 1, proximity.replace(game.session(), revision, List.of(), List.of(), same)
                .revision());
        assertEquals(revision + 1, proximity.replace(game.session(), revision + 1, List.of(), List.of(), same)
                .revision());
        assertEquals(revision + 2, proximity.replace(game.session(), revision + 1, List.of(), List.of(), flagged)
                .revision());
        assertStatus(409, () -> proximity.replace(game.session(), revision + 1, List.of(), List.of(), same));
        assertTrue(proximity.snapshot(game.session()).members().getFirst().huntersOutdated());
        publish(game, inside(game.ben(), lease, 1, since),
                new GameProximityService.MemberInput(game.sue().id(), T0.toString(), null, null, null,
                        lease.toString(), null, null, null));
        // A row that only counts hunters is no monitoring state.
        assertNull(((GameStatus.PlayerView) status.status(game.anna().userId()).status()).monitoring());
        assertEquals(List.of(game.sue().id()), spectator(game).monitoring().stream()
                .map(GameStatus.MemberMonitoring::memberId).toList());
        // Without a joker on, nobody sees a count.
        assertFalse(own(game.ben()).active());
        assertNull(own(game.ben()).huntersInside());
        new GameProximityService(transactions, publisher).reset(game.session());
    }

    @Test
    void huntersInsideShowOnlyWhileTheJokerIsWatched() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        byRequest(game, anna);
        GameStatus.Status hunterBefore = status.status(game.hunter().userId());
        Instant lease = T0.plusSeconds(120);
        Instant since = T0.minusSeconds(10);

        // No row, or a row without a count: left out.
        assertNull(own(anna).huntersInside());
        publish(game, new GameProximityService.MemberInput(anna.id(), T0.toString(), null, null, null,
                lease.toString(), null, null, null));
        assertNull(own(anna).huntersInside());
        assertFalse(JSON.writeValueAsString(own(anna)).contains("hunters"));

        // Above 0: the count and since when, for the holder and the spectators.
        publisher.clear();
        publish(game, inside(anna, lease, 2, since));
        assertEquals(Set.of(anna.id(), game.spectator().id()), statusRecipients());
        assertEquals(2, own(anna).huntersInside());
        assertEquals(since.toString(), own(anna).huntersInsideSince());
        GameStatus.MemberHunterProximity watched = spectator(game).hunterProximity().getFirst();
        assertEquals(2, watched.huntersInside());
        assertEquals(since.toString(), watched.huntersInsideSince());

        // A change of only the count, or only its time, tells the holder and the spectators, never hunters.
        for (var row : List.of(inside(anna, lease, 1, since), inside(anna, lease, 1, since.plusSeconds(5)))) {
            publisher.clear();
            publish(game, row);
            assertEquals(Set.of(anna.id(), game.spectator().id()), statusRecipients());
        }
        // A lease renewal changes nothing they see.
        publisher.clear();
        publish(game, inside(anna, lease.plusSeconds(30), 1, since.plusSeconds(5)));
        assertEquals(Set.of(), statusRecipients());

        // 0: the count without a time.
        publish(game, inside(anna, lease, 0, null));
        assertEquals(0, own(anna).huntersInside());
        assertNull(own(anna).huntersInsideSince());
        assertFalse(JSON.writeValueAsString(own(anna)).contains("huntersInsideSince"));
        assertEquals(0, spectator(game).hunterProximity().getFirst().huntersInside());

        // Paused: left out, whatever the row says.
        publish(game, inside(anna, lease, 3, since));
        noLease();
        assertEquals("noController", own(anna).pausedReason());
        assertNull(own(anna).huntersInside());
        assertNull(spectator(game).hunterProximity().getFirst().huntersInside());
        lease(game.session(), EPOCH);
        assertEquals(3, own(anna).huntersInside());

        // Hunters never see any of it.
        GameStatus.Status hunterAfter = status.status(game.hunter().userId());
        assertEquals(hunterBefore.hash(), hunterAfter.hash());
        assertFalse(JSON.writeValueAsString(hunterAfter).contains("hunters"));

        // An expired row: left out.
        clock.advance(Duration.ofSeconds(120));
        assertTrue(own(anna).watching());
        assertNull(own(anna).huntersInside());
        assertNull(spectator(game).hunterProximity().getFirst().huntersInside());
        // The purge runs across sessions: leave nothing behind.
        new GameProximityService(transactions, publisher).reset(game.session());
    }

    @Test
    void outdatedNamesTheOldLocationsOfAWatchedJoker() throws Exception {
        Game game = game();
        GameMember anna = game.anna();
        byRequest(game, anna);
        GameStatus.Status hunterBefore = status.status(game.hunter().userId());
        Instant lease = T0.plusSeconds(120);
        publish(game, row(anna, null, lease, 0, null, false));
        assertNull(own(anna).outdated());
        assertNull(spectator(game).hunterProximity().getFirst().outdated());
        assertFalse(JSON.writeValueAsString(own(anna)).contains("outdated"));
        assertFalse(JSON.writeValueAsString(spectator(game).hunterProximity()).contains("outdated"));

        // Each change reaches the holder and the spectators, never hunters; a hunter's old location alone too.
        record Case(String location, boolean hunters, String outdated) {
        }
        for (var item : List.of(new Case(null, true, "hunters"), new Case(GameProximityService.STALE, true, "both"),
                new Case(GameProximityService.STALE, false, "own"), new Case(null, false, null))) {
            publisher.clear();
            publish(game, row(anna, item.location(), lease, 0, null, item.hunters()));
            assertEquals(Set.of(anna.id(), game.spectator().id()), statusRecipients());
            assertTrue(own(anna).watching());
            assertEquals(0, own(anna).huntersInside());
            assertEquals(item.outdated(), own(anna).outdated());
            assertEquals(item.outdated(), spectator(game).hunterProximity().getFirst().outdated());
        }

        // A holder's row without a count still says that their own location is old.
        publish(game, row(anna, GameProximityService.STALE, lease, null, null, null));
        assertEquals("own", own(anna).outdated());

        // Paused: left out, whatever the row says.
        publish(game, row(anna, GameProximityService.STALE, lease, 1, T0, true));
        noLease();
        assertNull(own(anna).outdated());
        assertNull(spectator(game).hunterProximity().getFirst().outdated());
        lease(game.session(), EPOCH);
        assertEquals("both", own(anna).outdated());
        publish(game, row(anna, GameProximityService.MISSING, lease, 0, null, true));
        assertEquals("ownGps", own(anna).pausedReason());
        assertNull(own(anna).outdated());
        assertNull(spectator(game).hunterProximity().getFirst().outdated());

        // Hunters never see any of it.
        publish(game, row(anna, GameProximityService.STALE, lease, 1, T0, true));
        GameStatus.Status hunterAfter = status.status(game.hunter().userId());
        assertEquals(hunterBefore.hash(), hunterAfter.hash());
        assertFalse(JSON.writeValueAsString(hunterAfter).contains("outdated"));
        // Others without the joker have no warning either.
        assertNull(own(game.ben()).outdated());
        // The purge runs across sessions: leave nothing behind.
        new GameProximityService(transactions, publisher).reset(game.session());
    }

    // Alerts ------------------------------------------------------------------------------------------------

    @Test
    void hunterProximityAlertsReachTheHolderOnly() throws Exception {
        Game game = game();
        String generation = notifications.initialize(game.session()).generation();
        for (String type : List.of(GameNotificationService.HUNTER_PROXIMITY_ENTER,
                GameNotificationService.HUNTER_PROXIMITY_CLEAR)) {
            for (GameMember holder : List.of(game.anna(), game.sue())) {
                assertTrue(notifications.create(game.session(), generation, alert(type, "user", holder.id(),
                        holder.id())).created());
            }
            assertStatus(400, () -> notifications.create(game.session(), generation, alert(type, "user",
                    game.hunter().id(), game.hunter().id())));
            assertStatus(400, () -> notifications.create(game.session(), generation, alert(type, "user",
                    game.spectator().id(), game.spectator().id())));
            assertStatus(400, () -> notifications.create(game.session(), generation, alert(type, "user",
                    game.anna().id(), game.ben().id())));
            assertStatus(400, () -> notifications.create(game.session(), generation, alert(type, "session", null,
                    null)));
            assertStatus(400, () -> notifications.create(game.session(), generation, alert(type, "nonHunters",
                    null, null)));
        }
    }

    private GameNotificationService.Alert alert(String type, String audience, Long recipient, Long source) {
        return new GameNotificationService.Alert("alert-" + UUID.randomUUID(), type, audience, T0.toString(),
                "Europe/Zurich", "Hunters are near", null, recipient, source);
    }

}
