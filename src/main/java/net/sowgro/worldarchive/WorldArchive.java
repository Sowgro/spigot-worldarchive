package net.sowgro.worldarchive;

import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityPortalEnterEvent;
import org.bukkit.event.world.WorldInitEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;

public final class WorldArchive extends JavaPlugin implements Listener {
    private static final int LIMIT = 5;
    private static final long IDLE = Duration.ofHours(1).toNanos();
    static final String WORLD_PREFIX = "worldarchive-tmp-";

    // Session state belongs to the server thread. The worker only sees paths and immutable request identifiers.
    private static final class Session {
        final String name;
        final UUID id = UUID.randomUUID();
        final String worldName = WORLD_PREFIX + id;
        ArchiveFiles.Copy copy;
        World world;
        Iterator<SavedChunks.Pos> candidates;
        SavedChunks.Pos entry;
        final Set<UUID> warnedEditors = new HashSet<>();
        boolean fetching;
        long lastUse = System.nanoTime();

        /**
         * Initializes session state for an archive request.
         *
         * @param name requested archive name
         */
        Session(String name) {
            this.name = name;
        }
    }

    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<String, Session> byWorldName = new HashMap<>();
    private final Map<UUID, Session> requests = new HashMap<>();

    private record Passage(World from, boolean nether) {
    }

    private final Map<UUID, Passage> passages = new HashMap<>();
    private final Map<UUID, Long> lastPortalRequest = new HashMap<>();
    private ExecutorService io;
    private ArchiveFiles files;
    private Visitors visitors;
    private volatile boolean running;

    /**
     * Starts archive storage recovery, registers listeners and schedules idle-session cleanup.
     */
    @Override
    public void onEnable() {
        try {
            files = new ArchiveFiles(Path.of("archive"), getServer().getWorldContainer().toPath(),
                    Bukkit.getWorlds().getFirst().getWorldFolder().toPath());
        } catch (IOException ex) {
            throw new IllegalStateException("Could not locate the world container", ex);
        }
        visitors = new Visitors(this);
        io = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("WorldArchive-files").factory());
        running = true;
        Set<Path> loaded = new HashSet<>();
        for (World world : Bukkit.getWorlds()) {
            try {
                loaded.add(world.getWorldFolder().toPath().toRealPath());
            } catch (IOException ex) {
                throw new IllegalStateException("Could not resolve loaded world " + world.getName(), ex);
            }
        }
        io.execute(() -> {
            try {
                files.recover(loaded);
            } catch (IOException ex) {
                getLogger().log(Level.WARNING, "Could not clean up old archive copies", ex);
            }
        });
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(visitors, this);
        Bukkit.getScheduler().runTaskTimer(this, this::expire, 20, 20);
    }

    /**
     * Handles player requests to view an archive or leave the current visit.
     */
    @Override
    public boolean onCommand(CommandSender sender, Command command, String alias, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Run this command as a player.");
            return true;
        }
        Session current = byWorldName.get(p.getWorld().getName());
        if (current != null && args.length == 1 && args[0].equalsIgnoreCase("leave")) {
            cancelRequest(p);
            visitors.leave(p);
            return true;
        }
        if (args.length == 0 || !args[0].equalsIgnoreCase("view")) {
            p.sendMessage("Available commands: " + String.join(", ", subcommands(p)));
            return true;
        }
        if (!p.hasPermission("worldarchive.visit")) {
            p.sendMessage("You do not have permission to visit archived worlds.");
            return true;
        }
        if (args.length < 2) {
            p.sendMessage("Usage: /worldarchive view <folder name>");
            return true;
        }
        String name = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        cancelRequest(p);
        request(p, name);
        return true;
    }

    /**
     * Queues a visit against an existing session or starts preparing a new copy when capacity
     * permits.
     *
     * @param p    requesting player
     * @param name requested archive name
     */
    private void request(Player p, String name) {
        Session s = sessions.get(name);
        if (s != null) {
            requests.put(p.getUniqueId(), s);
            if (s.world != null) fetchEntry(s);
            else p.sendMessage("Preparing " + name + "…");
            return;
        }
        if (sessions.values().stream().filter(active -> active.world != null && !evictable(active)).count() >= LIMIT) {
            cancelRequest(p);
            p.sendMessage("All five archive worlds are occupied or busy. Try again after one is free.");
            return;
        }
        s = new Session(name);
        sessions.put(name, s);
        byWorldName.put(s.worldName, s);
        requests.put(p.getUniqueId(), s);
        p.sendMessage("Preparing " + name + "…");
        Session pending = s;
        io.execute(() -> prepare(pending));
    }

    /**
     * Lists the commands available in the player's current world.
     *
     * @param player command sender
     * @return subcommands available to the player
     */
    private List<String> subcommands(Player player) {
        List<String> available = new ArrayList<>();
        if (player.hasPermission("worldarchive.visit")) available.add("view");
        if (managed(player.getWorld())) available.add("leave");
        return available;
    }

    /**
     * Suggests permitted subcommands and completes archive folder names containing spaces.
     */
    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!(sender instanceof Player player) || args.length == 0) return List.of();
        boolean canVisit = sender.hasPermission("worldarchive.visit");
        if (args.length == 1) {
            var commands = subcommands(player);
            return commands.stream().filter(s -> s.regionMatches(true, 0, args[0], 0, args[0].length())).toList();
        }
        if (!canVisit || !args[0].equalsIgnoreCase("view")) return List.of();
        String prefix = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        // Bukkit replaces only the final argument when the player accepts a suggestion.
        int start = prefix.length() - args[args.length - 1].length();
        return files.matchingFolders(prefix).stream().map(name -> name.substring(start)).toList();
    }

    /**
     * Prepares a session's files on the I/O worker and schedules opening on the server thread.
     *
     * @param s session awaiting a terrain copy
     */
    private void prepare(Session s) {
        if (!running) return;
        try {
            ArchiveFiles.Copy copy = files.prepare(s.name, s.id);
            if (!running) {
                files.discard(copy.path());
                return;
            }
            nextTick(() -> open(s, copy));
        } catch (IOException | RuntimeException ex) {
            nextTick(() -> fail(s, "Could not open " + s.name + ": " + ex.getMessage()));
        }
    }

    /**
     * Schedules work on the server thread while the plugin is running.
     *
     * @param action work to schedule
     */
    private void nextTick(Runnable action) {
        if (!running) return;
        try {
            Bukkit.getScheduler().runTask(this, action);
        } catch (org.bukkit.plugin.IllegalPluginAccessException ex) {
            if (running) throw ex;
        }
    }

    /**
     * Opens a prepared dimension for waiting visitors and starts loading its entry chunk.
     *
     * @param s    session to open
     * @param copy prepared terrain copy
     */
    private void open(Session s, ArchiveFiles.Copy copy) {
        s.copy = copy;
        if (!requests.containsValue(s)) {
            close(s);
            return;
        }
        if (!makeRoom()) {
            fail(s, "All five archive worlds are occupied or busy. Try again after one is free.");
            return;
        }
        try {
            s.candidates = copy.chunks().entryCandidates();
            s.entry = copy.spawn() == null ? s.candidates.next() : copy.spawn().chunk();
            var environment = switch (copy.dimension()) {
                case OVERWORLD -> World.Environment.NORMAL;
                case NETHER -> World.Environment.NETHER;
                case END -> World.Environment.THE_END;
            };
            // Skip vanilla's spawn search, which can generate terrain before WorldLoadEvent.
            s.world = new WorldCreator(s.worldName).environment(environment)
                    .generator(new org.bukkit.generator.ChunkGenerator() {
                        /** Places the initial spawn inside an indexed archive chunk. */
                        @Override
                        public Location getFixedSpawnLocation(World world, Random random) {
                            if (copy.spawn() != null) return spawnLocation(world, copy.spawn());
                            return new Location(world, s.entry.x() * 16 + 8, 64, s.entry.z() * 16 + 8);
                        }
                    })
                    .generateStructures(false).createWorld();
            if (s.world == null || !java.nio.file.Files.isSameFile(s.world.getWorldFolder().toPath(), copy.path()))
                throw new IllegalStateException("Spigot did not open the prepared dimension.");
            fetchEntry(s);
        } catch (IOException | RuntimeException ex) {
            s.world = Bukkit.getWorld(s.worldName);
            getLogger().log(Level.WARNING, "Error loading " + s.name, ex);
            fail(s, "Spigot could not load " + s.name + ".");
        }
    }

    /**
     * Tries to free a world slot when the limit is reached, starting with the least recently used
     * eligible session.
     *
     * @return whether a slot is available
     */
    private boolean makeRoom() {
        var loaded = sessions.values().stream().filter(s -> s.world != null).toList();
        if (loaded.size() < LIMIT) return true;
        return loaded.stream().filter(this::evictable).sorted(Comparator.comparingLong(s -> s.lastUse))
                .anyMatch(this::close);
    }

    /**
     * Checks whether a loaded session can be unloaded.
     *
     * @param s loaded session
     * @return whether the session has no players, pending requests or entry fetch
     */
    private boolean evictable(Session s) {
        return !s.fetching && !requests.containsValue(s) && s.world.getPlayers().isEmpty();
    }

    /**
     * Starts loading the current entry candidate without generating terrain if visitors are
     * waiting.
     *
     * @param s session with a selected entry chunk
     */
    private void fetchEntry(Session s) {
        if (s.fetching || !requests.containsValue(s)) return;
        s.fetching = true;
        var pos = s.entry;
        nextTick(() -> {
            if (sessions.get(s.name) != s) return;
            boolean loaded;
            try {
                loaded = s.world.loadChunk(pos.x(), pos.z(), false);
            } catch (RuntimeException ex) {
                getLogger().log(Level.WARNING, "Error reading a chunk of " + s.name, ex);
                s.fetching = false;
                fail(s, "Spigot could not read the archive terrain.");
                return;
            }
            finishEntry(s, pos, loaded);
        });
    }

    /**
     * Selects the next saved chunk or fails the waiting requests when candidates run out.
     *
     * @param s session searching for an entry
     * @return whether another candidate was selected
     */
    private boolean advanceEntry(Session s) {
        if (s.candidates.hasNext()) {
            s.entry = s.candidates.next();
            return true;
        }
        s.fetching = false;
        s.candidates = s.copy.chunks().entryCandidates();
        s.entry = s.candidates.next();
        fail(s, "This archive has no loadable saved entry chunk.");
        return false;
    }

    /**
     * Handles entry chunk load completion, retrying unavailable candidates or admitting waiting
     * visitors.
     *
     * @param s      requesting session
     * @param pos    candidate chunk coordinates
     * @param loaded whether Spigot loaded the saved chunk
     */
    private void finishEntry(Session s, SavedChunks.Pos pos, boolean loaded) {
        s.fetching = false;
        if (!loaded) {
            if (advanceEntry(s)) fetchEntry(s);
            return;
        }
        if (!s.world.isChunkLoaded(pos.x(), pos.z())) {
            fetchEntry(s);
            return;
        }
        ArchiveFiles.Spawn spawn = s.copy.spawn();
        Location destination;
        if (spawn != null && pos.equals(spawn.chunk())) {
            destination = spawnLocation(s.world, spawn);
        } else {
            int x = pos.x() * 16 + 8, z = pos.z() * 16 + 8;
            int y = Math.min(s.world.getMaxHeight() - 1, s.world.getHighestBlockYAt(x, z) + 2);
            destination = new Location(s.world, x + 0.5, y, z + 0.5);
        }
        for (UUID id : waiting(s)) {
            Player p = Bukkit.getPlayer(id);
            Passage passage = passages.remove(id);
            if (p == null || (passage != null && p.getWorld() != passage.from())) continue;
            if (passage != null && passage.nether()) {
                p.setPortalCooldown(0);
                p.sendMessage("The linked dimension is ready. Use the Nether portal to cross.");
            } else {
                visitors.enter(p, destination, s.name);
            }
        }
        s.lastUse = System.nanoTime();
    }

    /**
     * Centers the visitor on the archived spawn block at its saved height and orientation.
     */
    private static Location spawnLocation(World world, ArchiveFiles.Spawn spawn) {
        return new Location(world, spawn.x() + 0.5, spawn.y(), spawn.z() + 0.5, spawn.yaw(), spawn.pitch());
    }

    /**
     * Removes all visit requests for a session.
     *
     * @param s session whose queue to drain
     * @return IDs of the players whose requests were removed
     */
    private List<UUID> waiting(Session s) {
        var ids = requests.entrySet().stream().filter(e -> e.getValue() == s).map(Map.Entry::getKey).toList();
        ids.forEach(requests::remove);
        return ids;
    }

    /**
     * Clears a player's visit request, portal passage and portal retry timer.
     *
     * @param p player whose request to cancel
     */
    void cancelRequest(Player p) {
        requests.remove(p.getUniqueId());
        passages.remove(p.getUniqueId());
        lastPortalRequest.remove(p.getUniqueId());
    }

    /**
     * Refreshes the last-use time for a managed world.
     *
     * @param w world whose activity changed
     */
    void touch(World w) {
        Session s = byWorldName.get(w.getName());
        if (s != null) s.lastUse = System.nanoTime();
    }

    /**
     * Checks whether the world name belongs to an archive session.
     *
     * @param w world to check
     * @return whether its name is registered
     */
    boolean managed(World w) {
        return byWorldName.containsKey(w.getName());
    }

    /**
     * Checks the archive's saved chunk index at a destination.
     *
     * @param to destination location
     * @return whether the destination chunk exists in a prepared copy
     */
    boolean archivedChunk(Location to) {
        Session s = byWorldName.get(to.getWorld().getName());
        int x = to.getBlockX() >> 4, z = to.getBlockZ() >> 4;
        return s != null && s.copy != null && s.copy.chunks().contains(x, z);
    }

    /**
     * Checks whether a visitor can move into the destination chunk.
     *
     * @param to destination location
     * @return whether the chunk is both saved and loaded
     */
    boolean viewable(Location to) {
        return archivedChunk(to) && to.getWorld().isChunkLoaded(to.getBlockX() >> 4, to.getBlockZ() >> 4);
    }

    /**
     * Cancels the visit request if the player is waiting for portal travel.
     *
     * @param player player whose passage to check
     */
    void cancelPendingPassage(Player player) {
        if (passages.containsKey(player.getUniqueId())) cancelRequest(player);
    }

    /**
     * Disables autosave, mob spawning, spawners and command blocks in managed worlds.
     *
     * @param e the world init event
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void init(WorldInitEvent e) {
        World w = e.getWorld();
        if (!managed(w)) return;
        w.setAutoSave(false);
        disableRule(w, "spawn_mobs");
        disableRule(w, "spawner_blocks_work");
        disableRule(w, "command_blocks_work");
    }

    /**
     * Disables a boolean game rule by its shared Minecraft registry key.
     */
    @SuppressWarnings("unchecked")
    private void disableRule(World world, String name) {
        // Spigot and Paper expose different GameRule constants for the same registry entries.
        GameRule<Boolean> rule = (GameRule<Boolean>) Objects.requireNonNull(
                Registry.GAME_RULE.get(NamespacedKey.minecraft(name)), name);
        world.setGameRule(rule, false);
    }

    /**
     * Warns an archive editor after an allowed block placement.
     *
     * @param event the block place event
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blockPlaced(org.bukkit.event.block.BlockPlaceEvent event) {
        if (event.canBuild()) warnEditor(event.getPlayer(), event.getBlock().getWorld());
    }

    /**
     * Warns an archive editor after a block break.
     *
     * @param event the block break event
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blockBroken(org.bukkit.event.block.BlockBreakEvent event) {
        warnEditor(event.getPlayer(), event.getBlock().getWorld());
    }

    /**
     * Warns each player once per archive session that edits are temporary.
     *
     * @param player player who edited a block
     * @param world  world containing the edit
     */
    private void warnEditor(Player player, World world) {
        Session current = byWorldName.get(world.getName());
        if (current != null && current.warnedEditors.add(player.getUniqueId()))
            player.sendMessage("You are playing in a temporary copy of this world, your changes will not be saved.");
    }

    /**
     * Cancels creature spawning in managed worlds.
     *
     * @param e the creature spawn event
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void spawn(CreatureSpawnEvent e) {
        if (managed(e.getLocation().getWorld())) e.setCancelled(true);
    }

    /**
     * Routes player portal travel between companion archives.
     *
     * @param e portal travel request
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void portal(PlayerPortalEvent e) {
        Session source = byWorldName.get(e.getFrom().getWorld().getName());
        if (source == null) {
            if (e.getTo() != null && managed(e.getTo().getWorld())) e.setCancelled(true);
            return;
        }
        boolean nether = e.getCause() == PlayerPortalEvent.TeleportCause.NETHER_PORTAL;
        if (!nether && e.getCause() != PlayerPortalEvent.TeleportCause.END_PORTAL) return;
        String name = linkedName(source, nether ? "_nether" : "_the_end");
        Session target = sessions.get(name);
        if (nether && target != null && target.world != null) {
            Location to = netherDestination(e.getFrom(), target.world);
            if (archivedChunk(to)) e.setTo(to);
            else e.setCancelled(true);
            return;
        }
        e.setCancelled(true);
        requestPassage(e.getPlayer(), name, nether);
    }

    /**
     * Scales the portal coordinates for travel into or out of the Nether.
     */
    private Location netherDestination(Location from, World target) {
        double scale = target.getEnvironment() == World.Environment.NETHER ? 0.125 : 8;
        return new Location(target, from.getX() * scale, from.getY(), from.getZ() * scale,
                from.getYaw(), from.getPitch());
    }

    /**
     * Routes non-player Nether travel to an already loaded archive companion.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void entityPortal(EntityPortalEvent e) {
        Session source = byWorldName.get(e.getFrom().getWorld().getName());
        if (source == null) {
            if (e.getTo() != null && managed(e.getTo().getWorld())) e.setCancelled(true);
            return;
        }
        if (e.getFrom().getBlock().getType() == Material.NETHER_PORTAL) {
            Session target = sessions.get(linkedName(source, "_nether"));
            if (target != null && target.world != null) {
                Location to = netherDestination(e.getFrom(), target.world);
                if (archivedChunk(to)) {
                    e.setTo(to);
                    return;
                }
            }
        }
        e.setCancelled(true);
    }

    /**
     * Requests the linked End dimension when a visitor touches an End portal.
     */
    @EventHandler
    public void endPortal(EntityPortalEnterEvent e) {
        if (!(e.getEntity() instanceof Player player)
                || e.getLocation().getBlock().getType() != Material.END_PORTAL) return;
        Session source = byWorldName.get(player.getWorld().getName());
        if (source != null) requestPassage(player, linkedName(source, "_the_end"), false);
    }

    /**
     * Resolves the linked archive name for outward or return portal travel.
     *
     * @param source originating session
     * @param suffix dimension suffix associated with the portal
     * @return the target archive name
     */
    private String linkedName(Session source, String suffix) {
        String current = ArchiveFiles.suffix(source.name);
        String base = source.name.substring(0, source.name.length() - current.length());
        boolean returning = suffix.equals("_nether") ? source.copy.dimension() == ArchiveFiles.Dimension.NETHER
                : source.copy.dimension() == ArchiveFiles.Dimension.END;
        return returning ? base : base + suffix;
    }

    /**
     * Requests a linked archive for portal travel, suppressing duplicate and rapid repeat
     * requests.
     *
     * @param p      travelling player
     * @param name   target archive name
     * @param nether whether to have the player re-enter a Nether portal when ready
     */
    private void requestPassage(Player p, String name, boolean nether) {
        UUID id = p.getUniqueId();
        if (requests.containsKey(id)) return;
        long now = System.nanoTime();
        Long previous = lastPortalRequest.get(id);
        if (previous != null && now - previous < Duration.ofSeconds(3).toNanos()) return;
        lastPortalRequest.put(id, now);
        request(p, name);
        if (requests.containsKey(p.getUniqueId())) passages.put(p.getUniqueId(), new Passage(p.getWorld(), nether));
    }

    /**
     * Checks on the next tick whether an external unload removed a managed world and fails its
     * waiting visits.
     *
     * @param e the world unload event
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void externalUnload(WorldUnloadEvent e) {
        Session s = byWorldName.get(e.getWorld().getName());
        if (s == null) return;
        nextTick(() -> {
            if (sessions.get(s.name) == s && Bukkit.getWorld(s.worldName) == null) {
                s.world = null;
                fail(s, "This archive was unloaded.");
            }
        });
    }

    /**
     * Closes eligible loaded sessions that have reached the idle timeout.
     */
    private void expire() {
        long now = System.nanoTime();
        for (Session s : List.copyOf(sessions.values())) {
            if (s.world != null && now - s.lastUse >= IDLE && evictable(s)) close(s);
        }
    }

    /**
     * Drains pending visits, notifies online requesters and attempts to close the session.
     *
     * @param s       failed session
     * @param message message for waiting visitors
     */
    private void fail(Session s, String message) {
        for (UUID id : waiting(s)) {
            passages.remove(id);
            Player p = Bukkit.getPlayer(id);
            if (p != null) p.sendMessage(message);
        }
        close(s);
    }

    /**
     * Attempts to unload an unoccupied world and queues disposal of its copy after closing the
     * session.
     *
     * @param s session to close
     * @return whether the session was removed
     */
    private boolean close(Session s) {
        if (s.world != null && (!s.world.getPlayers().isEmpty() || !Bukkit.unloadWorld(s.world, false))) {
            return false;
        }
        sessions.remove(s.name, s);
        byWorldName.remove(s.worldName, s);
        if (s.copy != null) {
            Path dir = s.copy.path();
            io.execute(() -> {
                try {
                    files.discard(dir);
                } catch (IOException ex) {
                    getLogger().log(Level.WARNING, "Could not remove " + dir, ex);
                }
            });
        }
        return true;
    }

    /**
     * Stops accepting work, attempts to return visitors and close loaded sessions, then shuts
     * down the file worker.
     */
    @Override
    public void onDisable() {
        running = false;
        if (io == null) return;
        for (Session s : List.copyOf(sessions.values())) {
            if (s.world == null) continue;
            for (Player p : List.copyOf(s.world.getPlayers())) visitors.leave(p);
            close(s);
        }
        io.shutdown();
    }
}
