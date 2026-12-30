/*
 * Copyright 2018 - 2026 Anton Tananaev (anton@traccar.org)
 * Copyright 2018 Andrey Kunitsyn (andrey@traccar.org)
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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.core.ApiFutureCallback;
import com.google.api.core.ApiFutures;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.AndroidNotification;
import com.google.firebase.messaging.ApnsConfig;
import com.google.firebase.messaging.Aps;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.MulticastMessage;
import com.google.firebase.messaging.SendResponse;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.Event;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.notification.NotificationFormatter;
import org.traccar.notification.NotificationMessage;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

@Singleton
public class NotificatorFirebase extends Notificator implements PhoneNotificator {

    private static final Logger LOGGER = LoggerFactory.getLogger(NotificatorFirebase.class);

    /** The most phones Firebase takes in one call. */
    private static final int MAX_TOKENS = 500;

    private final Storage storage;
    private final CacheManager cacheManager;
    private final ObjectMapper objectMapper;
    private final String mode;
    private final FirebaseMessaging firebaseMessaging;

    /** What became of a message; {@code failure} is an error other than a dead token, null without one. */
    private record Result(int skipped, boolean delivered, FirebaseMessagingException failure) {
    }

    @Inject
    public NotificatorFirebase(
            Config config, NotificationFormatter notificationFormatter,
            Storage storage, CacheManager cacheManager, ObjectMapper objectMapper) throws IOException {
        this(config, notificationFormatter, storage, cacheManager, objectMapper, createMessaging(config));
    }

    NotificatorFirebase(
            Config config, NotificationFormatter notificationFormatter,
            Storage storage, CacheManager cacheManager, ObjectMapper objectMapper,
            FirebaseMessaging firebaseMessaging) {
        super(notificationFormatter);
        this.storage = storage;
        this.cacheManager = cacheManager;
        this.objectMapper = objectMapper;
        this.mode = config.getString(Keys.NOTIFICATOR_FIREBASE_MODE);
        this.firebaseMessaging = firebaseMessaging;
    }

    private static FirebaseMessaging createMessaging(Config config) throws IOException {
        InputStream serviceAccount = new ByteArrayInputStream(
                config.getString(Keys.NOTIFICATOR_FIREBASE_SERVICE_ACCOUNT).getBytes(StandardCharsets.UTF_8));

        FirebaseOptions options = FirebaseOptions.builder()
                .setCredentials(GoogleCredentials.fromStream(serviceAccount))
                .build();

        return FirebaseMessaging.getInstance(
                FirebaseApp.initializeApp(options, "manager"));
    }

    @Override
    public CompletableFuture<Void> sendAsync(User user, NotificationMessage message, Event event, Position position) {
        return send(user, message, event, position, Set.of()).thenApply(result -> null);
    }

    @Override
    public CompletableFuture<Integer> sendExcept(User user, NotificationMessage message, Set<String> excluded) {
        return send(user, message, null, null, excluded).thenApply(result -> {
            // Firebase answers for each phone, also when it is unreachable or refuses the service account.
            if (!result.delivered() && result.failure() != null) {
                throw new CompletionException(result.failure());
            }
            return result.skipped();
        });
    }

    private CompletableFuture<Result> send(
            User user, NotificationMessage message, Event event, Position position, Set<String> excluded) {
        if (!user.hasAttribute("notificationTokens")) {
            return CompletableFuture.completedFuture(new Result(0, false, null));
        }

        List<String> registrationTokens = new ArrayList<>(
                Arrays.asList(user.getString("notificationTokens").split("[, ]")));
        registrationTokens.removeIf(String::isEmpty);
        List<String> tokens = registrationTokens.stream().filter(token -> !excluded.contains(token)).toList();
        int skipped = registrationTokens.size() - tokens.size();

        var batches = Lists.partition(tokens, MAX_TOKENS).stream()
                .map(batch -> sendBatch(createMessage(message, event, position, batch))).toList();
        return CompletableFuture.allOf(batches.toArray(CompletableFuture[]::new)).thenApply(done -> {
            List<SendResponse> responses = batches.stream()
                    .flatMap(batch -> batch.join().getResponses().stream()).toList();
            boolean delivered = false;
            FirebaseMessagingException failure = null;
            List<String> failedTokens = new LinkedList<>();
            for (int i = 0; i < responses.size(); i++) {
                if (responses.get(i).isSuccessful()) {
                    delivered = true;
                    continue;
                }
                FirebaseMessagingException exception = responses.get(i).getException();
                MessagingErrorCode error = exception.getMessagingErrorCode();
                if (error == MessagingErrorCode.INVALID_ARGUMENT || error == MessagingErrorCode.UNREGISTERED) {
                    failedTokens.add(tokens.get(i));
                } else {
                    failure = exception;
                }
                LOGGER.warn("Firebase user {} error", user.getId(), exception);
            }
            if (!failedTokens.isEmpty()) {
                registrationTokens.removeAll(failedTokens);
                if (registrationTokens.isEmpty()) {
                    user.removeAttribute("notificationTokens");
                } else {
                    user.set("notificationTokens", String.join(",", registrationTokens));
                }
                try {
                    storage.updateObject(user, new Request(
                            new Columns.Include("attributes"),
                            new Condition.Equals("id", user.getId())));
                    cacheManager.invalidateObject(true, User.class, user.getId(), ObjectOperation.UPDATE);
                } catch (Exception e) {
                    LOGGER.warn("Firebase token cleanup error", e);
                }
            }
            return new Result(skipped, delivered, failure);
        });
    }

    private MulticastMessage createMessage(
            NotificationMessage message, Event event, Position position, List<String> tokens) {
        var androidConfig = AndroidConfig.builder()
                .setNotification(AndroidNotification.builder().setSound("default").build());

        var apnsConfig = ApnsConfig.builder()
                .setAps(Aps.builder().setSound("default").build());

        if (message.priority()) {
            androidConfig.setPriority(AndroidConfig.Priority.HIGH);
            apnsConfig.putHeader("apns-priority", "10");
        }

        var messageBuilder = MulticastMessage.builder()
                .setAndroidConfig(androidConfig.build())
                .setApnsConfig(apnsConfig.build())
                .addAllTokens(tokens);

        // Without an event there is no data that an app could show instead of the text.
        if (!"data".equals(mode) || event == null) {
            messageBuilder.setNotification(com.google.firebase.messaging.Notification.builder()
                    .setTitle(message.subject())
                    .setBody(message.digest())
                    .build());
        }

        if (event != null) {
            messageBuilder.putData("eventId", String.valueOf(event.getId()));
            if (!"direct".equals(mode)) {
                try {
                    messageBuilder.putData("event", objectMapper.writeValueAsString(event));
                    if (position != null) {
                        messageBuilder.putData("position", objectMapper.writeValueAsString(position));
                    }
                } catch (JsonProcessingException e) {
                    LOGGER.warn("Firebase data serialization error", e);
                }
            }
        }

        return messageBuilder.build();
    }

    private CompletableFuture<BatchResponse> sendBatch(MulticastMessage message) {
        var future = new CompletableFuture<BatchResponse>();
        ApiFutures.addCallback(firebaseMessaging.sendEachForMulticastAsync(message), new ApiFutureCallback<>() {
            @Override
            public void onSuccess(BatchResponse result) {
                future.complete(result);
            }

            @Override
            public void onFailure(Throwable throwable) {
                future.completeExceptionally(throwable);
            }
        }, MoreExecutors.directExecutor());
        return future;
    }

}
