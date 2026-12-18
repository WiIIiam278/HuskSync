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

package net.william278.husksync.data;

import com.google.common.base.Throwables;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

// Deeply nested items can overflow 1.21.5+'s SNBT parser (vanilla allows 512 levels), so retry with a bigger stack
@ApiStatus.Internal
public final class SnbtParser {

    // A cold parser needs ~1.4 MB of stack for 512 levels
    private static final long LARGE_STACK_SIZE = 4L * 1024 * 1024;

    private SnbtParser() {
    }

    public static <T> T parse(@NotNull Callable<T> parser) {
        try {
            return parser.call();
        } catch (StackOverflowError | RuntimeException e) {
            // NBT-API wraps the overflow in an NbtApiException
            if (Throwables.getCausalChain(e).stream().noneMatch(StackOverflowError.class::isInstance)) {
                throw e;
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        final FutureTask<T> task = new FutureTask<>(parser);
        final Thread thread = new Thread(null, task, "HuskSync SNBT Parser", LARGE_STACK_SIZE);
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get();
        } catch (ExecutionException e) {
            throw new IllegalStateException("Failed to parse SNBT on a larger stack", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while parsing SNBT", e);
        }
    }

}
