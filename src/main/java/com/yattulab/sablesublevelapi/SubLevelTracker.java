package com.yattulab.sablesublevelapi;

import com.yattulab.sablesublevelapi.model.SubLevelBlockData;
import com.yattulab.sablesublevelapi.model.SubLevelData;
import com.yattulab.sablesublevelapi.model.SubLevelModelData;
import com.yattulab.sablesublevelapi.model.SubLevelRegistryData;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.ModList;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class SubLevelTracker {
    private static final long MODEL_REFRESH_INTERVAL_MS = 30_000L;
    /** Last known state of every sub-level, so unloaded ones stay on the map. */
    private static final String REGISTRY_FILE = "sablesublevelapi-sublevels.json";
    /** Publish at least this often even when nothing moved, so lastSeen stays fresh. */
    private static final long MAX_SNAPSHOT_AGE_MS = 30_000L;

    private static volatile List<SubLevelData> snapshot = List.of();
    private static long snapshotPublishedAt;
    private static volatile Map<String, SubLevelModelData> modelSnapshot = Map.of();

    private static final Map<UUID, SubLevelData> knownSubLevels = new HashMap<>();
    private static final Map<String, SubLevelModelData> knownModels = new HashMap<>();
    private static final Map<UUID, CachedModel> modelCache = new HashMap<>();

    private static final Set<Object> observedContainers =
            Collections.newSetFromMap(new IdentityHashMap<>());

    private static Path registryPath;
    private static boolean dirty;
    private static boolean sableAvailable;
    private static Class<?> subLevelContainerClass;
    private static Class<?> serverSubLevelContainerClass;
    private static Class<?> subLevelObserverClass;
    private static MethodHandle getContainerHandle;
    private static MethodHandle getAllSubLevelsHandle;
    private static MethodHandle addObserverHandle;

    private SubLevelTracker() {
    }

    public static void load(MinecraftServer server) {
        registryPath = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve(REGISTRY_FILE);

        knownSubLevels.clear();
        knownModels.clear();
        modelCache.clear();
        observedContainers.clear();

        sableAvailable = detectSable();

        if (Files.isRegularFile(registryPath)) {
            try (Reader reader = Files.newBufferedReader(registryPath, StandardCharsets.UTF_8)) {
                SubLevelRegistryData registry = Json.GSON.fromJson(reader, SubLevelRegistryData.class);
                if (registry == null) registry = new SubLevelRegistryData();

                if (registry.subLevels != null) {
                    for (SubLevelData data : registry.subLevels) {
                        if (data == null || data.id == null) continue;
                        data.loaded = false;
                        knownSubLevels.put(data.id, data);
                    }
                }

                if (registry.models != null) {
                    for (SubLevelModelData model : registry.models) {
                        if (model == null || model.id == null) continue;
                        knownModels.put(model.id, model);
                    }
                }
            } catch (Exception e) {
                SableSubLevelApiMod.LOGGER.error("Failed to read the sub-level registry {}", registryPath, e);
            }
        }

        if (sableAvailable) {
            SableSubLevelApiMod.LOGGER.info(
                    "Sable found: {} known sub-level(s), {} model(s)",
                    knownSubLevels.size(),
                    knownModels.size()
            );
        } else {
            SableSubLevelApiMod.LOGGER.info("Sable not found; the sub-level list stays empty");
        }

        dirty = false;
        publishSnapshots();
    }

    public static void update(MinecraftServer server) {
        if (!sableAvailable) {
            return;
        }

        final long now = System.currentTimeMillis();
        Set<UUID> liveIds = new HashSet<>();
        boolean changed = false;

        for (ServerLevel level : server.getAllLevels()) {
            Object container = getContainer(level);
            if (container == null) continue;

            ensureObserver(container);

            for (Object subLevel : getAllSubLevels(container)) {
                try {
                    UUID id = (UUID) invoke(subLevel, "getUniqueId");
                    if (id == null) continue;

                    SubLevelModelData model = getOrBuildModel(level, subLevel, id, now);
                    if (model == null || model.blocks == null || model.blocks.isEmpty()) {
                        continue;
                    }

                    knownModels.put(model.id, model);

                    SubLevelData data = readSubLevelData(level, subLevel, id, model.id, now);
                    knownSubLevels.put(id, data);
                    liveIds.add(id);
                    changed = true;
                } catch (Exception | LinkageError e) {
                    SableSubLevelApiMod.LOGGER.debug(
                            "Failed to inspect one Sable sub-level",
                            e
                    );
                }
            }
        }

        for (SubLevelData data : knownSubLevels.values()) {
            if (!liveIds.contains(data.id) && data.loaded) {
                data.loaded = false;
                changed = true;
            }
        }

        if (changed) {
            dirty = true;
            cleanupUnusedModels();
            publishSnapshots();
        }
    }

    public static List<SubLevelData> getSubLevels() {
        return snapshot;
    }

    public static SubLevelModelData getModel(String id) {
        return modelSnapshot.get(id);
    }

    public static boolean isSableAvailable() {
        return sableAvailable;
    }

    public static void save() {
        if (!dirty || registryPath == null) {
            return;
        }

        try {
            Files.createDirectories(registryPath.getParent());

            List<SubLevelData> subLevels = knownSubLevels.values()
                    .stream()
                    .map(SubLevelData::new)
                    .sorted(Comparator.comparing(data -> data.id.toString()))
                    .toList();

            subLevels.forEach(data -> data.loaded = false);

            List<SubLevelModelData> models = knownModels.values()
                    .stream()
                    .sorted(Comparator.comparing(model -> model.id))
                    .toList();

            Path tempPath = registryPath.resolveSibling(registryPath.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tempPath, StandardCharsets.UTF_8)) {
                Json.PRETTY.toJson(new SubLevelRegistryData(subLevels, models), writer);
            }

            try {
                Files.move(
                        tempPath,
                        registryPath,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                );
            } catch (IOException atomicMoveUnsupported) {
                Files.move(tempPath, registryPath, StandardCopyOption.REPLACE_EXISTING);
            }

            dirty = false;
        } catch (Exception e) {
            SableSubLevelApiMod.LOGGER.error(
                    "Failed to write the sub-level registry {}",
                    registryPath,
                    e
            );
        }
    }

    private static boolean detectSable() {
        if (!ModList.get().isLoaded("sable")) {
            return false;
        }

        try {
            subLevelContainerClass =
                    Class.forName("dev.ryanhcode.sable.api.sublevel.SubLevelContainer");
            serverSubLevelContainerClass =
                    Class.forName("dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer");
            subLevelObserverClass =
                    Class.forName("dev.ryanhcode.sable.api.sublevel.SubLevelObserver");

            // Do NOT use Class#getMethod(s) on SubLevelContainer here.
            // Sable 2.0.5 keeps both getContainer(ServerLevel) and
            // getContainer(ClientLevel) on the same common class. On a dedicated
            // server, reflecting over that method table attempts to resolve
            // net.minecraft.client.multiplayer.ClientLevel and crashes with
            // NoClassDefFoundError. MethodHandles resolve only the exact
            // server-side descriptors below.
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();

            getContainerHandle = lookup.findStatic(
                    subLevelContainerClass,
                    "getContainer",
                    MethodType.methodType(serverSubLevelContainerClass, ServerLevel.class)
            );

            getAllSubLevelsHandle = lookup.findVirtual(
                    subLevelContainerClass,
                    "getAllSubLevels",
                    MethodType.methodType(List.class)
            );

            addObserverHandle = lookup.findVirtual(
                    subLevelContainerClass,
                    "addObserver",
                    MethodType.methodType(void.class, subLevelObserverClass)
            );

            return true;
        } catch (ReflectiveOperationException | LinkageError e) {
            SableSubLevelApiMod.LOGGER.error(
                    "Sable is installed but its server-side sub-level API could not be reached; sub-level tracking is off",
                    e
            );
            getContainerHandle = null;
            getAllSubLevelsHandle = null;
            addObserverHandle = null;
            return false;
        }
    }

    private static SubLevelData readSubLevelData(
            ServerLevel level,
            Object subLevel,
            UUID id,
            String modelId,
            long now
    ) throws Exception {
        Object pose = invoke(subLevel, "logicalPose");
        Object position = invoke(pose, "position");
        Object orientation = invoke(pose, "orientation");
        Object scale = invoke(pose, "scale");

        SubLevelData data = new SubLevelData();
        data.id = id;
        data.dimension = level.dimension().location().toString();

        Object name = invoke(subLevel, "getName");
        data.name = name == null ? null : String.valueOf(name);
        data.modelId = modelId;

        // Rounded to what a map can show (1/1000 block, ~0.001° of rotation).
        // Shorter JSON, and the physics engine's sub-millimetre jitter on parked
        // sub-levels no longer counts as movement.
        data.x = round(component(position, "x"), 1e3);
        data.y = round(component(position, "y"), 1e3);
        data.z = round(component(position, "z"), 1e3);

        data.quaternionX = round(component(orientation, "x"), 1e5);
        data.quaternionY = round(component(orientation, "y"), 1e5);
        data.quaternionZ = round(component(orientation, "z"), 1e5);
        data.quaternionW = round(component(orientation, "w"), 1e5);

        data.scaleX = round(component(scale, "x"), 1e4);
        data.scaleY = round(component(scale, "y"), 1e4);
        data.scaleZ = round(component(scale, "z"), 1e4);

        data.loaded = true;
        data.lastSeen = now;
        return data;
    }

    private static SubLevelModelData getOrBuildModel(
            ServerLevel level,
            Object subLevel,
            UUID id,
            long now
    ) throws Exception {
        CachedModel cached = modelCache.get(id);
        if (cached != null && now < cached.rebuildAfter) {
            return cached.model;
        }

        SubLevelModelData model = buildModel(level, subLevel);
        modelCache.put(id, new CachedModel(model, now + MODEL_REFRESH_INTERVAL_MS));
        return model;
    }

    private static SubLevelModelData buildModel(ServerLevel level, Object subLevel) throws Exception {
        Object plot = invoke(subLevel, "getPlot");
        BlockPos center = (BlockPos) invoke(plot, "getCenterBlock");

        Object pose = invoke(subLevel, "logicalPose");
        Object rotationPoint = invoke(pose, "rotationPoint");

        double originOffsetX = center.getX() - component(rotationPoint, "x");
        double originOffsetY = center.getY() - component(rotationPoint, "y");
        double originOffsetZ = center.getZ() - component(rotationPoint, "z");

        List<SubLevelBlockData> blocks = new ArrayList<>();

        Object loadedChunksObject = invoke(plot, "getLoadedChunks");
        if (!(loadedChunksObject instanceof Collection<?> loadedChunks)) {
            return null;
        }

        for (Object holder : loadedChunks) {
            Object chunkObject = invoke(holder, "getChunk");
            if (!(chunkObject instanceof LevelChunk chunk)) continue;

            ChunkPos chunkPos = chunk.getPos();
            LevelChunkSection[] sections = chunk.getSections();

            for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
                LevelChunkSection section = sections[sectionIndex];
                if (section == null || section.hasOnlyAir()) continue;

                int minY = chunk.getSectionYFromSectionIndex(sectionIndex) << 4;

                for (int localX = 0; localX < 16; localX++) {
                    for (int localY = 0; localY < 16; localY++) {
                        for (int localZ = 0; localZ < 16; localZ++) {
                            BlockState state = section.getBlockState(localX, localY, localZ);
                            if (state.isAir()) continue;

                            int globalX = chunkPos.getMinBlockX() + localX;
                            int globalY = minY + localY;
                            int globalZ = chunkPos.getMinBlockZ() + localZ;

                            blocks.add(new SubLevelBlockData(
                                    globalX - center.getX(),
                                    globalY - center.getY(),
                                    globalZ - center.getZ(),
                                    state
                            ));
                        }
                    }
                }
            }
        }

        blocks.sort(
                Comparator.comparingInt((SubLevelBlockData block) -> block.x)
                        .thenComparingInt(block -> block.y)
                        .thenComparingInt(block -> block.z)
                        .thenComparing(block -> block.block)
        );

        String modelId = hashModel(
                originOffsetX,
                originOffsetY,
                originOffsetZ,
                blocks
        );

        return new SubLevelModelData(
                modelId,
                originOffsetX,
                originOffsetY,
                originOffsetZ,
                blocks
        );
    }

    private static String hashModel(
            double originOffsetX,
            double originOffsetY,
            double originOffsetZ,
            List<SubLevelBlockData> blocks
    ) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(Double.toHexString(originOffsetX).getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '|');
            digest.update(Double.toHexString(originOffsetY).getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '|');
            digest.update(Double.toHexString(originOffsetZ).getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');

            for (SubLevelBlockData block : blocks) {
                digest.update(block.hashKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }

            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static void ensureObserver(Object container) {
        if (observedContainers.contains(container)) {
            return;
        }

        try {
            Object observer = Proxy.newProxyInstance(
                    subLevelObserverClass.getClassLoader(),
                    new Class<?>[]{subLevelObserverClass},
                    (proxy, method, args) -> {
                        String methodName = method.getName();

                        if ("onSubLevelRemoved".equals(methodName) && args != null && args.length >= 2) {
                            Object subLevel = args[0];
                            Object reason = args[1];
                            try {
                                UUID id = (UUID) invoke(subLevel, "getUniqueId");
                                if ("REMOVED".equals(String.valueOf(reason))) {
                                    removeSubLevel(id);
                                } else {
                                    markSubLevelUnloaded(id);
                                }
                            } catch (Exception e) {
                                SableSubLevelApiMod.LOGGER.debug(
                                        "Failed to process Sable sub-level removal",
                                        e
                                );
                            }
                            return null;
                        }

                        if ("toString".equals(methodName)) {
                            return "sablesublevelapi sub-level observer";
                        }
                        if ("hashCode".equals(methodName)) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(methodName)) {
                            return proxy == (args == null ? null : args[0]);
                        }

                        return null;
                    }
            );

            invokeAddObserver(container, observer);
            observedContainers.add(container);
        } catch (Exception | LinkageError e) {
            SableSubLevelApiMod.LOGGER.warn(
                    "Could not register a Sable sub-level observer; removed sub-levels may stay listed until the next restart",
                    e
            );
            observedContainers.add(container);
        }
    }

    private static void removeSubLevel(UUID id) {
        SubLevelData removed = knownSubLevels.remove(id);
        modelCache.remove(id);
        if (removed == null) return;

        cleanupUnusedModels();
        dirty = true;
        publishSnapshots();
    }

    private static void markSubLevelUnloaded(UUID id) {
        SubLevelData data = knownSubLevels.get(id);
        if (data == null || !data.loaded) return;

        data.loaded = false;
        dirty = true;
        publishSnapshots();
    }

    private static void cleanupUnusedModels() {
        Set<String> referenced = new HashSet<>();
        for (SubLevelData data : knownSubLevels.values()) {
            if (data.modelId != null) {
                referenced.add(data.modelId);
            }
        }
        knownModels.keySet().retainAll(referenced);
    }

    /**
     * Publishes a new immutable list for the HTTP side. When nothing but the
     * lastSeen timestamps changed, the previous list object is kept (for up to
     * MAX_SNAPSHOT_AGE_MS), so the API can tell from the identity alone that
     * there is nothing new to send.
     */
    private static void publishSnapshots() {
        List<SubLevelData> next = knownSubLevels.values()
                .stream()
                .map(SubLevelData::new)
                .sorted(Comparator.comparing(data -> data.id.toString()))
                .toList();
        long now = System.currentTimeMillis();

        if (!sameIgnoringLastSeen(snapshot, next) || now - snapshotPublishedAt >= MAX_SNAPSHOT_AGE_MS) {
            snapshot = next;
            snapshotPublishedAt = now;
        }
        modelSnapshot = Map.copyOf(knownModels);
    }

    private static boolean sameIgnoringLastSeen(List<SubLevelData> a, List<SubLevelData> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).sameStateAs(b.get(i))) return false;
        }
        return true;
    }

    private static Object getContainer(ServerLevel level) {
        if (!sableAvailable || getContainerHandle == null) {
            return null;
        }

        try {
            return getContainerHandle.invoke(level);
        } catch (LinkageError e) {
            disableSableIntegration("Failed to resolve Sable server container", e);
            return null;
        } catch (Throwable e) {
            SableSubLevelApiMod.LOGGER.debug(
                    "Failed to get Sable server container for {}",
                    level.dimension().location(),
                    e
            );
            return null;
        }
    }

    private static List<?> getAllSubLevels(Object container) {
        if (!sableAvailable || getAllSubLevelsHandle == null || container == null) {
            return List.of();
        }

        try {
            Object value = getAllSubLevelsHandle.invoke(container);
            return value instanceof List<?> list ? list : List.of();
        } catch (LinkageError e) {
            disableSableIntegration("Failed to enumerate Sable server sub-levels", e);
            return List.of();
        } catch (Throwable e) {
            SableSubLevelApiMod.LOGGER.debug(
                    "Failed to enumerate Sable server sub-levels",
                    e
            );
            return List.of();
        }
    }

    private static void invokeAddObserver(Object container, Object observer) throws Exception {
        if (!sableAvailable || addObserverHandle == null) {
            throw new IllegalStateException("Sable addObserver MethodHandle is unavailable");
        }

        try {
            addObserverHandle.invoke(container, observer);
        } catch (LinkageError e) {
            disableSableIntegration("Failed to register Sable server observer", e);
            throw e;
        } catch (Throwable e) {
            if (e instanceof Exception exception) {
                throw exception;
            }
            throw new RuntimeException(e);
        }
    }

    private static void disableSableIntegration(String reason, LinkageError error) {
        if (!sableAvailable) {
            return;
        }

        sableAvailable = false;
        SableSubLevelApiMod.LOGGER.error(
                "{}; sub-level tracking is turned off so the server keeps running",
                reason,
                error
        );
    }

    private static Object invoke(Object target, String methodName, Object... args) throws Exception {
        Method best = null;

        for (Method method : target.getClass().getMethods()) {
            if (!method.getName().equals(methodName)) continue;
            if (method.getParameterCount() != args.length) continue;

            Class<?>[] parameterTypes = method.getParameterTypes();
            boolean compatible = true;

            for (int i = 0; i < parameterTypes.length; i++) {
                Object arg = args[i];
                if (arg == null) continue;
                if (!parameterTypes[i].isAssignableFrom(arg.getClass())) {
                    compatible = false;
                    break;
                }
            }

            if (compatible) {
                best = method;
                break;
            }
        }

        if (best == null) {
            throw new NoSuchMethodException(
                    target.getClass().getName() + "#" + methodName
            );
        }

        return best.invoke(target, args);
    }

    private static double round(double value, double scale) {
        return Double.isFinite(value) ? Math.rint(value * scale) / scale : value;
    }

    private static double component(Object vector, String methodName) throws Exception {
        Object value = invoke(vector, methodName);
        if (!(value instanceof Number number)) {
            throw new IllegalStateException(
                    vector.getClass().getName() + "#" + methodName + " did not return a number"
            );
        }
        return number.doubleValue();
    }

    private record CachedModel(SubLevelModelData model, long rebuildAfter) {
    }
}
