package org.traccar.game;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.model.Device;
import org.traccar.model.Geofence;
import org.traccar.model.Group;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Date;
import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Who hears of a committed game change: {@link GameServerPublisher} resolves member invalidations to accounts from
 * member rows, keeps proximity circles to hunters and spectators, and never throws after a commit.
 */
public class GameServerPublisherTest {

    private final ConnectionManager connections = mock(ConnectionManager.class);
    private final CacheManager cache = mock(CacheManager.class);
    private final GamePushOutbox outbox = mock(GamePushOutbox.class);
    private DataSource source;
    private GameServerPublisher publisher;
    private long session;
    private long player;
    private long hunter;
    private long spectator;
    private long retired;
    private long playerMember;

    private long insert(String sql, Object... params) throws Exception {
        try (var connection = source.getConnection();
             var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            statement.executeUpdate();
            try (var keys = statement.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0;
            }
        }
    }

    private long account(String name) throws Exception {
        return insert("INSERT INTO tc_users (name, email) VALUES (?, ?)", name, name);
    }

    @BeforeEach
    void setup() throws Exception {
        source = GameSchemaFixture.model2();
        GameTransactions transactions = new GameTransactions(source);
        var sessions = new GameSessionService(transactions, new ObjectMapper());
        var members = new GameSetupFixture(transactions, new GameMemberService(transactions), GamePublisher.NONE);
        session = sessions.create("Publisher", 5, 5, JsonNodeFactory.instance.objectNode()).id();
        long other = sessions.create("Other", 5, 5, JsonNodeFactory.instance.objectNode()).id();
        for (long id : List.of(session, other)) {
            transactions.write(transaction -> transaction.update("UPDATE tc_game_sessions SET phase = 'open',"
                    + " openedat = createdat WHERE id = ?", id));
        }
        player = account("player");
        hunter = account("hunter");
        spectator = account("spectator");
        retired = account("retired");
        playerMember = members.plan(session, GameMember.PLAYER, "Player").id();
        members.account(session, playerMember, player);
        members.account(session, members.plan(session, GameMember.HUNTER, "Hunter").id(), hunter);
        members.account(session, members.plan(session, GameMember.SPECTATOR, "Spectator").id(), spectator);
        long leaving = members.plan(session, GameMember.SUPPORTER, "Leaving").id();
        members.account(session, leaving, retired);
        members.retire(session, leaving);
        members.plan(session, GameMember.PLAYER, "Without account");
        members.account(other, members.plan(other, GameMember.PLAYER, "Elsewhere").id(), account("elsewhere"));
        publisher = new GameServerPublisher(transactions, cache, connections, outbox);
    }

    @Test
    void sessionWideInvalidationsReachTheActiveMembersAccounts() {
        publisher.invalidate(new GamePublisher.Invalidation(session, GamePublisher.STATUS, null));
        verify(connections).updateGameUsers(true, Set.of(player, hunter, spectator), GamePublisher.STATUS);
    }

    @Test
    void proximityCirclesReachOnlyHuntersAndTheSpectator() {
        publisher.invalidate(new GamePublisher.Invalidation(session, GamePublisher.PROXIMITY, null));
        verify(connections).updateGameUsers(true, Set.of(hunter, spectator), GamePublisher.PROXIMITY);
        publisher.proximityAccess(session, Set.of(player));
        verify(connections).updateGameAccess(true, Set.of(player));
    }

    @Test
    void memberInvalidationsReachOnlyTheNamedMembers() {
        publisher.invalidate(new GamePublisher.Invalidation(session, GamePublisher.JOKERS, Set.of(playerMember)));
        verify(connections).updateGameUsers(true, Set.of(player), GamePublisher.JOKERS);
        publisher.invalidate(new GamePublisher.Invalidation(session, GamePublisher.JOKERS, Set.of(-1L)));
        verify(connections).updateGameUsers(true, Set.of(), GamePublisher.JOKERS);
        publisher.accounts(Set.of(retired), GamePublisher.STATUS);
        verify(connections).updateGameUsers(true, Set.of(retired), GamePublisher.STATUS);
        publisher.operators("game-controller");
        verify(connections).updateGameAdmin(true, "game-controller");
    }

    @Test
    void positionsAndPushesGoToCachesAndTheOutboxAndFailuresNeverEscape() {
        Position position = new Position();
        position.setDeviceId(7);
        publisher.positions(List.of(7L), List.of(position));
        verify(connections).updateDevice(eq(7L), eq(Device.STATUS_ONLINE), any(Date.class));
        verify(cache).updatePosition(position);
        verify(connections).updatePosition(true, position);
        publisher.pushes(List.of(3L));
        verify(outbox).dispatch(List.of(3L));

        doThrow(new IllegalStateException("socket")).when(connections).updateGameUsers(
                eq(true), anySet(), anyString());
        doThrow(new IllegalStateException("socket")).when(connections).updateDevice(
                anyLong(), anyString(), any(Date.class));
        publisher.invalidate(new GamePublisher.Invalidation(session, GamePublisher.STATUS, null));
        publisher.accounts(Set.of(player), GamePublisher.STATUS);
        publisher.positions(List.of(7L), List.of());
    }

    @Test
    void geofencesReachPositionProcessingAndEveryClientOnceAlsoAfterAFailure() throws Exception {
        doThrow(new IllegalStateException("cache")).when(cache).invalidateObject(
                true, Geofence.class, 4L, ObjectOperation.UPDATE);
        long shown = geofence("Shown");
        insert("INSERT INTO tc_user_geofence (userid, geofenceid) VALUES (?, ?)", player, shown);
        publisher.geofences(new GamePublisher.Geofences(Set.of(4L, 5L), Set.of(6L), List.of(
                new GamePublisher.GeofenceLink(User.class, player, shown, true),
                new GamePublisher.GeofenceLink(Device.class, 7, 4, false))));
        verify(cache).invalidateObject(true, Geofence.class, 5L, ObjectOperation.UPDATE);
        verify(cache).invalidateObject(true, Geofence.class, 6L, ObjectOperation.DELETE);
        verify(cache).invalidatePermission(true, User.class, player, Geofence.class, shown, true);
        verify(cache).invalidatePermission(true, Device.class, 7L, Geofence.class, 4L, false);
        verify(connections).invalidateObject(eq(true), eq(Geofence.class), anyLong(), eq(ObjectOperation.UPDATE));
    }

    @Test
    void aLinkIsToldAsItIsStoredWhenALaterChangeWasPublishedFirst() throws Exception {
        long zone = geofence("Zone");
        // A field was activated and hidden at once, and the activation is published last.
        publisher.geofences(new GamePublisher.Geofences(Set.of(), Set.of(), List.of(
                new GamePublisher.GeofenceLink(User.class, player, zone, true))));
        verify(cache).invalidatePermission(true, User.class, player, Geofence.class, zone, false);
    }

    @Test
    void aLinkIsToldAsItWasChangedWhenItCannotBeRead() throws Exception {
        DataSource broken = mock(DataSource.class);
        doThrow(new SQLException("no connection")).when(broken).getConnection();
        new GameServerPublisher(new GameTransactions(broken), cache, connections, outbox).geofences(
                new GamePublisher.Geofences(Set.of(), Set.of(), List.of(
                        new GamePublisher.GeofenceLink(Device.class, 7, 4, false))));
        verify(cache).invalidatePermission(true, Device.class, 7L, Geofence.class, 4L, false);
    }

    private long geofence(String name) throws Exception {
        return insert("INSERT INTO tc_geofences (name, area) VALUES (?, ?)", name, "POLYGON ((0 0, 0 1, 1 1, 0 0))");
    }

    @Test
    void nobodyIsToldOfASessionThatIsNotOpen() throws Exception {
        GameTransactions transactions = new GameTransactions(source);
        var members = new GameSetupFixture(transactions, new GameMemberService(transactions), GamePublisher.NONE);
        long prepared = new GameSessionService(transactions, new ObjectMapper()).create("Prepared", 5, 5,
                JsonNodeFactory.instance.objectNode()).id();
        long member = members.plan(prepared, GameMember.PLAYER, "Player").id();
        members.account(prepared, member, account("planned"));
        publisher.invalidate(new GamePublisher.Invalidation(prepared, GamePublisher.STATUS, null));
        publisher.invalidate(new GamePublisher.Invalidation(prepared, GamePublisher.STATUS, Set.of(member)));
        verify(connections, times(2)).updateGameUsers(true, Set.of(), GamePublisher.STATUS);
    }

    @Test
    void changedLinksReachTheCacheAndEachAccountOnce() throws Exception {
        long device = insert("INSERT INTO tc_devices (name, uniqueid) VALUES ('Copy', 'copy')");
        long group = insert("INSERT INTO tc_groups (name) VALUES ('Copies')");
        insert("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", player, device);
        // The notice of a removal that a later change has overtaken says what is stored.
        publisher.access(List.of(new GamePublisher.AccessLink(player, Device.class, device, false),
                new GamePublisher.AccessLink(hunter, Group.class, group, false),
                new GamePublisher.AccessLink(player, Group.class, group, false)));
        verify(cache).invalidatePermission(true, User.class, player, Device.class, device, true);
        verify(cache).invalidatePermission(true, User.class, hunter, Group.class, group, false);
        verify(cache).invalidatePermission(true, User.class, player, Group.class, group, false);
        verify(connections).updateGameAccess(true, Set.of(player, hunter));
    }

    @Test
    void changedDevicesAndGroupsReachTheCacheAndTheAccounts() throws Exception {
        publisher.resources(new GamePublisher.Resources(Set.of(7L), Set.of(8L), Set.of(9L), Set.of(10L)), Set.of(hunter));
        verify(cache).invalidateObject(true, Device.class, 7L, ObjectOperation.UPDATE);
        verify(cache).invalidateObject(true, Group.class, 8L, ObjectOperation.UPDATE);
        verify(cache).invalidateObject(true, Device.class, 9L, ObjectOperation.DELETE);
        verify(cache).invalidateObject(true, Group.class, 10L, ObjectOperation.DELETE);
        verify(connections).updateGameAccess(true, Set.of(hunter));
    }

}
