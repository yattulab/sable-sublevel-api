/*
 * Loader for the Sable sub-level overlay.
 *
 * Put only this file into "scripts" in BlueMap's webapp.conf. BlueMap 5.7 does
 * not keep the order of that list, so this file loads the rest in order:
 *   1. sable-sublevels-config.js   (optional, your settings)
 *   2. sublevels.js                (the 3D overlay)
 *   3. sublevel-labels.js          (optional, name labels)
 */

(() => {
    if (window.__sableSubLevelsBootstrapStarted) return;
    window.__sableSubLevelsBootstrapStarted = true;

    const self = document.currentScript?.src ?? window.location.href;
    const base = new URL(".", self);
    // A version on this file's URL (sable-sublevels-bootstrap.js?v=2 in webapp.conf)
    // is passed on to the files it loads, so raising it refreshes cached copies.
    const version = new URL(self).searchParams.get("v");

    function load(fileName, { optional = false } = {}) {
        return new Promise((resolve, reject) => {
            const versioned = new URL(fileName, base);
            if (version) versioned.searchParams.set("v", version);
            const url = versioned.href;
            if ([...document.scripts].some(script => script.src === url)) {
                resolve();
                return;
            }
            const script = document.createElement("script");
            script.src = url;
            script.async = false;
            script.addEventListener("load", () => resolve(), { once: true });
            script.addEventListener("error", () => {
                if (optional) resolve();
                else reject(new Error(`could not load ${fileName}`));
            }, { once: true });
            document.body.appendChild(script);
        });
    }

    (async () => {
        try {
            await load("sable-sublevels-config.js", { optional: true });
            await load("sublevels.js");
            await load("sublevel-labels.js", { optional: true });
        } catch (error) {
            console.error("[SableSubLevels] startup failed", error);
        }
    })();
})();
