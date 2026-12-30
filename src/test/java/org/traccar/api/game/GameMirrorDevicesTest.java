package org.traccar.api.game;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.HashedWheelTimer;
import jakarta.inject.Inject;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.core.Response;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.velocity.tools.generic.DateTool;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jxls.common.Context;
import org.traccar.MainModule;
import org.traccar.NetworkMessage;
import org.traccar.Protocol;
import org.traccar.ServerManager;
import org.traccar.api.AsyncSocket;
import org.traccar.api.BaseResource;
import org.traccar.api.MediaFilter;
import org.traccar.api.resource.CommandResource;
import org.traccar.api.resource.DeviceResource;
import org.traccar.api.resource.PositionResource;
import org.traccar.api.resource.ShareResource;
import org.traccar.api.security.PermissionsService;
import org.traccar.api.signature.TokenManager;
import org.traccar.broadcast.BroadcastService;
import org.traccar.command.CommandSenderManager;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.database.CommandsManager;
import org.traccar.database.DeviceLookupService;
import org.traccar.database.MediaManager;
import org.traccar.database.NotificationManager;
import org.traccar.database.StatisticsManager;
import org.traccar.game.GameMember;
import org.traccar.game.GameMirrorDevices;
import org.traccar.game.GameResource;
import org.traccar.game.GameSignIns;
import org.traccar.game.GameTestBase;
import org.traccar.helper.SessionHelper;
import org.traccar.model.AttributeMap;
import org.traccar.model.Command;
import org.traccar.model.Device;
import org.traccar.model.DeviceAccumulators;
import org.traccar.model.LogRecord;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.model.User;
import org.traccar.protocol.OsmAndProtocolDecoder;
import org.traccar.reports.DevicesReportProvider;
import org.traccar.reports.common.ReportUtils;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.DatabaseStorage;
import org.traccar.storage.MemoryStorage;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Mirrors are written by the game only and keep their {@code uniqueId} to administrators: uploads over a tracker
 * protocol, the REST resources and the WebSocket, on real storage and the real connection manager. Runs on H2
 * ({@link GameMirrorDevicesH2Test}) and MySQL ({@link GameMirrorDevicesMySqlTest}).
 */
public abstract class GameMirrorDevicesTest extends GameTestBase {

    private static final int OK = 200;
    private static final int BAD_REQUEST = 400;
    private static final String MARKED = "{\"traccarToolMirror\":true}";

    private final ObjectMapper json = MainModule.provideObjectMapper();
    private final HashedWheelTimer timer = new HashedWheelTimer();
    private final AtomicInteger ports = new AtomicInteger(20000);
    private final NotificationManager notifications = mock(NotificationManager.class);
    private final CommandsManager commands = mock(CommandsManager.class);

    private Config config;
    private Storage storage;
    private GameMirrorDevices mirrors;
    private CacheManager cache;
    private ConnectionManager connections;

    private long session;
    private GameMember player;
    private long mirror;
    private long tracker;
    private long member;
    private long administrator;

    @Override
    protected void createServices() {
        config = new Config();
        config.setString(Keys.EVENT_STATUS_ENABLE, "true");
        config.setString(Keys.WEB_SHOW_UNKNOWN_DEVICES, "true");
        config.setString(Keys.TEMPLATES_ROOT, "templates");
        storage = new DatabaseStorage(config, source, json);
        mirrors = new GameMirrorDevices(source, json);
    }

    @AfterAll
    void stopTimer() {
        timer.stop();
    }

    @BeforeEach
    void prepare() throws Exception {
        cache = new CacheManager(config, storage, mock(BroadcastService.class));
        connections = new ConnectionManager(config, cache, storage, notifications, mock(BroadcastService.class),
                new DeviceLookupService(config, storage, timer), mirrors);
        clearInvocations(notifications, commands);

        session = session();
        player = bound(session, "player");
        mirror = device();
        setup.mirror(session, mirror, player.id(), "hunter", null);
        tracker = device();
        member = user();
        administrator = user();
        execute("UPDATE tc_users SET administrator = TRUE WHERE id = ?", administrator);
        for (long user : List.of(member, administrator)) {
            for (long device : List.of(mirror, tracker)) {
                allow(user, device);
            }
        }
    }

    // Helpers -----------------------------------------------------------------------------------------------

    private void allow(long user, long device) throws Exception {
        execute("INSERT INTO tc_user_device (userid, deviceid) VALUES (?, ?)", user, device);
    }

    /** A device without a mirror row that both accounts may see, with these stored attributes. */
    private long deviceWith(String attributes) throws Exception {
        long device = device();
        execute("UPDATE tc_devices SET attributes = ? WHERE id = ?", attributes, device);
        allow(member, device);
        allow(administrator, device);
        return device;
    }

    private String uniqueId(long device) throws Exception {
        return text("SELECT uniqueid FROM tc_devices WHERE id = ?", device);
    }

    private Device stored(long device) throws Exception {
        return storage.getObject(Device.class, new Request(
                new Columns.All(), new Condition.Equals("id", device)));
    }

    /** One connection to the OsmAnd port, as a phone or an attacker opens it. */
    private final class Client {
        private final InetSocketAddress address = new InetSocketAddress("127.0.0.1", ports.incrementAndGet());
        private final EmbeddedChannel channel;

        private Client() throws Exception {
            var decoder = new OsmAndProtocolDecoder(mock(Protocol.class));
            decoder.setConfig(config);
            decoder.setCacheManager(cache);
            decoder.setConnectionManager(connections);
            decoder.setStatisticsManager(mock(StatisticsManager.class));
            decoder.setMediaManager(mock(MediaManager.class));
            decoder.setCommandsManager(commands);
            channel = new EmbeddedChannel(decoder) {
                @Override
                protected SocketAddress localAddress0() {
                    return new InetSocketAddress("127.0.0.1", 5055);
                }

                @Override
                protected SocketAddress remoteAddress0() {
                    return address;
                }
            };
        }

        /** Uploads a position and returns the status of the answer. */
        private int upload(String uniqueId) {
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST,
                    "/?id=" + uniqueId + "&lat=47.1&lon=8.5&notificationToken=stolen");
            channel.writeInbound(new NetworkMessage(request, address));
            for (Object message = channel.readOutbound(); message != null; message = channel.readOutbound()) {
                if (message instanceof NetworkMessage network && network.getMessage() instanceof HttpResponse answer) {
                    return answer.status().code();
                }
            }
            throw new AssertionError("No answer");
        }

        private Position received() {
            return channel.readInbound();
        }

        private LogRecord record() {
            LogRecord record = new LogRecord(channel.localAddress(), address);
            record.setData("data");
            return record;
        }
    }

    /** Sets every injected field of a resource: the services of this test, mocks for the rest. */
    private <T> T wire(T resource) throws Exception {
        List<Object> services = List.of(storage, new PermissionsService(storage), mirrors, cache, connections, config);
        for (Class<?> type = resource.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                // The export providers keep the time zone they are loaded in, and these tests run in another one.
                if (field.isAnnotationPresent(Inject.class)
                        && !field.getType().getPackageName().equals("org.traccar.reports")) {
                    field.setAccessible(true);
                    field.set(resource, services.stream().filter(field.getType()::isInstance).findFirst()
                            .orElseGet(() -> mock(field.getType())));
                }
            }
        }
        return resource;
    }

    private DeviceResource devices(long user) throws Exception {
        return wire(new DeviceResource() {
            @Override
            protected long getUserId() {
                return user;
            }
        });
    }

    private List<Device> list(long user, List<String> uniqueIds, List<Long> ids, String keyword) throws Exception {
        try (var stream = devices(user).get(false, 0, uniqueIds, ids, 0, false, 0, 0, keyword)) {
            return stream.toList();
        }
    }

    private static Device find(List<Device> devices, long id) {
        return devices.stream().filter(device -> device.getId() == id).findFirst().orElseThrow();
    }

    private ConnectionManager.UpdateListener listen(long user) throws Exception {
        var listener = mock(ConnectionManager.UpdateListener.class);
        connections.addListener(user, listener);
        return listener;
    }

    // Marker ------------------------------------------------------------------------------------------------

    /** Checks every answer of {@link GameMirrorDevices}, and the storage condition, for one device. */
    private void assertMirror(boolean expected, long id) throws Exception {
        Device device = stored(id);
        String shown = expected ? "" : device.getUniqueId();
        assertEquals(expected, mirrors.contains(id));
        assertEquals(expected, mirrors.hidden(id));
        assertEquals(shown, mirrors.memberView(device).getUniqueId());
        assertEquals(shown, mirrors.memberView().apply(device).getUniqueId());
        // A device read without its attributes is judged by the database.
        Device bare = storage.getObject(Device.class, new Request(
                new Columns.Exclude("attributes"), new Condition.Equals("id", id)));
        assertEquals(shown, mirrors.memberView(bare).getUniqueId());
        assertEquals(shown, mirrors.memberView().apply(bare).getUniqueId());
        assertEquals(expected ? 0 : 1, storage.getObjects(Device.class, new Request(new Columns.All(),
                new Condition.And(new Condition.Equals("id", id), new Condition.NotGameDevice()))).size());
    }

    @Test
    void aDeviceIsAMirrorByItsRowOrByItsMarker() throws Exception {
        for (String attributes : List.of(
                "{\"traccarToolMirror\":true}",
                "{ \"traccarToolMirror\" : true }",
                "{\"a\":1, \"traccarToolMirror\": true, \"traccarToolMirrorAudience\": \"hunter\"}")) {
            assertMirror(true, deviceWith(attributes));
        }
        // By its row, with null attributes.
        assertNull(text("SELECT attributes FROM tc_devices WHERE id = ?", mirror));
        assertMirror(true, mirror);

        assertMirror(false, deviceWith(null));
        for (String attributes : List.of(
                "",
                "{}",
                "{\"traccarToolMirror\":false}",
                "{\"traccarToolMirror\": false, \"other\": true}",
                "{\"traccarToolMirror\":\"true\"}",
                "{\"traccarToolMirrorAudience\":\"hunter\"}",
                "{\"traccarToolMirrorAudience\":true}",
                "{\"note\":\"\\\"traccarToolMirror\\\":true\"}")) {
            assertMirror(false, deviceWith(attributes));
        }
    }

    @Test
    void theMarkerAloneProtectsAgainstUploads() throws Exception {
        long marked = deviceWith(MARKED);
        String before = json.writeValueAsString(stored(marked));
        Client client = new Client();
        assertEquals(BAD_REQUEST, client.upload(uniqueId(marked)));
        assertNull(client.received());
        assertNull(connections.getDeviceSession(marked));
        assertEquals(before, json.writeValueAsString(stored(marked)));
        verifyNoInteractions(notifications, commands);
        assertEquals(OK, new Client().upload(uniqueId(deviceWith("{\"traccarToolMirror\":false}"))));

        // Also over a connection from before the device was marked.
        Client open = new Client();
        assertEquals(OK, open.upload(uniqueId(tracker)));
        execute("UPDATE tc_devices SET attributes = ? WHERE id = ?", MARKED, tracker);
        assertEquals(BAD_REQUEST, open.upload(uniqueId(tracker)));
    }

    @Test
    void theMarkerAloneHidesTheUniqueId() throws Exception {
        long marked = deviceWith(MARKED);
        String secret = uniqueId(marked);
        assertEquals("", ((Device) devices(member).getSingle(marked).getEntity()).getUniqueId());
        assertEquals("", find(list(member, List.of(), List.of(), null), marked).getUniqueId());
        assertEquals("", find(list(member, List.of(), List.of(marked), null), marked).getUniqueId());
        try (var stream = devices(member).get(false, 0, List.of(), List.of(), 0, true, 0, 0, null)) {
            assertEquals("", find(stream.toList(), marked).getUniqueId());
        }
        assertEquals(secret, find(list(administrator, List.of(), List.of(), null), marked).getUniqueId());
        assertTrue(list(member, List.of(secret), List.of(), null).isEmpty());
        assertTrue(list(member, List.of(), List.of(), secret.substring(3, 20)).isEmpty());
        assertFalse(media(member, secret));
        assertTrue(media(administrator, secret));

        assertThrows(SecurityException.class, () -> command(member, marked));
        assertTrue(json.writeValueAsString(command(administrator, marked)).contains(secret));
        assertFalse(shareEmail(marked).contains(secret));
        var report = devicesReport();
        assertFalse(cells(report, member).contains(secret));
        assertTrue(cells(report, administrator).contains(secret));

        List<String> memberSent = new ArrayList<>();
        List<String> administratorSent = new ArrayList<>();
        socket(member, memberSent);
        socket(administrator, administratorSent);
        connections.updateDevice(true, stored(marked));
        assertTrue(memberSent.getLast().contains(stored(marked).getName()));
        assertFalse(String.join("", memberSent).contains(secret));
        assertTrue(administratorSent.getLast().contains(secret));
    }

    @Test
    void aMemberCannotRemoveTheMarker() throws Exception {
        long marked = deviceWith(MARKED);
        String secret = uniqueId(marked);
        for (Map<String, Object> sent : List.<Map<String, Object>>of(
                Map.of(), Map.of("traccarToolMirror", false), Map.of("traccarToolMirror", "x", "color", "red"))) {
            Device device = stored(marked);
            device.setUniqueId("taken-over");
            device.setAttributes(new AttributeMap(sent));
            Device answer = (Device) devices(member).update(marked, device).getEntity();
            assertEquals("", answer.getUniqueId());
            assertEquals(secret, uniqueId(marked));
            assertEquals(true, stored(marked).getAttributes().get("traccarToolMirror"));
            assertEquals(sent.get("color"), stored(marked).getAttributes().get("color"));
            assertMirror(true, marked);
        }
        trackerPosition(marked, 47.1, 8.5, T0);
        assertThrows(SecurityException.class,
                () -> devices(member).updateAccumulators(marked, accumulators(marked)));

        // A mirror by its row alone does not get the marker.
        devices(member).update(mirror, stored(mirror));
        assertFalse(stored(mirror).hasAttribute("traccarToolMirror"));

        Device device = stored(marked);
        device.setAttributes(new AttributeMap());
        devices(administrator).update(marked, device);
        assertMirror(false, marked);
    }

    @Test
    void theMemoryStorageFollowsTheMarker() {
        var memory = new MemoryStorage();
        for (Object value : new Object[] {true, false, null}) {
            Device device = new Device();
            if (value != null) {
                device.getAttributes().put("traccarToolMirror", value);
            }
            memory.addObject(device, new Request(new Columns.All()));
        }
        assertEquals(2, memory.getObjects(Device.class, new Request(
                new Columns.All(), new Condition.NotGameDevice())).size());
    }

    // Uploads -----------------------------------------------------------------------------------------------

    @Test
    void anUploadForAMirrorIsAnsweredLikeAnUnknownDeviceAndChangesNothing() throws Exception {
        var listener = listen(administrator);
        String before = json.writeValueAsString(stored(mirror));
        long positions = number("SELECT COUNT(*) FROM tc_positions");

        Client client = new Client();
        assertEquals(BAD_REQUEST, client.upload("unknown-device"));
        assertEquals(BAD_REQUEST, client.upload(uniqueId(mirror)));
        assertEquals(BAD_REQUEST, client.upload(uniqueId(mirror)));

        assertNull(client.received());
        assertEquals(before, json.writeValueAsString(stored(mirror)));
        assertEquals(positions, number("SELECT COUNT(*) FROM tc_positions"));
        assertNull(connections.getDeviceSession(mirror));
        assertNull(cache.getObject(Device.class, mirror));
        verify(listener, never()).onUpdateDevice(any());
        verifyNoInteractions(notifications, commands);
    }

    @Test
    void anOrdinaryDeviceStillUploads() throws Exception {
        Client client = new Client();
        for (int i = 0; i < 2; i++) {
            assertEquals(OK, client.upload(uniqueId(tracker)));
            assertEquals(tracker, client.received().getDeviceId());
        }
        assertEquals(Device.STATUS_ONLINE, stored(tracker).getStatus());
        assertNotNull(stored(tracker).getLastUpdate());
        assertNotNull(connections.getDeviceSession(tracker));
        // In protocols that name the device once, too.
        Client binary = new Client();
        for (String[] ids : List.of(new String[] {"0", uniqueId(tracker)}, new String[0])) {
            assertEquals(tracker, connections.getDeviceSession(
                    mock(Protocol.class), binary.channel, binary.address, ids).getDeviceId());
        }
    }

    /** Only uploads with a key write positions of a member's tracker, whoever learned its ID. */
    @Test
    void uploadsWithTheIdOfAMembersTrackerAreRefused() throws Exception {
        config.setString(Keys.DATABASE_REGISTER_UNKNOWN, "true");
        config.setString(Keys.DATABASE_REGISTER_UNKNOWN_REGEX, ".*");
        try {
            GameMember retired = setup.retire(session, bound(session, "hunter").id());
            assertFalse(retired.active());
            var listener = listen(member);
            var administratorListener = listen(administrator);
            for (long device : List.of(player.trackerId(), retired.trackerId())) {
                allow(member, device);
                allow(administrator, device);
                String before = json.writeValueAsString(stored(device));
                long devices = number("SELECT COUNT(*) FROM tc_devices");
                clearInvocations(administratorListener);

                Client client = new Client();
                assertEquals(BAD_REQUEST, client.upload(uniqueId(device)));
                connections.updateLog(client.record());
                assertNull(client.received());
                // Every other protocol asks here, by one or several IDs, and later by the connection alone.
                Client binary = new Client();
                for (String[] ids : List.of(new String[] {uniqueId(device)},
                        new String[] {"unknown-first", uniqueId(device)}, new String[0])) {
                    assertNull(connections.getDeviceSession(
                            mock(Protocol.class), binary.channel, binary.address, ids));
                }

                assertEquals(before, json.writeValueAsString(stored(device)));
                assertEquals(devices, number("SELECT COUNT(*) FROM tc_devices"));
                assertNull(connections.getDeviceSession(device));
                // Only administrators learn which ID was refused.
                verify(administratorListener).onUpdateLog(any());
            }
            verify(listener, never()).onUpdateLog(any());
            verify(listener, never()).onUpdateDevice(any());
            verifyNoInteractions(notifications, commands);
        } finally {
            config.setString(Keys.DATABASE_REGISTER_UNKNOWN, "false");
        }
    }

    @Test
    void aDeviceIsJudgedAtOnceWhenItBecomesAMirrorOrStopsBeingOne() throws Exception {
        Client open = new Client();
        assertEquals(OK, open.upload(uniqueId(tracker)));
        assertNotNull(open.received());
        var row = setup.mirror(session, tracker, player.id(), "player", null);
        Device before = stored(tracker);
        clearInvocations(notifications, commands);

        assertEquals(BAD_REQUEST, open.upload(uniqueId(tracker)));
        assertEquals(BAD_REQUEST, new Client().upload(uniqueId(tracker)));

        assertNull(open.received());
        assertNull(connections.getDeviceSession(tracker));
        assertNull(cache.getObject(Device.class, tracker));
        open.channel.close();
        connections.deviceDisconnected(open.channel, true);
        assertEquals(json.writeValueAsString(before), json.writeValueAsString(stored(tracker)));
        verifyNoInteractions(notifications, commands);

        setup.retiring(GameResource.Kind.MIRROR, session, row.id());
        assertEquals(BAD_REQUEST, new Client().upload(uniqueId(tracker)));
        execute("DELETE FROM tc_game_mirrors WHERE id = ?", row.id());
        assertEquals(OK, new Client().upload(uniqueId(tracker)));
    }

    @Test
    void aConnectionThatNamesItsDeviceOnceIsRefusedToo() throws Exception {
        Client client = new Client();
        assertNotNull(connections.getDeviceSession(
                mock(Protocol.class), client.channel, client.address, uniqueId(tracker)));
        assertNotNull(connections.getDeviceSession(mock(Protocol.class), client.channel, client.address));
        setup.mirror(session, tracker, player.id(), "player", null);
        assertNull(connections.getDeviceSession(mock(Protocol.class), client.channel, client.address));
    }

    // REST --------------------------------------------------------------------------------------------------

    @Test
    void onlyAdministratorsReadTheUniqueIdOfAMirror() throws Exception {
        String secret = uniqueId(mirror);
        for (List<Device> answer : List.of(list(member, List.of(), List.of(), null),
                list(member, List.of(), List.of(mirror, tracker), null))) {
            assertEquals("", find(answer, mirror).getUniqueId());
            assertEquals(uniqueId(tracker), find(answer, tracker).getUniqueId());
            assertFalse(json.writeValueAsString(answer).contains(secret));
        }
        assertEquals("", ((Device) devices(member).getSingle(mirror).getEntity()).getUniqueId());
        assertEquals(uniqueId(tracker), ((Device) devices(member).getSingle(tracker).getEntity()).getUniqueId());

        assertEquals(secret, find(list(administrator, List.of(), List.of(), null), mirror).getUniqueId());
        assertEquals(secret, find(list(administrator, List.of(), List.of(mirror), null), mirror).getUniqueId());
        assertEquals(secret, ((Device) devices(administrator).getSingle(mirror).getEntity()).getUniqueId());
    }

    @Test
    void aMemberCannotFindAMirrorByItsUniqueId() throws Exception {
        String secret = uniqueId(mirror);
        String part = secret.substring(3, 20);
        assertTrue(list(member, List.of(secret), List.of(), null).isEmpty());
        assertTrue(list(member, List.of(), List.of(), part).isEmpty());
        assertEquals(1, list(member, List.of(uniqueId(tracker)), List.of(), null).size());
        assertEquals(1, list(member, List.of(), List.of(), uniqueId(tracker).substring(3, 20)).size());
        // By its name it is still found.
        assertEquals(1, list(member, List.of(), List.of(), stored(mirror).getName()).size());

        assertEquals(1, list(administrator, List.of(secret), List.of(), null).size());
        assertEquals(1, list(administrator, List.of(), List.of(), part).size());

        assertFalse(media(member, secret));
        assertTrue(media(member, uniqueId(tracker)));
        assertTrue(media(administrator, secret));
    }

    /** Whether the media filter lets an account pass to a device's files. */
    private boolean media(long user, String uniqueId) throws Exception {
        var http = mock(HttpSession.class);
        when(http.getAttribute(SessionHelper.USER_ID_KEY)).thenReturn(user);
        var request = mock(HttpServletRequest.class);
        when(request.getSession(false)).thenReturn(http);
        when(request.getSession()).thenReturn(http);
        when(request.getPathInfo()).thenReturn("/" + uniqueId + "/device.png");
        var response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
        var chain = mock(FilterChain.class);
        new MediaFilter(storage, mock(StatisticsManager.class), () -> new PermissionsService(storage),
                new GameSignIns(transactions))
                .doFilter(request, response, chain);
        return !mockingDetails(chain).getInvocations().isEmpty();
    }

    @Test
    void aMemberWhoSavesAMirrorKeepsItsUniqueId() throws Exception {
        String secret = uniqueId(mirror);
        for (String sent : List.of("", "taken-over")) {
            Device device = find(list(member, List.of(), List.of(mirror), null), mirror);
            device.setUniqueId(sent);
            device.setModel("saved " + sent);
            Device answer = (Device) devices(member).update(mirror, device).getEntity();
            assertEquals("", answer.getUniqueId());
            assertEquals(secret, uniqueId(mirror));
            assertEquals(device.getModel(), stored(mirror).getModel());
        }
        Device device = stored(mirror);
        device.setUniqueId("changed-" + secret);
        assertEquals("changed-" + secret,
                ((Device) devices(administrator).update(mirror, device).getEntity()).getUniqueId());
        assertEquals("changed-" + secret, uniqueId(mirror));

        Device own = stored(tracker);
        own.setUniqueId("changed-" + own.getUniqueId());
        devices(member).update(tracker, own);
        assertEquals(own.getUniqueId(), uniqueId(tracker));
    }

    @Test
    void aMemberCannotWriteAPositionOfAMirror() throws Exception {
        trackerPosition(mirror, 47.1, 8.5, T0);
        trackerPosition(tracker, 47.1, 8.5, T0);
        long before = number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", mirror);
        assertThrows(SecurityException.class,
                () -> devices(member).updateAccumulators(mirror, accumulators(mirror)));
        assertEquals(before, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", mirror));
        assertEquals(204, devices(member).updateAccumulators(tracker, accumulators(tracker)).getStatus());
        assertEquals(204, devices(administrator).updateAccumulators(mirror, accumulators(mirror)).getStatus());
    }

    @Test
    void aMemberCannotDeleteAMirrorOrItsPositions() throws Exception {
        for (long device : List.of(mirror, deviceWith(MARKED))) {
            long position = trackerPosition(device, 47.1, 8.5, T0);
            assertThrows(SecurityException.class, () -> deletePositions(member, device));
            assertThrows(SecurityException.class, () -> positions(member).removeById(position));
            assertThrows(SecurityException.class, () -> devices(member).remove(device));
            assertEquals(1, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", device));

            assertEquals(204, positions(administrator).removeById(position).getStatus());
            trackerPosition(device, 47.1, 8.5, T0);
            assertEquals(204, deletePositions(administrator, device).getStatus());
            assertEquals(0, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", device));
            assertEquals(204, devices(administrator).remove(device).getStatus());
            assertNull(stored(device));
        }
        long position = trackerPosition(tracker, 47.1, 8.5, T0);
        assertEquals(204, positions(member).removeById(position).getStatus());
        trackerPosition(tracker, 47.1, 8.5, T0);
        assertEquals(204, deletePositions(member, tracker).getStatus());
        assertEquals(0, number("SELECT COUNT(*) FROM tc_positions WHERE deviceid = ?", tracker));
        assertEquals(204, devices(member).remove(tracker).getStatus());
        assertNull(stored(tracker));
    }

    private PositionResource positions(long user) throws Exception {
        return wire(new PositionResource() {
            @Override
            protected long getUserId() {
                return user;
            }
        });
    }

    private Response deletePositions(long user, long device) throws Exception {
        return positions(user).remove(device, Date.from(T0.minusSeconds(60)), Date.from(T0.plusSeconds(60)));
    }

    private static DeviceAccumulators accumulators(long device) {
        DeviceAccumulators result = new DeviceAccumulators();
        result.setDeviceId(device);
        result.setTotalDistance(1000.0);
        return result;
    }

    @Test
    void aCommandDoesNotEchoTheUniqueIdOfAMirrorToAMember() throws Exception {
        assertThrows(SecurityException.class, () -> command(member, mirror));
        assertTrue(json.writeValueAsString(command(member, tracker)).contains(uniqueId(tracker)));
        assertTrue(json.writeValueAsString(command(administrator, mirror)).contains(uniqueId(mirror)));
    }

    private Object command(long user, long device) throws Exception {
        CommandResource resource = wire(new CommandResource() {
            @Override
            protected long getUserId() {
                return user;
            }
        });
        Field field = CommandResource.class.getDeclaredField("commandsManager");
        field.setAccessible(true);
        field.set(resource, new CommandsManager(storage, mock(ServerManager.class), null, connections,
                mock(BroadcastService.class), notifications, cache, mock(CommandSenderManager.class)));
        Command command = new Command();
        command.setDeviceId(device);
        command.setType(Command.TYPE_CUSTOM);
        command.set(Command.KEY_DATA, "{uniqueId}");
        return resource.send(command, 0).getEntity();
    }

    @Test
    void aShareLinkOfAMirrorDoesNotNameItsUniqueId() throws Exception {
        for (long device : List.of(mirror, tracker)) {
            assertEquals(device == tracker, shareEmail(device).contains(uniqueId(device)));
        }
    }

    /** Shares a device and returns the address of the temporary account, which the holder of the link reads. */
    private String shareEmail(long device) throws Exception {
        ShareResource resource = wire(new ShareResource() {
            @Override
            protected long getUserId() {
                return administrator;
            }
        });
        Field field = ShareResource.class.getDeclaredField("tokenManager");
        field.setAccessible(true);
        TokenManager tokens = mock(TokenManager.class);
        when(tokens.generateToken(anyLong(), any())).thenReturn("token");
        field.set(resource, tokens);
        Field permissions = BaseResource.class.getDeclaredField("permissionsService");
        permissions.setAccessible(true);
        PermissionsService service = mock(PermissionsService.class);
        when(service.getServer()).thenReturn(new Server());
        when(service.getUser(anyLong())).thenReturn(storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("id", administrator))));
        permissions.set(resource, service);

        resource.shareDevice(device, new Date(System.currentTimeMillis() + 60000));
        return text("SELECT email FROM tc_users WHERE id = (SELECT MAX(id) FROM tc_users)");
    }

    @Test
    void theDevicesReportHidesTheUniqueIdOfAMirror() throws Exception {
        var report = devicesReport();
        assertFalse(cells(report, member).contains(uniqueId(mirror)));
        assertTrue(cells(report, member).contains(uniqueId(tracker)));
        assertTrue(cells(report, administrator).contains(uniqueId(mirror)));
    }

    private DevicesReportProvider devicesReport() throws Exception {
        var utils = mock(ReportUtils.class);
        when(utils.initializeContext(anyLong())).thenAnswer(call -> {
            var context = new Context();
            context.putVar("dateTool", new DateTool());
            context.putVar("locale", Locale.ENGLISH);
            context.putVar("timezone", TimeZone.getTimeZone("UTC"));
            return context;
        });
        return new DevicesReportProvider(config, utils, storage, mirrors);
    }

    private static List<String> cells(DevicesReportProvider report, long user) throws Exception {
        var output = new ByteArrayOutputStream();
        report.getExcel(output, user);
        List<String> result = new ArrayList<>();
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(output.toByteArray()))) {
            workbook.getSheetAt(0).forEach(row -> row.forEach(cell -> result.add(cell.toString())));
        }
        return result;
    }

    // WebSocket ---------------------------------------------------------------------------------------------

    /** A WebSocket of an account; what it sends is collected in {@code sent}. */
    private void socket(long user, List<String> sent) throws Exception {
        var socket = new AsyncSocket(json, connections, storage, new GameSignIns(transactions), user,
                GameSignIns.NONE);
        var remote = mock(Session.class);
        when(remote.isOpen()).thenReturn(true);
        doAnswer(call -> sent.add(call.getArgument(0))).when(remote).sendText(anyString(), any());
        socket.onWebSocketOpen(remote);
    }

    @Test
    void theWebSocketSendsTheUniqueIdOfAMirrorToAdministratorsOnly() throws Exception {
        List<String> memberSent = new ArrayList<>();
        List<String> administratorSent = new ArrayList<>();
        socket(member, memberSent);
        socket(administrator, administratorSent);

        Device device = stored(mirror);
        connections.updateDevice(true, device);
        connections.updateDevice(true, stored(tracker));

        String secret = uniqueId(mirror);
        assertEquals(secret, device.getUniqueId());
        assertFalse(String.join("", memberSent).contains(secret));
        var sent = json.readTree(memberSent.get(memberSent.size() - 2)).at("/devices/0");
        assertEquals(json.readTree(json.writeValueAsString(device).replace(secret, "")), sent);
        assertTrue(memberSent.getLast().contains(uniqueId(tracker)));
        assertTrue(administratorSent.get(administratorSent.size() - 2).contains(secret));
    }

    @Test
    void theProtocolLogShowsUploadsForMirrorsToAdministratorsOnly() throws Exception {
        var memberListener = listen(member);
        var administratorListener = listen(administrator);
        Client client = new Client();
        assertEquals(OK, client.upload(uniqueId(tracker)));
        connections.updateLog(client.record());
        verify(memberListener).onUpdateLog(any());
        verify(administratorListener).onUpdateLog(any());

        setup.mirror(session, tracker, player.id(), "player", null);
        clearInvocations(memberListener, administratorListener);
        connections.updateLog(client.record());
        assertEquals(BAD_REQUEST, client.upload(uniqueId(tracker)));
        connections.updateLog(client.record());
        verify(memberListener, never()).onUpdateLog(any());
        verify(administratorListener, times(2)).onUpdateLog(any());
    }

}
