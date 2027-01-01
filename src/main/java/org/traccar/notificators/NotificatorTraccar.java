/*
 * Copyright 2020 - 2026 Anton Tananaev (anton@traccar.org)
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
package org.traccar.notificators;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.game.GamePushPhones;
import org.traccar.helper.WebHelper;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.notification.NotificationFormatter;
import org.traccar.notification.NotificationMessage;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.json.JsonObject;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.Entity;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

@Singleton
public class NotificatorTraccar extends Notificator implements PhoneNotificator {

    private static final Logger LOGGER = LoggerFactory.getLogger(NotificatorTraccar.class);

    private final Client client;
    private final GamePushPhones phones;

    private final String url;
    private final String key;

    public static class NotificationObject {
        @JsonProperty("title")
        private String title;
        @JsonProperty("body")
        private String body;
        @JsonProperty("sound")
        private String sound;
    }

    public static class Message {
        @JsonProperty("type")
        private String type;
        @JsonProperty("registration_ids")
        private String[] tokens;
        @JsonProperty("notification")
        private NotificationObject notification;
        @JsonProperty("priority")
        private boolean priority;
    }

    @Inject
    public NotificatorTraccar(
            Config config, NotificationFormatter notificationFormatter, Client client, GamePushPhones phones) {
        super(notificationFormatter);
        this.client = client;
        this.phones = phones;
        this.url = "https://www.traccar.org/push/";
        this.key = config.getString(Keys.NOTIFICATOR_TRACCAR_KEY);
    }

    @Override
    public CompletableFuture<Void> sendAsync(
            User user, NotificationMessage shortMessage, Event event, Position position) {
        return sendExcept(user, shortMessage, Set.of()).thenApply(skipped -> null);
    }

    @Override
    public CompletableFuture<Integer> sendExcept(User user, NotificationMessage shortMessage, Set<String> excluded) {
        if (!user.hasAttribute("notificationTokens")) {
            return CompletableFuture.completedFuture(0);
        }

        NotificationObject item = new NotificationObject();
        item.title = shortMessage.subject();
        item.body = shortMessage.digest();
        item.sound = "default";

        List<String> registrationTokens = Arrays.asList(user.getString("notificationTokens").split("[, ]"));
        String[] tokenArray = registrationTokens.stream()
                .filter(token -> !excluded.contains(token)).toArray(String[]::new);
        int skipped = registrationTokens.size() - tokenArray.length;
        if (tokenArray.length == 0) {
            return CompletableFuture.completedFuture(skipped);
        }

        Message message = new Message();
        message.type = "manager";
        message.tokens = tokenArray;
        message.notification = item;
        message.priority = shortMessage.priority();

        var request = client.target(url).request().header("Authorization", "key=" + key);
        return WebHelper.post(request, Entity.json(message), rawResponse -> {
            var json = rawResponse.readEntity(JsonObject.class);
            List<String> failedTokens = new LinkedList<>();
            var responses = json.getJsonArray("responses");
            for (int i = 0; i < responses.size(); i++) {
                var response = responses.getJsonObject(i);
                if (!response.getBoolean("success")) {
                    var error = response.getJsonObject("error");
                    String errorCode = error.getString("code");
                    if (errorCode.equals("messaging/invalid-argument")
                            || errorCode.equals("messaging/registration-token-not-registered")) {
                        failedTokens.add(tokenArray[i]);
                    }
                    LOGGER.warn("Push user {} error - {}", user.getId(), error.getString("message"));
                }
            }
            if (!failedTokens.isEmpty()) {
                phones.remove(user.getId(), failedTokens);
            }
        }).thenApply(done -> skipped);
    }

}
