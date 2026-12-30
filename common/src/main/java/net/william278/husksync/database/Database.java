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

package net.william278.husksync.database;

import lombok.Getter;
import net.william278.husksync.HuskSync;
import net.william278.husksync.config.Settings;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.user.User;
import org.intellij.lang.annotations.Language;
import org.jetbrains.annotations.Blocking;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.BiConsumer;

/**
 * An abstract representation of the plugin database, storing player data.
 * <p>
 * Implemented by different database platforms - MySQL, SQLite, etc. - as configured by the administrator.
 */
public abstract class Database {

    protected final HuskSync plugin;

    protected Database(@NotNull HuskSync plugin) {
        this.plugin = plugin;
    }

    /**
     * Loads SQL table creation schema statements from a resource file as a string array
     *
     * @param schemaFileName database script resource file to load from
     * @return Array of string-formatted table creation schema statements
     * @throws IOException if the resource could not be read
     */
    @SuppressWarnings("SameParameterValue")
    @NotNull
    protected final String[] getSchemaStatements(@NotNull String schemaFileName) throws IOException {
        return Arrays.stream(formatStatementTables(new String(Objects.requireNonNull(plugin.getResource(schemaFileName))
                .readAllBytes(), StandardCharsets.UTF_8)).split(";")).filter(s -> !s.isBlank()).toArray(String[]::new);
    }

    /**
     * Format all table name placeholder strings in an SQL statement
     *
     * @param sql the SQL statement with unformatted table name placeholders
     * @return the formatted statement, with table placeholders replaced with the correct names
     */
    @NotNull
    protected final String formatStatementTables(@NotNull @Language("SQL") String sql) {
        final Settings.DatabaseSettings settings = plugin.getSettings().getDatabase();
        return sql.replaceAll("%users_table%", settings.getTableName(TableName.USERS))
                .replaceAll("%user_data_table%", settings.getTableName(TableName.USER_DATA))
                .replaceAll("%map_data_table%", settings.getTableName(TableName.MAP_DATA))
                .replaceAll("%map_ids_table%", settings.getTableName(TableName.MAP_IDS));
    }

    /**
     * Initialize the database and ensure tables are present; create tables if they do not exist.
     *
     * @throws IllegalStateException if the database could not be initialized
     */
    @Blocking
    public abstract void initialize() throws IllegalStateException;

    /**
     * Ensure a {@link User} has an entry in the database and that their username is up-to-date
     *
     * @param user The {@link User} to ensure
     */
    @Blocking
    public abstract void ensureUser(@NotNull User user);

    /**
     * Get a player by their Minecraft account {@link UUID}
     *
     * @param uuid Minecraft account {@link UUID} of the {@link User} to get
     * @return An optional with the {@link User} present if they exist
     */
    @Blocking
    public abstract Optional<User> getUser(@NotNull UUID uuid);

    /**
     * Get a user by their username (<i>case-insensitive</i>)
     *
     * @param username Username of the {@link User} to get (<i>case-insensitive</i>)
     * @return An optional with the {@link User} present if they exist
     */
    @Blocking
    public abstract Optional<User> getUserByName(@NotNull String username);

    /**
     * Get all users
     *
     * @return A list of all users
     */
    @NotNull
    @Blocking
    public abstract List<User> getAllUsers();

    /**
     * Get the latest data snapshot for a user.
     *
     * @param user The user to get data for
     * @return an optional containing the {@link DataSnapshot}, if it exists, or an empty optional if it does not
     */
    @Blocking
    public abstract Optional<DataSnapshot.Packed> getLatestSnapshot(@NotNull User user);

    /**
     * Get the latest data snapshot for a user whose save cause is one of the given causes.
     *
     * @param user       The user to get data for
     * @param saveCauses The {@link DataSnapshot.SaveCause} names to match
     * @return an optional containing the {@link DataSnapshot}, if a match exists, or an empty optional if not
     * @since 4.1.0
     */
    @Blocking
    public abstract Optional<DataSnapshot.Packed> getLatestSnapshot(@NotNull User user, @NotNull Collection<String> saveCauses);

    /**
     * Get all {@link DataSnapshot} entries for a user from the database.
     *
     * @param user The user to get data for
     * @return The list of a user's {@link DataSnapshot} entries
     */
    @Blocking
    @NotNull
    public abstract List<DataSnapshot.Packed> getAllSnapshots(@NotNull User user);

    /**
     * Get the number of unpinned {@link DataSnapshot}s a user has
     *
     * @param user the user to count snapshots for
     * @return the number of snapshots this user has saved
     */
    @Blocking
    public abstract int getUnpinnedSnapshotCount(@NotNull User user);

    /**
     * Gets a specific {@link DataSnapshot} entry for a user from the database, by its UUID.
     *
     * @param user        The user to get data for
     * @param versionUuid The UUID of the {@link DataSnapshot} entry to get
     * @return An optional containing the {@link DataSnapshot}, if it exists
     */
    @Blocking
    public abstract Optional<DataSnapshot.Packed> getSnapshot(@NotNull User user, @NotNull UUID versionUuid);

    /**
     * <b>(Internal)</b> Prune user data for a given user to the maximum value as configured.
     *
     * @param user The user to prune data for
     * @implNote Data snapshots marked as {@code pinned} are exempt from rotation
     */
    @Blocking
    protected abstract void rotateSnapshots(@NotNull User user);

    /**
     * Deletes a specific {@link DataSnapshot} entry for a user from the database, by its UUID.
     *
     * @param user        The user to get data for
     * @param versionUuid The UUID of the {@link DataSnapshot} entry to delete
     */
    @Blocking
    public abstract boolean deleteSnapshot(@NotNull User user, @NotNull UUID versionUuid);


    /**
     * Save user data to the database, doing the following (in order):
     * <ol>
     *     <li>Create the snapshot</li>
     *     <li>Delete the snapshot it replaces, if that was created within the backup frequency time</li>
     *     <li>Rotate snapshot backups</li>
     * </ol>
     * The snapshot is written first: were the old one deleted before a write that is slow or fails, a server reading
     * the database meanwhile would load a backup that is hours old. If the write fails, nothing is deleted.
     * <p>
     * This is an expensive blocking method and should be run off the main thread.
     *
     * @param user     The user to add data for
     * @param snapshot The {@link DataSnapshot} to set.
     * @apiNote Prefer {@link net.william278.husksync.sync.DataSyncer#saveData(User, DataSnapshot.Packed, BiConsumer)}.
     * </p>This method will not fire the {@link net.william278.husksync.event.DataSaveEvent}
     */
    @Blocking
    public void addSnapshot(@NotNull User user, @NotNull DataSnapshot.Packed snapshot) {
        if (!this.createSnapshot(user, snapshot)) {
            return;
        }
        final int backupFrequency = plugin.getSettings().getSynchronization().getSnapshotBackupFrequency();
        if (!snapshot.isPinned() && backupFrequency > 0) {
            this.rotateReplacedSnapshot(user, snapshot, snapshot.getTimestamp().minusHours(backupFrequency));
        }
        this.rotateSnapshots(user);
    }

    /**
     * Create a snapshot in the database, without rotating out a previous backup or pruning old snapshots first.
     * <p>
     * Intended for retrying a write that could not be confirmed after a call to {@link #addSnapshot}: that
     * method's rotation steps have already run for this snapshot, so simply calling it again on retry would
     * repeat them and could delete further, unrelated backups without ever confirming a successful write.
     *
     * @param user     The user to add data for
     * @param snapshot The {@link DataSnapshot} to set.
     * @see #addSnapshot(User, DataSnapshot.Packed)
     * @since 4.1.0
     */
    @Blocking
    public void addSnapshotWithoutRotation(@NotNull User user, @NotNull DataSnapshot.Packed snapshot) {
        this.createSnapshot(user, snapshot);
    }

    /**
     * Deletes the data snapshot of the given {@link User user} that a newly written one replaces
     * The snapshot must have been created after {@link OffsetDateTime time} and NOT be pinned
     * Facilities the backup frequency feature, reducing redundant snapshots from being saved longer than needed
     * <p>
     * A snapshot newer than the written one is never deleted: saves of different servers may arrive out of order.
     *
     * @param user   The user to delete a snapshot for
     * @param latest The snapshot that has just been written, which is kept
     * @param within The time to delete a snapshot after
     */
    @Blocking
    protected abstract void rotateReplacedSnapshot(@NotNull User user, @NotNull DataSnapshot.Packed latest,
                                                   @NotNull OffsetDateTime within);

    /**
     * <b>Internal</b> - Create user data in the database
     *
     * @param user The user to add data for
     * @param data The {@link DataSnapshot} to set.
     * @return whether the snapshot was written
     */
    @Blocking
    protected abstract boolean createSnapshot(@NotNull User user, @NotNull DataSnapshot.Packed data);

    /**
     * Update a saved {@link DataSnapshot} by given version UUID
     *
     * @param user     The user whose data snapshot
     * @param snapshot The {@link DataSnapshot} to update
     */
    @Blocking
    public abstract void updateSnapshot(@NotNull User user, @NotNull DataSnapshot.Packed snapshot);

    /**
     * Unpin a saved {@link DataSnapshot} by given version UUID, setting it's {@code pinned} state to {@code false}.
     *
     * @param user        The user to unpin the data for
     * @param versionUuid The UUID of the user's {@link DataSnapshot} entry to unpin
     * @see DataSnapshot#isPinned()
     */
    @Blocking
    public final void unpinSnapshot(@NotNull User user, @NotNull UUID versionUuid) {
        this.getSnapshot(user, versionUuid).ifPresent(data -> {
            data.edit(plugin, (snapshot) -> snapshot.setPinned(false));
            this.updateSnapshot(user, data);
        });
    }

    /**
     * Pin a saved {@link DataSnapshot} by given version UUID, setting it's {@code pinned} state to {@code true}.
     *
     * @param user        The user to pin the data for
     * @param versionUuid The UUID of the user's {@link DataSnapshot} entry to pin
     */
    @Blocking
    public final void pinSnapshot(@NotNull User user, @NotNull UUID versionUuid) {
        this.getSnapshot(user, versionUuid).ifPresent(data -> {
            data.edit(plugin, (snapshot) -> snapshot.setPinned(true));
            this.updateSnapshot(user, data);
        });
    }

    /**
     * Write map data to a database
     *
     * @param serverName Name of the server the map originates from
     * @param mapId      Original map ID
     * @param data       Map data
     */
    @Blocking
    public abstract void saveMapData(@NotNull String serverName, int mapId, byte @NotNull [] data);

    /**
     * Read map data from a database
     *
     * @param serverName Name of the server the map originates from
     * @param mapId      Original map ID
     * @return the map data bytes, or null if not found
     */
    @Blocking
    public abstract byte @Nullable [] getMapData(@NotNull String serverName, int mapId);

    /**
     * Reverse lookup: given a local map binding, find the origin server and map ID.
     *
     * @param serverName Name of the local server (to_server_name in the binding)
     * @param mapId      Local map ID on this server (to_id in the binding)
     * @return Map.Entry with origin server name (key) and origin map ID (value), or null if not found
     */
    @Blocking
    public abstract @Nullable Map.Entry<String, Integer> getMapBinding(@NotNull String serverName, int mapId);

    /**
     * Bind map IDs across different servers
     *
     * @param fromServerName Name of the server the map originates from
     * @param fromMapId      Original map ID
     * @param toServerName   Name of the new server
     * @param toMapId        New map ID
     */
    @Blocking
    public abstract void setMapBinding(@NotNull String fromServerName, int fromMapId, @NotNull String toServerName, int toMapId);

    /**
     * Get map ID for the new server
     *
     * @param fromServerName Name of the server the map originates from
     * @param fromMapId      Original map ID
     * @param toServerName   Name of the new server
     * @return New map ID or -1 if not found
     */
    @Blocking
    public abstract int getBoundMapId(@NotNull String fromServerName, int fromMapId, @NotNull String toServerName);

    /**
     * Wipes <b>all</b> {@link User} entries from the database.
     * <b>This should only be used when preparing tables for a data migration.</b>
     */
    @Blocking
    public abstract void wipeDatabase();

    /**
     * Close the database connection
     */
    public abstract void terminate();

    /**
     * Identifies types of databases
     */
    @Getter
    public enum Type {
        MYSQL("MySQL", "mysql"),
        MARIADB("MariaDB", "mariadb"),
        POSTGRES("PostgreSQL", "postgresql"),
        MONGO("MongoDB", "mongo");

        private final String displayName;
        private final String protocol;

        Type(@NotNull String displayName, @NotNull String protocol) {
            this.displayName = displayName;
            this.protocol = protocol;
        }
    }

    /**
     * Represents the names of tables in the database
     */
    @Getter
    public enum TableName {
        USERS("husksync_users"),
        USER_DATA("husksync_user_data"),
        MAP_DATA("husksync_map_data"),
        MAP_IDS("husksync_map_ids");

        private final String defaultName;

        TableName(@NotNull String defaultName) {
            this.defaultName = defaultName;
        }

        @NotNull
        private Map.Entry<String, String> toEntry() {
            return Map.entry(name().toLowerCase(Locale.ENGLISH), defaultName);
        }

        @SuppressWarnings("unchecked")
        @NotNull
        public static Map<String, String> getDefaults() {
            return Map.ofEntries(Arrays.stream(values())
                    .map(TableName::toEntry)
                    .toArray(Map.Entry[]::new));
        }
    }
}
