/*
 * Optional name labels for Sable sub-levels on BlueMap 5.7.
 *
 * Adds a marker set (window.SABLE_SUBLEVEL_NAMES_LABEL, default "Sable sub-level
 * names") with one label per named sub-level that follows it around. Names come
 * from Sable (Aeronautics nameplates or /sable sub_level set_name).
 *
 * Needs sublevels.js to be loaded first and reuses its live stream.
 */

(() => {
    if (window.__sableSubLevelLabelsInstalled) return;
    window.__sableSubLevelLabelsInstalled = true;

    const MARKER_SET_ID = "sable-sublevel-names";
    const MARKER_SET_LABEL = window.SABLE_SUBLEVEL_NAMES_LABEL ?? "Sable sub-level names";
    const MARKER_CLASS = "sable-sublevel-name-marker";
    const LABEL_OFFSET_Y = 4.0;
    const MOVE_DURATION_MS = 200;
    const maxDistance = (() => {
        const value = Number(window.SABLE_SUBLEVEL_LABEL_MAX_DISTANCE);
        return Number.isFinite(value) && value > 0 ? value : 4096;
    })();

    const mapViewer = window.bluemap?.mapViewer;
    const BlueMap = window.BlueMap;
    const overlay = window.SableSubLevelOverlay;

    if (!mapViewer || !BlueMap?.MarkerSet || !BlueMap?.HtmlMarker) {
        console.error("[SableSubLevelLabels] BlueMap marker API is unavailable");
        return;
    }
    if (!overlay?.subscribe) {
        console.error("[SableSubLevelLabels] load sublevels.js before sublevel-labels.js");
        return;
    }

    const root = mapViewer.markers;
    // Registered by sublevels.js; keeps our set alive when BlueMap reloads markers.json.
    root.__sableSubLevelMarkerSets?.add?.(MARKER_SET_ID);

    function labelMarkerSet() {
        let set = root.markerSets.get(MARKER_SET_ID);
        if (set) return set;

        set = new BlueMap.MarkerSet(MARKER_SET_ID, {
            label: MARKER_SET_LABEL,
            toggleable: true,
            defaultHidden: false,
            sorting: 104,
            markerSets: {},
            markers: {},
        });
        root.add(set);
        return set;
    }

    (function installStyles() {
        const style = document.createElement("style");
        style.textContent = `
#map-container .bm-marker-html.${MARKER_CLASS} {
    position: relative;
    pointer-events: none;
    user-select: none;
}
#map-container .bm-marker-html.${MARKER_CLASS} .sable-sublevel-name {
    position: absolute;
    top: 0;
    left: 0;
    transform: translate(-50%, -100%) translate(0, -0.5em);
    white-space: nowrap;
    max-width: 20em;
    overflow: hidden;
    text-overflow: ellipsis;
    padding: 0.25em 0.45em;
    border-radius: 0.2em;
    background-color: #000a;
    color: #fff;
    filter: drop-shadow(1px 1px 3px #0008);
    font-size: 0.9em;
    line-height: 1.2em;
}
#map-container .bm-marker-html.${MARKER_CLASS} .sable-sublevel-name::after {
    position: absolute;
    left: 50%;
    bottom: -0.4em;
    transform: translateX(-50%);
    content: "";
    border: solid 0.2em transparent;
    border-top-color: #000a;
}`;
        document.head.appendChild(style);
    })();

    const escapeHtml = value => String(value)
        .replaceAll("&", "&amp;")
        .replaceAll("<", "&lt;")
        .replaceAll(">", "&gt;")
        .replaceAll('"', "&quot;")
        .replaceAll("'", "&#039;");

    function displayName(subLevel) {
        const name = subLevel?.name == null ? "" : String(subLevel.name).trim();
        return name.length > 0 ? name : null;
    }

    // id -> { markerId, from, to, startTime, endTime }
    const motions = new Map();

    function positionAt(motion, now) {
        const span = Math.max(1, motion.endTime - motion.startTime);
        const t = Math.max(0, Math.min(1, (now - motion.startTime) / span));
        return {
            x: motion.from.x + (motion.to.x - motion.from.x) * t,
            y: motion.from.y + (motion.to.y - motion.from.y) * t,
            z: motion.from.z + (motion.to.z - motion.from.z) * t,
        };
    }

    function update(subLevels) {
        const set = labelMarkerSet();
        const now = performance.now();
        const wanted = new Map(); // markerId -> id

        subLevels.forEach((subLevel, index) => {
            const name = displayName(subLevel);
            if (!name || !overlay.matchesCurrentMap(subLevel.dimension)) return;

            const id = String(subLevel.id);
            const markerId = `sable-sublevel-name-${encodeURIComponent(id)}`;
            const target = {
                x: Number(subLevel.x) || 0,
                y: Number(subLevel.y) || 0,
                z: Number(subLevel.z) || 0,
            };
            const previous = motions.get(id);
            const from = previous ? positionAt(previous, now) : target;

            motions.set(id, {
                markerId,
                from,
                to: target,
                startTime: now,
                endTime: previous && subLevel.loaded ? now + MOVE_DURATION_MS : now,
            });

            let marker = set.markers.get(markerId);
            if (!marker || !marker.isHtmlMarker) {
                if (marker) set.remove(marker);
                marker = new BlueMap.HtmlMarker(markerId);
                set.add(marker);
            }
            // Rebuilding the marker re-creates its HTML; animate() moves it.
            const key = `${name}\n${index}\n${maxDistance}`;
            if (marker.__sableLabelKey === key) {
                wanted.set(markerId, id);
                return;
            }
            marker.__sableLabelKey = key;
            marker.updateFromData({
                position: { x: from.x, y: from.y + LABEL_OFFSET_Y, z: from.z },
                label: name,
                sorting: index,
                listed: true,
                anchor: { x: 0, y: 0 },
                html: `<div class="sable-sublevel-name">${escapeHtml(name)}</div>`,
                classes: [MARKER_CLASS],
                minDistance: 0,
                maxDistance,
            });
            marker.visible = true;
            wanted.set(markerId, id);
        });

        [...set.markers.entries()].forEach(([markerId, marker]) => {
            if (!wanted.has(markerId)) set.remove(marker);
        });
        const wantedIds = new Set(wanted.values());
        [...motions.keys()].forEach(id => {
            if (!wantedIds.has(id)) motions.delete(id);
        });
    }

    function animate() {
        const set = root.markerSets.get(MARKER_SET_ID);
        if (set?.visible && motions.size > 0) {
            const now = performance.now();
            let moving = false;
            motions.forEach(motion => {
                const marker = set.markers.get(motion.markerId);
                if (!marker) return;
                const p = positionAt(motion, now);
                marker.position.set(p.x, p.y + LABEL_OFFSET_Y, p.z);
                if (now < motion.endTime) moving = true;
            });
            // HTML markers are only repositioned when BlueMap draws a frame, which it
            // does at least every 50 ms; ask for every frame only while one moves.
            if (moving) mapViewer.redraw?.();
        }
        requestAnimationFrame(animate);
    }

    let latest = [];
    overlay.subscribe(subLevels => {
        latest = subLevels;
        update(latest);
    });
    window.bluemap?.events?.addEventListener?.("bluemapMapChanged", () => update(latest));

    animate();
    console.log("[SableSubLevelLabels] name labels started");
})();
