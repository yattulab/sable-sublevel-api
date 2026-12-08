/*
 * Settings for the Sable sub-level overlay.
 *
 * Copy this file to "sable-sublevels-config.js" next to
 * sable-sublevels-bootstrap.js in BlueMap's web root and adjust it.
 * Every setting is optional.
 */

// Where browsers can reach the mod's web server: its port (8081 by default)
// or the URL of a reverse proxy in front of it.
window.SABLE_SUBLEVEL_API_URL = "https://sublevels.example.com";

// Names of the two entries in BlueMap's marker menu.
// window.SABLE_SUBLEVEL_LABEL = "Sable sub-levels";
// window.SABLE_SUBLEVEL_NAMES_LABEL = "Sable sub-level names";

// Name labels fade out with distance and are hidden beyond this many blocks.
// window.SABLE_SUBLEVEL_LABEL_MAX_DISTANCE = 4096;

// Draw sub-levels on top of the terrain instead of letting terrain hide them.
// window.SABLE_SUBLEVELS_THROUGH_TERRAIN = false;

// Map BlueMap map ids to Minecraft dimensions when they can't be guessed from
// the map's name. Keys are matched case-insensitively.
// window.SABLE_SUBLEVEL_DIMENSION_OVERRIDES = {
//     "skylands": "mymod:skylands",
// };

// Troubleshooting switches for the model drawing optimizations.
// window.SABLE_SUBLEVEL_PRBM_OPTIMIZATION = false;
// window.SABLE_SUBLEVEL_FRUSTUM_CULLING = false;
