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

package net.william278.husksync.redis;

import io.lettuce.core.*;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.pubsub.RedisPubSubListener;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import io.lettuce.core.support.ConnectionPoolSupport;
import net.william278.husksync.HuskSync;
import net.william278.husksync.config.Settings;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.user.User;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.jetbrains.annotations.Blocking;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Level;

/**
 * Manages the connection to Redis, handling the caching of user data
 */
public class RedisManager implements RedisPubSubListener<byte[], byte[]> {

    protected static final String KEY_NAMESPACE = "husksync:";

    static {
        // Force Lettuce to use NIO transport
        System.setProperty("io.lettuce.core.epoll", "false");
        System.setProperty("io.lettuce.core.kqueue", "false");
        System.setProperty("io.lettuce.core.iouring", "false");
    }

    private final HuskSync plugin;
    private final String clusterId;
    private RedisClient lettuceClient;
    private StatefulRedisPubSubConnection<byte[], byte[]> pubSubConnection;
    private GenericObjectPool<StatefulRedisConnection<byte[], byte[]>> lettucePool;
    private final Map<UUID, CompletableFuture<Optional<DataSnapshot.Packed>>> pendingRequests;

    public RedisManager(@NotNull HuskSync plugin) {
        this.plugin = plugin;
        this.clusterId = plugin.getSettings().getClusterId();
        this.pendingRequests = new ConcurrentHashMap<>();
    }

    /**
     * Initialize Redis connection pool
     */

    @Blocking
    public void initialize() throws IllegalStateException {
        final Settings.RedisSettings.RedisCredentials credentials = plugin.getSettings().getRedis().getCredentials();

        final String user = credentials.getUser();
        final String password = credentials.getPassword();
        final String host = credentials.getHost();
        final int port = credentials.getPort();
        final int database = credentials.getDatabase();
        final boolean useSSL = credentials.isUseSsl();

        // 1. BUILD REDIS URI WITH AUTHENTICATION
        RedisURI.Builder redisUriBuilder = RedisURI.Builder.redis(host, port)
                .withAuthentication(RedisCredentialsProvider.from(() -> RedisCredentials.just(user, password)))
                .withDatabase(database)
                .withSsl(useSSL);

        // 2. CONFIGURE REDIS SENTINEL (if applicable)
        final Settings.RedisSettings.RedisSentinel sentinel = plugin.getSettings().getRedis().getSentinel();

        // Set the master ID if Sentinel is configured
        if (!sentinel.getMaster().isEmpty()) {
            redisUriBuilder.withSentinelMasterId(sentinel.getMaster());
        }

        // Add each Sentinel node with optional password authentication
        for (String node : sentinel.getNodes()) {
            final String[] parts = node.split(":");

            if (sentinel.getPassword().isEmpty()) {
                // Add Sentinel node without password
                redisUriBuilder.withSentinel(parts[0], Integer.parseInt(parts[1]));
            } else {
                // Add Sentinel node with password
                redisUriBuilder.withSentinel(parts[0], Integer.parseInt(parts[1]), sentinel.getPassword());
            }
        }

        // Build the final Redis URI
        RedisURI redisUri = redisUriBuilder.build();

        // 3. CREATE AND CONFIGURE REDIS CLIENT
        this.lettuceClient = RedisClient.create();

        // Configure client options with connection and socket timeouts
        this.lettuceClient.setOptions(ClientOptions.builder()
                .timeoutOptions(TimeoutOptions
                        .enabled(Duration.ofMillis(credentials.getConnectionTimeout())))
                .socketOptions(SocketOptions.builder()
                        .connectTimeout(Duration.ofMillis(credentials.getSocketTimeout()))
                        .build())
                .build());

        // 4. CREATE CONNECTION POOL
        this.lettucePool = ConnectionPoolSupport.createGenericObjectPool(
                () -> this.lettuceClient.connect(ByteArrayCodec.INSTANCE, redisUri),
                buildPoolConfig(credentials));

        // 5. VERIFY CONNECTION
        try (var lettuceConnection = this.lettucePool.borrowObject()) {
            lettuceConnection.sync().ping();
        } catch (LinkageError e) {
            // N.B. an error here would mean that the server's bundled Netty version does
            // not match what our lettuce_version in gradle.properties expects at runtime.
            // TODO - consider shading/relocating io.netty + io.lettuce to remove this coupling.
            throw new IllegalStateException(
                    "Failed to initialize the Redis client due to a Netty/Lettuce version mismatch with " +
                            "this server. Please check for a HuskSync update before reporting this as a " +
                            "configuration issue.", e);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to establish connection with Redis. " +
                            "Please check the supplied credentials in the config file", e);
        }

        // 6. SETUP PUB/SUB CONNECTION
        this.pubSubConnection = lettuceClient.connectPubSub(ByteArrayCodec.INSTANCE, redisUri);

        pubSubConnection.addListener(this);

        // Subscribe to all message type channels for this cluster
        pubSubConnection.async().subscribe(
                Arrays.stream(RedisMessage.Type.values())
                        .map(type -> type.getMessageChannel(clusterId).getBytes(StandardCharsets.UTF_8))
                        .toArray(byte[][]::new));
    }

    private static GenericObjectPoolConfig<StatefulRedisConnection<byte[], byte[]>> buildPoolConfig(Settings.RedisSettings.RedisCredentials credentials) {
        GenericObjectPoolConfig<StatefulRedisConnection<byte[], byte[]>> poolConfig = new GenericObjectPoolConfig<>();
        poolConfig.setMaxIdle(credentials.getMaxIdleConnections());
        poolConfig.setMinIdle(credentials.getMinIdleConnections());
        poolConfig.setMaxTotal(credentials.getMaxTotalConnections());
        poolConfig.setTestOnBorrow(credentials.isTestOnBorrow());
        poolConfig.setTestOnReturn(credentials.isTestOnReturn());
        poolConfig.setTestWhileIdle(credentials.isTestWhileIdle());
        poolConfig.setMinEvictableIdleDuration(Duration.ofMillis(credentials.getMinEvictableIdleTimeMillis()));
        poolConfig.setTimeBetweenEvictionRuns(Duration.ofMillis(credentials.getTimeBetweenEvictionRunsMillis()));
        poolConfig.setMaxWait(Duration.ofMillis(Math.max(1000, credentials.getConnectionTimeout())));
        return poolConfig;
    }


    @Override
    public void message(byte[] channel, byte[] message) {
        onMessage(new String(channel, StandardCharsets.UTF_8), new String(message, StandardCharsets.UTF_8));
    }

    @Override
    public void message(byte[] pattern, byte[] channel, byte[] message) {
        onMessage(new String(channel, StandardCharsets.UTF_8), new String(message, StandardCharsets.UTF_8));
    }

    private void onMessage(@NotNull String channel, @NotNull String message) {
        final RedisMessage.Type messageType = RedisMessage.Type.getTypeFromChannel(channel, clusterId).orElse(null);
        if (messageType == null) {
            return;
        }

        final RedisMessage redisMessage = RedisMessage.fromJson(plugin, message);
        switch (messageType) {
            case UPDATE_USER_DATA -> redisMessage.getTargetUser(plugin).ifPresent(
                    user -> plugin.runAsync(() -> {
                        plugin.lockPlayer(user.getUuid());
                        try {
                            final DataSnapshot.Packed data = DataSnapshot.deserialize(plugin,
                                    redisMessage.getPayload());
                            user.applySnapshot(data, DataSnapshot.UpdateCause.UPDATED);
                        } catch (Throwable e) {
                            plugin.log(Level.SEVERE, "An exception occurred updating user data from Redis", e);
                            user.completeSync(false, DataSnapshot.UpdateCause.UPDATED, plugin);
                        }
                    }));
            case REQUEST_USER_DATA -> redisMessage.getTargetUser(plugin).ifPresent(
                    user -> plugin.runSync(() -> {
                        final DataSnapshot.Packed snapshot = user.createSnapshot(
                                DataSnapshot.SaveCause.INVENTORY_COMMAND);
                        RedisMessage.create(
                                        UUID.fromString(new String(redisMessage.getPayload(),
                                                StandardCharsets.UTF_8)),
                                        snapshot.asBytes(plugin))
                                .dispatch(plugin, RedisMessage.Type.RETURN_USER_DATA);
                    }, user));
            case CHECK_IN_PETITION -> {
                if (!redisMessage.isTargetServer(plugin)
                        || !plugin.getSettings().getSynchronization().isCheckinPetitions()) {
                    return;
                }
                final String payload = new String(redisMessage.getPayload(), StandardCharsets.UTF_8);
                final User user = new User(UUID.fromString(payload.split("/")[0]), payload.split("/")[1]);

                plugin.runAsync(() -> {
                    // Only release checkout if user is truly offline AND not being processed
                    final boolean isOnline = plugin.getOnlineUser(user.getUuid()).isPresent();
                    final boolean isLocked = plugin.isLocked(user.getUuid());

                    if (isOnline || isLocked) {
                        plugin.debug("[%s] Petition ignored - user still being processed (online=%s, locked=%s)"
                            .formatted(user.getName(), isOnline, isLocked));
                        return;
                    }

                    plugin.getRedisManager().setUserCheckedOut(user, false);
                    plugin.debug("[%s] Petition accepted - user checked in".formatted(user.getName()));
                });
            }
            case RETURN_USER_DATA -> {
                final UUID target = redisMessage.getTargetUuid().orElse(null);
                final CompletableFuture<Optional<DataSnapshot.Packed>> future = pendingRequests.get(target);
                if (future != null) {
                    try {
                        final DataSnapshot.Packed data = DataSnapshot.deserialize(plugin, redisMessage.getPayload());
                        future.complete(Optional.of(data));
                    } catch (Throwable e) {
                        plugin.log(Level.SEVERE, "An exception occurred returning user data from Redis", e);
                        future.complete(Optional.empty());
                    }
                    pendingRequests.remove(target);
                }
            }
        }
    }

    @Blocking
    protected void sendMessage(@NotNull String channel, @NotNull String message) {
        tryExecute(connection -> {
                    connection.sync().publish(channel.getBytes(StandardCharsets.UTF_8), message.getBytes(StandardCharsets.UTF_8));
                    return null;
                }, (t) -> null, "An exception occurred publish a message to Redis channel " + channel,
                plugin.getSettings().getRedis().getCredentials().getMaxRetries());

    }

    @Blocking
    public void sendUserDataUpdate(@NotNull User user, @NotNull DataSnapshot.Packed data) {
        final RedisMessage redisMessage = RedisMessage.create(user.getUuid(), data.asBytes(plugin));
        redisMessage.dispatch(plugin, RedisMessage.Type.UPDATE_USER_DATA);
    }

    @Blocking
    public void petitionServerCheckin(@NotNull String server, @NotNull User user) {
        final RedisMessage redisMessage = RedisMessage.create(
                server, "%s/%s".formatted(user.getUuid(), user.getName()).getBytes(StandardCharsets.UTF_8));
        redisMessage.dispatch(plugin, RedisMessage.Type.CHECK_IN_PETITION);
    }

    public CompletableFuture<Optional<DataSnapshot.Packed>> getOnlineUserData(@NotNull UUID requestId,
            @NotNull User user,
            @NotNull DataSnapshot.SaveCause saveCause) {
        return plugin.getOnlineUser(user.getUuid())
                .map(online -> CompletableFuture.completedFuture(
                        Optional.of(online.createSnapshot(saveCause))))
                .orElse(this.getNetworkedUserData(requestId, user));
    }

    // Request a user's dat x-server
    private CompletableFuture<Optional<DataSnapshot.Packed>> getNetworkedUserData(@NotNull UUID requestId,
            @NotNull User user) {
        final CompletableFuture<Optional<DataSnapshot.Packed>> future = new CompletableFuture<>();
        pendingRequests.put(requestId, future);
        plugin.runAsync(() -> {
            final RedisMessage redisMessage = RedisMessage.create(
                    user.getUuid(),
                    requestId.toString().getBytes(StandardCharsets.UTF_8));
            redisMessage.dispatch(plugin, RedisMessage.Type.REQUEST_USER_DATA);
        });
        return future
                .orTimeout(
                        plugin.getSettings().getSynchronization().getNetworkLatencyMilliseconds(),
                        TimeUnit.MILLISECONDS)
                .exceptionally(throwable -> {
                    pendingRequests.remove(requestId);
                    return Optional.empty();
                });
    }

    /**
     * Set a user's data to Redis, unless the snapshot already cached there is more recent
     *
     * @return {@code true} if Redis has a snapshot at least as new as {@code data} - either
     * because the write succeeds, or a cached snapshot has a newer timestamp. {@code false}
     * if the write errors, meaning any cached key may now be stale compared to {@code data}
     * @since 4.1.0
     */
    @Blocking
    public boolean setUserData(@NotNull User user, @NotNull DataSnapshot.Packed data) {
        return tryExecute(connection -> {
            final byte[] key = getKey(RedisKeyType.LATEST_SNAPSHOT, user.getUuid(), clusterId);
            final byte[] existingBytes = connection.sync().get(key);
            if (existingBytes != null) {
                // If the existing Redis snapshot is newer than this snapshot, discard the write
                final DataSnapshot.Packed existing = deserializeExistingSnapshot(user, existingBytes);
                if (existing != null && existing.getTimestamp().isAfter(data.getTimestamp())) {
                    plugin.log(Level.WARNING, String.format(
                        "[%s] Discarded a stale %s write to Redis: incoming %s snapshot (%s)"
                        + "would overwrite a newer %s snapshot (%s) that is already cached.",
                        user.getName(), RedisKeyType.LATEST_SNAPSHOT, data.getSaveCause(),
                        data.getTimestamp(), existing.getSaveCause(), existing.getTimestamp()));
                    return true;
                }
            }
            connection.sync().setex(key, RedisKeyType.TTL_1_YEAR, data.asBytes(plugin));
            plugin.debug(String.format("[%s] Set %s key on Redis (cause: %s, timestamp: %s)",
                    user.getName(), RedisKeyType.LATEST_SNAPSHOT, data.getSaveCause(), data.getTimestamp()));
            return true;
        }, (t) -> false, "An exception occurred setting user data on Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    /**
     * Deserialize the snapshot currently cached on Redis
     *
     * @param user          the user the cached data belongs to
     * @param existingBytes the raw bytes read from the user's {@link RedisKeyType#LATEST_SNAPSHOT} key
     * @return the deserialized snapshot, or {@code null} if it could not be read
     */
    @Nullable
    private DataSnapshot.Packed deserializeExistingSnapshot(@NotNull User user, byte[] existingBytes) {
        try {
            return DataSnapshot.deserialize(plugin, existingBytes);
        } catch (Throwable e) {
            plugin.debug(String.format("[%s] Could not deserialize the existing %s key on Redis: %s",
                user.getName(), RedisKeyType.LATEST_SNAPSHOT, e.getMessage()));
            return null;
        }
    }

    @Blocking
    public void clearUserData(@NotNull User user) {
        tryExecute(connection -> {
            connection.sync().del(
                    getKey(RedisKeyType.LATEST_SNAPSHOT, user.getUuid(), clusterId));
            plugin.debug(String.format("[%s] Cleared %s on Redis", user.getName(), RedisKeyType.LATEST_SNAPSHOT));
            return null;
        }, (t) -> null, "An exception occurred clearing user data on Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    // Deletes a checkout key only if it names this server (ARGV[1]), and returns the server it named
    private static final String CHECK_IN_SCRIPT = """
            local holder = redis.call('GET', KEYS[1])
            if holder == ARGV[1] then
                redis.call('DEL', KEYS[1])
            end
            return holder""";

    @Blocking
    public void setUserCheckedOut(@NotNull User user, boolean checkedOut) {
        tryExecute(connection -> {
            final String key = getKeyString(RedisKeyType.DATA_CHECKOUT, user.getUuid(), clusterId);
            final byte[] serverName = plugin.getServerName().getBytes(StandardCharsets.UTF_8);
            if (checkedOut) {
                connection.sync().set(key.getBytes(StandardCharsets.UTF_8), serverName);
            } else {
                // Only check in this server's checkout. Another server may have checked them out as soon as this one
                // released them (e.g. before a late check-in petition), and deleting that would let a third server
                // apply an older snapshot while their data is still being saved
                final byte[] holder = connection.sync().eval(CHECK_IN_SCRIPT, ScriptOutputType.VALUE,
                        new byte[][]{key.getBytes(StandardCharsets.UTF_8)}, serverName);
                if (holder == null) {
                    plugin.debug(String.format("[%s] %s key not set on Redis when attempting removal (%s)",
                            user.getName(), RedisKeyType.DATA_CHECKOUT, key));
                    return null;
                }
                if (!Arrays.equals(holder, serverName)) {
                    plugin.debug(String.format("[%s] %s key held by %s, not removing it from Redis (%s)",
                            user.getName(), RedisKeyType.DATA_CHECKOUT, new String(holder, StandardCharsets.UTF_8),
                            key));
                    return null;
                }
            }
            plugin.debug(String.format("[%s] %s %s key %s Redis (%s)", user.getName(),
                    checkedOut ? "Set" : "Removed", RedisKeyType.DATA_CHECKOUT, checkedOut ? "to" : "from", key));
            return null;
        }, (t) -> null, "An exception occurred setting checkout to Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    @Blocking
    public Optional<String> getUserCheckedOut(@NotNull User user) {
        return tryExecute(connection -> {
                    final byte[] key = getKey(RedisKeyType.DATA_CHECKOUT, user.getUuid(), clusterId);
                    final byte[] readData = connection.sync().get(key);
                    if (readData != null) {
                        final String checkoutServer = new String(readData, StandardCharsets.UTF_8);
                        plugin.debug(String.format("[%s] Waiting for %s %s key to be unset on Redis",
                                user.getName(), checkoutServer, RedisKeyType.DATA_CHECKOUT));
                        return Optional.of(checkoutServer);
                    }
                    plugin.debug(String.format("[%s] %s key not set on Redis", user.getName(),
                            RedisKeyType.DATA_CHECKOUT));
                    return Optional.empty();
                }, (t) -> Optional.empty(), "An exception occurred getting a user's checkout key from Redis",
                plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    @Blocking
    public void clearUsersCheckedOutOnServer() {
        final byte[] keyFormat = String.format("%s*", RedisKeyType.DATA_CHECKOUT.getKeyPrefix(clusterId))
                .getBytes(StandardCharsets.UTF_8);
        tryExecute(connection -> {
                    final List<byte[]> keys = connection.sync().keys(keyFormat);
                    for (byte[] key : keys) {
                        if (Arrays.equals(connection.sync().get(key), plugin.getServerName().getBytes(StandardCharsets.UTF_8))) {
                            connection.sync().del(key);
                        }
                    }
                    return null;
                }, (t) -> null, "An exception occurred clearing this server's checkout keys on Redis",
                plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    /**
     * Set a user's server switch to Redis
     *
     * @param user the user to set the server switch for
     */
    @Blocking
    public void setUserServerSwitch(@NotNull User user) {
        tryExecute(connection -> {
                    connection.sync().setex(
                            getKey(RedisKeyType.SERVER_SWITCH, user.getUuid(), clusterId),
                            RedisKeyType.TTL_10_SECONDS,
                            new byte[0]);
                    plugin.debug(String.format("[%s] Set %s key to Redis",
                            user.getName(), RedisKeyType.SERVER_SWITCH));
                    return null;
                }, (t) -> null, "An exception occurred setting a user's server switch key on Redis",
                plugin.getSettings().getRedis().getCredentials().getMaxRetries());

    }

    /**
     * Fetch a user's data from Redis and consume the key if found
     *
     * @param user The user to fetch data for
     * @return The user's data, if it's present on the database. Otherwise, an empty
     * optional.
     */
    @Blocking
    public Optional<DataSnapshot.Packed> getUserData(@NotNull User user) {
        return tryExecute(connection -> {
            final byte[] key = getKey(RedisKeyType.LATEST_SNAPSHOT, user.getUuid(), clusterId);
            final byte[] dataByteArray = connection.sync().get(key);
            if (dataByteArray == null) {
                plugin.debug(String.format("[%s] Waiting for %s key from Redis",
                        user.getName(), RedisKeyType.LATEST_SNAPSHOT));
                return Optional.empty();
            }
            plugin.debug(String.format("[%s] Read %s key from Redis",
                    user.getName(), RedisKeyType.LATEST_SNAPSHOT));

            // Consume the key (delete from redis)
            connection.sync().del(key);

            // Use Snappy to decompress the json
            return Optional.of(DataSnapshot.deserialize(plugin, dataByteArray));
        }, (t) -> Optional.empty(), "An exception occurred getting a user's data from Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    @Blocking
    public boolean getUserServerSwitch(@NotNull User user) {
        return tryExecute(connection -> {
            final byte[] key = getKey(RedisKeyType.SERVER_SWITCH, user.getUuid(), clusterId);
            final byte[] readData = connection.sync().get(key);
            if (readData == null) {
                plugin.debug(String.format("[%s] Waiting for %s key from Redis",
                        user.getName(), RedisKeyType.SERVER_SWITCH));
                return false;
            }
            plugin.debug(String.format("[%s] Read %s key from Redis",
                    user.getName(), RedisKeyType.SERVER_SWITCH));

            // Consume the key (delete from redis)
            connection.sync().del(key);
            return true;
        }, (t) -> false, "An exception occurred getting a user's server switch from Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    @Blocking
    public String getStatusDump() {
        try (var lettuceConnection = lettucePool.borrowObject()) {
            return lettuceConnection.sync().info();
        } catch (Exception e) {
            plugin.log(Level.WARNING, "An exception occurred pinging Redis to get status dump", e);
            return "";
        }
    }

    @Blocking
    public long getLatency() {
        final long startTime = System.currentTimeMillis();
        try (var lettuceConnection = lettucePool.borrowObject()) {
            lettuceConnection.sync().ping();
            return System.currentTimeMillis() - startTime;
        } catch (Exception e) {
            plugin.log(Level.WARNING, "An exception occurred pinging Redis to get latency", e);
            return -1;
        }
    }

    @Blocking
    public String getVersion() {
        final String info = getStatusDump();
        for (String line : info.split("\n")) {
            if (line.startsWith("redis_version:")) {
                return line.split(":")[1];
            }
        }
        return "unknown";
    }

    @Blocking
    public void bindMapIds(@NotNull String fromServer, int fromId, @NotNull String toServer, int toId) {
        tryExecute(connection -> {
            connection.sync().setex(
                    getMapIdKey(fromServer, fromId, toServer, clusterId),
                    RedisKeyType.TTL_1_YEAR,
                    String.valueOf(toId).getBytes(StandardCharsets.UTF_8));
            connection.sync().setex(
                    getReversedMapIdKey(toServer, toId, clusterId),
                    RedisKeyType.TTL_1_YEAR,
                    String.format("%s:%s", fromServer, fromId).getBytes(StandardCharsets.UTF_8));
            plugin.debug(String.format("Bound map %s:%s -> %s:%s on Redis", fromServer, fromId, toServer, toId));
            return null;
        }, (t) -> null, "An exception occurred binding map ids on Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    @Blocking
    public Optional<Integer> getBoundMapId(@NotNull String fromServer, int fromId, @NotNull String toServer) {
        return tryExecute(connection -> {
            final byte[] readData = connection.sync().get(getMapIdKey(fromServer, fromId, toServer, clusterId));
            if (readData == null) {
                plugin.debug(String.format("[%s:%s] No bound map id for server %s Redis",
                        fromServer, fromId, toServer));
                return Optional.empty();
            }
            plugin.debug(String.format("[%s:%s] Read bound map id for server %s from Redis",
                    fromServer, fromId, toServer));

            return Optional.of(Integer.parseInt(new String(readData, StandardCharsets.UTF_8)));
        }, (t) -> Optional.empty(), "An exception occurred getting bound map id from Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    @Blocking
    public @Nullable Map.Entry<String, Integer> getReversedMapBound(@NotNull String toServer, int toId) {
        return tryExecute(connection -> {
            final byte[] readData = connection.sync().get(getReversedMapIdKey(toServer, toId, clusterId));
            if (readData == null) {
                plugin.debug(String.format("[%s:%s] No reversed map bound on Redis",
                        toServer, toId));
                return null;
            }
            plugin.debug(String.format("[%s:%s] Read reversed map bound from Redis",
                    toServer, toId));

            String[] parts = new String(readData, StandardCharsets.UTF_8).split(":");
            return Map.entry(parts[0], Integer.parseInt(parts[1]));
        }, (t) -> null, "An exception occurred reading reversed map bound from Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    @Blocking
    public void setMapData(@NotNull String serverName, int mapId, byte[] data) {
        tryExecute(connection -> {
            connection.sync().setex(
                    getMapDataKey(serverName, mapId, clusterId),
                    RedisKeyType.TTL_1_YEAR,
                    data);
            plugin.debug(String.format("Set map data %s:%s on Redis", serverName, mapId));
            return null;
        }, (t) -> null, "An exception occurred setting map data on Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    @Blocking
    public byte @Nullable [] getMapData(@NotNull String serverName, int mapId) {
        return tryExecute(connection -> {
            final byte[] readData = connection.sync().get(getMapDataKey(serverName, mapId, clusterId));
            if (readData == null) {
                plugin.debug(String.format("[%s:%s] No map data on Redis",
                        serverName, mapId));
                return null;
            }
            plugin.debug(String.format("[%s:%s] Read map data from Redis",
                    serverName, mapId));

            return readData;
        }, (t) -> null, "An exception occurred reading map data from Redis",
        plugin.getSettings().getRedis().getCredentials().getMaxRetries());
    }

    private <T> T tryExecute(Function<StatefulRedisConnection<byte[], byte[]>, T> consumer, Function<Throwable, T> returnOnError, String errorMessage, int tries) {
        try (var lettuceConnection = lettucePool.borrowObject()) {
            return consumer.apply(lettuceConnection);
        } catch (Throwable e) {
            // Avoid retry during shutdown to avoid blocking main thread or eating into the server watchdog timeout
            // Anything left unresolved (e.g. stale checkout key) should be handled by the check-in petition system
            if (plugin.isDisabling()) {
                plugin.log(Level.WARNING, errorMessage + " not retrying during server shutdown", e);
                return returnOnError.apply(e);
            }
            if (tries > 0) {
                plugin.log(Level.WARNING, errorMessage + " retry remaining: " + tries);
                try {
                    Thread.sleep(plugin.getSettings().getRedis().getCredentials().getRetryBackoffMillis()); // Brief pause before retrying
                } catch (InterruptedException ignored) {}
                return tryExecute(consumer, returnOnError, errorMessage, tries - 1);
            } else {
                plugin.log(Level.SEVERE, errorMessage + " after multiple attempts", e);
                return returnOnError.apply(e);
            }
        }
    }

    @Blocking
    public void terminate() {
        if (lettucePool != null) {
            if (!lettucePool.isClosed()) {
                lettucePool.close();
            }
        }
        if (pubSubConnection != null) {
            pubSubConnection.sync().unsubscribe(
                Arrays.stream(RedisMessage.Type.values())
                    .map(type -> type.getMessageChannel(clusterId).getBytes(StandardCharsets.UTF_8))
                    .toArray(byte[][]::new));
        }
        if (lettuceClient != null) {
            lettuceClient.shutdown();
        }
    }

    private static byte[] getKey(@NotNull RedisKeyType keyType, @NotNull UUID uuid, @NotNull String clusterId) {
        return getKeyString(keyType, uuid, clusterId).getBytes(StandardCharsets.UTF_8);
    }

    @NotNull
    private static String getKeyString(@NotNull RedisKeyType keyType, @NotNull UUID uuid, @NotNull String clusterId) {
        return String.format("%s:%s", keyType.getKeyPrefix(clusterId), uuid);
    }

private static byte[] getMapIdKey(@NotNull String fromServer, int fromId, @NotNull String toServer,
            @NotNull String clusterId) {
        return String.format("%s:%s:%s:%s", RedisKeyType.MAP_ID.getKeyPrefix(clusterId), fromServer, fromId, toServer)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] getReversedMapIdKey(@NotNull String toServer, int toId, @NotNull String clusterId) {
        return String.format("%s:%s:%s", RedisKeyType.MAP_ID_REVERSED.getKeyPrefix(clusterId), toServer, toId)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] getMapDataKey(@NotNull String serverName, int mapId, @NotNull String clusterId) {
        return String.format("%s:%s:%s", RedisKeyType.MAP_DATA.getKeyPrefix(clusterId), serverName, mapId)
                .getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void subscribed(byte[] channel, long count) {
        plugin.log(Level.INFO, "Redis subscribed to channel '" + new String(channel, StandardCharsets.UTF_8) + "'");
    }

    @Override
    public void psubscribed(byte[] pattern, long count) {
        plugin.log(Level.INFO, "Redis subscribed to pattern '" + new String(pattern, StandardCharsets.UTF_8) + "'");
    }

    @Override
    public void unsubscribed(byte[] channel, long count) {
        plugin.log(Level.INFO, "Redis unsubscribed to channel '" + new String(channel, StandardCharsets.UTF_8) + "'");
    }

    @Override
    public void punsubscribed(byte[] pattern, long count) {
        plugin.log(Level.INFO, "Redis unsubscribed to pattern '" + new String(pattern, StandardCharsets.UTF_8) + "'");
    }
}
