/*
 * Copyright 2015 - 2025 Anton Tananaev (anton@traccar.org)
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
package org.traccar.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jetty.ee10.websocket.server.JettyWebSocketServlet;
import org.eclipse.jetty.ee10.websocket.server.JettyWebSocketServletFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.api.security.LoginResult;
import org.traccar.api.security.LoginService;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.game.GameSignIns;
import org.traccar.helper.SessionHelper;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.storage.Storage;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;

@Singleton
public class AsyncSocketServlet extends JettyWebSocketServlet {

    private static final Logger LOGGER = LoggerFactory.getLogger(AsyncSocketServlet.class);

    private final Config config;
    private final ObjectMapper objectMapper;
    private final ConnectionManager connectionManager;
    private final Storage storage;
    private final LoginService loginService;
    private final GameSignIns signIns;

    @Inject
    public AsyncSocketServlet(
            Config config, ObjectMapper objectMapper, ConnectionManager connectionManager, Storage storage,
            LoginService loginService, GameSignIns signIns) {
        this.config = config;
        this.objectMapper = objectMapper;
        this.connectionManager = connectionManager;
        this.storage = storage;
        this.loginService = loginService;
        this.signIns = signIns;
    }

    @Override
    public void configure(JettyWebSocketServletFactory factory) {
        factory.setIdleTimeout(Duration.ofMillis(config.getLong(Keys.WEB_TIMEOUT)));
        factory.setCreator((req, resp) -> {
            LoginResult signIn = null;
            List<String> tokens = req.getParameterMap().get("token");
            if (tokens != null && !tokens.isEmpty()) {
                String token = tokens.iterator().next();
                try {
                    signIn = loginService.login(token);
                } catch (SecurityException e) {
                    LOGGER.debug("WebSocket sign-in refused", e);
                } catch (StorageException | GeneralSecurityException | IOException e) {
                    throw new RuntimeException(e);
                }
            } else if (SessionHelper.isSessionOriginValid(req.getHttpServletRequest())) {
                try {
                    signIn = signIn((HttpSession) req.getSession());
                } catch (StorageException e) {
                    throw new RuntimeException(e);
                }
            }
            if (signIn != null && signIn.getUser() != null) {
                return new AsyncSocket(objectMapper, connectionManager, storage, signIns,
                        signIn.getUser().getId(), signIn.getSignInsFrom());
            }
            resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Not signed in");
            return null;
        });
    }

    /** The sign-in of an HTTP session, if it still counts and the account is not disabled. */
    LoginResult signIn(HttpSession session) throws StorageException {
        Long userId = (Long) session.getAttribute(SessionHelper.USER_ID_KEY);
        long signInsFrom = SessionHelper.signInsFrom(session);
        if (userId == null || !signIns.valid(userId, signInsFrom)) {
            return null;
        }
        User user = storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("id", userId)));
        if (user == null) {
            return null;
        }
        try {
            user.checkDisabled();
        } catch (SecurityException e) {
            return null;
        }
        return new LoginResult(user, null, signInsFrom);
    }

}
