package net.conczin.immersive_gateways.data;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.conczin.immersive_gateways.Blocks;
import net.conczin.immersive_gateways.Common;
import net.conczin.immersive_gateways.TreeCleaner;
import net.conczin.immersive_gateways.Utils;
import net.conczin.immersive_gateways.compat.StructurifyCompat;
import net.conczin.immersive_gateways.config.Config;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.tags.TagKey;
import net.minecraft.util.RandomSource;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.ThreadSafeLegacyRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Manages portal data storage and searching.
 * A portal is a pair of portals, each defined as a bounding box.
 */
public class PortalDataManager {
    private static final long MAX_INHABITED_TIME = 20L * 60L;
    private static final long SEARCH_ATTEMPTS = 16;
    private static final long SEARCH_FALLBACK_ATTEMPTS = 5;
    private static final int TOO_CLOSE_CHUNKS = 2;
    private static final int CHUNK_LOAD_ATTEMPTS = 7;
    private static final long CHUNK_RETRY_BASE_DELAY_MS = 50L;
    private static final int CHUNK_TICKET_LIFETIME_TICKS = 20 * 30;
    private static final TicketType GATEWAY_GENERATION_TICKET = new TicketType(CHUNK_TICKET_LIFETIME_TICKS, TicketType.FLAG_LOADING);
    private static final SavedDataType<PortalDataLookup> DATA_TYPE = new SavedDataType<>(
            Common.locate("immersive_gateways"),
            PortalDataLookup::new,
            PortalDataLookup.CODEC,
            DataFixTypes.SAVED_DATA_MAP_DATA
    );
    private static final Set<Path> CHECKED_DATA_PATHS = ConcurrentHashMap.newKeySet();

    private static final RandomSource random = new ThreadSafeLegacyRandomSource(RandomSupport.generateUniqueSeed());

    public static long toLong(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    public static PortalDataLookup getState(ServerLevel level) {
        migrateLegacyData(level);
        return level.getDataStorage().computeIfAbsent(DATA_TYPE);
    }

    private static void migrateLegacyData(ServerLevel level) {
        Path dimensionRoot = DimensionType.getStorageFolder(
                level.dimension(),
                level.getServer().getWorldPath(LevelResource.ROOT)
        );
        Path dataRoot = dimensionRoot.resolve("data");
        Path legacyFile = dataRoot.resolve(Common.MOD_ID + ".dat");
        Path namespacedFile = DATA_TYPE.id().withSuffix(".dat").resolveAgainst(dataRoot);
        Path checkedPath = namespacedFile.toAbsolutePath().normalize();

        if (!CHECKED_DATA_PATHS.add(checkedPath)) {
            return;
        }

        if (!Files.isRegularFile(legacyFile) || Files.exists(namespacedFile)) {
            return;
        }

        try {
            Files.createDirectories(namespacedFile.getParent());
            Files.copy(legacyFile, namespacedFile);
            Common.LOGGER.info("Migrated legacy gateway data to {}", namespacedFile);
        } catch (IOException exception) {
            CHECKED_DATA_PATHS.remove(checkedPath);
            throw new IllegalStateException("Failed to migrate legacy gateway data from " + legacyFile, exception);
        }
    }

    /**
     * Searches for a portal destination at the given position, or creates a new one if none is found.
     */
    public static PortalPair search(ServerLevel level, BlockPos pos, boolean generate) {
        PortalDataLookup state = onServer(level, () -> getState(level));

        // Check if a known portal is nearby
        PortalPair portal = state.search(pos);

        // Create a new draft portal if none is found
        if (portal == null && generate) {
            long t = System.currentTimeMillis();

            // Pick a random position
            BlockPos target = null;
            int attempt = 0;
            for (; attempt < SEARCH_ATTEMPTS; attempt++) {
                Config c = Config.getInstance();
                float distance = random.nextFloat() * (c.maxDistance - c.minDistance) + c.minDistance;
                double angle = random.nextFloat() * Math.PI;

                // Approximate Target position
                target = new BlockPos(
                        (int) (pos.getX() + Math.cos(angle) * distance),
                        pos.getY(),
                        (int) (pos.getZ() + Math.sin(angle) * distance)
                );

                // Real resolved position
                BlockPos realTarget = placeStructure(level, target, attempt >= SEARCH_ATTEMPTS - SEARCH_FALLBACK_ATTEMPTS, attempt != SEARCH_ATTEMPTS - 1, attempt != SEARCH_ATTEMPTS - 1);
                if (realTarget != null) {
                    target = realTarget;
                    break;
                }
            }

            // Add portal and initialize search
            portal = new PortalPair(
                    new Portal(estimateBoundingBox(level, pos), getColor(level, pos)),
                    new Portal(estimateBoundingBox(level, target), getColor(level, target))
            );
            PortalPair createdPortal = portal;
            onServer(level, () -> {
                state.add(createdPortal);
                return null;
            });

            // Logging
            long delta = System.currentTimeMillis() - t;
            Common.LOGGER.info("Portal created in {} ms using {} attempts", delta, attempt);
        }

        return portal;
    }

    public static void addManualConnection(ServerLevel level, BlockPos first, BlockPos second) {
        PortalDataLookup state = onServer(level, () -> getState(level));
        state.remove(first);
        state.remove(second);

        PortalPair pair = new PortalPair(
                new Portal(estimateBoundingBox(level, first), getColor(level, first)),
                new Portal(estimateBoundingBox(level, second), getColor(level, second))
        );

        state.add(pair);
    }

    public static BlockPos placeStructure(ServerLevel level, BlockPos pos, boolean useFallback, boolean protectExisting, boolean checkWorldBorder) {
        Registry<Structure> registry = level.registryAccess().lookup(Registries.STRUCTURE).orElse(null);
        if (registry == null) {
            return null;
        }

        // Respect Structurify's global structure disable
        if (StructurifyCompat.areAllStructuresDisabled()) {
            return null;
        }

        // Prevent generating outside the world border
        if (checkWorldBorder && !level.getWorldBorder().isWithinBounds(pos)) {
            return null;
        }

        // Prevent nuking player builds
        ChunkAccess chunk = getChunkWithRetry(level, pos);
        if (protectExisting && chunk.getInhabitedTime() > MAX_INHABITED_TIME) {
            return null;
        }

        // Prevent generating in already linked areas
        PortalDataLookup state = onServer(level, () -> getState(level));
        for (int x = -TOO_CLOSE_CHUNKS; x <= TOO_CLOSE_CHUNKS; x++) {
            for (int z = -TOO_CLOSE_CHUNKS; z <= TOO_CLOSE_CHUNKS; z++) {
                PortalPair pair = state.search(pos.offset(x * 16, 0, z * 16));
                if (pair != null) {
                    return null;
                }
            }
        }

        // List all valid structures for target biomes
        Holder<Biome> biome = level.getBiome(pos);
        List<? extends Holder<Structure>> structures = registry
                .listElements().filter(holder -> {
                    Identifier key = holder.key().identifier();
                    return holder.value().biomes().contains(biome) && key.getNamespace().equals(Common.MOD_ID);
                }).toList();

        // If not structure works for this biome, use default
        if (structures.isEmpty() && useFallback) {
            TagKey<Structure> structureTagKey = TagKey.create(Registries.STRUCTURE, Common.locate("plains"));
            structures = registry.get(structureTagKey)
                    .map(t -> t.stream().toList())
                    .orElse(List.of());

            Identifier biomeName = biome.unwrapKey().map(ResourceKey::identifier).orElse(Identifier.parse("minecraft:unknown"));
            Common.LOGGER.info("No structure found for biome {}, using default plains structures.", biomeName);
        }

        // Respect Structurify's per-structure disable
        structures = structures.stream()
                .filter(holder -> holder.unwrapKey()
                        .map(ResourceKey::identifier)
                        .map(identifier -> !StructurifyCompat.isStructureDisabled(identifier))
                        .orElse(true))
                .toList();

        if (structures.isEmpty()) {
            return null;
        }

        // Find the start position
        Holder<Structure> selected = structures.get(random.nextInt(structures.size()));
        Structure structure = selected.value();
        ChunkGenerator chunkgenerator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        StructureStart structureStart = structure.generate(
                selected,
                level.dimension(),
                level.registryAccess(),
                chunkgenerator,
                chunkgenerator.getBiomeSource(),
                randomState.createClimateSampler(SamplerContext.EMPTY_UNCACHED),
                randomState,
                level.getStructureTemplateManager(),
                level.getSeed(),
                ChunkPos.containing(pos),
                0,
                level,
                (holder) -> true
        );

        // Generate
        if (structureStart.isValid()) {
            BoundingBox boundingbox = structureStart.getBoundingBox();
            Utils.getChunksInBoundingBox(boundingbox.inflatedBy(1)).forEach(chunkPos -> getChunkWithRetry(level, chunkPos));

            // Prevent overwriting other structures
            if (protectExisting && onServer(level, () -> overlapsExistingStructure(level, boundingbox))) {
                return null;
            }

            // Remove trees that would be cut off by the structure
            onServer(level, () -> {
                TreeCleaner.clear(level, boundingbox);
                return null;
            });

            Utils.getChunksInBoundingBox(boundingbox).forEach((chunkPos) -> {
                level.getServer().executeBlocking(() -> structureStart.placeInChunk(
                        level,
                        level.structureManager(),
                        chunkgenerator,
                        random,
                        new BoundingBox(
                                chunkPos.getMinBlockX(),
                                level.getMinY(),
                                chunkPos.getMinBlockZ(),
                                chunkPos.getMaxBlockX(),
                                level.getMaxY(),
                                chunkPos.getMaxBlockZ()
                        ),
                        chunkPos
                ));
            });

            onServer(level, () -> {
                Utils.updateBoxSurroundings(level, boundingbox);
                return null;
            });
            return findBlockInArea(level, boundingbox);
        }
        return null;
    }

    private static boolean overlapsExistingStructure(ServerLevel level, BoundingBox box) {
        return Utils.getChunksInBoundingBox(box).anyMatch(chunkPos ->
                level.structureManager().startsForStructure(chunkPos.x(), chunkPos.z(), structure -> true).stream()
                        .anyMatch(start -> start.getPieces().stream()
                                .anyMatch(piece -> piece.getBoundingBox().intersects(box))));
    }

    /**
     * Estimates the bounding box of the portal by searching for connected blocks.
     */
    private static BoundingBox estimateBoundingBox(ServerLevel level, BlockPos pos) {
        int minX = pos.getX(), minY = pos.getY(), minZ = pos.getZ();
        int maxX = pos.getX(), maxY = pos.getY(), maxZ = pos.getZ();

        Set<BlockPos> open = new HashSet<>();
        Set<BlockPos> closed = new HashSet<>();
        open.add(pos);
        closed.add(pos);
        while (!open.isEmpty()) {
            BlockPos current = open.iterator().next();
            open.remove(current);

            // Check if the block is a portal
            if (level.getBlockState(current).is(Blocks.GATEWAY)) {
                minX = Math.min(minX, current.getX());
                minY = Math.min(minY, current.getY());
                minZ = Math.min(minZ, current.getZ());
                maxX = Math.max(maxX, current.getX());
                maxY = Math.max(maxY, current.getY());
                maxZ = Math.max(maxZ, current.getZ());

                for (int x = -1; x <= 1; x++) {
                    for (int y = -1; y <= 1; y++) {
                        for (int z = -1; z <= 1; z++) {
                            BlockPos neighbor = current.offset(x, y, z);
                            if (!closed.contains(neighbor)) {
                                open.add(neighbor);
                                closed.add(neighbor);
                            }
                        }
                    }
                }
            }
        }

        return new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Finds a gateway block in the area around the given position.
     * Tries to optimize the search.
     */
    private static BlockPos findBlockInArea(ServerLevel level, BoundingBox box) {
        BlockPos.MutableBlockPos gatewayPos = new BlockPos.MutableBlockPos();
        for (ChunkPos chunkPos : Utils.getChunksInBoundingBox(box).toList()) {
            LevelChunk chunk = getChunkWithRetry(level, chunkPos);
            for (int cy = 0; cy < chunk.getSectionsCount(); cy++) {
                LevelChunkSection section = chunk.getSection(cy);
                if (section.hasOnlyAir()) continue;
                if (!section.maybeHas(s -> s.is(Blocks.GATEWAY))) continue;
                for (int x = 0; x < 16; x++) {
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            gatewayPos.set(
                                    SectionPos.sectionToBlockCoord(chunkPos.x(), x),
                                    SectionPos.sectionToBlockCoord(chunk.getSectionYFromSectionIndex(cy), y),
                                    SectionPos.sectionToBlockCoord(chunkPos.z(), z)
                            );
                            if (chunk.getBlockState(gatewayPos).is(Blocks.GATEWAY)) {
                                return gatewayPos;
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    private static ChunkAccess getChunkWithRetry(ServerLevel level, BlockPos pos) {
        return getChunkWithRetry(level, ChunkPos.containing(pos));
    }

    private static LevelChunk getChunkWithRetry(ServerLevel level, ChunkPos pos) {
        if (level.getServer().isSameThread()) {
            throw new IllegalStateException("Gateway chunks must be loaded from the searcher thread");
        }

        int attempts = 0;
        while (true) {
            try {
                // The UNKNOWN ticket added by getChunkFuture expires after one tick.
                onServer(level, () -> {
                    level.getChunkSource().addTicketWithRadius(GATEWAY_GENERATION_TICKET, pos, 0);
                    return null;
                });

                ChunkAccess chunk = level.getChunkSource()
                        .getChunkFuture(pos.x(), pos.z(), ChunkStatus.FULL, true)
                        .join()
                        .orElseThrow(() -> new RetryableChunkLoadException(pos));
                return (LevelChunk) chunk;
            } catch (RetryableChunkLoadException exception) {
                if (++attempts >= CHUNK_LOAD_ATTEMPTS) {
                    throw exception;
                }

                long retryDelayMs = CHUNK_RETRY_BASE_DELAY_MS << (attempts - 1);
                Common.LOGGER.warn(
                        "Failed to load gateway chunk {}, retrying in {} ms (attempt {}/{})",
                        pos, retryDelayMs, attempts + 1, CHUNK_LOAD_ATTEMPTS
                );
                try {
                    //noinspection BusyWait
                    Thread.sleep(retryDelayMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Interrupted while waiting for gateway chunk " + pos, interrupted);
                }
            }
        }
    }

    private static final class RetryableChunkLoadException extends IllegalStateException {
        private RetryableChunkLoadException(ChunkPos pos) {
            super("Chunk not there when requested: " + pos);
        }
    }

    private static <T> T onServer(ServerLevel level, Supplier<T> action) {
        if (level.getServer().isSameThread()) {
            return action.get();
        }
        return level.getServer().submit(action).join();
    }

    private static int getColor(ServerLevel level, BlockPos pos) {
        Holder<Biome> biome = level.getBiome(pos);
        Identifier resourceLocation = biome.unwrapKey().map(ResourceKey::identifier).orElse(Identifier.parse("minecraft:plains"));
        if (!Config.getInstance().colors.containsKey(resourceLocation.toString())) {
            Common.LOGGER.info("Biome {} not found in color config, using default foliage color.", resourceLocation);
        }
        return Config.getInstance().colors.getOrDefault(resourceLocation.toString(), biome.value().getFoliageColor());
    }

    public static class PortalDataLookup extends SavedData {
        private static final Codec<PortalDataLookup> CODEC = Codec.unboundedMap(Codec.STRING, PortalPair.CODEC)
                .xmap(PortalDataLookup::new, PortalDataLookup::serialize);

        final Set<PortalPair> portals = new HashSet<>();
        final Map<Long, Set<PortalPair>> lookup = new HashMap<>();

        public PortalDataLookup() {
        }

        private PortalDataLookup(Map<String, PortalPair> encoded) {
            for (PortalPair pair : encoded.values()) {
                portals.add(pair);
                populateLookup(pair);
            }
        }

        private Map<String, PortalPair> serialize() {
            Map<String, PortalPair> encoded = new LinkedHashMap<>();
            int index = 0;
            for (PortalPair pair : portals) {
                encoded.put(String.valueOf(index++), pair);
            }
            return encoded;
        }

        public synchronized void add(PortalPair data) {
            portals.add(data);
            populateLookup(data);
            setDirty();
        }

        public synchronized void remove(BlockPos pos) {
            PortalPair pair = search(pos);
            if (pair != null) {
                portals.remove(pair);
                rebuildLookup();
                setDirty();
            }
        }

        private void rebuildLookup() {
            lookup.clear();
            for (PortalPair pair : portals) {
                populateLookup(pair);
            }
        }

        private void populateLookup(PortalPair data) {
            populateLookup(data, data.first);
            populateLookup(data, data.second);
        }

        private void populateLookup(PortalPair data, Portal portal) {
            int minX = portal.boundingBox().minX() >> 4;
            int minZ = portal.boundingBox().minZ() >> 4;
            int maxX = portal.boundingBox().maxX() >> 4;
            int maxZ = portal.boundingBox().maxZ() >> 4;

            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    long cellId = toLong(x, z);
                    lookup.computeIfAbsent(cellId, k -> new HashSet<>()).add(data);
                }
            }
        }

        public synchronized PortalPair search(BlockPos pos) {
            int cx = pos.getX() >> 4;
            int cz = pos.getZ() >> 4;
            long cellId = toLong(cx, cz);
            Set<PortalPair> candidates = lookup.get(cellId);
            if (candidates != null) {
                for (PortalPair candidate : candidates) {
                    if (candidate.first.boundingBox().isInside(pos) || candidate.second.boundingBox().isInside(pos)) {
                        return candidate;
                    }
                }
            }
            return null;
        }
    }

    public record Portal(BoundingBox boundingBox, int color) {
        public static final Codec<Portal> CODEC = RecordCodecBuilder.create((portal)
                -> portal.group(
                BoundingBox.CODEC.fieldOf("boundingBox").forGetter(Portal::boundingBox),
                Codec.INT.fieldOf("color").forGetter(Portal::color)
        ).apply(portal, Portal::new));

        public BlockPos getSafePosition(ServerLevel level) {
            List<BlockPos> candidates = new LinkedList<>();

            if (boundingBox.getZSpan() > 1) {
                int z = (boundingBox.minZ() + boundingBox.maxZ()) / 2;
                candidates.add(new BlockPos(boundingBox.minX() - 1, boundingBox.minY(), z));
                candidates.add(new BlockPos(boundingBox.maxX() + 1, boundingBox.minY(), z));
            }

            if (boundingBox.getXSpan() > 1) {
                int x = (boundingBox.minX() + boundingBox.maxX()) / 2;
                candidates.add(new BlockPos(x, boundingBox.minY(), boundingBox.minZ() - 1));
                candidates.add(new BlockPos(x, boundingBox.minY(), boundingBox.maxZ() + 1));
            }

            BlockPos center = boundingBox.getCenter();
            level.getChunkSource().addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(center), 3);

            for (int y = boundingBox.minY(); y <= level.getMaxY(); y++) {
                for (BlockPos candidate : candidates) {
                    BlockPos pos = new BlockPos(candidate.getX(), y, candidate.getZ());
                    if (level.getBlockState(pos).isAir() && level.getBlockState(pos.offset(0, 1, 0)).isAir()) {
                        return pos;
                    }
                }
            }

            return center;
        }
    }

    public record PortalPair(Portal first, Portal second) {
        public static final Codec<PortalPair> CODEC = RecordCodecBuilder.create((pair) -> pair.group(
                Portal.CODEC.fieldOf("first").forGetter(PortalPair::first),
                Portal.CODEC.fieldOf("second").forGetter(PortalPair::second)
        ).apply(pair, PortalPair::new));

        public Portal getTarget(BlockPos pos) {
            double dist1 = first.boundingBox.getCenter().distSqr(pos);
            double dist2 = second.boundingBox.getCenter().distSqr(pos);
            return dist1 < dist2 ? second : first;
        }
    }
}
