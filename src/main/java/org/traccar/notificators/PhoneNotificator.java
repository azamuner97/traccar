/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.notificators;

import org.traccar.model.User;
import org.traccar.notification.NotificationMessage;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** A notificator that sends to the phones whose push tokens a user has (attribute {@code notificationTokens}). */
public interface PhoneNotificator {

    /**
     * Sends to the user's phones except those with an {@code excluded} token; answers how many it left out, and fails
     * when the push service did not take the message. Tokens the service calls dead are removed from the user, which
     * is no failure; an error of a single phone is only logged when others got the message.
     */
    CompletableFuture<Integer> sendExcept(User user, NotificationMessage message, Set<String> excluded);

}
