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

import lombok.Getter;
import net.william278.husksync.BukkitHuskSync;
import net.william278.husksync.data.BukkitData;
import net.william278.husksync.user.BukkitUser;
import net.william278.husksync.user.OnlineUser;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.MapInitializeEvent;
import org.bukkit.event.world.WorldSaveEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.Collectors;

@Getter
public class BukkitEventListener extends EventListener implements BukkitJoinEventListener, BukkitQuitEventListener,
        BukkitDeathEventListener, Listener {

    protected LockedHandler lockedHandler;
    private volatile boolean lateQuitListenerRegistered;

    public BukkitEventListener(@NotNull BukkitHuskSync plugin) {
        super(plugin);
    }

    public void onLoad() {
        this.lockedHandler = createLockedHandler((BukkitHuskSync) plugin);
    }

    public void onEnable() {
        getPlugin().getServer().getPluginManager().registerEvents(this, getPlugin());
        lockedHandler.onEnable();
        registerLateQuitListener();
    }

    // Register a "late quit" listener on the next tick, after other plugins have registered their listeners
    protected final void registerLateQuitListener() {
        getPlugin().runSync(() -> {
            getPlugin().getServer().getPluginManager().registerEvent(PlayerQuitEvent.class, new Listener() {
            }, EventPriority.MONITOR, (listener, event) -> handlePlayerQuitMonitor(
                    BukkitUser.adapt(((PlayerQuitEvent) event).getPlayer(), getPlugin())), getPlugin(), true);
            lateQuitListenerRegistered = true;
        });
    }

    @Override
    public boolean isLateQuitListenerRegistered() {
        return lateQuitListenerRegistered;
    }

    public void handlePluginDisable() {
        super.handlePluginDisable();
        lockedHandler.onDisable();
    }

    // The server only closes menus after plugins are disabled, dropping their items once the save has been made
    @Override
    protected void prepareShutdownSave(@NotNull OnlineUser user) {
        final Player player = ((BukkitUser) user).getPlayer();
        try {
            player.closeInventory();
            returnHeldItems(player);
        } catch (Throwable e) {
            plugin.log(Level.WARNING, "Failed to return held items to " + player.getName() + " before shutdown", e);
        }
    }

    @NotNull
    private LockedHandler createLockedHandler(@NotNull BukkitHuskSync plugin) {
        if (!getPlugin().getSettings().isCancelPackets()) {
            return new BukkitLockedEventListener(plugin);
        }
        if (getPlugin().isDependencyLoaded("PacketEvents")) {
            return new BukkitPacketEventsLockedPacketListener(plugin);
        } else if (getPlugin().isDependencyLoaded("ProtocolLib")) {
            return new BukkitProtocolLibLockedPacketListener(plugin);
        }

        return new BukkitLockedEventListener(plugin);
    }

    @Override
    public boolean handleEvent(@NotNull ListenerType type, @NotNull Priority priority) {
        return plugin.getSettings().getSynchronization().getEventPriority(type).equals(priority);
    }

    @Override
    public void handlePlayerQuit(@NotNull BukkitUser bukkitUser) {
        if (!bukkitUser.isLocked()) {
            returnHeldItems(bukkitUser.getPlayer());
        }
        super.handlePlayerQuit(bukkitUser);
    }

    // Put items on the cursor or the crafting grid back in the inventory, like closing it, so they get saved.
    private void returnHeldItems(@NotNull Player player) {
        final List<ItemStack> items = new ArrayList<>();
        items.add(player.getItemOnCursor());
        player.setItemOnCursor(null);
        final Inventory crafting = player.getOpenInventory().getTopInventory();
        if (crafting.getType() == InventoryType.CRAFTING) {
            for (int slot = 1; slot < 5; slot++) {
                items.add(crafting.getItem(slot));
                crafting.setItem(slot, null);
            }
        }
        items.removeIf(item -> item == null || item.getType().isAir());
        if (items.isEmpty()) {
            return;
        }
        plugin.debug("Returning " + items + " to " + player.getName() + "'s inventory");
        player.getInventory().addItem(items.toArray(ItemStack[]::new)).values()
                .forEach(item -> player.getWorld().dropItem(player.getLocation(), item));
    }

    @Override
    public void saveOnPlayerQuit(@NotNull BukkitUser bukkitUser) {
        super.saveOnPlayerQuit(bukkitUser);
    }

    @Override
    public void handlePlayerJoin(@NotNull BukkitUser bukkitUser) {
        super.handlePlayerJoin(bukkitUser);
    }

    @Override
    public void handlePlayerDeath(@NotNull PlayerDeathEvent event) {
        final OnlineUser user = BukkitUser.adapt(event.getEntity(), plugin);

        // If the player is locked or the plugin disabling, clear their drops
        if (lockedHandler.cancelPlayerEvent(user.getUuid())) {
            event.getDrops().clear();
            return;
        }

        // Handle saving player data snapshots on death
        if (!plugin.getSettings().getSynchronization().getSaveOnDeath().isEnabled()) {
            return;
        }

        // Truncate the dropped items list to the inventory size and save the player's inventory
        final int maxInventorySize = BukkitData.Items.Inventory.INVENTORY_SLOT_COUNT;
        if (event.getDrops().size() > maxInventorySize) {
            event.getDrops().subList(maxInventorySize, event.getDrops().size()).clear();
        }
        super.saveOnPlayerDeath(user, BukkitData.Items.ItemArray.adapt(event.getDrops()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onWorldSave(@NotNull WorldSaveEvent event) {
        if (!plugin.getSettings().getSynchronization().isSaveOnWorldSave()) {
            return;
        }

        // Handle saving player data snapshots when the world saves
        super.saveOnWorldSave(event.getWorld().getPlayers()
                .stream().map(player -> BukkitUser.adapt(player, plugin))
                .collect(Collectors.toList()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onMapInitialize(@NotNull MapInitializeEvent event) {
        if (plugin.getSettings().getSynchronization().isPersistLockedMaps() && event.getMap().isLocked()) {
            getPlugin().runAsync(() -> ((BukkitHuskSync) plugin).renderInitializingLockedMap(event.getMap()));
        }
    }

    // We handle commands here to allow specific command handling on ProtocolLib servers
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onCommandProcessed(@NotNull PlayerCommandPreprocessEvent event) {
        if (!lockedHandler.isCommandDisabled(event.getMessage().substring(1).split(" ")[0])) {
            return;
        }
        if (lockedHandler.cancelPlayerEvent(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @NotNull
    @Override
    public BukkitHuskSync getPlugin() {
        return (BukkitHuskSync) plugin;
    }

}
