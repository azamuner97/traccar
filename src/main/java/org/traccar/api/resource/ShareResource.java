/*
 * Copyright 2026 Anton Tananaev (anton@traccar.org)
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

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Date;
import java.util.Locale;

import org.traccar.api.BaseResource;
import org.traccar.api.signature.TokenManager;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.game.GameMirrorDevices;
import org.traccar.game.GameOwnershipService;
import org.traccar.game.GameSignIns;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

@Path("share")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ShareResource extends BaseResource {

    @Inject
    private Config config;

    @Inject
    private TokenManager tokenManager;

    @Inject
    private GameMirrorDevices mirrors;

    @Inject
    private GameSignIns signIns;

    @Inject
    private GameOwnershipService ownership;

    /** A link would outlive the role, the session and the account that gave the access to a game's device. */
    private void checkGame(User user, Class<? extends BaseModel> clazz, long id) throws StorageException {
        if (signIns.person(user.getId())) {
            throw new ForbiddenException("People of the game cannot share");
        }
        if (user.getAdministrator()) {
            return;
        }
        GameOwnershipService.Owned owned;
        try {
            owned = ownership.owned();
        } catch (Exception error) {
            throw new StorageException(error);
        }
        if ((clazz == Device.class ? owned.devices() : owned.groups()).contains(id)) {
            throw new ForbiddenException("Only administrators share devices and groups of a game session");
        }
    }

    private String share(User user, Class<? extends BaseModel> clazz, long id, Date expiration)
            throws StorageException, GeneralSecurityException, IOException {

        if (permissionsService.getServer().getBoolean(Keys.DEVICE_SHARE_DISABLE.getKey())) {
            throw new SecurityException("Sharing is disabled");
        }
        if (user.getTemporary()) {
            throw new SecurityException("Temporary user");
        }
        checkGame(user, clazz, id);
        if (user.getExpirationTime() != null && user.getExpirationTime().before(expiration)) {
            expiration = user.getExpirationTime();
        }

        BaseModel object = storage.getObject(clazz, new Request(
                new Columns.All(),
                new Condition.And(
                        new Condition.Equals("id", id),
                        new Condition.Permission(User.class, user.getId(), clazz).excludeTemporary())));
        if (object == null) {
            throw new SecurityException("Permanent access required for sharing");
        }

        String shareEmail;
        if (clazz == Device.class && !mirrors.contains(id)) {
            shareEmail = user.getEmail() + ":" + ((Device) object).getUniqueId();
        } else {
            shareEmail = user.getEmail() + ":" + clazz.getSimpleName().toLowerCase(Locale.ROOT) + ":" + object.getId();
        }

        User share = storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("email", shareEmail)));

        if (share == null) {
            share = new User();
            share.setName(clazz == Device.class ? ((Device) object).getName() : ((Group) object).getName());
            share.setEmail(shareEmail);
            share.setExpirationTime(expiration);
            share.setTemporary(true);
            share.setReadonly(true);
            share.setLimitCommands(user.getLimitCommands() || !config.getBoolean(Keys.WEB_SHARE_DEVICE_COMMANDS));
            share.setDisableReports(user.getDisableReports() || !config.getBoolean(Keys.WEB_SHARE_DEVICE_REPORTS));

            share.setId(storage.addObject(share, new Request(new Columns.Exclude("id"))));

            storage.addPermission(new Permission(User.class, share.getId(), clazz, id));
        }

        return tokenManager.generateToken(share.getId(), expiration);
    }

    @Path("device")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @POST
    public String shareDevice(
            @FormParam("deviceId") long deviceId,
            @FormParam("expiration") Date expiration) throws StorageException, GeneralSecurityException, IOException {
        return share(permissionsService.getUser(getUserId()), Device.class, deviceId, expiration);
    }

    @Path("group")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @POST
    public String shareGroup(
            @FormParam("groupId") long groupId,
            @FormParam("expiration") Date expiration) throws StorageException, GeneralSecurityException, IOException {
        return share(permissionsService.getUser(getUserId()), Group.class, groupId, expiration);
    }

}
