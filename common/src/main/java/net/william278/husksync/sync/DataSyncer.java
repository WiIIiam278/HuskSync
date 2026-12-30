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
import net.william278.husksync.api.HuskSyncAPI;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.database.Database;
import net.william278.husksync.redis.RedisManager;
import net.william278.husksync.user.OnlineUser;
import net.william278.husksync.user.User;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Blocking;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * Handles the synchronization of data when a player changes servers or logs in
 *
 * @since 3.1
 */
public abstract class DataSyncer {

    // Bounds on retries for DISCONNECT save database writes while the plugin is disabling
    private static final long SHUTDOWN_CRITICAL_DB_ATTEMPTS = 3;
    private static final long SHUTDOWN_CRITICAL_DB_RETRY_BACKOFF_MILLIS = 250;

    // Bounds on the configurable shutdown save timeout to prevent exceeding a typical 60s server watchdog
    private static final long MIN_SHUTDOWN_SAVE_TIMEOUT_MILLIS = 5000;
    private static final long MAX_SHUTDOWN_SAVE_TIMEOUT_MILLIS = 50000;

    // How fresh a Redis snapshot must be to skip staleness checks in #applyLatestSnapshot
    private static final long REDIS_SNAPSHOT_STALE_THRESHOLD_SECONDS = 5;
    // Maximum tick backoff between poll attempts in #pollForRedisData
    private static final long REDIS_SNAPSHOT_MAX_POLL_TICK_DELAY = 10;
    // How long to poll before falling back to the database. Must be kept equal to the staleness threshold
    private static final long REDIS_SNAPSHOT_MAX_POLL_TICKS = 20 * REDIS_SNAPSHOT_STALE_THRESHOLD_SECONDS;
    // How long to poll while another server still holds the user's data. That server may be frozen, and the database
    // does not have their latest snapshot until it saves, so falling back early would roll the player back
    private static final long HELD_DATA_MAX_POLL_TICKS = 20 * 30;

    // Save causes triggered by shutdown which if not written correctly may cause rollbacks and duplication.
    // Preferred over a Redis snapshot older than REDIS_SNAPSHOT_STALE_THRESHOLD_SECONDS upon player rejoin.
    private static final Set<String> SHUTDOWN_CRITICAL_CAUSES = Set.of(
            DataSnapshot.SaveCause.SERVER_SHUTDOWN.name(),
            DataSnapshot.SaveCause.DISCONNECT.name()
    );

    protected final HuskSync plugin;
    private final Map<CompletableFuture<Void>, User> pendingSaves = new ConcurrentHashMap<>();
    private final Map<UUID, SaveLock> saveLocks = new ConcurrentHashMap<>();

    // Runs any tracked saves immediately, so that saves made as the server stops can still complete.
    // Server scheduler risks data loss if the server stops before starting tasks on the next tick.
    private final ExecutorService saveExecutor = Executors.newCachedThreadPool(runnable -> {
        final Thread thread = new Thread(runnable, "HuskSync Save Thread");
        thread.setDaemon(true);
        return thread;
    });

    @ApiStatus.Internal
    protected DataSyncer(@NotNull HuskSync plugin) {
        this.plugin = plugin;
    }

    /**
     * API-exposed constructor for a {@link DataSyncer}
     *
     * @param api instance of the {@link HuskSyncAPI}
     */
    @SuppressWarnings("unused")
    public DataSyncer(@NotNull HuskSyncAPI api) {
        this(api.getPlugin());
    }

    /**
     * Called when the plugin is enabled
     */
    public void initialize() {
    }

    /**
     * Called when the plugin is disabled
     */
    public void terminate() {
    }

    /**
     * Called when a user's data should be fetched and applied to them as part of a synchronization process
     *
     * @param user the user to fetch data for
     */
    public abstract void syncApplyUserData(@NotNull OnlineUser user);

    /**
     * Called when a user's data should be serialized and saved as part of a synchronization process
     *
     * @param user the user to save
     */
    public abstract void syncSaveUserData(@NotNull OnlineUser user);

    /**
     * Save a user's current data, tracking the save so that {@link #awaitPendingSaves} can wait
     * for it to complete during shutdown, rather than losing it if the plugin disables mid-save
     * <p>
     * Disconnect and shutdown saves take their snapshot on the calling thread in ({@link
     * #takeSnapshotAndSave}), so they aren't lost if the server stops straight afterwards. Other
     * saves are dropped if a user disconnects before they're written, as these saves are newer.
     *
     * @param onlineUser the user to save data for
     * @param cause      the save cause
     * @return A future which will complete once the save (and any resulting Redis write) has finished
     * @since 4.1.0
     */
    public CompletableFuture<Void> saveCurrentUserData(@NotNull OnlineUser onlineUser, @NotNull DataSnapshot.SaveCause cause) {
        final BiConsumer<User, DataSnapshot.Packed> after = (user, data) -> {
            if (!getRedis().setUserData(user, data) && isShutdownCritical(data.getSaveCause())) {
                // Fresh snapshot couldn't be confirmed on Redis, drop the stale LATEST_SNAPSHOT key
                // Next login will use the verified database snapshot, to avoid any item duplication
                getRedis().clearUserData(user);
            }
        };
        // Disconnect and shutdown saves can happen as the server stops, so take the snapshot on this thread now
        if (isShutdownCritical(cause)) {
            return takeSnapshotAndSave(onlineUser, cause, after);
        }
        // Any other saves can take their snapshot on the HuskSync save thread
        // N.B. these other saves can be dropped if the user disconnects first
        return runTrackedAsync(onlineUser, () -> saveData(onlineUser, onlineUser.createSnapshot(cause), null, after, true));
    }

    // TODO - consider making these various 'save' method names and their flow clearer for future maintainers
    /**
     * Save a user's current data so it isn't lost if a server stops after, e.g. a player disconnecting as
     * part of a restart. Stopping servers may not tick again, so this save doesn't depend on a tick to run.
     * <p>
     * The snapshot is taken and any {@link net.william278.husksync.event.DataSaveEvent} fired on the calling thread,
     * e.g. during the player's quit event. The database and Redis writes start immediately on a HuskSync thread, and
     * server shutdowns wait for them, up to the configured timeout, before closing connections.
     * <p>
     * When called from a thread other than the server thread, the event can't be fired immediately, so it's fired on
     * a later server tick instead, followed by the writes. Shutdowns don't wait for these, so they may be lost if the
     * server stops first.
     *
     * @param onlineUser the user to save data for
     * @param cause      the save cause
     * @param after      a consumer to run once the snapshot is saved, or {@code null}
     * @return A future which completes once the snapshot is saved and {@code after} has run. If the DataSaveEvent is
     * cancelled, it completes immediately, and if called off the server thread, once the event has been scheduled
     * @since 4.1.0
     */
    protected CompletableFuture<Void> takeSnapshotAndSave(@NotNull OnlineUser onlineUser,
                                                          @NotNull DataSnapshot.SaveCause cause,
                                                          @Nullable BiConsumer<User, DataSnapshot.Packed> after) {
        return takeSnapshotAndSave(onlineUser, cause, null, after);
    }

    /**
     * As {@link #takeSnapshotAndSave(OnlineUser, DataSnapshot.SaveCause, BiConsumer)}, also running {@code before}
     * once the snapshot is final and just before it's written to the database.
     *
     * @param before a consumer to run before the (possibly slow) database write, or {@code null}
     */
    protected CompletableFuture<Void> takeSnapshotAndSave(@NotNull OnlineUser onlineUser,
                                                          @NotNull DataSnapshot.SaveCause cause,
                                                          @Nullable BiConsumer<User, DataSnapshot.Packed> before,
                                                          @Nullable BiConsumer<User, DataSnapshot.Packed> after) {
        final DataSnapshot.Packed data;
        final boolean eventFired;
        final boolean cancelled;
        try {
            data = onlineUser.createSnapshot(cause);
            eventFired = shouldFireDataSaveEvent(data) && plugin.isEventThread();
            cancelled = eventFired && plugin.fireIsCancelled(plugin.getDataSaveEvent(onlineUser, data));
        } catch (Throwable t) {
            plugin.log(Level.WARNING, "Failed to save %s data for player %s (%s): %s".formatted(
                    cause.name(), onlineUser.getName(), onlineUser.getUuid(), t.getMessage()), t);
            return CompletableFuture.failedFuture(t);
        }
        if (cancelled) {
            return CompletableFuture.completedFuture(null);
        }
        // If the event was fired above, just write the snapshot. Otherwise, saveData() writes it straight away when no
        // event is due (e.g. shutdown saves), or first dispatches an event that couldn't be fired on the calling thread
        return runTrackedAsync(onlineUser, () -> {
            if (eventFired) {
                addSnapshotToDatabase(onlineUser, data, before, after, false);
            } else {
                saveData(onlineUser, data, before, after, false); // saveData() will fire the event, if it should be fired
            }
        });
    }

    /**
     * Save a {@link DataSnapshot.Packed user's data snapshot} to the database,
     * first firing the {@link net.william278.husksync.event.DataSaveEvent}. This will not update data on Redis.
     *
     * @param user  the user to save the data for
     * @param data  the data to save
     * @param after a consumer to run after data has been saved. Will be run async (off the main thread).
     * @apiNote Data will not be saved if the {@link net.william278.husksync.event.DataSaveEvent} is canceled.
     * Note that this method can also edit the data before saving it.
     * @implNote Note that the {@link net.william278.husksync.event.DataSaveEvent} will <b>not</b> be fired if
     * {@code fireDataSaveEvent()} is {@code false} (e.g., with the SERVER_SHUTDOWN cause).
     * @since 3.3.2
     */
    @Blocking
    public void saveData(@NotNull User user, @NotNull DataSnapshot.Packed data,
                         @Nullable BiConsumer<User, DataSnapshot.Packed> after) {
        saveData(user, data, null, after, false);
    }

    @Blocking
    private void saveData(@NotNull User user, @NotNull DataSnapshot.Packed data,
                          @Nullable BiConsumer<User, DataSnapshot.Packed> before,
                          @Nullable BiConsumer<User, DataSnapshot.Packed> after, boolean dropIfDisconnected) {
        if (!shouldFireDataSaveEvent(data)) {
            addSnapshotToDatabase(user, data, before, after, dropIfDisconnected);
            return;
        }
        plugin.fireEvent(
                plugin.getDataSaveEvent(user, data),
                (event) -> addSnapshotToDatabase(user, data, before, after, dropIfDisconnected)
        );
    }

    // Whether to fire a DataSaveEvent before saving. False if the plugin is disabling, as the event and write would
    // dispatch via the server scheduler, which a stopping server may not run and #awaitPendingSaves won't wait for.
    private boolean shouldFireDataSaveEvent(@NotNull DataSnapshot.Packed data) {
        return data.getSaveCause().fireDataSaveEvent() && !plugin.isDisabling();
    }

    /**
     * Save a {@link DataSnapshot.Packed user's data snapshot} to the database,
     * first firing the {@link net.william278.husksync.event.DataSaveEvent}. This will not update data on Redis.
     *
     * @param user the user to save the data for
     * @param data the data to save
     * @apiNote Data will not be saved if the {@link net.william278.husksync.event.DataSaveEvent} is canceled.
     * Note that this method can also edit the data before saving it.
     * @implNote Note that the {@link net.william278.husksync.event.DataSaveEvent} will <b>not</b> be fired if
     * {@code fireDataSaveEvent()} is {@code false} (e.g., with the SERVER_SHUTDOWN cause).
     * @since 3.3.3
     */
    public void saveData(@NotNull User user, @NotNull DataSnapshot.Packed data) {
        saveData(user, data, null);
    }

    // Adds a snapshot to the database and runs the after consumer, one at a time for each user. 
    // The save gets dropped if the user has left by its turn, as the save made then is newer.
    @Blocking
    private void addSnapshotToDatabase(@NotNull User user, @NotNull DataSnapshot.Packed data,
                                       @Nullable BiConsumer<User, DataSnapshot.Packed> before,
                                       @Nullable BiConsumer<User, DataSnapshot.Packed> after, boolean dropIfDisconnected) {
        runWithSaveLock(user, () -> {
            if (dropIfDisconnected && hasDisconnected(user)) {
                plugin.debug(String.format("[%s] Dropped a save as they've left (save cause: %s, timestamp: %s)",
                        user.getName(), data.getSaveCause(), data.getTimestamp()));
                return;
            }
            plugin.debug(String.format("[%s] Saving data (save cause: %s, timestamp: %s, id: %s)",
                    user.getName(), data.getSaveCause(), data.getTimestamp(), data.getId()));
            if (before != null) {
                before.accept(user, data);
            }
            persistSnapshot(user, data);
            if (dropIfDisconnected && hasDisconnected(user)) {
                plugin.debug(String.format("[%s] Not setting Redis data as they've left (save cause: %s)",
                        user.getName(), data.getSaveCause()));
                return;
            }
            if (after != null) {
                after.accept(user, data);
            }
        });
    }

    // Whether a user has left, or is locked while their data is saved (i.e. disconnect or server shutdown)
    private boolean hasDisconnected(@NotNull User user) {
        return plugin.getDisconnectingPlayers().contains(user.getUuid()) || plugin.isLocked(user.getUuid());
    }

    // Run a save holding the user's save lock, which is removed once none of their saves are using it
    @Blocking
    private void runWithSaveLock(@NotNull User user, @NotNull Runnable save) {
        final SaveLock lock = saveLocks.compute(user.getUuid(),
                (uuid, held) -> held == null ? new SaveLock() : held.share());
        try {
            synchronized (lock) {
                save.run();
            }
        } finally {
            saveLocks.computeIfPresent(user.getUuid(), (uuid, held) -> held.release() ? null : held);
        }
    }

    // Writes a snapshot to the database, verifying and retrying DISCONNECT snapshots while the plugin is disabling.
    // A failed write here would likely result in player inventory rollback (and item duplication) on the next login.
    @Blocking
    private void persistSnapshot(@NotNull User user, @NotNull DataSnapshot.Packed data) {
        final boolean verifyAndRetry = plugin.isDisabling()
                && DataSnapshot.SaveCause.DISCONNECT.name().equals(data.getSaveCause().name());
        if (!verifyAndRetry) {
            getDatabase().addSnapshot(user, data);
            return;
        }
        for (int attempt = 1; attempt <= SHUTDOWN_CRITICAL_DB_ATTEMPTS; attempt++) {
            final boolean alreadyPersisted = attempt > 1 && getDatabase().getSnapshot(user, data.getId()).isPresent();
            if (!alreadyPersisted) {
                // Only the first attempt runs a normal #addSnapshot and rotates out a previous backup
                if (attempt == 1) {
                    getDatabase().addSnapshot(user, data);
                } else {
                    getDatabase().addSnapshotWithoutRotation(user, data);
                }
            }
            if (alreadyPersisted || getDatabase().getSnapshot(user, data.getId()).isPresent()) {
                return;
            }
            plugin.log(Level.WARNING, "Database save for %s (%s) unconfirmed on attempt %d/%d; retrying".formatted(
                    user.getName(), data.getSaveCause().name(), attempt, SHUTDOWN_CRITICAL_DB_ATTEMPTS));
            if (attempt < SHUTDOWN_CRITICAL_DB_ATTEMPTS) {
                try {
                    Thread.sleep(SHUTDOWN_CRITICAL_DB_RETRY_BACKOFF_MILLIS);
                } catch (InterruptedException ignored) {
                }
            }
        }
        plugin.log(Level.SEVERE, ("Could not confirm %s's data reached the database after %d attempts "
                + "(it may still have been written); check database health").formatted(
                user.getName(), SHUTDOWN_CRITICAL_DB_ATTEMPTS));
    }

    // Set a user's data from the database, or set them as a new user
    @ApiStatus.Internal
    protected void setUserFromDatabase(@NotNull OnlineUser user) {
        try {
            getDatabase().getLatestSnapshot(user).ifPresentOrElse(
                    snapshot -> user.applySnapshot(snapshot, DataSnapshot.UpdateCause.SYNCHRONIZED),
                    () -> user.completeSync(true, DataSnapshot.UpdateCause.NEW_USER, plugin)
            );
        } catch (Throwable e) {
            plugin.log(Level.WARNING, "Failed to set %s's data from the database".formatted(user.getName()), e);
            user.completeSync(false, DataSnapshot.UpdateCause.SYNCHRONIZED, plugin);
        }
    }

    /**
     * Apply the latest snapshot data, either from Redis or the database, for a user during sync.
     * <p>
     * Fresh Redis snapshots are applied immediately, database only gets queried if a snapshot is older than
     * {@link #REDIS_SNAPSHOT_STALE_THRESHOLD_SECONDS}, after which the Redis snapshot gets assumed as stale.
     * <p>
     * If the Redis snapshot is stale, then the database snapshot gets evaluated, to check if it has a newer,
     * shutdown-critical snapshot - i.e. any save that a server shutdown could have failed to save to Redis.
     * <p>
     * Otherwise, the Redis snapshot is applied as-is. A normal sync should have matching database and Redis
     * snapshots, and newer database snapshots from a non-shutdown cause (e.g. a DB-only DEATH) are ignored.
     *
     * @param user      the user to apply data to
     * @param redisData the snapshot consumed from Redis
     * @since 4.1.0
     */
    @ApiStatus.Internal
    protected void applyLatestSnapshot(@NotNull OnlineUser user, @NotNull DataSnapshot.Packed redisData) {
        // Apply any fresh Redis snapshot directly, no database snapshot comparison
        if (Duration.between(redisData.getTimestamp(), OffsetDateTime.now()).toSeconds()
                < REDIS_SNAPSHOT_STALE_THRESHOLD_SECONDS) {
            applyRedisSnapshot(user, redisData);
            return;
        }
        try {
            // Check if the database has a shutdown-critical snapshot with a newer timestamp than the Redis snapshot
            final Optional<DataSnapshot.Packed> dbData = getDatabase().getLatestSnapshot(user, SHUTDOWN_CRITICAL_CAUSES);
            if (dbData.isPresent() && dbData.get().getTimestamp().isAfter(redisData.getTimestamp())) {
                plugin.debug(("[%s] Applying newer database snapshot (%s, %s) over older Redis snapshot (%s) "
                        + "to avoid a stale restart rollback").formatted(user.getName(), dbData.get().getTimestamp(),
                        dbData.get().getSaveCause(), redisData.getTimestamp()));
                user.applySnapshot(dbData.get(), DataSnapshot.UpdateCause.SYNCHRONIZED);
                return;
            }
        } catch (Throwable e) {
            plugin.log(Level.WARNING, "[%s] Failed to compare Redis and database snapshots; applying the Redis snapshot"
                    .formatted(user.getName()), e);
        }
        applyRedisSnapshot(user, redisData);
    }

    // Applies a Redis snapshot, failing the sync gracefully if it cannot be applied
    private void applyRedisSnapshot(@NotNull OnlineUser user, @NotNull DataSnapshot.Packed redisData) {
        try {
            user.applySnapshot(redisData, DataSnapshot.UpdateCause.SYNCHRONIZED);
        } catch (Throwable e) {
            plugin.log(Level.WARNING, "[%s] Failed to apply Redis snapshot".formatted(user.getName()), e);
            user.completeSync(false, DataSnapshot.UpdateCause.SYNCHRONIZED, plugin);
        }
    }

    // Whether a save cause must be reliably persisted around a restart. A failed save with one of these
    // causes would likely result in player inventory rollback (and item duplication) on the next login.
    protected static boolean isShutdownCritical(@NotNull DataSnapshot.SaveCause cause) {
        return SHUTDOWN_CRITICAL_CAUSES.contains(cause.name());
    }

    // Continuously listen for data from Redis
    @ApiStatus.Internal
    protected void listenForRedisData(@NotNull OnlineUser user, @NotNull Supplier<Boolean> completionSupplier) {
        pollForRedisData(user, completionSupplier, 0L, 0L, 0L, 1L);
    }

    // Whether another server still holds the user's data, and so has yet to save their latest snapshot
    @Blocking
    protected boolean isDataHeldElsewhere(@NotNull OnlineUser user) {
        return false;
    }

    // Called when another server held the user's data for too long, before falling back to the database
    @Blocking
    protected void onHeldDataTimeout(@NotNull OnlineUser user) {
    }

    // Polls for data, rescheduling with a growing delay if not found (capped at REDIS_SNAPSHOT_MAX_POLL_TICK_DELAY).
    private void pollForRedisData(@NotNull OnlineUser user, @NotNull Supplier<Boolean> completionSupplier,
                                  long elapsedTicks, long previousTickDelay, long currentTickDelay, long attempt) {
        plugin.runAsyncDelayed(() -> {
            if (user.cannotApplySnapshot()) {
                return;
            }

            // Timeout if plugin is disabling or the max number of ticks to wait has been reached
            final long ticksSoFar = elapsedTicks + currentTickDelay;
            final boolean heldTooLong = ticksSoFar > HELD_DATA_MAX_POLL_TICKS;
            // Read before checking Redis: were their data released in between, the database would not have it yet
            final boolean released = ticksSoFar > REDIS_SNAPSHOT_MAX_POLL_TICKS && !isDataHeldElsewhere(user);
            if (!plugin.isDisabling() && !heldTooLong && completionSupplier.get()) {
                return;
            }
            if (plugin.isDisabling() || heldTooLong || released) {
                if (heldTooLong) {
                    plugin.log(Level.WARNING, ("Another server didn't release %s's data within %s seconds; loading "
                            + "their latest database snapshot, which may be out of date").formatted(
                            user.getName(), HELD_DATA_MAX_POLL_TICKS / 20));
                    onHeldDataTimeout(user);
                }
                plugin.debug(String.format("[%s] Redis timed out after %s attempts; setting from database",
                        user.getName(), attempt));
                setUserFromDatabase(user);
                return;
            }

            // If unable to find Redis data thus far, poll again with a growing Fibonacci delay to slowly back off
            final long nextDelayTicks = currentTickDelay == 0 ? 1 :
                    Math.min(REDIS_SNAPSHOT_MAX_POLL_TICK_DELAY, previousTickDelay + currentTickDelay);
            pollForRedisData(user, completionSupplier, ticksSoFar, currentTickDelay, nextDelayTicks, attempt + 1);
        }, currentTickDelay);
    }

    // TODO - consider making these various 'save' method names and their flow clearer for future maintainers
    /**
     * Runs a save task on a HuskSync thread, tracked along with the user it's saving data for.
     * {@link #awaitPendingSaves} waits for this save task during shutdown.
     * <p>
     * Taking a snapshot has to wait for the server thread, and may not finish if the server is stopping.
     * For disconnect and shutdown saves, use {@link #takeSnapshotAndSave} as it takes the snapshot first,
     * and only uses this method for the database and Redis writes.
     *
     * @since 4.1.0
     */
    protected CompletableFuture<Void> runTrackedAsync(@NotNull User user, @NotNull Runnable task) {
        final CompletableFuture<Void> future = new CompletableFuture<>();
        saveExecutor.execute(() -> {
            try {
                task.run();
                future.complete(null);
            } catch (Throwable t) {
                plugin.log(Level.WARNING, "Failed to save data for player %s (%s): %s".formatted(
                        user.getName(), user.getUuid(), t.getMessage()), t);
                future.completeExceptionally(t);
            }
        });
        pendingSaves.put(future, user);
        future.whenComplete((v, t) -> pendingSaves.remove(future));
        return future;
    }

    /**
     * Wait for all pending disconnect saves to complete, up to the configured shutdown save timeout value.
     * Clamped between {@value #MIN_SHUTDOWN_SAVE_TIMEOUT_MILLIS}ms and {@value #MAX_SHUTDOWN_SAVE_TIMEOUT_MILLIS}ms
     * to leave headroom within the server's watchdog. Called during plugin shutdown before connections are closed.
     *
     * @implNote Runs on the main thread - keep the configured timeout below the server's watchdog timeout.
     * @since 4.1.0
     */
    public void awaitPendingSaves() {
        if (pendingSaves.isEmpty()) {
            return;
        }
        final long timeoutMillis = Math.min(MAX_SHUTDOWN_SAVE_TIMEOUT_MILLIS, Math.max(MIN_SHUTDOWN_SAVE_TIMEOUT_MILLIS,
            plugin.getSettings().getSynchronization().getShutdownSaveTimeoutMilliseconds()
        ));
        final Map<CompletableFuture<Void>, User> tracked = Map.copyOf(pendingSaves);
        try {
            CompletableFuture.allOf(tracked.keySet().toArray(CompletableFuture[]::new))
                    .get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            final String unfinished = tracked.entrySet().stream()
                    .filter(entry -> !entry.getKey().isDone())
                    .map(entry -> "%s (%s)".formatted(entry.getValue().getName(), entry.getValue().getUuid()))
                    .collect(Collectors.joining(", "));
            plugin.log(Level.WARNING, ("Timed out during shutdown after %dms waiting for player saves to complete. "
                    + "Data for the following player(s) could appear reverted the next time they join: %s").formatted(
                    timeoutMillis, unfinished.isEmpty() ? "(unknown - completed just after timing out)" : unfinished));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            plugin.log(Level.WARNING, "Interrupted during shutdown while waiting for player saves to complete; "
                    + "some player data may not have been correctly saved to the database or Redis");
        } catch (ExecutionException e) {
            // Failures for pending saves are logged per player in runTrackedAsync()
        }
    }

    @NotNull
    protected RedisManager getRedis() {
        return plugin.getRedisManager();
    }

    @NotNull
    protected Database getDatabase() {
        return plugin.getDatabase();
    }

    // A user's save lock. Counts the saves holding or waiting for it
    private static final class SaveLock {
        private int saves = 1;

        @NotNull
        private SaveLock share() {
            saves++;
            return this;
        }

        private boolean release() {
            return --saves == 0;
        }
    }

    /**
     * Represents the different available default modes of {@link DataSyncer}
     *
     * @since 3.1
     */
    public enum Mode {
        LOCKSTEP(LockstepDataSyncer::new),
        DELAY(DelayDataSyncer::new);

        private final Function<HuskSync, ? extends DataSyncer> supplier;

        Mode(@NotNull Function<HuskSync, ? extends DataSyncer> supplier) {
            this.supplier = supplier;
        }

        @NotNull
        public DataSyncer create(@NotNull HuskSync plugin) {
            return supplier.apply(plugin);
        }

    }
}
