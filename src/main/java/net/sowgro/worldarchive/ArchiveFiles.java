package net.sowgro.worldarchive;

import net.kyori.adventure.nbt.BinaryTagIO;
import net.kyori.adventure.nbt.IntBinaryTag;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class ArchiveFiles {
    enum Dimension {OVERWORLD, NETHER, END}

    record Spawn(int x, int y, int z, float yaw, float pitch) {
        /**
         * Returns the chunk containing the saved spawn block.
         */
        SavedChunks.Pos chunk() {
            return new SavedChunks.Pos(x >> 4, z >> 4);
        }
    }

    record Copy(
            Path path,
            Dimension dimension,
            SavedChunks chunks,
            Spawn spawn
    ) {
    }

    private record Source(
            Path path,
            Dimension dimension
    ) {
    }

    private static final String MARKER = ".world-archive-copy";
    // World identity, saved chunk tickets and scheduled commands belong to the original server.
    private static final Set<Path> OMIT = Set.of(Path.of("paper/metadata.dat"),
            Path.of("minecraft/chunk_tickets.dat"), Path.of("minecraft/chunks.dat"), Path.of("chunks.dat"),
            Path.of("minecraft/scheduled_events.dat"));
    private final Path archive;
    private final Path copies;
    private final boolean sharedLevel;

    /**
     * Locates the directory in which the server opens named worlds.
     *
     * @param archive   archive root
     * @param container Spigot world container
     * @param overworld folder reported for the primary overworld
     * @throws IOException if the world container cannot be resolved
     */
    ArchiveFiles(Path archive, Path container, Path overworld) throws IOException {
        this.archive = archive.toAbsolutePath().normalize();
        // Paper exposes the dimension directory here. Spigot exposes the whole save.
        Path primary = overworld.toAbsolutePath().normalize();
        this.sharedLevel = primary.endsWith(Path.of("dimensions/minecraft/overworld"));
        this.copies = (sharedLevel ? primary.getParent() : container).toRealPath();
    }

    /**
     * Finds base archive folders whose names start with the prefix, ignoring case.
     *
     * @param prefix typed folder prefix
     * @return matching names in case-insensitive order, or an empty list if listing fails
     */
    List<String> matchingFolders(String prefix) {
        try (var entries = Files.list(archive)) {
            return entries.filter(entry -> Files.isDirectory(entry, NOFOLLOW_LINKS))
                    .map(entry -> entry.getFileName().toString())
                    .filter(name -> suffix(name).isEmpty())
                    .filter(name -> name.regionMatches(true, 0, prefix, 0, prefix.length()))
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
        } catch (IOException | java.io.UncheckedIOException ex) {
            return List.of();
        }
    }

    /**
     * Locates terrain in modern or legacy dimension layouts.
     *
     * @param name requested archive folder name
     * @return the first matching terrain source
     * @throws IOException if the name is invalid or the terrain cannot be resolved safely
     */
    private Source source(String name) throws IOException {
        if (name.isBlank() || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals(".."))
            throw new IOException("Use the name of a folder directly inside ./archive.");
        String suffix = suffix(name);
        Path root = archive.resolve(name);
        var candidates = new java.util.ArrayList<Source>();
        if (!suffix.isEmpty()) {
            Dimension dimension = suffix.equals("_nether") ? Dimension.NETHER : Dimension.END;
            String modern = dimension == Dimension.NETHER ? "the_nether" : "the_end";
            String legacy = dimension == Dimension.NETHER ? "DIM-1" : "DIM1";
            String base = name.substring(0, name.length() - suffix.length());
            if (!base.isBlank() && !base.equals(".") && !base.equals("..")) {
                Path family = archive.resolve(base);
                candidates.add(new Source(family.resolve("dimensions/minecraft/" + modern), dimension));
                candidates.add(new Source(family.resolve(legacy), dimension));
            }
            candidates.add(new Source(root.resolve("dimensions/minecraft/" + modern), dimension));
            candidates.add(new Source(root.resolve(legacy), dimension));
        }
        candidates.addAll(List.of(new Source(root.resolve("dimensions/minecraft/overworld"), Dimension.OVERWORLD),
                new Source(root, dimensionFromName(name)), new Source(root.resolve("DIM-1"), Dimension.NETHER),
                new Source(root.resolve("DIM1"), Dimension.END)));
        if (!Files.isDirectory(archive)) throw new IOException("The archive directory is missing.");
        Path realArchive = archive.toRealPath();
        for (var candidate : candidates) {
            Path region = candidate.path.resolve("region");
            if (!Files.isDirectory(region, NOFOLLOW_LINKS)) continue;
            if (!region.toRealPath().equals(realArchive.resolve(archive.relativize(region))))
                throw new IOException("The archive terrain path contains a symbolic link.");
            return candidate;
        }
        throw new IOException("No archived terrain found for " + name + ".");
    }

    /**
     * Recognizes dimension suffixes regardless of case.
     *
     * @param name archive folder name
     * @return the canonical dimension suffix, or an empty string
     */
    static String suffix(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith("_nether")) return "_nether";
        if (lower.endsWith("_the_end")) return "_the_end";
        return "";
    }

    /**
     * Infers the dimension from conventional folder names.
     *
     * @param name archive folder name
     * @return the inferred dimension, defaulting to the overworld
     */
    private Dimension dimensionFromName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith("_nether") || lower.equals("dim-1") || lower.equals("nether")) return Dimension.NETHER;
        if (lower.endsWith("_the_end") || lower.equals("dim1") || lower.equals("the_end")) return Dimension.END;
        return Dimension.OVERWORLD;
    }

    /**
     * Creates and indexes a disposable copy directly in the world directory used by Spigot.
     *
     * @param name requested archive name
     * @param id   unique identifier used to name the temporary world
     * @return the prepared copy
     * @throws IOException if the source, copy or chunk index cannot be prepared
     */
    Copy prepare(String name, UUID id) throws IOException {
        Source src = source(name);
        checkStorageRoot();

        Path dest = Files.createDirectory(copies.resolve(WorldArchive.WORLD_PREFIX + id));
        try {
            Files.writeString(dest.resolve(MARKER), dest.getFileName().toString(), StandardOpenOption.CREATE_NEW);
            String folder = switch (src.dimension) {
                case OVERWORLD -> "overworld";
                case NETHER -> "the_nether";
                case END -> "the_end";
            };
            Path terrain = sharedLevel ? dest : Files.createDirectories(dest.resolve("dimensions/minecraft").resolve(folder));
            for (String part : List.of("region", "entities", "poi", "data")) {
                Path tree = src.path.resolve(part);
                if (Files.exists(tree, NOFOLLOW_LINKS))
                    copyTree(tree, terrain.resolve(part), part.equals("data") ? OMIT : Set.of());
            }
            SavedChunks chunks = SavedChunks.read(terrain.resolve("region"));
            Spawn spawn = readSpawn(src, folder, name);
            if (spawn != null && !chunks.contains(spawn.x >> 4, spawn.z >> 4)) spawn = null;
            return new Copy(dest, src.dimension, chunks, spawn);
        } catch (IOException | RuntimeException ex) {
            try {
                deleteTree(dest);
            } catch (IOException cleanup) {
                ex.addSuppressed(cleanup);
            }
            throw ex;
        }
    }

    /**
     * Reads the owning save's modern or legacy spawn without importing its server settings.
     */
    private Spawn readSpawn(Source src, String dimensionFolder, String requestedName) throws IOException {
        Path save = archive.resolve(archive.relativize(src.path).getName(0));
        Path metadata = save.resolve("level.dat");
        if (!Files.isRegularFile(metadata, NOFOLLOW_LINKS)) return null;
        try (var in = Files.newInputStream(metadata, NOFOLLOW_LINKS)) {
            var data = BinaryTagIO.reader(64L * 1024 * 1024).read(in, BinaryTagIO.Compression.GZIP).getCompound("Data");
            var spawn = data.getCompound("spawn");
            int[] pos = spawn.getIntArray("pos");
            if (pos.length == 3 && spawn.getString("dimension").equals("minecraft:" + dimensionFolder))
                return new Spawn(pos[0], pos[1], pos[2], spawn.getFloat("yaw"), spawn.getFloat("pitch"));

            // A legacy multi-dimension save records only its overworld spawn in level.dat.
            if (src.dimension != Dimension.OVERWORLD && !save.getFileName().toString().equals(requestedName))
                return null;
            if (data.get("SpawnX") instanceof IntBinaryTag x && data.get("SpawnY") instanceof IntBinaryTag y
                    && data.get("SpawnZ") instanceof IntBinaryTag z)
                return new Spawn(x.value(), y.value(), z.value(), data.getFloat("SpawnAngle"), 0);
            return null;
        }
    }

    /**
     * Copies a directory tree into new writable files, rejecting links and special files outside
     * the omission set.
     *
     * @param from    source root
     * @param to      destination root
     * @param omitted relative file paths to skip
     * @throws IOException if traversal or copying fails, or copying is interrupted
     */
    private static void copyTree(Path from, Path to, Set<Path> omitted) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            /**
             * Creates the corresponding directory in the destination tree.
             */
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectory(to.resolve(from.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            /**
             * Copies each included regular file to its relative destination.
             */
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (omitted.contains(from.relativize(file))) return FileVisitResult.CONTINUE;
                if (!attrs.isRegularFile())
                    throw new IOException("Archive contains a link or special file: " + file.getFileName());
                if (Thread.currentThread().isInterrupted()) throw new IOException("Archive copy was interrupted.");
                // Create new writable files even when the source is mounted read-only or chmod 0444.
                try (var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                    Files.copy(in, to.resolve(from.relativize(file)));
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Deletes a recognized disposable dimension directory.
     *
     * @param dir copy directory
     * @throws IOException if ownership cannot be verified or removal fails
     */
    void discard(Path dir) throws IOException {
        checkStorageRoot();
        if (!copies.equals(dir.getParent()) || !owned(dir))
            throw new IOException("Unrecognized disposable directory: " + dir);
        deleteTree(dir);
    }

    /**
     * Removes owned copies left by earlier runs while preserving loaded worlds.
     *
     * @param loaded paths of loaded worlds
     * @throws IOException if cleanup would enter the archive or filesystem access fails
     */
    void recover(Set<Path> loaded) throws IOException {
        checkStorageRoot();
        if (!Files.isDirectory(copies, NOFOLLOW_LINKS)) return;
        try (var dirs = Files.newDirectoryStream(copies, WorldArchive.WORLD_PREFIX + "*")) {
            for (Path dir : dirs) {
                if (!loaded.contains(dir) && owned(dir)) deleteTree(dir);
            }
        }
    }

    /**
     * Verifies that the dimension storage path stays inside the resolved level and outside the archive.
     *
     * @throws IOException if a storage directory is a symbolic link or lies inside the source archive
     */
    private void checkStorageRoot() throws IOException {
        if (Files.isSymbolicLink(copies))
            throw new IOException("The dimension storage path contains a symbolic link.");
        if (Files.exists(archive) && copies.startsWith(archive.toRealPath()))
            throw new IOException("The disposable world directory is inside ./archive.");
    }

    /**
     * Checks for a disposable world whose prefixed UUID matches its ownership marker.
     *
     * @param dir directory to inspect
     * @return whether the directory has a matching ownership marker
     * @throws IOException if inspecting the marker fails
     */
    private boolean owned(Path dir) throws IOException {
        if (Files.exists(archive) && archive.toRealPath().startsWith(dir)) return false;
        Path marker = dir.resolve(MARKER);
        String name = dir.getFileName().toString();
        return name.matches(WorldArchive.WORLD_PREFIX + "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                && Files.isDirectory(dir, NOFOLLOW_LINKS) && Files.isRegularFile(marker, NOFOLLOW_LINKS)
                && Files.size(marker) == name.length() && Files.readString(marker).equals(name);
    }

    /**
     * Deletes files before their parent directories without following symbolic links.
     *
     * @param root root to remove
     * @throws IOException if traversal or deletion fails
     */
    private static void deleteTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            /**
             * Deletes the visited file or symbolic link.
             */
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            /**
             * Deletes the emptied directory after a successful traversal.
             */
            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
