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

package net.william278.husksync.listener;

import net.william278.husksync.HuskSync;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.sync.DataSyncer;
import net.william278.husksync.user.OnlineUser;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@DisplayName("Shutdown Save Tests")
public class ShutdownSaveTests {

    private final HuskSync plugin = mock(HuskSync.class);
    private final DataSyncer syncer = mock(DataSyncer.class);
    private final OnlineUser user = mock(OnlineUser.class);
    @SuppressWarnings("unchecked")
    private final Consumer<OnlineUser> prepare = mock(Consumer.class);
    private final EventListener listener = new EventListener(plugin) {
        @Override
        protected void prepareShutdownSave(@NotNull OnlineUser user) {
            prepare.accept(user);
        }
    };

    @BeforeEach
    void setUp() {
        when(plugin.getDataSyncer()).thenReturn(syncer);
        when(plugin.getOnlineUsers()).thenReturn(Set.of(user));
        when(user.getUuid()).thenReturn(UUID.randomUUID());
    }

    @Test
    @DisplayName("Test held items are returned before the user is locked and saved")
    void preparesUserBeforeSave() {
        listener.handlePluginDisable();

        final InOrder order = inOrder(prepare, plugin, syncer);
        order.verify(prepare).accept(user);
        order.verify(plugin).lockPlayer(user.getUuid());
        order.verify(syncer).saveCurrentUserData(user, DataSnapshot.SaveCause.SERVER_SHUTDOWN);
        order.verify(syncer).awaitPendingSaves();
    }

    @Test
    @DisplayName("Test a user whose data has not been applied yet is left alone")
    void leavesLockedUserAlone() {
        when(plugin.isLocked(user.getUuid())).thenReturn(true);

        listener.handlePluginDisable();

        verify(prepare, never()).accept(any());
        verify(syncer, never()).saveCurrentUserData(any(), any());
    }

}
