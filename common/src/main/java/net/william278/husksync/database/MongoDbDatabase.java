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

import com.google.common.collect.Lists;
import com.mongodb.ConnectionString;
import com.mongodb.MongoException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.model.Updates;
import net.william278.husksync.HuskSync;
import net.william278.husksync.config.Settings;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.database.mongo.MongoCollectionHelper;
import net.william278.husksync.database.mongo.MongoConnectionHandler;
import net.william278.husksync.user.User;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Binary;
import org.jetbrains.annotations.Blocking;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.logging.Level;

public class MongoDbDatabase extends Database {
    private MongoConnectionHandler mongoConnectionHandler;
    private MongoCollectionHelper mongoCollectionHelper;

    private final String usersTable;
    private final String userDataTable;
    private final String mapDataTable;
    private final String mapIdsTable;

    public MongoDbDatabase(@NotNull HuskSync plugin) {
        super(plugin);
        this.usersTable = plugin.getSettings().getDatabase().getTableName(TableName.USERS);
        this.userDataTable = plugin.getSettings().getDatabase().getTableName(TableName.USER_DATA);
        this.mapDataTable = plugin.getSettings().getDatabase().getTableName(TableName.MAP_DATA);
        this.mapIdsTable = plugin.getSettings().getDatabase().getTableName(TableName.MAP_IDS);
    }

    @Override
    public void initialize() throws IllegalStateException {
        final Settings.DatabaseSettings.DatabaseCredentials credentials = plugin.getSettings().getDatabase().getCredentials();
        try {
            ConnectionString URI = createConnectionURI(credentials);
            mongoConnectionHandler = new MongoConnectionHandler(URI, credentials.getDatabase());
            mongoCollectionHelper = new MongoCollectionHelper(mongoConnectionHandler);

            // Check config for if tables should be created
            if (!plugin.getSettings().getDatabase().isCreateTables()) return;

            if (mongoCollectionHelper.getCollection(usersTable) == null) {
                mongoCollectionHelper.createCollection(usersTable);
            }
            if (mongoCollectionHelper.getCollection(userDataTable) == null) {
                mongoCollectionHelper.createCollection(userDataTable);
            }
            if (mongoCollectionHelper.getCollection(mapDataTable) == null) {
                mongoCollectionHelper.createCollection(mapDataTable);
            }
            if (mongoCollectionHelper.getCollection(mapIdsTable) == null) {
                mongoCollectionHelper.createCollection(mapIdsTable);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to establish a connection to the MongoDB database. " +
                    "Please check the supplied database credentials in the config file", e);
        }
    }

    @NotNull
    private ConnectionString createConnectionURI(Settings.DatabaseSettings.DatabaseCredentials credentials) {
        String baseURI = plugin.getSettings().getDatabase().getMongoSettings().isUsingAtlas() ?
                "mongodb+srv://{0}:{1}@{2}/{4}{5}" : "mongodb://{0}:{1}@{2}:{3}/{4}{5}";
        baseURI = baseURI.replace("{0}", credentials.getUsername());
        baseURI = baseURI.replace("{1}", credentials.getPassword());
        baseURI = baseURI.replace("{2}", credentials.getHost());
        baseURI = baseURI.replace("{3}", String.valueOf(credentials.getPort()));
        baseURI = baseURI.replace("{4}", credentials.getDatabase());
        baseURI = baseURI.replace("{5}", plugin.getSettings().getDatabase().getMongoSettings().getParameters());
        return new ConnectionString(baseURI);
    }

    @Blocking
    @Override
    public void ensureUser(@NotNull User user) {
        try {
            getUser(user.getUuid()).ifPresentOrElse(
                    existingUser -> {
                        if (!existingUser.getName().equals(user.getName())) {
                            // Update a user's name if it has changed in the database
                            try {
                                Document filter = new Document("uuid", existingUser.getUuid());
                                Document doc = mongoCollectionHelper.getCollection(usersTable).find(filter).first();
                                if (doc == null) {
                                    throw new MongoException("User document returned null!");
                                }

                                Bson updates = Updates.set("username", user.getName());
                                mongoCollectionHelper.updateDocument(usersTable, doc, updates);
                            } catch (MongoException e) {
                                plugin.log(Level.SEVERE, "Failed to insert a user into the database", e);
                            }
                        }
                    },
                    () -> {
                        // Insert new player data into the database
                        try {
                            Document doc = new Document("uuid", user.getUuid()).append("username", user.getName());
                            mongoCollectionHelper.insertDocument(usersTable, doc);
                        } catch (MongoException e) {
                            plugin.log(Level.SEVERE, "Failed to insert a user into the database", e);
                        }
                    }
            );
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to ensure user data is in the database", e);
        }
    }

    @Blocking
    @Override
    public Optional<User> getUser(@NotNull UUID uuid) {
        try {
            Document filter = new Document("uuid", uuid);
            Document doc = mongoCollectionHelper.getCollection(usersTable).find(filter).first();
            if (doc != null) {
                return Optional.of(new User(uuid, doc.getString("username")));
            }
            return Optional.empty();
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get user data from the database", e);
            return Optional.empty();
        }
    }

    @Blocking
    @Override
    public Optional<User> getUserByName(@NotNull String username) {
        try {
            Document filter = new Document("username", username);
            Document doc = mongoCollectionHelper.getCollection(usersTable).find(filter).first();
            if (doc != null) {
                return Optional.of(new User(doc.get("uuid", UUID.class),
                        doc.getString("username")));
            }
            return Optional.empty();
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get user data from the database", e);
            return Optional.empty();
        }
    }

    @Override
    @NotNull
    public List<User> getAllUsers() {
        final List<User> users = Lists.newArrayList();
        try {
            final FindIterable<Document> doc = mongoCollectionHelper.getCollection(usersTable).find();
            for (Document document : doc) {
                users.add(new User(
                        UUID.fromString(document.getString("uuid")),
                        document.getString("username")
                ));
            }
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get all users from the database", e);
        }
        return users;
    }

    @Blocking
    @Override
    public Optional<DataSnapshot.Packed> getLatestSnapshot(@NotNull User user) {
        try {
            Document filter = new Document("player_uuid", user.getUuid());
            Document sort = new Document("timestamp", -1); // -1 = Descending
            FindIterable<Document> iterable = mongoCollectionHelper.getCollection(userDataTable).find(filter).sort(sort);
            Document doc = iterable.first();
            if (doc != null) {
                final UUID versionUuid = doc.get("version_uuid", UUID.class);
                final OffsetDateTime timestamp = OffsetDateTime.ofInstant(Instant.ofEpochMilli((long) doc.get("timestamp")), TimeZone.getDefault().toZoneId());
                final Binary bin = doc.get("data", Binary.class);
                final byte[] dataByteArray = bin.getData();
                return Optional.of(DataSnapshot.deserialize(plugin, dataByteArray, versionUuid, timestamp));
            }
            return Optional.empty();
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get latest snapshot from the database", e);
            return Optional.empty();
        }
    }

    @Blocking
    @Override
    public Optional<DataSnapshot.Packed> getLatestSnapshot(@NotNull User user, @NotNull Collection<String> saveCauses) {
        if (saveCauses.isEmpty()) {
            return Optional.empty();
        }
        try {
            Document filter = new Document("player_uuid", user.getUuid())
                    .append("save_cause", new Document("$in", new ArrayList<>(saveCauses)));
            Document sort = new Document("timestamp", -1); // -1 = Descending
            FindIterable<Document> iterable = mongoCollectionHelper.getCollection(userDataTable).find(filter).sort(sort);
            Document doc = iterable.first();
            if (doc != null) {
                final UUID versionUuid = doc.get("version_uuid", UUID.class);
                final OffsetDateTime timestamp = OffsetDateTime.ofInstant(Instant.ofEpochMilli((long) doc.get("timestamp")), TimeZone.getDefault().toZoneId());
                final Binary bin = doc.get("data", Binary.class);
                final byte[] dataByteArray = bin.getData();
                return Optional.of(DataSnapshot.deserialize(plugin, dataByteArray, versionUuid, timestamp));
            }
            return Optional.empty();
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get latest snapshot from the database", e);
            return Optional.empty();
        }
    }

    @Blocking
    @Override
    @NotNull
    public List<DataSnapshot.Packed> getAllSnapshots(@NotNull User user) {
        try {
            final List<DataSnapshot.Packed> retrievedData = Lists.newArrayList();
            Document filter = new Document("player_uuid", user.getUuid());
            Document sort = new Document("timestamp", -1); // -1 = Descending
            FindIterable<Document> iterable = mongoCollectionHelper.getCollection(userDataTable).find(filter).sort(sort);
            for (Document doc : iterable) {
                final UUID versionUuid = doc.get("version_uuid", UUID.class);
                final OffsetDateTime timestamp = OffsetDateTime.ofInstant(Instant.ofEpochMilli((long) doc.get("timestamp")), TimeZone.getDefault().toZoneId());
                final Binary bin = doc.get("data", Binary.class);
                final byte[] dataByteArray = bin.getData();
                retrievedData.add(DataSnapshot.deserialize(plugin, dataByteArray, versionUuid, timestamp));
            }
            return retrievedData;
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get all snapshots from the database", e);
            return Lists.newArrayList();
        }
    }

    @Override
    public int getUnpinnedSnapshotCount(@NotNull User user) {
        try {
            Document filter = new Document("player_uuid", user.getUuid()).append("pinned", false);
            return (int) mongoCollectionHelper.getCollection(userDataTable).countDocuments(filter);
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to fetch a user's current snapshot count", e);
        }
        return 0;
    }

    @Blocking
    @Override
    public Optional<DataSnapshot.Packed> getSnapshot(@NotNull User user, @NotNull UUID versionUuid) {
        try {
            Document filter = new Document("player_uuid", user.getUuid()).append("version_uuid", versionUuid);
            Document sort = new Document("timestamp", -1); // -1 = Descending
            FindIterable<Document> iterable = mongoCollectionHelper.getCollection(userDataTable).find(filter).sort(sort);
            Document doc = iterable.first();
            if (doc != null) {
                final OffsetDateTime timestamp = OffsetDateTime.ofInstant(Instant.ofEpochMilli((long) doc.get("timestamp")), TimeZone.getDefault().toZoneId());
                final Binary bin = doc.get("data", Binary.class);
                final byte[] dataByteArray = bin.getData();
                return Optional.of(DataSnapshot.deserialize(plugin, dataByteArray, versionUuid, timestamp));
            }
            return Optional.empty();
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get snapshot from the database", e);
            return Optional.empty();
        }
    }

    @Blocking
    @Override
    protected void rotateSnapshots(@NotNull User user) {
        try {
            final int unpinnedSnapshots = getUnpinnedSnapshotCount(user);
            final int maxSnapshots = plugin.getSettings().getSynchronization().getMaxUserDataSnapshots();
            if (unpinnedSnapshots > maxSnapshots) {
                Document filter = new Document("player_uuid", user.getUuid()).append("pinned", false);
                Document sort = new Document("timestamp", 1); // 1 = Ascending
                FindIterable<Document> iterable = mongoCollectionHelper.getCollection(userDataTable)
                        .find(filter).sort(sort)
                        .limit(unpinnedSnapshots - maxSnapshots);

                for (Document doc : iterable) {
                    mongoCollectionHelper.deleteDocument(userDataTable, doc);
                }
            }
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to rotate snapshots", e);
        }
    }

    @Blocking
    @Override
    public boolean deleteSnapshot(@NotNull User user, @NotNull UUID versionUuid) {
        try {
            Document filter = new Document("player_uuid", user.getUuid()).append("version_uuid", versionUuid);
            Document doc = mongoCollectionHelper.getCollection(userDataTable).find(filter).first();
            if (doc == null) {
                return false;
            }
            mongoCollectionHelper.deleteDocument(userDataTable, doc);
            return true;
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to delete specific user data from the database", e);
        }
        return false;
    }

    @Blocking
    @Override
    protected void rotateReplacedSnapshot(@NotNull User user, @NotNull DataSnapshot.Packed latest,
                                          @NotNull OffsetDateTime within) {
        try {
            Document filter = new Document("player_uuid", user.getUuid()).append("pinned", false);
            Document sort = new Document("timestamp", 1); // 1 = Ascending
            FindIterable<Document> iterable = mongoCollectionHelper.getCollection(userDataTable)
                    .find(filter)
                    .sort(sort);

            for (Document doc : iterable) {
                final OffsetDateTime timestamp = OffsetDateTime.ofInstant(
                        Instant.ofEpochMilli((long) doc.get("timestamp")), TimeZone.getDefault().toZoneId()
                );
                if (timestamp.isAfter(latest.getTimestamp())) {
                    return;
                }
                if (timestamp.isAfter(within) && !latest.getId().equals(doc.get("version_uuid"))) {
                    mongoCollectionHelper.deleteDocument(userDataTable, doc);
                    return;
                }
            }
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to rotate latest snapshot from the database", e);
        }
    }

    @Blocking
    @Override
    protected boolean createSnapshot(@NotNull User user, @NotNull DataSnapshot.Packed data) {
        try {
            Document doc = new Document("player_uuid", user.getUuid())
                    .append("version_uuid", data.getId())
                    .append("timestamp", data.getTimestamp().toInstant().toEpochMilli())
                    .append("save_cause", data.getSaveCause().name())
                    .append("pinned", data.isPinned())
                    .append("data", new Binary(data.asBytes(plugin)));
            mongoCollectionHelper.insertDocument(userDataTable, doc);
            return true;
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to set user data in the database", e);
        }
        return false;
    }

    @Blocking
    @Override
    public void updateSnapshot(@NotNull User user, @NotNull DataSnapshot.Packed data) {
        try {
            Document doc = new Document("player_uuid", user.getUuid()).append("version_uuid", data.getId());
            Bson updates = Updates.combine(
                    Updates.set("save_cause", data.getSaveCause().name()),
                    Updates.set("pinned", data.isPinned()),
                    Updates.set("data", new Binary(data.asBytes(plugin)))
            );
            mongoCollectionHelper.updateDocument(userDataTable, doc, updates);
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to update snapshot in the database", e);
        }
    }

    @Blocking
    @Override
    public void saveMapData(@NotNull String serverName, int mapId, byte @NotNull [] data) {
        try {
            Document doc = new Document("server_name", serverName)
                    .append("map_id", mapId)
                    .append("data", new Binary(data));
            mongoCollectionHelper.insertDocument(mapDataTable, doc);
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to write map data to the database", e);
        }
    }

    @Blocking
    @Override
    public byte @Nullable [] getMapData(@NotNull String serverName, int mapId) {
        try {
            Document filter = new Document("server_name", serverName).append("map_id", mapId);
            FindIterable<Document> iterable = mongoCollectionHelper.getCollection(mapDataTable).find(filter);
            Document doc = iterable.first();
            if (doc != null) {
                final Binary bin = doc.get("data", Binary.class);
                return bin.getData();
            }
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get map data from the database", e);
        }
        return null;
    }

    @Blocking
    @Override
    public @Nullable Map.Entry<String, Integer> getMapBinding(@NotNull String serverName, int mapId) {
        final Document filter = new Document("to_server_name", serverName).append("to_id", mapId);
        final FindIterable<Document> iterable = mongoCollectionHelper.getCollection(mapIdsTable).find(filter);
        final Document doc = iterable.first();
        if (doc != null) {
            return new AbstractMap.SimpleImmutableEntry<>(
                    doc.getString("from_server_name"),
                    doc.getInteger("from_id")
            );
        }
        return null;
    }

    @Blocking
    @Override
    public void setMapBinding(@NotNull String fromServerName, int fromMapId, @NotNull String toServerName, int toMapId) {
        try {
            final Document doc = new Document("from_server_name", fromServerName)
                    .append("from_id", fromMapId)
                    .append("to_server_name", toServerName)
                    .append("to_id", toMapId);
            mongoCollectionHelper.insertDocument(mapIdsTable, doc);
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to connect map IDs in the database", e);
        }
    }

    @Blocking
    @Override
    public int getBoundMapId(@NotNull String fromServerName, int fromMapId, @NotNull String toServerName) {
        try {
            final Document filter = new Document("from_server_name", fromServerName)
                    .append("from_id", fromMapId)
                    .append("to_server_name", toServerName);
            final FindIterable<Document> iterable = mongoCollectionHelper.getCollection(mapIdsTable).find(filter);

            final Document doc = iterable.first();
            if (doc != null) {
                return doc.getInteger("to_id");
            }
            return -1;
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to get new map id from the database", e);
            return -1;
        }
    }

    @Blocking
    @Override
    public void wipeDatabase() {
        try {
            mongoCollectionHelper.deleteCollection(usersTable);
        } catch (MongoException e) {
            plugin.log(Level.SEVERE, "Failed to wipe the database", e);
        }
    }

    @Override
    public void terminate() {
        if (mongoConnectionHandler != null) {
            mongoConnectionHandler.closeConnection();
        }
    }
}
