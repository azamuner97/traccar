package org.traccar.api.security;

import org.traccar.model.User;

import java.util.Date;

public class LoginResult {

    private final User user;
    private final Date expiration;
    private final long signInsFrom;

    public LoginResult(User user, Date expiration, long signInsFrom) {
        this.user = user;
        this.expiration = expiration;
        this.signInsFrom = signInsFrom;
    }

    public User getUser() {
        return user;
    }

    public Date getExpiration() {
        return expiration;
    }

    /** What the sign-in carries so that it can be ended, see {@link org.traccar.game.GameSignIns}. */
    public long getSignInsFrom() {
        return signInsFrom;
    }

}
