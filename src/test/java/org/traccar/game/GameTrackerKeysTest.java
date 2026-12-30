package org.traccar.game;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.util.HashedWheelTimer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.MainModule;
import org.traccar.Protocol;
import org.traccar.WrapperInboundHandler;
import org.traccar.WrapperOutboundHandler;
import org.traccar.broadcast.BroadcastService;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.database.CommandsManager;
import org.traccar.database.DeviceLookupService;
import org.traccar.database.MediaManager;
import org.traccar.database.NotificationManager;
import org.traccar.database.StatisticsManager;
import org.traccar.forward.NetworkForwarder;
import org.traccar.handler.network.NetworkForwarderHandler;
import org.traccar.handler.network.NetworkMessageHandler;
import org.traccar.handler.network.StandardLoggingHandler;
import org.traccar.model.Position;
import org.traccar.protocol.OsmAndProtocolDecoder;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.DatabaseStorage;
import org.traccar.storage.Storage;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Uploads with tracker keys: over real HTTP, through the handlers of the OsmAnd port, on real storage. */
abstract class GameTrackerKeysTest extends GameCastTestBase {

    private final HashedWheelTimer timer = new HashedWheelTimer();
    private final List<Position> received = new CopyOnWriteArrayList<>();
    private final List<String> output = new CopyOnWriteArrayList<>();
    private final CommandsManager commands = mock(CommandsManager.class);
    private final Handler logs = new Handler() {
        @Override
        public void publish(java.util.logging.LogRecord record) {
            output.add(record.getMessage() + " " + record.getThrown());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    private GameTrackerKeys keys;
    private Storage storage;
    private Config config;
    private ConnectionManager connections;
    private NioEventLoopGroup loop;
    private Channel server;
    private HttpClient client;
    private Cast cast;
    private volatile boolean lookupFails;
    private final List<Throwable> failures = new CopyOnWriteArrayList<>();

    @BeforeEach
    void listen() throws Exception {
        config = new Config();
        config.setString(Keys.DATABASE_REGISTER_UNKNOWN, "true");
        config.setString(Keys.DATABASE_REGISTER_UNKNOWN_REGEX, ".*");
        config.setString(Keys.WEB_SHOW_UNKNOWN_DEVICES, "true");
        config.setString(Keys.LOGGER_TEXT_PROTOCOL, "true");
        storage = new DatabaseStorage(config, source, MainModule.provideObjectMapper());
        var cache = new CacheManager(config, storage, mock(BroadcastService.class));
        connections = new ConnectionManager(config, cache, storage, mock(NotificationManager.class),
                mock(BroadcastService.class), new DeviceLookupService(config, storage, timer) {
                    @Override
                    public org.traccar.model.Device lookup(String[] uniqueIds) {
                        return lookupFails ? null : super.lookup(uniqueIds);
                    }
                },
                new GameMirrorDevices(source, MainModule.provideObjectMapper()));
        keys = new GameTrackerKeys(source);
        var forwarder = mock(NetworkForwarder.class);
        doAnswer(call -> output.add(new String((byte[]) call.getArgument(3), StandardCharsets.UTF_8)))
                .when(forwarder).forward(any(), anyInt(), anyBoolean(), any());

        loop = new NioEventLoopGroup(1);
        server = new ServerBootstrap().group(loop).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        var forwarding = new NetworkForwarderHandler(5055);
                        forwarding.setNetworkForwarder(forwarder);
                        var logging = new StandardLoggingHandler("osmand");
                        logging.setConfig(config);
                        logging.setConnectionManager(connections);
                        var decoder = new OsmAndProtocolDecoder(mock(Protocol.class));
                        decoder.setConfig(config);
                        decoder.setCacheManager(cache);
                        decoder.setConnectionManager(connections);
                        decoder.setStatisticsManager(mock(StatisticsManager.class));
                        decoder.setMediaManager(mock(MediaManager.class));
                        decoder.setCommandsManager(commands);
                        decoder.setTrackerKeys(keys);
                        channel.pipeline().addLast(forwarding, new NetworkMessageHandler(), logging,
                                new WrapperOutboundHandler(new HttpResponseEncoder()),
                                new WrapperInboundHandler(new HttpRequestDecoder()),
                                new WrapperInboundHandler(new HttpObjectAggregator(65535)), decoder,
                                new ChannelInboundHandlerAdapter() {
                                    @Override
                                    public void channelRead(ChannelHandlerContext context, Object message) {
                                        if (message instanceof Position position) {
                                            received.add(position);
                                        }
                                    }

                                    @Override
                                    public void exceptionCaught(ChannelHandlerContext context, Throwable error) {
                                        failures.add(error);
                                        context.close();
                                    }
                                });
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        clearInvocations(commands);
        received.clear();
        lookupFails = false;
        output.clear();
        Logger.getLogger("").addHandler(logs);
        Logger.getLogger("org.traccar").setLevel(Level.ALL);
        cast = openCast();
    }

    @AfterEach
    void stop() throws Exception {
        Logger.getLogger("").removeHandler(logs);
        Logger.getLogger("org.traccar").setLevel(null);
        client.close();
        server.close().sync();
        loop.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
    }

    @AfterAll
    void stopTimer() {
        timer.stop();
    }

    // Helpers -----------------------------------------------------------------------------------------------

    private String key(String name, String phone) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(cast.session);
            return GameTrackerKeys.create(transaction, cast.members.get(name), phone);
        });
    }

    private int post(String type, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + ((InetSocketAddress) server.localAddress()).getPort() + "/"))
                .header("Content-Type", type).timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        // What the handlers do after the answer is done when the loop has run another task.
        loop.submit(() -> { }).sync();
        return status;
    }

    private int form(String id, Instant time) throws Exception {
        return post("application/x-www-form-urlencoded",
                "id=" + id + "&lat=47.1&lon=8.5&timestamp=" + time.getEpochSecond());
    }

    private int json(String id, Instant time) throws Exception {
        return post("application/json", "{\"device_id\":\"" + id + "\",\"location\":{\"timestamp\":\"" + time
                + "\",\"coords\":{\"latitude\":47.1,\"longitude\":8.5,\"speed\":1,\"heading\":2,\"accuracy\":3,"
                + "\"altitude\":4}}}");
    }

    /** Uploads both ways; whether the positions arrived at this person's tracker, or at nobody's. */
    private boolean counts(String name, String key, Instant time) throws Exception {
        received.clear();
        assertEquals(200, form(key, time));
        assertEquals(200, json(key, time));
        if (received.isEmpty()) {
            return false;
        }
        assertEquals(List.of(cast.devices.get(name), cast.devices.get(name)),
                received.stream().map(Position::getDeviceId).toList());
        return true;
    }

    private String online(String name) throws Exception {
        return text("SELECT TRIM(status) FROM tc_devices WHERE id = ?", cast.devices.get(name));
    }

    /** Adds a new member to the cast. */
    private void take(String name, GameMember member) {
        cast.members.put(name, member.id());
        cast.devices.put(name, member.trackerId());
    }

    private String uniqueId(String name) throws Exception {
        return text("SELECT uniqueid FROM tc_devices WHERE id = ?", cast.devices.get(name));
    }

    private void assertSecret(String... secrets) {
        assertTrue(output.stream().anyMatch(line -> line.contains("****")));
        for (String secret : secrets) {
            String hex = io.netty.buffer.ByteBufUtil.hexDump(secret.getBytes(StandardCharsets.US_ASCII));
            for (String line : output) {
                assertFalse(line.contains(secret.substring(4)) || line.contains(hex.substring(8)), line);
            }
        }
    }

    // Uploads -----------------------------------------------------------------------------------------------

    @Test
    void aKeyIsASecretThatTheDatabaseDoesNotKnow() throws Exception {
        String key = key("Anna", "phone-1");
        assertTrue(key.matches("mhk_[A-Za-z0-9_-]{43}"), key.length() + " characters");
        assertNotEquals(key, key("Ben", "phone-2"));
        assertEquals(GameTrackerKeys.hash(key), text("SELECT keyhash FROM tc_game_tracker_keys WHERE memberid = ?",
                cast.members.get("Anna")));
    }

    @Test
    void theLimitsOfTheKeyAndOfTheSessionCount() throws Exception {
        clock.set(T0.plusMillis(60_700));
        String first = key("Anna", "phone-1");
        // The first key counts from the opening, because the clocks of phones differ.
        assertFalse(counts("Anna", first, T0.minusSeconds(1)));
        assertTrue(counts("Anna", first, T0));
        // No rule of its own for clocks that are ahead.
        assertTrue(counts("Anna", first, T0.plus(Duration.ofDays(1))));

        clock.set(T0.plusSeconds(120));
        String second = key("Anna", "phone-2");
        assertTrue(counts("Anna", first, T0.plusSeconds(120)));
        assertFalse(counts("Anna", first, T0.plusSeconds(121)));
        assertFalse(counts("Anna", second, T0.plusSeconds(119)));
        assertTrue(counts("Anna", second, T0.plusSeconds(120)));

        clock.set(T0.plusSeconds(180));
        phases.close(cast.session, operator);
        assertTrue(counts("Anna", first, T0.plusSeconds(100)));
        assertTrue(counts("Anna", second, T0.plusSeconds(180)));
        assertFalse(counts("Anna", second, T0.plusSeconds(181)));
        clock.set(T0.plusSeconds(240));
        phases.open(cast.session, operator);
        assertTrue(counts("Anna", second, T0.plusSeconds(240)));
        assertSecret(first, second);
    }

    @Test
    void aNewKeyOfTheSamePhoneTakesWhatThePhoneHasStored() throws Exception {
        clock.set(T0.plusSeconds(60));
        String other = key("Anna", "phone-1");
        clock.set(T0.plusSeconds(120));
        String old = key("Anna", "phone-2");
        clock.set(T0.plusSeconds(180));
        key("Anna", "phone-2");
        clock.set(T0.plusSeconds(240));
        String newest = key("Anna", "phone-2");
        assertTrue(counts("Anna", newest, T0.plusSeconds(120)));
        assertFalse(counts("Anna", newest, T0.plusSeconds(119)));
        assertTrue(counts("Anna", old, T0.plusSeconds(180)));
        assertFalse(counts("Anna", old, T0.plusSeconds(181)));
        assertTrue(counts("Anna", other, T0.plusSeconds(120)));

        // After a simulation the start is strict again.
        clock.set(T0.plusSeconds(300));
        String simulation = key("Anna", null);
        assertFalse(counts("Anna", simulation, T0.plusSeconds(299)));
        clock.set(T0.plusSeconds(360));
        assertFalse(counts("Anna", key("Anna", "phone-2"), T0.plusSeconds(359)));
    }

    /** The phone keeps its stored positions when its person becomes another member. */
    @Test
    void positionsOfTheFormerMemberNeverReachTheNewOne() throws Exception {
        String former = key("Ben", "phone-1");
        clock.set(T0.plusMillis(60_700));
        long account = cast.account("Ben");
        setup.retire(cast.session, cast.members.get("Ben"));
        take("New Ben", setup.add(cast.session, "hunter", "New Ben", account));
        clock.set(T0.plusSeconds(120));
        String key = key("New Ben", "phone-1");
        for (int second : List.of(0, 30, 59, 60)) {
            assertFalse(counts("New Ben", key, T0.plusSeconds(second)), second + " s");
            assertTrue(counts("Ben", former, T0.plusSeconds(second)), second + " s");
        }
        // Before the key was made, but as the new member.
        assertTrue(counts("New Ben", key, T0.plusSeconds(61)));

        // Somebody else on a member that had a key: strict.
        key("Anna", "phone-2");
        setup.person(cast.session, cast.members.get("Anna"), (long) user());
        clock.set(T0.plusSeconds(180));
        assertFalse(counts("Anna", key("Anna", "phone-3"), T0.plusSeconds(179)));
    }

    @Test
    void theFirstSimulationOfAPlaceholderStartsWithIt() throws Exception {
        clock.set(T0.plusSeconds(60));
        take("Place", setup.add(cast.session, "player", "Place", null));
        setup.person(cast.session, cast.members.get("Carl"), null);
        clock.set(T0.plusSeconds(120));
        String key = key("Place", null);
        assertTrue(counts("Place", key, T0.plusSeconds(60)));
        assertFalse(counts("Place", key, T0.plusSeconds(59)));
        // Nothing tells since when nobody plays Carl.
        assertFalse(counts("Carl", key("Carl", null), T0.plusSeconds(119)));
    }

    @Test
    void anUploadIsRepeatedWhenTheTrackerCannotBeLookedUp() throws Exception {
        String key = key("Anna", "phone-1");
        lookupFails = true;
        assertEquals(400, form(key, T0));
        assertEquals(400, json(key, T0));
        assertEquals(200, form(key, T0.minusSeconds(1)));
        assertTrue(received.isEmpty());
        assertNull(online("Anna"));
        lookupFails = false;
        assertTrue(counts("Anna", key, T0));
    }

    /** The ID of a tracker is no key: it is refused, also on the connection of its phone, which goes on. */
    @Test
    void uploadsWithTheIdOfATrackerAreRefused() throws Exception {
        String key = key("Anna", "phone-1");
        assertTrue(counts("Anna", key, T0));
        long devices = number("SELECT COUNT(*) FROM tc_devices");
        execute("UPDATE tc_devices SET status = NULL WHERE id = ?", cast.devices.get("Anna"));
        clearInvocations(commands);
        received.clear();
        output.clear();
        for (String name : List.of("Anna", "Hugo", "Anna>hunter")) {
            assertEquals(400, form(uniqueId(name), T0));
            assertEquals(404, json(uniqueId(name), T0));
            assertEquals(400, post("application/x-www-form-urlencoded", "notificationToken=stolen&id="
                    + uniqueId(name) + "&notificationToken=stolen"));
            assertNull(online(name));
        }
        assertTrue(received.isEmpty());
        assertEquals(devices, number("SELECT COUNT(*) FROM tc_devices"));
        verifyNoInteractions(commands);
        // The connection log names what was sent, as for every device; the refusal names only the number.
        List<String> refusals = output.stream().filter(line -> line.startsWith("Refused upload")).toList();
        assertEquals(9, refusals.size());
        assertTrue(refusals.getFirst().contains("game device " + cast.devices.get("Anna")), refusals.getFirst());
        assertNotNull(connections.getDeviceSession(cast.devices.get("Anna")));
        assertTrue(counts("Anna", key, T0.plusSeconds(1)));
        assertEquals("online", online("Anna"));
    }

    @Test
    void whatWasRecordedBeforeTheNewestResetIsDiscarded() throws Exception {
        String anna = key("Anna", "phone-1");
        Cast other = cast;
        cast = openCast();
        String elsewhere = key("Anna", "phone-2");
        Cast playing = cast;
        cast = other;

        var resets = new GameResetService(transactions, new GameProximityService(transactions, publisher), publisher);
        for (int second : List.of(60, 120)) {
            clock.set(T0.plusSeconds(second).plusMillis(700));
            resets.reset(cast.session, UUID.randomUUID().toString(), operator);
            execute("UPDATE tc_devices SET status = NULL WHERE id = ?", cast.devices.get("Anna"));
            assertFalse(counts("Anna", anna, T0.plusSeconds(second - 1)));
            assertNull(online("Anna"));
            assertTrue(counts("Anna", anna, T0.plusSeconds(second)));
        }
        // A key made after the reset takes what its phone stored since the reset, and nothing before.
        clock.set(T0.plusSeconds(180));
        String newer = key("Anna", "phone-1");
        assertFalse(counts("Anna", newer, T0.plusSeconds(119)));
        assertTrue(counts("Anna", newer, T0.plusSeconds(120)));
        // Another session was not reset.
        cast = playing;
        assertTrue(counts("Anna", elsewhere, T0));
    }

    /** It repeats the last location, so without one it would be stored as 0/0. */
    @Test
    void anUploadWithoutCoordinatesNeedsALastLocation() throws Exception {
        String key = key("Anna", "phone-1");
        long anna = cast.devices.get("Anna");
        var resets = new GameResetService(transactions, new GameProximityService(transactions, publisher), publisher);
        for (int second : List.of(0, 60)) {
            Instant now = T0.plusSeconds(second);
            clock.set(now);
            if (second > 0) {
                resets.reset(cast.session, UUID.randomUUID().toString(), operator);
            }
            execute("UPDATE tc_devices SET status = NULL WHERE id = ?", anna);
            assertEquals(List.of(), heartbeats(key, now));
            assertNull(online("Anna"));

            Position position = new Position("osmand");
            position.setDeviceId(anna);
            position.setServerTime(java.util.Date.from(now));
            position.setTime(java.util.Date.from(now));
            position.setLatitude(47);
            position.setId(storage.addObject(position, new org.traccar.storage.query.Request(
                    new org.traccar.storage.query.Columns.Exclude("id"))));
            execute("UPDATE tc_devices SET positionid = ? WHERE id = ?", position.getId(), anna);
            List<Position> repeated = heartbeats(key, now.plusSeconds(5));
            assertEquals(List.of(anna, anna), repeated.stream().map(Position::getDeviceId).toList());
            assertTrue(repeated.stream().allMatch(Position::getOutdated));
            assertEquals("online", online("Anna"));
            assertEquals(List.of(), heartbeats(key, now.minusSeconds(1)));
        }
        // An ordinary device is stored as before.
        received.clear();
        assertEquals(200, post("application/x-www-form-urlencoded", "id=" + text(
                "SELECT uniqueid FROM tc_devices WHERE id = ?", device()) + "&batt=50"));
        assertEquals(1, received.size());
    }

    /** Uploads the state of the phone without a location, in both ways; what arrived of it. */
    private List<Position> heartbeats(String key, Instant time) throws Exception {
        received.clear();
        assertEquals(200, post("application/x-www-form-urlencoded", "id=" + key + "&batt=50&lat=47.1&timestamp="
                + time.getEpochSecond()));
        assertEquals(200, post("application/json", "{\"device_id\":\"" + key + "\",\"location\":{\"timestamp\":\""
                + time + "\",\"battery\":{\"level\":0.5,\"is_charging\":false}}}"));
        return List.copyOf(received);
    }

    @Test
    void aMalformedFormDoesNotShowItsKey() throws Exception {
        String key = key("Anna", "phone-1");
        failures.clear();
        for (String body : List.of("id=" + key + "&lat=47.1%zz", "id=" + key + "&lat=47.1%")) {
            assertThrows(java.io.IOException.class, () -> post("application/x-www-form-urlencoded", body));
        }
        assertEquals(2, failures.size());
        for (Throwable failure : failures) {
            assertEquals("Malformed request parameters", failure.getMessage());
            assertNull(failure.getCause());
        }
        assertSecret(key);
    }

    @Test
    void aSessionThatWasNeverOpenTakesNothing() throws Exception {
        cast = cast();
        String key = key("Anna", null);
        assertFalse(counts("Anna", key, T0));
        assertNull(online("Anna"));
    }

    @Test
    void oneConnectionCarriesTheKeysOfTwoPeople() throws Exception {
        String anna = key("Anna", "phone-1");
        String hugo = key("Hugo", "phone-2");
        for (int round = 0; round < 2; round++) {
            assertTrue(counts("Anna", anna, T0));
            assertTrue(counts("Hugo", hugo, T0));
        }
        assertEquals("online", online("Anna"));
        execute("UPDATE tc_devices SET status = NULL WHERE id IN (?, ?)", cast.devices.get("Anna"),
                cast.devices.get("Hugo"));

        // A key that ends is refused on the open connection, and the other device of it is not marked online.
        clock.advance(Duration.ofSeconds(10));
        key("Anna", "phone-3");
        assertFalse(counts("Anna", anna, T0.plusSeconds(11)));
        assertNull(online("Anna"));
        assertNull(online("Hugo"));
        assertSecret(anna, hugo);
    }

    @Test
    void unknownKeysLeaveNoTrace() throws Exception {
        long devices = number("SELECT COUNT(*) FROM tc_devices");
        var administrator = user();
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", administrator);
        var listener = mock(ConnectionManager.UpdateListener.class);
        connections.addListener(administrator, listener);
        String unknown = GameTrackerKeys.PREFIX + "Unknown0123456789Unknown0123456789Unknown01";
        for (String key : List.of(unknown, "mhk_", "mhk_short", "mhk_x%00y")) {
            assertEquals(200, form(key, T0));
        }
        assertEquals(200, json(unknown, T0));
        assertEquals(200, post("text/plain", "id=" + unknown + "&lat=broken&notificationToken=token"));
        assertEquals(200, post("text/plain", "id=mhk%5F" + unknown.substring(4) + "&lat=47&lon=8"));
        assertTrue(received.isEmpty());
        assertEquals(devices, number("SELECT COUNT(*) FROM tc_devices"));
        verifyNoInteractions(listener, commands);
        assertSecret(unknown);

        // A protocol that resolves no keys refuses them without a trace, too.
        assertNull(connections.getDeviceSession(mock(Protocol.class), server, new InetSocketAddress(1), unknown));
        assertEquals(devices, number("SELECT COUNT(*) FROM tc_devices"));
        assertSecret(unknown);

        // Any other unknown ID is registered as before.
        assertEquals(200, form("other-" + UUID.randomUUID(), T0));
        assertEquals(devices + 1, number("SELECT COUNT(*) FROM tc_devices"));
    }

    @Test
    void aKeyInTwoPacketsIsMaskedToo() throws Exception {
        String key = key("Anna", "phone-1");
        for (int split : List.of(2, 4, 20)) {
            var handler = new NetworkForwarderHandler(5055);
            List<String> parts = new ArrayList<>();
            var forwarder = mock(NetworkForwarder.class);
            doAnswer(call -> parts.add(new String((byte[]) call.getArgument(3), StandardCharsets.US_ASCII)))
                    .when(forwarder).forward(any(), anyInt(), anyBoolean(), any());
            handler.setNetworkForwarder(forwarder);
            var context = mock(ChannelHandlerContext.class);
            when(context.channel()).thenReturn(mock(Channel.class));
            handler.channelRead(context, Unpooled.copiedBuffer("id=" + key.substring(0, split),
                    StandardCharsets.US_ASCII));
            handler.channelRead(context, Unpooled.copiedBuffer(key.substring(split) + "&lat=47",
                    StandardCharsets.US_ASCII));
            assertEquals("id=mhk_" + "*".repeat(43) + "&lat=47", String.join("", parts));
        }
    }

    // What ends a key ---------------------------------------------------------------------------------------

    @Test
    void retiringAndANewPersonEndTheKeyForWhatIsRecordedLater() throws Exception {
        String anna = key("Anna", "phone-1");
        String ben = key("Ben", "phone-2");
        String carl = key("Carl", null);
        clock.advance(Duration.ofSeconds(60));
        setup.retire(cast.session, cast.members.get("Anna"));
        setup.person(cast.session, cast.members.get("Ben"), (long) user());
        setup.person(cast.session, cast.members.get("Carl"), (long) user());
        for (String name : List.of("Anna", "Ben")) {
            String key = name.equals("Anna") ? anna : ben;
            assertTrue(counts(name, key, T0.plusSeconds(60)));
            assertFalse(counts(name, key, T0.plusSeconds(61)));
        }
        // The simulation of a place goes on when somebody gets it.
        assertTrue(counts("Carl", carl, T0.plusSeconds(61)));
        setup.retire(cast.session, cast.members.get("Carl"));
        assertFalse(counts("Carl", carl, T0.plusSeconds(61)));
    }

    @Test
    void theKeysOfADeletedSessionAreUnknown() throws Exception {
        String key = key("Anna", "phone-1");
        assertTrue(counts("Anna", key, T0));
        assertEquals(0, sessions.delete(cast.session));
        assertFalse(counts("Anna", key, T0));
        assertEquals(0, number("SELECT COUNT(*) FROM tc_game_tracker_keys WHERE gamesessionid = ?", cast.session));
    }

    @Test
    void aDeletionTakesNoMorePositionsFromItsFirstStepOn() throws Exception {
        String key = key("Anna", "phone-1");
        for (int i = 0; i < 3; i++) {
            execute("INSERT INTO tc_positions (deviceid, servertime, devicetime, fixtime, valid, latitude, longitude,"
                    + " altitude, speed, course) VALUES (?, ?, ?, ?, TRUE, 1, 1, 0, 0, 0)", cast.devices.get("Anna"),
                    T0, T0, T0);
        }
        var limits = new GameDeviceHistory.Limits(1, Duration.ZERO);
        assertTrue(new GameSessionDeletion(transactions, publisher, cast.session, limits).run() > 0);
        assertFalse(counts("Anna", key, T0));
    }

    /** One connection can carry several devices, and what is discarded or refused leaves no mark on it. */
    @Test
    void onlyAdministratorsReceiveTheProtocolLog() throws Exception {
        config.setString(Keys.DATABASE_REGISTER_UNKNOWN, "false");
        long van = device();
        String vanId = text("SELECT uniqueid FROM tc_devices WHERE id = ?", van);
        long administrator = user();
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", administrator);
        for (long user : List.of(administrator, cast.account("Hugo"))) {
            execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", user, van);
        }
        String key = key("Anna", "phone-1");
        var hunter = mock(ConnectionManager.UpdateListener.class);
        var operators = mock(ConnectionManager.UpdateListener.class);
        connections.addListener(cast.account("Hugo"), hunter);
        connections.addListener(administrator, operators);

        for (String first : List.of("somebody-else", vanId)) {
            assertEquals(first.equals(vanId) ? 200 : 400, form(first, T0));
            for (String refused : List.of(uniqueId("Anna"), uniqueId("Anna>hunter"))) {
                clearInvocations(operators);
                assertEquals(200, form(key, T0.minusSeconds(1)));
                verify(operators, atLeastOnce()).onUpdateLog(any());
                clearInvocations(operators);
                assertEquals(400, form(refused, T0));
                verify(operators, atLeastOnce()).onUpdateLog(any());
            }
        }
        assertEquals(200, form(key, T0));
        verify(hunter, never()).onUpdateLog(any());
    }

    @Test
    void onlyAdministratorsReadTheUniqueIdOfATracker() throws Exception {
        var mirrors = new GameMirrorDevices(source, MainModule.provideObjectMapper());
        setup.retire(cast.session, cast.members.get("Ben"));
        for (String name : List.of("Anna", "Ben", "Hugo", "Anna>hunter")) {
            assertTrue(mirrors.hidden(cast.devices.get(name)), name);
        }
        assertFalse(mirrors.contains(cast.devices.get("Anna")));
        assertFalse(mirrors.hidden(device()));

        // The raw log of a connection carries the ID and the positions of its trackers.
        var player = mock(ConnectionManager.UpdateListener.class);
        connections.addListener(cast.account("Anna"), player);
        assertTrue(counts("Anna", key("Anna", "phone-1"), T0));
        verify(player, never()).onUpdateLog(any());
        var shown = org.mockito.ArgumentCaptor.forClass(org.traccar.model.Device.class);
        connections.updateDevice(true, storage.getObject(org.traccar.model.Device.class,
                new org.traccar.storage.query.Request(new org.traccar.storage.query.Columns.All(),
                        new org.traccar.storage.query.Condition.Equals("id", cast.devices.get("Anna")))));
        verify(player, atLeastOnce()).onUpdateDevice(shown.capture());
        assertTrue(shown.getAllValues().stream().allMatch(device -> device.getUniqueId().isEmpty()));
    }

}
