package org.traccar.game;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Runs the tests of the phases on a MySQL test server ({@link GameMySqlFixture}), and what needs its row locks. */
@EnabledIfEnvironmentVariable(named = GameMySqlFixture.URL, matches = ".*\\{database}.*")
public class GamePhasesMySqlTest extends GamePhasesTest {

    private final GameMySqlFixture mysql = new GameMySqlFixture();

    @Override
    protected DataSource database() throws Exception {
        return mysql.create();
    }

    @AfterAll
    void dropDatabases() throws Exception {
        mysql.dropAll();
    }

    /** The unique key decides: the slower opening waits for the faster one and is refused without names. */
    @Test
    void anOpeningWaitsForAnotherOneWithTheSamePerson() throws Exception {
        Cast first = cast();
        Cast second = new Cast(Map.of("Anna", first.accounts.get("Anna")));
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<Integer> slower = transactions.write(transaction -> {
                transaction.lockSession(first.session);
                transaction.update("UPDATE tc_game_sessions SET phase = 'open', openedat = ? WHERE id = ?", T0,
                        first.session);
                GameMemberAccounts.begin(transaction, first.session, first.members.get("Anna"),
                        first.account("Anna"));
                Future<Integer> result = executor.submit(() -> refused(409,
                        () -> phases.open(second.session, operator)).get("people").size());
                Thread.sleep(500);
                assertEquals(false, result.isDone());
                return result;
            });
            assertEquals(0, slower.get(10, TimeUnit.SECONDS));
        }
        assertEquals("prepared", sessions.get(second.session).phase());
        // Make the first session what its marker says, for the check after every test.
        members.unbindAccount(first.session, first.members.get("Anna"));
        sessions.delete(first.session);
    }

    @Test
    void ofTwoSessionsThatOpenAtTheSameMomentOneOpens() throws Exception {
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 8; round++) {
                Cast first = cast();
                // The same people in another order of members, so the order of the accounts matters.
                Cast second = new Cast(Map.of("Anna", first.accounts.get("Sue"), "Ben", first.accounts.get("Hugo"),
                        "Hera", first.accounts.get("Anna"), "Sue", first.accounts.get("Ben")));
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Integer>> results = new ArrayList<>();
                for (Cast cast : List.of(first, second)) {
                    results.add(executor.submit(() -> {
                        start.await();
                        try {
                            phases.open(cast.session, operator);
                            return 200;
                        } catch (jakarta.ws.rs.WebApplicationException error) {
                            return error.getResponse().getStatus();
                        }
                    }));
                }
                start.countDown();
                assertEquals(609, results.get(0).get(20, TimeUnit.SECONDS) + results.get(1).get(20,
                        TimeUnit.SECONDS));
                assertMarkers();
            }
        }
    }

}
