package net.sowgro.worldarchive;

import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.persistence.PersistentDataType;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;

import java.util.UUID;

/**
 * Keeps a return point across archive-to-archive visits, disconnects and server restarts.
 */
final class Visitors implements Listener {
    private final WorldArchive plugin;
    private final NamespacedKey returnKey;
    private final Location defaultSpawn;

    /**
     * Captures the default spawn and initializes the persistent return-point key.
     *
     * @param plugin plugin that manages archive visits
     */
    Visitors(WorldArchive plugin) {
        this.plugin = plugin;
        this.defaultSpawn = Bukkit.getWorlds().getFirst().getSpawnLocation();
        this.returnKey = new NamespacedKey(plugin, "return_point");
    }

    private record ReturnPoint(UUID world, double x, double y, double z, float yaw, float pitch) {
        /**
         * Captures a player's world, position and facing direction.
         *
         * @param player player whose location to capture
         * @return the current return point
         */
        static ReturnPoint from(Player player) {
            Location p = player.getLocation();
            return new ReturnPoint(p.getWorld().getUID(), p.getX(), p.getY(), p.getZ(),
                    p.getYaw(), p.getPitch());
        }

        /**
         * Serializes this return point for persistent player data.
         *
         * @return the space-delimited world ID, coordinates and rotation
         */
        String encode() {
            return world + " " + x + " " + y + " " + z + " " + yaw + " " + pitch;
        }

        /**
         * Reads a stored return point, accepting the legacy game-mode prefix.
         *
         * @param value serialized return point
         * @return the decoded return point
         */
        static ReturnPoint decode(String value) {
            String[] v = value.split(" ");
            // Version 1.0.0 prefixed the location with the player's game mode.
            int i = v.length == 7 ? 1 : 0;
            return new ReturnPoint(UUID.fromString(v[i]), Double.parseDouble(v[i + 1]),
                    Double.parseDouble(v[i + 2]), Double.parseDouble(v[i + 3]),
                    Float.parseFloat(v[i + 4]), Float.parseFloat(v[i + 5]));
        }

        /**
         * Resolves the saved world and coordinates.
         *
         * @return the stored location, or the primary world's spawn if the saved world is unavailable
         */
        Location location() {
            World dest = Bukkit.getWorld(world);
            return dest == null ? Bukkit.getWorlds().getFirst().getSpawnLocation()
                    : new Location(dest, x, y, z, yaw, pitch);
        }
    }

    /**
     * Reads the player's persistent return point.
     *
     * @param p player to look up
     * @return the stored point, or {@code null} when absent
     */
    private ReturnPoint point(Player p) {
        String saved = p.getPersistentDataContainer().get(returnKey, PersistentDataType.STRING);
        return saved == null ? null : ReturnPoint.decode(saved);
    }

    /**
     * Preserves the original return point across archive visits and attempts to teleport the
     * player.
     *
     * @param p        visitor
     * @param location archive entry location
     * @param name     archive name shown to the visitor
     */
    void enter(Player p, Location location, String name) {
        if (point(p) == null) {
            p.getPersistentDataContainer().set(returnKey, PersistentDataType.STRING, ReturnPoint.from(p).encode());
        }
        try {
            if (p.teleport(location)) {
                p.sendMessage("Viewing " + name + ". Use /worldarchive leave to return.");
            } else {
                p.sendMessage("The archive visit was cancelled.");
            }
        } finally {
            if (!plugin.managed(p.getWorld())) clearReturnPoint(p);
        }
    }

    /**
     * Attempts to return the visitor and clears the stored point on success.
     *
     * @param player visitor to return
     */
    void leave(Player player) {
        ReturnPoint prior = point(player);
        if (prior == null) {
            player.sendMessage("You are not visiting an archive.");
        } else if (!player.teleport(prior.location())) {
            player.sendMessage("Your return teleport was cancelled.");
        } else {
            clearReturnPoint(player);
        }
    }

    /**
     * Removes the stored return point from persistent player data.
     *
     * @param player player whose point to clear
     */
    private void clearReturnPoint(Player player) {
        player.getPersistentDataContainer().remove(returnKey);
    }

    /**
     * Updates activity for both worlds and clears the return point when the player leaves managed
     * worlds.
     *
     * @param e the player changed world event
     */
    @EventHandler
    public void changedWorld(PlayerChangedWorldEvent e) {
        plugin.touch(e.getFrom());
        plugin.touch(e.getPlayer().getWorld());
        if (!plugin.managed(e.getPlayer().getWorld())) clearReturnPoint(e.getPlayer());
    }

    /**
     * Cancels attempts to set a player's spawn in an archive.
     *
     * @param e the player set spawn event
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void setSpawn(PlayerSpawnChangeEvent e) {
        Location spawn = e.getNewSpawn();
        if (spawn != null && plugin.managed(spawn.getWorld())) e.setCancelled(true);
    }

    /**
     * Redirects archive respawns to the player's return point or default spawn.
     *
     * @param e the player respawn event
     */
    @EventHandler
    public void respawn(PlayerRespawnEvent e) {
        if (plugin.managed(e.getRespawnLocation().getWorld())) {
            ReturnPoint prior = point(e.getPlayer());
            e.setRespawnLocation(prior == null ? defaultSpawn.clone() : prior.location());
        }
    }

    /**
     * Updates archive activity and cancels outstanding visit requests on disconnect.
     *
     * @param e the player quit event
     */
    @EventHandler
    public void quit(PlayerQuitEvent e) {
        plugin.touch(e.getPlayer().getWorld());
        plugin.cancelRequest(e.getPlayer());
    }

    /**
     * Redirects a login targeting a temporary archive world to the default spawn.
     *
     * @param e the async player spawn location event
     */
    @EventHandler
    public void loginLocation(PlayerSpawnLocationEvent e) {
        if (e.getSpawnLocation().getWorld().getName().startsWith(WorldArchive.WORLD_PREFIX))
            e.setSpawnLocation(defaultSpawn.clone());
    }

    /**
     * Returns a reconnecting visitor to their stored return point.
     *
     * @param e the player join event
     */
    @EventHandler
    public void join(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (point(p) != null) leave(p);
    }

    /**
     * Allows teleports into archives only for visitors with a return point and a saved
     * destination chunk.
     *
     * @param e the player teleport event
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent e) {
        Location to = e.getTo();
        if (!plugin.managed(to.getWorld())) return;
        // Spigot loads a teleport destination after the event. A saved chunk can be off-screen.
        if (point(e.getPlayer()) == null || !plugin.archivedChunk(to)) {
            e.setCancelled(true);
            if (e.getCause() == PlayerTeleportEvent.TeleportCause.COMMAND) {
                e.getPlayer().sendMessage(point(e.getPlayer()) == null
                        ? "Enter the archive with /worldarchive view first."
                        : "That destination is outside the saved archive terrain.");
            }
        }
    }

    /**
     * Cancels a pending portal passage after an accepted command teleport.
     *
     * @param e the player teleport event
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void commandTeleport(PlayerTeleportEvent e) {
        if (e.getCause() == PlayerTeleportEvent.TeleportCause.COMMAND)
            plugin.cancelPendingPassage(e.getPlayer());
    }

    /**
     * Cancels movement across chunk boundaries into unloaded or unsaved archive terrain.
     *
     * @param e the player move event
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(PlayerMoveEvent e) {
        Location from = e.getFrom(), to = e.getTo();
        if ((from.getBlockX() >> 4) == (to.getBlockX() >> 4) && (from.getBlockZ() >> 4) == (to.getBlockZ() >> 4))
            return;
        if (plugin.managed(to.getWorld()) && !plugin.viewable(to)) e.setCancelled(true);
    }
}
