/*
 * This file is part of HuskSync, licensed under the Apache License 2.0.
 *
 *  Copyright (c) William278 <will27528@gmail.com>
 *  Copyright (c) contributors
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package net.william278.husksync.sync;

import net.william278.husksync.HuskSync;
import net.william278.husksync.config.Settings;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.database.Database;
import net.william278.husksync.redis.RedisManager;
import net.william278.husksync.user.OnlineUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

@DisplayName("Lockstep Handover Tests")
public class LockstepHandoverTests {

    private static final int HELD_TIMEOUT_TICKS = 600;

    private final HuskSync plugin = mock(HuskSync.class);
    private final RedisManager redis = mock(RedisManager.class);
    private final Database database = mock(Database.class);
    private final OnlineUser user = mock(OnlineUser.class);
    private final DataSnapshot.Packed data = mock(DataSnapshot.Packed.class);
    private final Queue<Runnable> scheduled = new ArrayDeque<>();
    private long scheduledTicks;

    @BeforeEach
    void setUp() {
        when(plugin.getRedisManager()).thenReturn(redis);
        when(plugin.getDatabase()).thenReturn(database);
        when(plugin.getSettings()).thenReturn(mock(Settings.class, RETURNS_DEEP_STUBS));
        when(plugin.getServerName()).thenReturn("hub");
        when(plugin.isEventThread()).thenReturn(true);
        when(user.getUuid()).thenReturn(UUID.randomUUID());
        when(user.getName()).thenReturn("Steve");
        when(user.createSnapshot(any())).thenReturn(data);
        when(data.getSaveCause()).thenReturn(DataSnapshot.SaveCause.DISCONNECT);
        when(database.getLatestSnapshot(user)).thenReturn(Optional.of(data));
        doAnswer(call -> {
            scheduled.add(call.getArgument(0));
            scheduledTicks += call.<Long>getArgument(1);
            return null;
        }).when(plugin).runAsyncDelayed(any(), anyLong());
    }

    @Test
    @DisplayName("Test a user is handed over while the database write is stuck")
    void handsOverBeforeDatabaseWrite() throws InterruptedException {
        final CountDownLatch stuck = new CountDownLatch(1);
        when(redis.setUserData(user, data)).thenReturn(true);
        doAnswer(call -> {
            stuck.await();
            return null;
        }).when(database).addSnapshot(user, data);

        new LockstepDataSyncer(plugin).syncSaveUserData(user);

        try {
            verify(redis, timeout(5000)).setUserCheckedOut(user, false);
            verify(plugin, timeout(5000)).unlockPlayer(user.getUuid());
        } finally {
            stuck.countDown();
        }
        verify(database, timeout(5000)).addSnapshot(user, data);
    }

    @Test
    @DisplayName("Test a user is only released after the database write if Redis fails")
    void releasesAfterDatabaseWriteWithoutRedis() {
        when(redis.setUserData(user, data)).thenReturn(false);

        new LockstepDataSyncer(plugin).syncSaveUserData(user);

        verify(plugin, timeout(5000)).unlockPlayer(user.getUuid());
        final InOrder order = inOrder(database, redis);
        order.verify(database).addSnapshot(user, data);
        order.verify(redis).clearUserData(user);
        order.verify(redis).setUserCheckedOut(user, false);
    }

    @Test
    @DisplayName("Test data held by another server is awaited past the normal timeout")
    void awaitsDataHeldElsewhere() {
        when(redis.getUserCheckedOut(user)).thenReturn(Optional.of("dungeon"));
        new LockstepDataSyncer(plugin).syncApplyUserData(user);
        runUntilTicks(300);
        verify(database, never()).getLatestSnapshot(user);

        when(redis.getUserCheckedOut(user)).thenReturn(Optional.empty());
        when(redis.getUserData(user)).thenReturn(Optional.of(data));
        when(data.getTimestamp()).thenReturn(OffsetDateTime.now());
        runUntilTicks(HELD_TIMEOUT_TICKS);

        verify(user).applySnapshot(data, DataSnapshot.UpdateCause.SYNCHRONIZED);
        verify(database, never()).getLatestSnapshot(user);
    }

    @Test
    @DisplayName("Test an unresponsive server loses its checkout after the long timeout")
    void takesOverFromUnresponsiveServer() {
        when(redis.getUserCheckedOut(user)).thenReturn(Optional.of("dungeon"));
        new LockstepDataSyncer(plugin).syncApplyUserData(user);
        runUntilTicks(HELD_TIMEOUT_TICKS + 20);

        verify(redis).setUserCheckedOut(user, true);
        verify(user).applySnapshot(data, DataSnapshot.UpdateCause.SYNCHRONIZED);
        assertTrue(scheduled.isEmpty());
    }

    private void runUntilTicks(long ticks) {
        while (scheduledTicks <= ticks && !scheduled.isEmpty()) {
            scheduled.remove().run();
        }
    }

}
