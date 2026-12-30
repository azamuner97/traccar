/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.handler.network;

import io.netty.buffer.ByteBuf;
import org.traccar.game.GameTrackerKeys;

import java.nio.charset.StandardCharsets;

/**
 * Copies the bytes a connection receives with every key of a game tracker ({@link GameTrackerKeys}) replaced by
 * asterisks, for logs and for forwarding. It remembers where the last bytes ended, because a key can arrive in two
 * parts.
 */
final class TrackerKeyMask {

    private static final byte[] PREFIX = GameTrackerKeys.PREFIX.getBytes(StandardCharsets.US_ASCII);
    private static final int NAME = PREFIX.length - 1;

    private int matched;
    private boolean masking;

    /** The readable bytes, without moving the reader index. */
    byte[] read(ByteBuf buffer) {
        byte[] data = new byte[buffer.readableBytes()];
        buffer.getBytes(buffer.readerIndex(), data);
        for (int i = 0; i < data.length; i++) {
            byte value = data[i];
            if (masking && keyCharacter(value)) {
                data[i] = '*';
            } else if (matched == NAME && (value == PREFIX[NAME] || value == '%')) {
                // The underscore can be escaped in a form.
                masking = true;
                matched = 0;
            } else {
                masking = false;
                matched = value == PREFIX[matched] ? matched + 1 : value == PREFIX[0] ? 1 : 0;
            }
        }
        return data;
    }

    private static boolean keyCharacter(byte value) {
        return value >= '0' && value <= '9' || value >= 'A' && value <= 'Z' || value >= 'a' && value <= 'z'
                || value == '-' || value == '_' || value == '%';
    }

}
