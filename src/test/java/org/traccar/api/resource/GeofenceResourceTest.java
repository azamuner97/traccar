package org.traccar.api.resource;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.api.BaseObjectResource;
import org.traccar.api.BaseResource;
import org.traccar.api.security.PermissionsService;
import org.traccar.api.security.ServiceAccountUser;
import org.traccar.config.Config;
import org.traccar.game.GameSchemaFixture;
import org.traccar.game.GameTransactions;
import org.traccar.game.GeofenceKml;
import org.traccar.helper.LogAction;
import org.traccar.model.Geofence;
import org.traccar.model.ObjectOperation;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.DatabaseStorage;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class GeofenceResourceTest {

    private static final String AREA = "POLYGON ((47.1 8.5, 47.1 8.6, 47.2 8.6, 47.1 8.5))";
    private static final String OTHER_AREA = "POLYGON ((46 9, 46 9.1, 46.1 9.1, 46 9))";

    private DataSource dataSource;
    private Storage storage;
    private CacheManager cacheManager;
    private ConnectionManager connectionManager;
    private long member;

    @BeforeEach
    void setup() throws Exception {
        dataSource = GameSchemaFixture.model2();
        storage = new DatabaseStorage(new Config(), dataSource, new ObjectMapper());
        cacheManager = mock(CacheManager.class);
        connectionManager = mock(ConnectionManager.class);
        member = user("member", false);
    }

    private long user(String name, boolean readonly) throws Exception {
        User user = new User();
        user.setName(name);
        user.setEmail(name);
        user.setReadonly(readonly);
        return storage.addObject(user, new Request(new Columns.Exclude("id")));
    }

    private void inject(Object object, Class<?> type, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    private GeofenceResource resource(long userId) throws Exception {
        GeofenceResource resource = new GeofenceResource() {
            @Override
            protected long getUserId() {
                return userId;
            }
        };
        inject(resource, BaseResource.class, "storage", storage);
        inject(resource, BaseResource.class, "permissionsService", new PermissionsService(storage));
        inject(resource, BaseObjectResource.class, "cacheManager", cacheManager);
        inject(resource, BaseObjectResource.class, "connectionManager", connectionManager);
        inject(resource, BaseObjectResource.class, "actionLogger", mock(LogAction.class));
        inject(resource, GeofenceResource.class, "transactions", new GameTransactions(dataSource));
        return resource;
    }

    private static byte[] kml(GeofenceKml.Polygon... polygons) {
        return GeofenceKml.write(List.of(polygons)).getBytes(StandardCharsets.UTF_8);
    }

    private static GeofenceKml.Polygon polygon(String name, String area) {
        return new GeofenceKml.Polygon(name, area);
    }

    private List<Geofence> all() throws Exception {
        return storage.getObjects(Geofence.class, new Request(new Columns.All()));
    }

    private int linked(long userId) throws Exception {
        return storage.getPermissions(User.class, userId, Geofence.class, 0).size();
    }

    private long stored(String name, String area) throws Exception {
        Geofence geofence = new Geofence();
        geofence.setName(name);
        geofence.setArea(area);
        return ((Geofence) resource(ServiceAccountUser.ID).add(geofence).getEntity()).getId();
    }

    @Test
    void anUploadedGeofenceIsStoredLikeADrawnOneAndHidden() throws Exception {
        Geofence drawn = new Geofence();
        drawn.setName("Zone 1");
        drawn.setArea(AREA);
        drawn.set("hide", true);
        resource(member).add(drawn);

        List<Geofence> created = resource(member).uploadKml("file",
                kml(polygon("zone 1", AREA), polygon("Zone 2", OTHER_AREA), polygon("Zone 2", AREA)));

        assertEquals(List.of("zone 1 (2)", "Zone 2", "Zone 2 (2)"), created.stream().map(Geofence::getName).toList());
        assertEquals(4, all().size());
        for (Geofence geofence : all()) {
            assertEquals(drawn.getAttributes(), geofence.getAttributes());
            assertEquals(0, geofence.getCalendarId());
            assertNull(geofence.getDescription());
        }
        assertEquals(OTHER_AREA, storage.getObject(Geofence.class, new Request(
                new Columns.All(), new Condition.Equals("id", created.get(1).getId()))).getArea());
        assertEquals(4, linked(member));
        for (Geofence geofence : created) {
            verify(cacheManager).invalidatePermission(
                    true, User.class, member, Geofence.class, geofence.getId(), true);
            verify(connectionManager).invalidateObject(
                    true, Geofence.class, geofence.getId(), ObjectOperation.ADD);
        }
    }

    @Test
    void aRefusedOrFailedUploadCreatesNothing() throws Exception {
        String hole = "<kml><Placemark><Polygon><outerBoundaryIs><LinearRing><coordinates>8,47 9,47 9,48"
                + "</coordinates></LinearRing></outerBoundaryIs></Polygon></Placemark><Placemark><Polygon>"
                + "<innerBoundaryIs/></Polygon></Placemark></kml>";
        assertThrows(BadRequestException.class,
                () -> resource(member).uploadKml("file", hole.getBytes(StandardCharsets.UTF_8)));
        assertThrows(BadRequestException.class, () -> resource(member).uploadKml("file", null));

        // The second insert fails in the database: the first one is rolled back with it.
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE UNIQUE INDEX test_area ON tc_geofences (area)");
        }
        assertThrows(Exception.class,
                () -> resource(member).uploadKml("file", kml(polygon("A", AREA), polygon("B", AREA))));

        assertTrue(all().isEmpty());
        assertEquals(0, linked(member));
        verifyNoInteractions(cacheManager, connectionManager);
    }

    @Test
    void aReadOnlyAccountCannotUpload() throws Exception {
        long reader = user("reader", true);
        assertThrows(SecurityException.class,
                () -> resource(reader).uploadKml("file", kml(polygon("A", AREA))));
        assertTrue(all().isEmpty());
    }

    @Test
    void theExportKeepsTheOrderOfTheIdsAndCanBeUploadedAgain() throws Exception {
        long first = stored("Zone 1", AREA);
        long second = stored("Zürich \"Süd\"/2", OTHER_AREA);
        long admin = ServiceAccountUser.ID;

        Response response = resource(admin).exportKml(List.of(second, first, second));
        byte[] file = (byte[]) response.getEntity();
        assertEquals(List.of(polygon("Zürich \"Süd\"/2", OTHER_AREA), polygon("Zone 1", AREA)),
                GeofenceKml.read(file, "file"));
        assertEquals("attachment; filename=\"geofences.kml\"; filename*=UTF-8''geofences.kml",
                response.getHeaderString("Content-Disposition"));
        assertEquals("attachment; filename=\"Z_rich _S_d__2.kml\"; filename*=UTF-8''Z%C3%BCrich%20_S%C3%BCd__2.kml",
                resource(admin).exportKml(List.of(second)).getHeaderString("Content-Disposition"));

        List<Geofence> again = resource(member).uploadKml("file", file);
        assertEquals(List.of("Zürich \"Süd\"/2 (2)", "Zone 1 (2)"), again.stream().map(Geofence::getName).toList());
        assertEquals(List.of(OTHER_AREA, AREA), again.stream().map(Geofence::getArea).toList());
    }

    @Test
    void theExportRefusesWhatTheAccountMayNotSeeAndWhatIsNoPolygon() throws Exception {
        List<Geofence> own = resource(member).uploadKml("file", kml(polygon("Own", AREA)));
        long hidden = stored("Other", OTHER_AREA);
        long circle = stored("Circle", "CIRCLE (47 8, 100)");

        long mine = own.getFirst().getId();
        assertEquals(200, resource(member).exportKml(List.of(mine)).getStatus());
        assertThrows(SecurityException.class, () -> resource(member).exportKml(List.of(mine, hidden)));
        assertThrows(BadRequestException.class, () -> resource(ServiceAccountUser.ID).exportKml(List.of(circle)));
        assertThrows(BadRequestException.class, () -> resource(member).exportKml(List.of()));
    }

}
