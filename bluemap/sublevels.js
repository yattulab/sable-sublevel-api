/*
 * Live Sable sub-level overlay for BlueMap 5.7.
 *
 * Draws every sub-level the sablesublevelapi mod reports (ships, aircraft, cars
 * and anything else Sable simulates) with BlueMap's own textures: the server
 * turns each block model into BlueMap PRBM geometry and the browser applies the
 * live pose. Until a PRBM is available, coloured voxels stand in.
 *
 * Reads from window.SABLE_SUBLEVEL_API_URL:
 *   - /sublevelsLive                  one stream per page, shared via subscribe()
 *   - /sublevelModels/<modelId>.prbm
 *   - /sublevelModels/<modelId>       JSON fallback
 *
 * Exposes window.SableSubLevelOverlay. The overlay draws itself on top of the
 * map every frame. Another script that already runs its own overlay pass can set
 * `SableSubLevelOverlay.hostRendered = true` and render `.scene` in its own
 * order instead (see README).
 */
(() => {
    if (window.__sableSubLevelOverlayInstalled) return;
    window.__sableSubLevelOverlayInstalled = true;

    const host = (window.SABLE_SUBLEVEL_API_URL ?? "http://localhost:8081")
        .replace(/\/+$/, "");

    const PRBM_RETRY_MS = 10000;

    const mapViewer = window.bluemap?.mapViewer;
    const renderer = mapViewer?.renderer;
    const THREE = window.BlueMap?.Three;

    if (!mapViewer || !renderer || !THREE || !window.BlueMap?.MarkerSet) {
        console.error("[SableSubLevels] BlueMap renderer API is unavailable");
        return;
    }

    const scene = new THREE.Scene();
    const objects = new Map();
    const liveStates = new Map();

    // modelCache values:
    //   { kind: "prbm", geometry }
    //   { kind: "voxel", data, retryAt }
    const modelCache = new Map();
    const modelRequests = new Map();

    const sharedCubeGeometry = new THREE.BoxGeometry(1, 1, 1);
    const materialCache = new Map();

    const MARKER_SET_ID = "sable-sublevels";
    const MARKER_SET_LABEL = window.SABLE_SUBLEVEL_LABEL ?? "Sable sub-levels";

    // BlueMap 5.7 drops marker sets that are not in markers.json whenever it
    // reloads that file. Keep the ids registered here alive across reloads.
    function keepMarkerSetAcrossReloads(id) {
        const root = mapViewer.markers;
        if (!root.__sableSubLevelMarkerSets) {
            const original = root.updateMarkerSetsFromData.bind(root);
            Object.defineProperty(root, "__sableSubLevelMarkerSets", { value: new Set() });
            root.updateMarkerSetsFromData = function (data = {}, ignore = []) {
                return original(data, [...(ignore ?? []), ...root.__sableSubLevelMarkerSets]);
            };
        }
        root.__sableSubLevelMarkerSets.add(id);
    }

    function createToggleMarkerSet() {
        const existing = mapViewer.markers.markerSets?.get(MARKER_SET_ID);
        if (existing) {
            existing.data.label = MARKER_SET_LABEL;
            existing.data.toggleable = true;
            existing.data.sorting = 103;
            return existing;
        }

        const markerSet = new window.BlueMap.MarkerSet(MARKER_SET_ID, {
            label: MARKER_SET_LABEL,
            toggleable: true,
            defaultHidden: false,
            sorting: 103,
            markerSets: {},
            markers: {},
        });
        mapViewer.markers.add(markerSet);
        return markerSet;
    }

    keepMarkerSetAcrossReloads(MARKER_SET_ID);
    const toggle = createToggleMarkerSet();

    function currentMapIdentities() {
        const map = mapViewer.map;
        const data = map?.data ?? {};
        const values = [
            data.name,
            data.world,
            data.dimension,
            data.id,
            data.key,
            map?.id,
            map?.key,
        ]
            .filter(value => typeof value === "string" && value.length > 0)
            .map(value => value.toLocaleLowerCase());

        for (const value of [...values]) {
            const match = /\((?<name>.*)\)/.exec(value);
            if (match?.groups?.name) values.push(match.groups.name.toLocaleLowerCase());
        }

        return [...new Set(values)];
    }

    function configuredDimensionForCurrentMap() {
        const overrides = window.SABLE_SUBLEVEL_DIMENSION_OVERRIDES;
        if (!overrides || typeof overrides !== "object") return null;

        for (const identity of currentMapIdentities()) {
            const configured = overrides[identity];
            if (typeof configured === "string" && configured.length > 0) {
                return configured.toLocaleLowerCase();
            }
        }

        return null;
    }

    function inferredDimensionForCurrentMap() {
        const configured = configuredDimensionForCurrentMap();
        if (configured) return configured;

        const identities = currentMapIdentities();
        if (identities.some(identity => identity.includes("nether"))) {
            return "minecraft:the_nether";
        }
        if (identities.some(identity =>
            identity === "end" ||
            identity.includes("the_end") ||
            identity.includes("the end")
        )) {
            return "minecraft:the_end";
        }

        return "minecraft:overworld";
    }

    function dimensionMatchesCurrentMap(dimension) {
        const dim = String(dimension ?? "").toLocaleLowerCase();
        if (!dim) return false;

        const identities = currentMapIdentities();
        if (identities.some(identity =>
            dim.includes(identity) || identity.includes(dim)
        )) {
            return true;
        }

        return dim === inferredDimensionForCurrentMap();
    }

    function findLoadedBlueMap() {
        if (mapViewer.map?.hiresTileManager) {
            return mapViewer.map;
        }

        let found = null;
        window.bluemap?.maps?.forEach?.(map => {
            if (!found && map.hiresTileManager) found = map;
        });
        return found;
    }

    function colorForBlock(blockId) {
        let hash = 2166136261;
        for (let i = 0; i < blockId.length; i++) {
            hash ^= blockId.charCodeAt(i);
            hash = Math.imul(hash, 16777619);
        }

        const hue = ((hash >>> 0) % 360) / 360;
        return new THREE.Color().setHSL(hue, 0.45, 0.56);
    }

    function materialForBlock(blockId) {
        if (!materialCache.has(blockId)) {
            materialCache.set(
                blockId,
                new THREE.MeshBasicMaterial({ color: colorForBlock(blockId) })
            );
        }

        return materialCache.get(blockId);
    }

    async function loadJsonFallback(modelId) {
        const response = await fetch(
            `${host}/sublevelModels/${encodeURIComponent(modelId)}`
        );
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        return response.json();
    }

    // Only called by ensureModelLoad, which already skips cached and in-flight models.
    function loadModel(modelId, dimension) {
        const request = (async () => {
            try {
                const prbmUrl =
                    `${host}/sublevelModels/${encodeURIComponent(modelId)}.prbm` +
                    `?dimension=${encodeURIComponent(dimension ?? "")}`;

                const response = await fetch(prbmUrl);
                if (!response.ok) throw new Error(`PRBM HTTP ${response.status}`);

                const map = findLoadedBlueMap();
                const loader = map?.hiresTileManager?.tileLoader?.bufferGeometryLoader;
                if (!loader) {
                    throw new Error("BlueMap PRBM geometry loader is unavailable");
                }

                const buffer = await response.arrayBuffer();
                const geometry = loader.parse(buffer);
                const model = { kind: "prbm", geometry };
                modelCache.set(modelId, model);

                console.debug(
                    `[SableSubLevels] textured PRBM loaded: ${modelId}`
                );
                return model;
            } catch (prbmError) {
                console.debug(
                    `[SableSubLevels] PRBM unavailable for ${modelId}; using voxel fallback`,
                    prbmError
                );

                try {
                    const data = await loadJsonFallback(modelId);
                    const model = {
                        kind: "voxel",
                        data,
                        retryAt: Date.now() + PRBM_RETRY_MS,
                    };
                    modelCache.set(modelId, model);
                    return model;
                } catch (jsonError) {
                    console.error(
                        `[SableSubLevels] failed to load model ${modelId}`,
                        jsonError
                    );
                    modelCache.delete(modelId);
                    return null;
                }
            } finally {
                modelRequests.delete(modelId);
            }
        })();

        modelRequests.set(modelId, request);
        return request;
    }

    function buildVoxelModel(model) {
        const group = new THREE.Group();
        group.position.set(
            Number(model.originOffsetX ?? 0),
            Number(model.originOffsetY ?? 0),
            Number(model.originOffsetZ ?? 0)
        );

        const byBlock = new Map();
        for (const block of model.blocks ?? []) {
            if (!byBlock.has(block.block)) byBlock.set(block.block, []);
            byBlock.get(block.block).push(block);
        }

        const matrix = new THREE.Matrix4();

        byBlock.forEach((blocks, blockId) => {
            const mesh = new THREE.InstancedMesh(
                sharedCubeGeometry,
                materialForBlock(blockId),
                blocks.length
            );

            blocks.forEach((block, index) => {
                matrix.makeTranslation(
                    block.x + 0.5,
                    block.y + 0.5,
                    block.z + 0.5
                );
                mesh.setMatrixAt(index, matrix);
            });

            mesh.instanceMatrix.needsUpdate = true;
            mesh.frustumCulled = false;
            group.add(mesh);
        });

        return group;
    }

    /**
     * Regroup BlueMap PRBM triangles by material without changing the vertices,
     * texture coordinates, normals, or triangle winding.
     *
     * BlueMap often writes one geometry group per block face, so a single ship
     * can issue thousands of WebGL draw calls. Opaque triangles may be rendered
     * in material order; keep transparent groups as separate, ordered ranges
     * so the existing blending order is not destroyed.
     *
     * Supports both indexed and non-indexed BufferGeometry. A non-indexed
     * PRBM receives an index buffer that references its original vertices.
     * Malformed/partial groups are left untouched instead of losing faces.
     */
    function optimizePrbmGeometry(geometry, materials) {
        const groups = geometry?.groups ?? [];
        const result = {
            before: groups.length,
            after: groups.length,
            opaqueMaterials: 0,
            transparentGroups: 0,
            optimized: false,
            reason: "",
        };

        if (groups.length < 2) {
            result.reason = "already compact";
            return result;
        }
        if (!Array.isArray(materials) || materials.length === 0) {
            result.reason = "BlueMap material gallery unavailable";
            return result;
        }

        const position = geometry.getAttribute?.("position");
        const originalIndex = geometry.getIndex?.() ?? geometry.index;
        const source = originalIndex?.array ?? null;
        const elementCount = source?.length ?? position?.count;

        if (!position || !Number.isSafeInteger(elementCount) || elementCount <= 0) {
            result.reason = "invalid PRBM geometry";
            return result;
        }
        const drawRange = geometry.drawRange;
        if (drawRange && (drawRange.start !== 0 ||
                (Number.isFinite(drawRange.count) && drawRange.count < elementCount))) {
            result.reason = "partially drawn PRBM geometry";
            return result;
        }

        const opaque = new Map();
        const transparent = [];
        let expectedStart = 0;

        for (const group of groups) {
            const { start, count, materialIndex = 0 } = group;

            if (start !== expectedStart || !Number.isSafeInteger(count) ||
                    count <= 0 || count % 3 !== 0 ||
                    !Number.isSafeInteger(materialIndex) ||
                    materialIndex < 0 || !materials[materialIndex] ||
                    start + count > elementCount) {
                result.reason = "non-contiguous or invalid PRBM groups";
                return result;
            }
            expectedStart += count;

            const material = materials[materialIndex];
            const isTransparent = material.transparent === true ||
                material.depthWrite === false ||
                (typeof material.opacity === "number" && material.opacity < 1) ||
                (THREE.NormalBlending !== undefined &&
                    material.blending !== undefined &&
                    material.blending !== THREE.NormalBlending);

            if (isTransparent) {
                transparent.push({ materialIndex, slices: [group] });
            } else {
                if (!opaque.has(materialIndex)) opaque.set(materialIndex, []);
                opaque.get(materialIndex).push(group);
            }
        }

        if (expectedStart !== elementCount) {
            result.reason = "PRBM groups do not cover the geometry";
            return result;
        }

        const batches = [
            ...[...opaque.entries()].map(([materialIndex, slices]) =>
                ({ materialIndex, slices })),
            ...transparent,
        ];
        result.opaqueMaterials = opaque.size;
        result.transparentGroups = transparent.length;

        if (batches.length >= groups.length) {
            result.reason = "no safe group merges available";
            return result;
        }

        // Use Uint32 only when an index may exceed the Uint16 range.
        const IndexArray = position.count > 65535 ? Uint32Array : Uint16Array;
        const reordered = new IndexArray(elementCount);
        const newGroups = [];
        let cursor = 0;

        for (const batch of batches) {
            const start = cursor;

            for (const slice of batch.slices) {
                if (source) {
                    reordered.set(
                        source.subarray(slice.start, slice.start + slice.count),
                        cursor
                    );
                    cursor += slice.count;
                } else {
                    for (let i = 0; i < slice.count; i++) {
                        reordered[cursor++] = slice.start + i;
                    }
                }
            }

            newGroups.push({
                start,
                count: cursor - start,
                materialIndex: batch.materialIndex,
            });
        }

        // Commit only after all validation/copying has succeeded.
        geometry.setIndex(new THREE.BufferAttribute(reordered, 1));
        geometry.clearGroups();
        for (const group of newGroups) {
            geometry.addGroup(group.start, group.count, group.materialIndex);
        }

        result.after = newGroups.length;
        result.optimized = true;
        return result;
    }

    function buildPrbmModel(model) {
        const map = findLoadedBlueMap();
        let material = map?.hiresMaterial;

        if (!material) {
            material = model.geometry.getAttribute("color")
                ? new THREE.MeshStandardMaterial({
                    vertexColors: true,
                    flatShading: true,
                })
                : new THREE.MeshStandardMaterial({
                    color: 0x55aacc,
                    flatShading: true,
                });
        }

        // A modelId is shared by all instances of the same block layout.
        // Optimize only once; live pose updates never touch it.
        if (!model.optimization &&
                window.SABLE_SUBLEVEL_PRBM_OPTIMIZATION !== false &&
                Array.isArray(material)) {
            try {
                model.optimization = optimizePrbmGeometry(model.geometry, material);
                const info = model.optimization;
                console.debug(
                    "[SableSubLevels] PRBM groups: " + info.before + " → " + info.after +
                    " (" + (info.before - info.after) + " saved;" +
                    " " + info.transparentGroups + " transparent groups)" +
                    (info.reason ? " [" + info.reason + "]" : "")
                );
            } catch (error) {
                // Keep the original PRBM rather than losing the sub-level.
                console.warn("[SableSubLevels] PRBM optimization skipped", error);
            }
        }

        const mesh = new THREE.Mesh(model.geometry, material);
        // The geometry belongs to modelCache; only a material made here is ours.
        if (material !== map?.hiresMaterial) mesh.userData.ownsMaterial = true;

        // PRBM vertices (including Sable's pivot offset) are in local space.
        // Three.js automatically transforms this sphere with the live world
        // position, quaternion and scale when testing camera visibility.
        try {
            if (!model.geometry.boundingSphere) {
                model.geometry.computeBoundingSphere();
            }
            const sphere = model.geometry.boundingSphere;
            mesh.frustumCulled = window.SABLE_SUBLEVEL_FRUSTUM_CULLING !== false &&
                Boolean(sphere && Number.isFinite(sphere.radius) &&
                    sphere.radius >= 0 &&
                    Number.isFinite(sphere.center.x) &&
                    Number.isFinite(sphere.center.y) &&
                    Number.isFinite(sphere.center.z));
        } catch (error) {
            mesh.frustumCulled = false;
            console.warn("[SableSubLevels] unable to calculate PRBM bounds", error);
        }

        return mesh;
    }

    function buildFallbackModel() {
        const group = new THREE.Group();
        const mesh = new THREE.Mesh(
            new THREE.BoxGeometry(6, 3, 6),
            new THREE.MeshBasicMaterial({
                color: 0x00b7ff,
                wireframe: true,
            })
        );

        mesh.userData.ownsGeometry = true;
        mesh.userData.ownsMaterial = true;
        group.add(mesh);
        return group;
    }

    // Free what a renderable built for itself. Cached PRBM geometry, BlueMap's
    // material and the shared voxel cube/materials stay; releaseUnusedModels frees those.
    function disposeRenderable(object) {
        object.traverse(child => {
            if (child.isInstancedMesh) child.dispose();
            if (child.userData.ownsGeometry) child.geometry?.dispose();
            if (child.userData.ownsMaterial) child.material?.dispose?.();
        });
    }

    // Drop cached models that no sub-level shows or wants any more. A sub-level gets
    // a new modelId whenever its blocks change, so without this every edit would
    // keep the previous model (and its GPU buffers) until the page is closed.
    function releaseUnusedModels() {
        const used = new Set();
        liveStates.forEach(state => used.add(state.data.modelId));
        objects.forEach(root => used.add(root.userData.modelId));

        modelCache.forEach((model, modelId) => {
            if (used.has(modelId) || modelRequests.has(modelId)) return;
            if (model?.kind === "prbm") model.geometry.dispose();
            modelCache.delete(modelId);
        });
    }

    function buildRenderableModel(model) {
        if (!model) return buildFallbackModel();
        if (model.kind === "prbm") return buildPrbmModel(model);
        if (model.kind === "voxel") return buildVoxelModel(model.data);
        return buildFallbackModel();
    }

    function createRenderable(data) {
        const root = new THREE.Group();
        root.userData.modelId = data.modelId;

        root.add(buildRenderableModel(modelCache.get(data.modelId)));

        scene.add(root);
        return root;
    }

    function replaceRenderableModel(root, modelId) {
        let replacement;
        try {
            replacement = buildRenderableModel(modelCache.get(modelId));
        } catch (error) {
            console.error(
                `[SableSubLevels] failed to build renderable model ${modelId}`,
                error
            );
            return;
        }

        while (root.children.length) {
            const child = root.children[0];
            root.remove(child);
            disposeRenderable(child);
        }

        root.add(replacement);
        root.userData.modelId = modelId;
    }

    function quaternionFromData(data) {
        const quaternion = new THREE.Quaternion(
            Number(data.quaternionX ?? 0),
            Number(data.quaternionY ?? 0),
            Number(data.quaternionZ ?? 0),
            Number(data.quaternionW ?? 1)
        );

        if (
            !Number.isFinite(quaternion.x) ||
            !Number.isFinite(quaternion.y) ||
            !Number.isFinite(quaternion.z) ||
            !Number.isFinite(quaternion.w) ||
            quaternion.lengthSq() < 1e-10
        ) {
            return new THREE.Quaternion();
        }

        return quaternion.normalize();
    }

    function scaleFromData(data) {
        return new THREE.Vector3(
            Number(data.scaleX ?? 1),
            Number(data.scaleY ?? 1),
            Number(data.scaleZ ?? 1)
        );
    }

    function ensureModelLoad(item) {
        const cached = modelCache.get(item.modelId);
        const needsRetry =
            cached?.kind === "voxel" && Date.now() >= cached.retryAt;

        if (
            (cached && !needsRetry) ||
            modelRequests.has(item.modelId)
        ) {
            return;
        }

        if (needsRetry) {
            modelCache.delete(item.modelId);
        }

        loadModel(item.modelId, item.dimension).then(model => {
            if (!model) return;

            liveStates.forEach((state, id) => {
                if (state.data.modelId !== item.modelId) return;

                const root = objects.get(id);
                if (root) replaceRenderableModel(root, item.modelId);
            });
            releaseUnusedModels();
        });
    }

    function updateLiveStates(data) {
        const now = performance.now();
        const seen = new Set();

        for (const item of data) {
            seen.add(item.id);

            const endPosition = new THREE.Vector3(item.x, item.y, item.z);
            const endQuaternion = quaternionFromData(item);
            const endScale = scaleFromData(item);
            const previous = liveStates.get(item.id);

            const startPosition = previous
                ? previous.endPosition.clone()
                : endPosition.clone();
            const startQuaternion = previous
                ? previous.endQuaternion.clone()
                : endQuaternion.clone();
            const startScale = previous
                ? previous.endScale.clone()
                : endScale.clone();

            liveStates.set(item.id, {
                data: item,
                startPosition,
                endPosition,
                startQuaternion,
                endQuaternion,
                startScale,
                endScale,
                startTime: now,
                endTime: previous && item.loaded ? now + 200 : now,
            });

            ensureModelLoad(item);
        }

        for (const id of [...liveStates.keys()]) {
            if (!seen.has(id)) liveStates.delete(id);
        }

        syncRenderables();
    }

    function syncRenderables() {
        const wanted = new Set();

        liveStates.forEach((state, id) => {
            const item = state.data;
            if (!dimensionMatchesCurrentMap(item.dimension)) return;

            wanted.add(id);

            let root = objects.get(id);
            if (!root) {
                root = createRenderable(item);
                objects.set(id, root);
            } else if (root.userData.modelId !== item.modelId &&
                    modelCache.has(item.modelId)) {
                // Otherwise keep showing the previous model until the new one has
                // loaded; ensureModelLoad swaps it in then.
                replaceRenderableModel(root, item.modelId);
            }
        });

        objects.forEach((root, id) => {
            if (wanted.has(id)) return;
            scene.remove(root);
            disposeRenderable(root);
            objects.delete(id);
        });

        releaseUnusedModels();
    }

    function refreshMaterialsForCurrentMap() {
        objects.forEach(root => {
            replaceRenderableModel(root, root.userData.modelId);
        });
    }

    function animate() {
        if (!toggle.visible) return;

        const now = performance.now();

        liveStates.forEach((state, id) => {
            if (!dimensionMatchesCurrentMap(state.data.dimension)) return;

            const root = objects.get(id);
            if (!root) return;

            const duration = Math.max(1, state.endTime - state.startTime);
            const t = Math.max(0, Math.min(1, (now - state.startTime) / duration));

            root.position
                .copy(state.startPosition)
                .lerp(state.endPosition, t);

            root.quaternion
                .copy(state.startQuaternion)
                .slerp(state.endQuaternion, t);

            root.scale
                .copy(state.startScale)
                .lerp(state.endScale, t);
        });
    }

    // One live stream per page. Other scripts (sublevel-labels.js) subscribe to it
    // instead of opening a second connection.
    const subscribers = new Set();
    let latest = [];

    function subscribe(callback) {
        subscribers.add(callback);
        if (latest.length > 0) callback(latest);
        return () => subscribers.delete(callback);
    }

    let retryDelay = 1000;

    function connect() {
        const source = new EventSource(`${host}/sublevelsLive`);

        source.onmessage = event => {
            let data;
            try {
                data = JSON.parse(event.data);
            } catch (error) {
                console.error("[SableSubLevels] invalid live update", error);
                return;
            }
            latest = Array.isArray(data) ? data : [];
            updateLiveStates(latest);
            subscribers.forEach(callback => {
                try {
                    callback(latest);
                } catch (error) {
                    console.error("[SableSubLevels] subscriber failed", error);
                }
            });
        };

        source.onopen = () => {
            retryDelay = 1000;
        };

        // EventSource retries a dropped connection by itself, but gives up for
        // good after an error response (e.g. a 502 from a proxy while the
        // Minecraft server restarts). Start over in that case, backing off.
        source.onerror = () => {
            if (source.readyState !== EventSource.CLOSED) {
                console.debug("[SableSubLevels] live stream interrupted, reconnecting");
                return;
            }
            console.warn(`[SableSubLevels] live stream closed, retrying in ${retryDelay / 1000}s`);
            setTimeout(connect, retryDelay);
            retryDelay = Math.min(retryDelay * 2, 30000);
        };

        return source;
    }

    // Draw the overlay after BlueMap has drawn the map, every frame, unless a
    // host script has taken over (hostRendered = true).
    function renderLoop() {
        const overlay = window.SableSubLevelOverlay;
        if (overlay && !overlay.hostRendered && toggle.visible) {
            animate();
            const camera = mapViewer.camera;
            if (window.SABLE_SUBLEVELS_THROUGH_TERRAIN === true) renderer.clearDepth();
            renderer.render(scene, camera);
        }
        requestAnimationFrame(renderLoop);
    }

    // BlueMap only redraws the map while something changes. Moving sub-levels
    // need a fresh frame every time, or the overlay would smear over old frames,
    // so report "changed just now" while there is something of ours to show.
    // Another overlay script may already have hooked this property; chain to it.
    try {
        const previous = Object.getOwnPropertyDescriptor(mapViewer, "lastRedrawChange");
        let stored = mapViewer.lastRedrawChange;
        const read = () => previous?.get ? previous.get.call(mapViewer) : stored;
        Object.defineProperty(mapViewer, "lastRedrawChange", {
            configurable: true,
            get: () => (toggle.visible && objects.size > 0) ? Date.now() : read(),
            set: value => {
                if (previous?.set) previous.set.call(mapViewer, value);
                else stored = value;
            },
        });
    } catch (error) {
        console.warn("[SableSubLevels] could not keep BlueMap redrawing", error);
    }

    // Put the marker set back if BlueMap removed it while reloading markers.
    setInterval(() => {
        const current = mapViewer.markers.markerSets?.get(MARKER_SET_ID);
        if (current === toggle) return;
        if (current) mapViewer.markers.remove(current);
        mapViewer.markers.add(toggle);
    }, 500);

    let lastWorldSignature = currentMapIdentities().join("|");
    let lastDiagnostic = "";

    setInterval(() => {
        const signature = currentMapIdentities().join("|");

        if (signature !== lastWorldSignature) {
            lastWorldSignature = signature;
            syncRenderables();
            refreshMaterialsForCurrentMap();
        }

        liveStates.forEach(state => ensureModelLoad(state.data));

        const matched = [...liveStates.values()].filter(state =>
            dimensionMatchesCurrentMap(state.data.dimension)
        ).length;

        const loaded = [...liveStates.values()].filter(state =>
            state.data.loaded
        ).length;

        const prbmModels = [...modelCache.values()].filter(model =>
            model?.kind === "prbm"
        ).length;

        const diagnostic =
            `${signature}:${liveStates.size}:${matched}:${loaded}:${objects.size}:${prbmModels}`;

        if (diagnostic !== lastDiagnostic) {
            lastDiagnostic = diagnostic;
            console.debug(
                "[SableSubLevels] map identities:",
                currentMapIdentities(),
                "dimension:",
                inferredDimensionForCurrentMap(),
                "live:",
                liveStates.size,
                "matched:",
                matched,
                "loaded:",
                loaded,
                "rendered:",
                objects.size,
                "PRBM models:",
                prbmModels
            );
        }
    }, 500);

    function optimizationStats() {
        return [...modelCache.entries()]
            .filter(([, model]) => model?.kind === "prbm")
            .map(([modelId, model]) => ({
                modelId,
                groupsBefore: model.optimization?.before ?? model.geometry.groups.length,
                groupsAfter: model.geometry.groups.length,
                savedDrawCalls: model.optimization?.optimized
                    ? model.optimization.before - model.optimization.after : 0,
                transparentGroups: model.optimization?.transparentGroups ?? null,
                optimized: model.optimization?.optimized ?? false,
                reason: model.optimization?.reason ?? "not optimized yet",
            }));
    }

    window.SableSubLevelOverlay = {
        scene,
        /** BlueMap marker set that switches the overlay on and off (`.visible`). */
        toggle,
        animate,
        optimizationStats,
        subscribe,
        /** True if a sub-level in this dimension belongs on the map shown now. */
        matchesCurrentMap: dimensionMatchesCurrentMap,
        /** Set to true by a script that renders `scene` itself. */
        hostRendered: false,
        /** Whether the scene should be drawn on top of the terrain. */
        throughTerrain: () => window.SABLE_SUBLEVELS_THROUGH_TERRAIN === true,
    };

    connect();
    renderLoop();
    console.log("[SableSubLevels] overlay started");
})();
