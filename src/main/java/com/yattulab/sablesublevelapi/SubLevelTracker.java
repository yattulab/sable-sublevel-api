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
    /** Without the block-change hook, re-read every sub-level's blocks this often. */
    private static final long MODEL_REFRESH_WITHOUT_HOOK_MS = 30_000L;
    /** With the hook, still re-read now and then, in case a change was missed. */
    private static final long MODEL_REFRESH_WITH_HOOK_MS = 600_000L;
    /** After a change, a sub-level is re-read this soon at the earliest... */
    private static final long MODEL_MIN_REBUILD_MS = 2_000L;
    /**
     * ...and if it keeps changing (a blinking lamp, a redstone clock), the wait
     * doubles with every change-driven re-read up to this, so such a sub-level
     * costs no more than without the hook.
     */
    private static final long MODEL_MAX_REBUILD_MS = 30_000L;
    /** Last known state of every sub-level, so unloaded ones stay on the map. */
    private static final String REGISTRY_FILE = "sablesublevelapi-sublevels.json";
    /** Publish at least this often even when nothing moved, so lastSeen stays fresh. */
    private static final long MAX_SNAPSHOT_AGE_MS = 30_000L;

    /** Writes the registry file off the server thread, one write at a time. */
    private static final java.util.concurrent.ExecutorService SAVE_THREAD =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "sablesublevelapi-save");
                thread.setDaemon(true);
                return thread;
            });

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
                    SubLevelData previous = knownSubLevels.put(id, data);
                    liveIds.add(id);
                    // A fresh lastSeen alone is not worth rewriting the registry file for.
                    if (!data.sameStateAs(previous)) {
                        changed = true;
                    }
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
        }
        // Cheap: the list object is only replaced when something visible changed,
        // or every MAX_SNAPSHOT_AGE_MS to refresh lastSeen.
        if (changed || !liveIds.isEmpty()) {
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

    /**
     * Writes the registry file if something changed since the last write.
     * The lists are copied on the calling (server) thread; turning them into
     * JSON and writing the file happens on a background thread, so the server
     * tick never waits for the disk.
     *
     * @param force write even if nothing changed (used when the server stops,
     *              so the latest lastSeen values are kept)
     */
    public static void save(boolean force) {
        if ((!dirty && !force) || registryPath == null) {
            return;
        }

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

        dirty = false;
        Path target = registryPath;
        SAVE_THREAD.execute(() -> writeRegistry(target, new SubLevelRegistryData(subLevels, models)));
    }

    /** Waits for pending writes; call when the server stops. */
    public static void flush() {
        try {
            SAVE_THREAD.submit(() -> { }).get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            SableSubLevelApiMod.LOGGER.warn("Timed out waiting for the sub-level registry to be written", e);
        }
    }

    private static void writeRegistry(Path target, SubLevelRegistryData registry) {
        try {
            Files.createDirectories(target.getParent());
            Path tempPath = target.resolveSibling(target.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tempPath, StandardCharsets.UTF_8)) {
                Json.PRETTY.toJson(registry, writer);
            }
            try {
                Files.move(tempPath, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicMoveUnsupported) {
                Files.move(tempPath, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            SableSubLevelApiMod.LOGGER.error("Failed to write the sub-level registry {}", target, e);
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
        Object plot = invoke(subLevel, "getPlot");
        CachedModel cached = modelCache.get(id);
        if (cached != null && !needsRebuild(plot, cached, now)) {
            return cached.model;
        }

        boolean changeDriven = cached != null && SubLevelChanges.isHookActive() && SubLevelChanges.isChanged(plot);
        long nextWait = MODEL_MIN_REBUILD_MS;
        if (changeDriven && cached.changeDriven && now - cached.builtAt <= cached.retryAfterChange * 2) {
            // Changed again right after the last change-driven re-read: back off.
            nextWait = Math.min(cached.retryAfterChange * 2, MODEL_MAX_REBUILD_MS);
        }

        // Block changes and this read both happen on the server thread, so nothing
        // can change in between; clear the mark only once the read succeeded.
        SubLevelModelData model = buildModel(plot, subLevel);
        SubLevelChanges.clear(plot);
        modelCache.put(id, new CachedModel(model, now, nextWait, changeDriven));
        return model;
    }

    private static boolean needsRebuild(Object plot, CachedModel cached, long now) {
        long age = now - cached.builtAt;
        if (!SubLevelChanges.isHookActive()) {
            return age >= MODEL_REFRESH_WITHOUT_HOOK_MS;
        }
        if (SubLevelChanges.isChanged(plot)) {
            return age >= cached.retryAfterChange;
        }
        return age >= MODEL_REFRESH_WITH_HOOK_MS;
    }

    private static SubLevelModelData buildModel(Object plot, Object subLevel) throws Exception {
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

    /**
     * Public no-argument methods found by name, per class. Sable is only reached
     * through reflection; looking each method up once instead of scanning
     * getMethods() on every call keeps the per-tick cost low.
     */
    private static final ClassValue<java.util.concurrent.ConcurrentHashMap<String, Method>> METHODS =
            new ClassValue<>() {
                @Override
                protected java.util.concurrent.ConcurrentHashMap<String, Method> computeValue(Class<?> type) {
                    return new java.util.concurrent.ConcurrentHashMap<>();
                }
            };

    /** Calls a public no-argument method by name. */
    private static Object invoke(Object target, String methodName) throws Exception {
        Class<?> type = target.getClass();
        Method method = METHODS.get(type).get(methodName);
        if (method == null) {
            for (Method candidate : type.getMethods()) {
                if (candidate.getName().equals(methodName) && candidate.getParameterCount() == 0) {
                    method = candidate;
                    break;
                }
            }
            if (method == null) {
                throw new NoSuchMethodException(type.getName() + "#" + methodName + "()");
            }
            METHODS.get(type).put(methodName, method);
        }
        return method.invoke(target);
    }

    private static double round(double value, double scale) {
        return Math.rint(value * scale) / scale;
    }

    /** Reads one coordinate; rejects NaN and infinity, which browsers can't parse as JSON. */
    private static double component(Object vector, String methodName) throws Exception {
        Object value = invoke(vector, methodName);
        if (!(value instanceof Number number)) {
            throw new IllegalStateException(
                    vector.getClass().getName() + "#" + methodName + " did not return a number"
            );
        }
        double result = number.doubleValue();
        if (!Double.isFinite(result)) {
            throw new IllegalStateException(
                    vector.getClass().getName() + "#" + methodName + " returned " + result
            );
        }
        return result;
    }

    /**
     * @param retryAfterChange how long a change has to wait before the next re-read
     * @param changeDriven     whether this read was caused by a block change
     */
    private record CachedModel(SubLevelModelData model, long builtAt, long retryAfterChange, boolean changeDriven) {
    }
}
