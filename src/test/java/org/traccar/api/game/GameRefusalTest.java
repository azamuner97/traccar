package org.traccar.api.game;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.glassfish.jersey.jackson.JacksonFeature;
import org.glassfish.jersey.server.ApplicationHandler;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ContainerResponse;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.Test;
import org.traccar.api.ResourceErrorHandler;
import org.traccar.game.GameErrors;
import org.traccar.game.GameText;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** How refusals leave the server, through Jersey with Traccar's error handler. */
public class GameRefusalTest {

    private static final GameText TEXT = new GameText("Too late", "Zu spät");

    @Path("refusals")
    @Produces(MediaType.APPLICATION_JSON)
    public static class Refusals {

        @GET
        @Path("conflict")
        public String conflict() {
            throw GameErrors.conflict(TEXT);
        }

        @GET
        @Path("invalid")
        public String invalid() {
            throw GameErrors.invalid(TEXT);
        }

        @GET
        @Path("forbidden")
        public String forbidden() {
            throw GameErrors.forbidden(TEXT);
        }

        @GET
        @Path("missing")
        public String missing() {
            throw GameErrors.notFound(TEXT);
        }

        @GET
        @Path("operator")
        public String operator() {
            throw GameErrors.conflict("Timetable revision conflict");
        }
    }

    private final ApplicationHandler handler = new ApplicationHandler(new ResourceConfig(Refusals.class,
            ResourceErrorHandler.class, JacksonFeature.class));

    private String body(String path, int status) throws Exception {
        URI base = URI.create("http://localhost/api/");
        ContainerRequest request = new ContainerRequest(base, base.resolve("refusals/" + path), "GET", null,
                new MapPropertiesDelegate(), null);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ContainerResponse response = handler.apply(request, output).get();
        assertEquals(status, response.getStatus());
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void membersGetBothLanguagesInsteadOfAStackTrace() throws Exception {
        String expected = "{\"message\":\"Too late\",\"messageDe\":\"Zu spät\"}";
        assertEquals(expected, body("conflict", 409));
        assertEquals(expected, body("invalid", 400));
        assertEquals(expected, body("forbidden", 403));
        assertEquals(expected, body("missing", 404));
        assertTrue(body("operator", 409).startsWith("jakarta.ws.rs.WebApplicationException: Timetable revision"));
    }

}
