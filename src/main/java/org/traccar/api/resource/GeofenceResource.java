/*
 * Copyright 2016 - 2026 Anton Tananaev (anton@traccar.org)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.api.resource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.traccar.api.ExtendedObjectResource;
import org.traccar.api.security.ServiceAccountUser;
import org.traccar.game.GameErrors;
import org.traccar.game.GamePlayingFieldService;
import org.traccar.game.GameTransactions;
import org.traccar.game.GeofenceKml;
import org.traccar.model.Geofence;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@Path("geofences")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class GeofenceResource extends ExtendedObjectResource<Geofence> {

    @Inject
    private GameTransactions transactions;

    @Inject
    private GamePlayingFieldService playingFields;

    public GeofenceResource() {
        super(Geofence.class, "name", List.of("name"));
    }

    @Path("{id}")
    @PUT
    @Override
    public Response update(@PathParam("id") long id, Geofence entity) throws Exception {
        checkPathId(id, entity.getId());
        permissionsService.checkWritePermission(Geofence.class, getUserId(), id);
        permissionsService.checkEdit(getUserId(), entity, false, false);
        playingFields.editing(id);
        Response response = super.update(id, entity);
        playingFields.edited(id);
        return response;
    }

    @Path("kml")
    @GET
    @Produces(GeofenceKml.MEDIA_TYPE)
    public Response exportKml(@QueryParam("id") List<Long> ids) throws StorageException {
        if (ids.isEmpty()) {
            throw GameErrors.invalid("Choose at least one geofence to export.");
        }
        List<GeofenceKml.Polygon> polygons = new ArrayList<>();
        for (long id : new LinkedHashSet<>(ids)) {
            permissionsService.checkPermission(Geofence.class, getUserId(), id);
            Geofence geofence = storage.getObject(Geofence.class, new Request(
                    new Columns.All(), new Condition.Equals("id", id)));
            if (geofence == null) {
                throw GameErrors.notFound("Geofence not found");
            }
            polygons.add(new GeofenceKml.Polygon(geofence.getName(), geofence.getArea()));
        }
        String name = polygons.size() == 1 ? polygons.getFirst().name() : "geofences";
        return Response.ok(GeofenceKml.write(polygons).getBytes(StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, attachment(name)).build();
    }

    /** Creates one hidden geofence per polygon of the file, all or none, as {@code POST /geofences} would. */
    @Path("kml")
    @POST
    @Consumes(GeofenceKml.MEDIA_TYPE)
    public List<Geofence> uploadKml(@QueryParam("name") String fileName, byte[] kml) throws Exception {
        long userId = getUserId();
        permissionsService.checkEdit(userId, new Geofence(), true, false);
        List<GeofenceKml.Polygon> polygons = GeofenceKml.read(kml != null ? kml : new byte[0], fileName);

        List<Geofence> created = transactions.write(transaction -> {
            Set<String> names = new HashSet<>(transaction.list("SELECT name FROM tc_geofences",
                    rows -> rows.getString(1).toLowerCase(Locale.ROOT)));
            List<Geofence> geofences = new ArrayList<>();
            for (GeofenceKml.Polygon polygon : polygons) {
                Geofence geofence = new Geofence();
                geofence.setName(GeofenceKml.freeName(polygon.name(), names));
                geofence.setArea(polygon.area());
                geofence.set("hide", true);
                geofence.setId(transaction.insert(
                        "INSERT INTO tc_geofences (name, area, attributes) VALUES (?, ?, ?)",
                        geofence.getName(), geofence.getArea(), "{\"hide\":true}"));
                if (userId != ServiceAccountUser.ID) {
                    transaction.update("INSERT INTO tc_user_geofence (userid, geofenceid) VALUES (?, ?)",
                            userId, geofence.getId());
                }
                geofences.add(geofence);
            }
            return geofences;
        });

        for (Geofence geofence : created) {
            announceAdded(geofence);
        }
        return created;
    }

    /** A download named after the geofence; {@code filename*} carries what a plain header cannot (RFC 5987). */
    private static String attachment(String name) {
        String safe = name.replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|;]", "_").strip();
        String file = (safe.isEmpty() ? "geofence" : safe) + ".kml";
        return "attachment; filename=\"" + file.replaceAll("[^ -~]", "_") + "\"; filename*=UTF-8''"
                + URLEncoder.encode(file, StandardCharsets.UTF_8).replace("+", "%20");
    }

}
