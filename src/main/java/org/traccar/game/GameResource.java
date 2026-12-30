/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

/**
 * A Traccar resource that a game session owns: a mirror device or a group (plan §1).
 *
 * <p>A row is {@code active} while the game uses it. A session set up before the server did it can have rows in the
 * state {@code retiring}: they still own the Traccar resource, but nobody sees it, until the next setup takes them
 * into use again. The Traccar ID is null after the resource was deleted in Traccar ({@code ON DELETE SET NULL}).
 */
public sealed interface GameResource permits GameResource.Mirror, GameResource.Group {

    String ACTIVE = "active";

    enum Kind { MIRROR, GROUP }

    long id();

    long gameSessionId();

    String state();

    Kind kind();

    default boolean active() {
        return ACTIVE.equals(state());
    }

    /** A mirror device that shows a source member's position to a role or to one member. */
    record Mirror(long id, long gameSessionId, Long deviceId, long sourceMemberId, String destinationRole,
                  Long destinationMemberId, String state) implements GameResource {

        @Override
        public Kind kind() {
            return Kind.MIRROR;
        }
    }

    /** A Traccar group with its purpose; per-member purposes name the member. */
    record Group(long id, long gameSessionId, Long groupId, String purpose, Long memberId, String state)
            implements GameResource {

        @Override
        public Kind kind() {
            return Kind.GROUP;
        }
    }

}
