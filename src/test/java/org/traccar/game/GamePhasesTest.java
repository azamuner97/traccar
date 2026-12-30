package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Opening, closing and opening again, and who plays whom meanwhile ({@link GamePhaseService}). */
public abstract class GamePhasesTest extends GameCastTestBase {

    protected static final long EPOCH = 7;

    private GameStatusService statuses;
    private GameExecutionService execution;
    private GamePlayingFieldService fields;

    @Override
    protected void createServices() throws Exception {
        super.createServices();
        statuses = new GameStatusService(transactions);
        execution = new GameExecutionService(transactions,
                new GameControllerService(transactions, 30, 5, null, publisher), publisher);
        fields = new GamePlayingFieldService(transactions, publisher);
    }

    @AfterEach
    void markers() throws Exception {
        assertMarkers();
        execute("UPDATE tc_game_session_state SET state = 'stopped', runningkey = NULL WHERE runningkey = 1");
        execute("DELETE FROM tc_game_playing_fields");
        publisher.clear();
        settlePushes();
    }

    protected JsonNode refused(int expected, Executable call) {
        WebApplicationException error = assertThrows(WebApplicationException.class, call);
        assertEquals(expected, error.getResponse().getStatus(), error.getMessage());
        return mapper.valueToTree(error.getResponse().getEntity());
    }

    private String events(long session) throws Exception {
        return String.join(",", publisher.events.stream().filter(event -> event.gameSessionId() == session)
                .map(event -> event.data().get("type").asText()).toList());
    }

    private void grant(long session, long member) throws Exception {
        jokers.change(session, new GameJokerService.Change(member, GameJokerRepository.BREAK, 1, 600, null),
                "Operator");
    }

    @Test
    void aSessionOpensClosesAndOpensAgain() throws Exception {
        Cast cast = cast();
        assertEquals("prepared", sessions.get(cast.session).phase());
        assertNull(sessions.get(cast.session).openedAt());
        assertStatus(409, () -> phases.close(cast.session, operator));
        assertStatus(404, () -> phases.open(-1, operator));
        assertMarkers();
        publisher.clear();

        long revision = revision(cast.session);
        var opened = phases.open(cast.session, operator);
        assertEquals("open", opened.phase());
        assertEquals(T0, opened.openedAt());
        assertNull(opened.closedAt());
        assertEquals(revision + 1, opened.revision());
        assertEquals("sessionOpened", events(cast.session));
        assertEquals(List.of(GamePublisher.STATUS, GamePublisher.DRAWINGS), publisher.accountTopics);
        assertEquals(EVERYBODY.size(), publisher.accounts.getFirst().size());
        assertEquals(1, publisher.access.size());
        assertEquals(List.of(GameSessionService.SESSIONS_INVALIDATION), publisher.operatorTopics);
        assertMarkers();
        assertEquals("Anna", statuses.status(cast.account("Anna")).displayName());

        // Again changes nothing and tells nobody.
        publisher.clear();
        assertEquals(opened, phases.open(cast.session, operator));
        assertTrue(publisher.events.isEmpty() && publisher.accounts.isEmpty() && publisher.access.isEmpty());

        clock.advance(Duration.ofHours(1));
        var closed = phases.close(cast.session, operator);
        assertEquals("closed", closed.phase());
        assertEquals(T0, closed.openedAt());
        assertEquals(T0.plusSeconds(3600), closed.closedAt());
        assertEquals("sessionClosed", events(cast.session));
        assertEquals(EVERYBODY.size(), publisher.accounts.getFirst().size());
        assertMarkers();
        publisher.clear();
        assertEquals(closed, phases.close(cast.session, operator));
        assertTrue(publisher.events.isEmpty());
        // Closing is no unbinding.
        assertEquals(cast.account("Anna"), members.get(cast.session, cast.members.get("Anna")).userId());

        clock.advance(Duration.ofHours(1));
        var again = phases.open(cast.session, operator);
        assertEquals(T0, again.openedAt());
        assertNull(again.closedAt());
        var listed = sessions.list().stream().filter(item -> item.id() == cast.session).findFirst().orElseThrow();
        assertEquals("open", listed.phase());
        assertEquals(T0, listed.openedAt());
        assertEquals("Anna", statuses.status(cast.account("Anna")).displayName());
    }

    @Test
    void aGameRunsOnlyInAnOpenSession() throws Exception {
        Cast cast = cast();
        lease(prepared("{}"), EPOCH);
        stopGame(cast.session);
        execute("UPDATE tc_game_session_state SET state = 'stopped', runningkey = NULL");
        execute("UPDATE tc_game_controller SET userid = ?, instanceid = ?", operator, UUID.randomUUID().toString());
        Executable start = () -> execution.change(cast.session, GameExecutionService.RUNNING, operator, EPOCH);
        GameResetService resets = new GameResetService(transactions, new GameProximityService(transactions, publisher),
                publisher);

        assertStatus(409, start);
        phases.open(cast.session, operator);
        execution.change(cast.session, GameExecutionService.RUNNING, operator, EPOCH);
        assertStatus(409, () -> phases.close(cast.session, operator));
        assertEquals("open", sessions.get(cast.session).phase());
        execution.change(cast.session, GameExecutionService.STOPPED, operator, EPOCH);
        phases.close(cast.session, operator);
        assertStatus(409, start);
        assertStatus(409, () -> resets.reset(cast.session, UUID.randomUUID().toString(), operator));
        phases.open(cast.session, operator);
        resets.reset(cast.session, UUID.randomUUID().toString(), operator);
        assertEquals(EVERYBODY.size(), number("SELECT COUNT(*) FROM tc_game_member_accounts WHERE gamesessionid = ?"
                + " AND unboundat IS NULL", cast.session));
    }

    @Test
    void anAccountTakesPartInOneOpenSession() throws Exception {
        Cast first = cast();
        execute("UPDATE tc_users SET name = 'Anna A' WHERE id = ?", first.account("Anna"));
        execute("UPDATE tc_users SET name = 'Hugo H' WHERE id = ?", first.account("Hugo"));
        // Planned in two sessions.
        Cast second = new Cast(Map.of("Anna", first.accounts.get("Anna"), "Hugo", first.accounts.get("Hugo")));
        phases.open(first.session, operator);

        JsonNode answer = refused(409, () -> phases.open(second.session, operator));
        assertEquals("peopleInOtherSession", answer.get("code").asText());
        assertTrue(answer.get("message").asText().contains("Anna A"));
        assertFalse(answer.get("messageDe").asText().isEmpty());
        String name = sessions.get(first.session).name();
        assertEquals(json("[{\"name\": \"Anna A\", \"sessionName\": \"" + name + "\"},"
                + " {\"name\": \"Hugo H\", \"sessionName\": \"" + name + "\"}]"), answer.get("people"));
        assertEquals("prepared", sessions.get(second.session).phase());
        assertEquals(List.of(), second.links("Ben"));
        assertEquals("Anna", statuses.status(first.account("Anna")).displayName());
        assertEquals(first.session, statuses.status(first.account("Anna")).gameSessionId());
        assertMarkers();

        // The same when a binding of an open session would bring somebody from another one.
        phases.close(first.session, operator);
        phases.open(second.session, operator);
        assertEquals(second.session, statuses.status(first.account("Anna")).gameSessionId());
        Cast third = openCast();
        answer = refused(409, () -> members.bindAccount(third.session, third.members.get("Ben"),
                first.account("Anna")));
        assertEquals("peopleInOtherSession", answer.get("code").asText());
        assertEquals("Anna A", answer.path("people").path(0).path("name").asText());
        assertEquals(third.account("Ben"), members.get(third.session, third.members.get("Ben")).userId());
        assertStatus(409, () -> phases.open(first.session, operator));
        phases.close(second.session, operator);
        phases.open(first.session, operator);
    }

    @Test
    void nobodyLearnsOfASessionThatIsNotOpen() throws Exception {
        Cast cast = cast();
        long anna = cast.account("Anna");
        // The answer is exactly the one for somebody who is in no session at all.
        JsonNode stranger = refused(403, () -> statuses.status(user()));
        assertEquals("noGame", stranger.get("code").asText());
        assertEquals(3, stranger.size());
        assertEquals(stranger, refused(403, () -> statuses.status(anna)));
        assertTrue(members.find(anna).isEmpty());
        assertStatus(403, () -> statuses.speedhuntHistory(anna));

        // Jokers are granted without a word.
        grant(cast.session, cast.members.get("Anna"));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_push_outbox WHERE gamesessionid = ?", cast.session));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_notifications WHERE gamesessionid = ?", cast.session));
        assertTrue(publisher.accounts.isEmpty());

        phases.open(cast.session, operator);
        grant(cast.session, cast.members.get("Anna"));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_push_outbox WHERE gamesessionid = ?", cast.session));

        // Closed: the status says which game is over, until the account takes part in another one.
        clock.advance(Duration.ofHours(1));
        phases.close(cast.session, operator);
        JsonNode closed = refused(403, () -> statuses.status(anna));
        assertEquals("closed", closed.get("code").asText());
        assertEquals(sessions.get(cast.session).name(), closed.get("sessionName").asText());
        assertEquals(T0.plusSeconds(3600), Instant.parse(closed.get("closedAt").asText()));
        assertTrue(closed.get("messageDe").asText().endsWith("ist vorbei"));
        assertStatus(403, () -> statuses.speedhuntHistory(anna));
        grant(cast.session, cast.members.get("Anna"));
        assertEquals(1, number("SELECT COUNT(*) FROM tc_game_push_outbox WHERE gamesessionid = ?", cast.session));
        Cast next = new Cast(Map.of("Anna", (int) anna));
        assertEquals("closed", refused(403, () -> statuses.status(anna)).get("code").asText());
        phases.open(next.session, operator);
        assertEquals(next.session, statuses.status(anna).gameSessionId());
        phases.close(next.session, operator);
        assertEquals(sessions.get(next.session).name(),
                refused(403, () -> statuses.status(anna)).get("sessionName").asText());
        // A person who left an open session is in none.
        phases.open(next.session, operator);
        members.unbindAccount(next.session, next.members.get("Anna"));
        assertEquals(stranger, refused(403, () -> statuses.status(anna)));
    }

    @Test
    void theHistoryNamesWhoPlayedWhomAndWhen() throws Exception {
        Cast cast = cast();
        long ben = cast.members.get("Ben");
        execute("UPDATE tc_users SET name = 'First' WHERE id = ?", cast.account("Ben"));
        int second = user();
        execute("UPDATE tc_users SET name = 'Second' WHERE id = ?", second);
        members.unbindAccount(cast.session, ben);
        members.bindAccount(cast.session, ben, cast.account("Ben"));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_member_accounts WHERE memberid = ?", ben));

        phases.open(cast.session, operator);
        clock.advance(Duration.ofMinutes(1));
        members.bindAccount(cast.session, ben, second);
        assertMarkers();
        clock.advance(Duration.ofMinutes(1));
        phases.close(cast.session, operator);
        clock.advance(Duration.ofMinutes(1));
        phases.open(cast.session, operator);
        clock.advance(Duration.ofMinutes(1));
        members.retire(cast.session, ben);
        assertMarkers();
        phases.close(cast.session, operator);
        phases.open(cast.session, operator);

        List<String> rows = transactions.read(transaction -> transaction.list("SELECT accountname, boundat, unboundat"
                + " FROM tc_game_member_accounts WHERE memberid = ? ORDER BY id", row -> row.getString(1) + " "
                        + Duration.between(T0, GameTime.get(row, "boundat")).toMinutes() + "-"
                        + Duration.between(T0, GameTime.get(row, "unboundat")).toMinutes(), ben));
        assertEquals(List.of("First 0-1", "Second 1-2", "Second 3-4"), rows);
        // The name stays when the account is deleted.
        execute("DELETE FROM tc_users WHERE id = ?", second);
        assertEquals(2, number("SELECT COUNT(*) FROM tc_game_member_accounts WHERE memberid = ? AND userid IS NULL"
                + " AND accountname = 'Second'", ben));
    }

    @Test
    void anAccountDeletedInTraccarLeavesNoOpenHistoryRowAtTheNextChange() throws Exception {
        Cast cast = openCast();
        execute("DELETE FROM tc_users WHERE id = ?", cast.account("Ben"));
        members.bindAccount(cast.session, cast.members.get("Ben"), user());
        assertMarkers();
    }

    @Test
    void spectatorsComeAndGoLikeEverybody() throws Exception {
        Cast cast = openCast();
        assertEquals(2, statuses.status(cast.account("Sue")).number());
        assertEquals(4, ((GameStatus.SpectatorView) statuses.status(cast.account("Sue")).status()).participants()
                .size());
        members.retire(cast.session, cast.members.get("Sam"));
        assertEquals(List.of(), cast.links("Sam"));
        assertEquals("noGame", refused(403, () -> statuses.status(cast.account("Sam"))).get("code").asText());
        assertEquals(3, cast.links("Sue").size());
        assertEquals(3, members.plan(cast.session, "spectator", null, "Third").number());
    }

    @Test
    void aRetiredMemberKeepsItsTrackerWithoutDisturbingOthers() throws Exception {
        Cast cast = openCast();
        long field = polygon("Field " + UUID.randomUUID(), 47);
        fields.update(cast.session, field, new GamePlayingFieldService.Input(0L, List.of("player"), List.of(), null,
                null, null, null, null), "Operator");
        fields.changeState(cast.session, field, new GamePlayingFieldService.StateInput(1L, "active"), "Operator");
        long tracker = cast.devices.get("Anna");
        String linked = "SELECT COUNT(*) FROM tc_device_geofence WHERE deviceid = ?";
        assertEquals(1, number(linked, tracker));

        members.retire(cast.session, cast.members.get("Anna"));
        assertEquals(tracker, members.get(cast.session, cast.members.get("Anna")).trackerId());
        // It is not checked against the fields, is nobody's status, and cannot be given to anybody else.
        assertEquals(0, number(linked, tracker));
        assertEquals(3, ((GameStatus.SpectatorView) statuses.status(cast.account("Sam")).status()).participants()
                .size());
        assertStatus(409, () -> members.bindTracker(cast.session, cast.members.get("Ben"), tracker));
        long renewed = members.plan(cast.session, "player", null, "Anna again").id();
        members.bindAccount(cast.session, renewed, cast.account("Anna"));
        long replacement = device();
        members.bindTracker(cast.session, renewed, replacement);
        assertEquals(replacement, statuses.status(cast.account("Anna")).trackerId());
        assertEquals(1, number(linked, replacement));
        fields.changeState(cast.session, field, new GamePlayingFieldService.StateInput(2L, "hidden"), "Operator");
        fields.changeState(cast.session, field, new GamePlayingFieldService.StateInput(3L, "active"), "Operator");
        assertEquals(0, number(linked, tracker));
        // In another session the tracker is free.
        Cast other = cast();
        members.bindTracker(other.session, other.members.get("Anna"), tracker);
    }

    @Test
    void whatFellDueBeforeTheOpeningHappensAtTheOpening() throws Exception {
        Cast cast = cast();
        long field = polygon("Field " + UUID.randomUUID(), 47);
        fields.update(cast.session, field, new GamePlayingFieldService.Input(0L, List.of("player"), List.of("hunter"),
                T0.plusSeconds(60).toString(), T0.plusSeconds(120).toString(), null, null, null), "Operator");
        var runner = new GamePlayingFieldRunner(transactions, publisher);
        clock.advance(Duration.ofMinutes(5));
        assertEquals(List.of(), transactions.read(transaction ->
                GamePlayingFieldRepository.due(transaction, clock.instant())));
        runner.run(cast.session);
        String state = "SELECT state FROM tc_game_playing_fields WHERE geofenceid = ?";
        assertEquals("hidden", text(state, field));

        phases.open(cast.session, operator);
        assertEquals("active", text(state, field));
        // Players, hunters and spectators.
        String viewers = "SELECT COUNT(*) FROM tc_user_geofence WHERE geofenceid = ?";
        assertEquals(6, number(viewers, field));
        assertEquals(2, number("SELECT COUNT(*) FROM tc_device_geofence WHERE geofenceid = ?", field));
        assertEquals(6, publisher.geofences.stream().flatMap(item -> item.links().stream())
                .filter(link -> link.owner() == org.traccar.model.User.class && link.added()).count());

        phases.close(cast.session, operator);
        assertEquals("active", text(state, field));
        assertEquals(0, number(viewers, field));
        phases.open(cast.session, operator);
        assertEquals(6, number(viewers, field));
    }

    @Test
    void closingEndsProximityAndDeletingAnOpenSessionWithdrawsIt() throws Exception {
        Cast cast = openCast();
        execute("INSERT INTO tc_game_proximity_state (gamesessionid, revision, contenthash, updatedat)"
                + " VALUES (?, 5, 'hash', ?)", cast.session, T0);
        execute("INSERT INTO tc_game_proximity_grants (gamesessionid, recipientmemberid, targetmemberid, episodeid,"
                + " userid, deviceid, expiresat, phase) VALUES (?, ?, ?, 'e', ?, ?, ?, 'close')", cast.session,
                cast.members.get("Anna"), cast.members.get("Ben"), cast.account("Anna"), cast.devices.get("Ben"),
                T0.plusSeconds(600));
        phases.close(cast.session, operator);
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_proximity_grants WHERE gamesessionid = ?",
                cast.session));

        phases.open(cast.session, operator);
        publisher.clear();
        sessions.delete(cast.session);
        assertEquals(EVERYBODY.size(), publisher.accounts.getFirst().size());
        for (String name : EVERYBODY) {
            assertEquals(List.of(), cast.links(name));
        }
        assertEquals("noGame", refused(403, () -> statuses.status(cast.account("Anna"))).get("code").asText());
    }

    /** Both lock the account before the member rows, so the opening waits and goes on without the person. */
    @Test
    void aPersonIsDeletedWhileTheSessionOpensAgain() throws Exception {
        Cast cast = openCast();
        phases.close(cast.session, operator);
        long ben = cast.account("Ben");
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var opening = transactions.write(transaction -> {
                assertTrue(GameMemberRepository.lockUser(transaction, ben));
                var result = executor.submit(() -> phases.open(cast.session, operator));
                Thread.sleep(500);
                assertFalse(result.isDone());
                transaction.update("DELETE FROM tc_users WHERE id = ?", ben);
                return result;
            });
            assertEquals("open", opening.get(10, java.util.concurrent.TimeUnit.SECONDS).phase());
        }
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_session_members WHERE id = ? AND openuserid IS NOT NULL",
                cast.members.get("Ben")));
    }

}
