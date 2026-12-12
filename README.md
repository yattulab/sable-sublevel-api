# Sable Sub-Level API

[日本語](README.ja.md)

A server-side NeoForge mod for Minecraft 1.21.1 that publishes every
[Sable](https://modrinth.com/mod/sable) sub-level over HTTP, together with
[BlueMap](https://modrinth.com/plugin/bluemap) web scripts that draw them on the map in real time,
with BlueMap's own block textures.

BlueMap renders its map tiles from the saved world, so the tiles can't follow sub-levels, which move
independently of the terrain. The scripts draw each sub-level as a separate 3D model on top of the
tiles and move it as the live positions come in.

| Map tiles only | With the overlay |
|---|---|
| ![A dock on BlueMap with an empty berth](docs/images/overlay-off.jpg) | ![The same dock with a ship in the berth and its name label](docs/images/overlay-on.jpg) |

The same dock on BlueMap. The map tiles show only the empty berth. The overlay adds the ship, drawn with
BlueMap's textures, and its name label.

Sable calls each separately simulated, movable chunk of blocks a *sub-level*. Ships, aircraft and cars
built with [Create Aeronautics](https://modrinth.com/mod/create-aeronautics) are sub-levels, and so is
anything else Sable simulates, for example blocks broken off with `/sable sub_level shatter`.

- Server-side only. Players don't need the mod.
- No bundled libraries: the web server is the JDK's `com.sun.net.httpserver` and JSON comes from the
  Gson that ships with Minecraft. Sable is accessed through reflection.
- Works without BlueMap too, with the JSON endpoints only.

## Endpoints

Default port: `8081`.

| Path | Content |
|---|---|
| `GET /sublevels` | Every known sub-level: id, name, dimension, position, rotation, scale, model id, loaded |
| `GET /sublevelsLive` | The same list as Server-Sent Events, sent whenever it changes |
| `GET /sublevelModels/{modelId}` | The blocks of a sub-level (JSON) |
| `GET /sublevelModels/{modelId}.prbm?dimension=...` | The same model as BlueMap PRBM geometry (needs BlueMap) |
| `GET /status` | Version, counts, traffic counters and whether the block-change hook is active (`blockChangeHook`) |

Example entry of `/sublevels`:

```json
{
  "id": "5f0c...", "dimension": "minecraft:overworld", "name": "HRI-RG54",
  "modelId": "9a41...", "x": 2526.4, "y": 71.0, "z": 257.2,
  "quaternionX": 0.0, "quaternionY": 0.38, "quaternionZ": 0.0, "quaternionW": 0.92,
  "scaleX": 1.0, "scaleY": 1.0, "scaleZ": 1.0, "loaded": true, "lastSeen": 1796700000000
}
```

Sub-levels in unloaded chunks stay in the list with `loaded: false` and their last known pose. The list
is kept in `world/data/sablesublevelapi-sublevels.json` across restarts.

### How the live stream behaves

- An event is only sent when something changed (a position, a name, loading or unloading). Positions
  are rounded to 1/1000 block and rotations to 5 decimals, and the tiny jitter of parked sub-levels is
  ignored. While everything stands still, the stream only carries a short keep-alive comment every
  15 seconds, plus a refresh every 30 seconds to keep `lastSeen` current.
- Each event is the complete list.
- A sub-level's blocks are read again only when one of them changes. Sable reports block changes to the
  mod through a small mixin. If that hook can't be installed (for example after Sable renamed the method),
  the blocks are read again every 30 seconds instead. A sub-level whose blocks keep changing (a blinking
  lamp, a redstone clock) is read again at most every 2 seconds at first, and the wait doubles up to
  30 seconds while the changes go on.
- Each connection is served by its own (virtual) thread that always sends the newest list, so a slow
  client only delays itself and nothing piles up in server memory.
- Responses are gzip-compressed for clients that accept it, the live stream included.
- Model ids are hashes of the blocks, so `/sublevelModels/...` responses are marked immutable and can
  be cached by browsers and CDNs for up to a year.
- The map overlay reconnects by itself, also after the server was down for a restart.

## Installing

1. Put `sablesublevelapi-neoforge-1.21.1-<version>.jar` into the server's `mods/` folder.
2. Copy `sable-sublevels-bootstrap.js`, `sublevels.js` and `sublevel-labels.js` into BlueMap's web root
   (`bluemap/web/`).
3. Copy `sable-sublevels-config.example.js` to `sable-sublevels-config.js` and set
   `window.SABLE_SUBLEVEL_API_URL` to the address browsers can reach the mod at.
4. Add `sable-sublevels-bootstrap.js` to `scripts` in `config/bluemap/webapp.conf`.
5. Restart the server and reload BlueMap. "Sable sub-levels" and "Sable sub-level names" appear in the
   marker menu.

When you update the scripts later, add or raise a version on the loader in `webapp.conf`
(`sable-sublevels-bootstrap.js?v=2`). The loader passes it on to the files it loads, so browsers fetch the
new files instead of a cached copy.

If BlueMap is served over HTTPS, the API has to be reachable over HTTPS as well (a reverse proxy or a
tunnel in front of port 8081), or browsers will block it.

## Access

The API has no authentication. Anyone who can reach the port can read the position, name and blocks of
every sub-level. That is what lets a public map show them. If your map is not public, keep the port
private as well: for example, set `serverHost` to `127.0.0.1` and put a reverse proxy with
authentication in front of it, or close the port with a firewall.

The live stream limits connections per address (`maxLiveClientsPerIp`). Behind a proxy, enable
`trustProxyHeaders` so that the limit counts the real client addresses instead of the proxy's.

## Config

`config/sablesublevelapi-common.toml`

| Key | Default | |
|---|---|---|
| `enabled` | `true` | Run the web server |
| `serverHost` | `0.0.0.0` | Address to listen on |
| `serverPort` | `8081` | Port |
| `liveIntervalMs` | `200` | How often the live stream checks for changes |
| `maxLiveClients` | `256` | Live connections at the same time |
| `maxLiveClientsPerIp` | `8` | Live connections from one address |
| `trustProxyHeaders` | `false` | Read the client address from `CF-Connecting-IP` / `X-Forwarded-For`. Only enable behind a proxy |
| `compress` | `true` | gzip responses |

## Map settings

Everything goes into `sable-sublevels-config.js`. All of it is optional except the URL.

| Setting | Default | |
|---|---|---|
| `SABLE_SUBLEVEL_API_URL` | `http://localhost:8081` | Where the mod's web server is |
| `SABLE_SUBLEVEL_LABEL` | `Sable sub-levels` | Marker-menu entry of the 3D models |
| `SABLE_SUBLEVEL_NAMES_LABEL` | `Sable sub-level names` | Marker-menu entry of the name labels |
| `SABLE_SUBLEVEL_LABEL_MAX_DISTANCE` | `4096` | Name labels are hidden beyond this distance |
| `SABLE_SUBLEVELS_THROUGH_TERRAIN` | `false` | Draw sub-levels on top of the terrain |
| `SABLE_SUBLEVEL_DIMENSION_OVERRIDES` | (none) | Map id → dimension, for maps whose dimension can't be guessed |

### Using the overlay from another script

`sublevels.js` exposes `window.SableSubLevelOverlay`:

- `subscribe(callback)`: receive every live update without opening another connection.
- `scene`, `animate()`: the Three.js scene and the per-frame pose interpolation.
- `toggle`: the marker-menu entry; don't draw `scene` while `toggle.visible` is `false`.
- `throughTerrain()`: whether `SABLE_SUBLEVELS_THROUGH_TERRAIN` asks for drawing on top of the terrain.
- `matchesCurrentMap(dimension)`: whether sub-levels in that dimension belong on the map shown now.
- `hostRendered`: the overlay draws itself right after each frame BlueMap draws. BlueMap is asked to draw every
  frame only while a sub-level moves. A script that already renders
  its own overlays can set this to `true`, call `animate()` and render `scene` in its own pass
  (for example before clearing the depth buffer for through-terrain overlays).

## PRBM draw-call optimization

When a model is first shown, `sublevels.js`:

- merges opaque groups that use the same material by reordering the index buffer (vertices, UVs and
  triangle winding stay untouched),
- keeps transparent groups in their original order so blending stays correct,
- enables frustum culling with a bounding sphere in model space.

The optimized geometry is cached per model id. Inspect it in the browser console:

```js
console.table(window.SableSubLevelOverlay.optimizationStats());
```

To rule the optimizations out when debugging, set `window.SABLE_SUBLEVEL_PRBM_OPTIMIZATION = false` or
`window.SABLE_SUBLEVEL_FRUSTUM_CULLING = false` in `sable-sublevels-config.js`.

## Building

Install JDK 21 and run `./gradlew build`. The jar ends up in `build/libs/`. GitHub Actions builds every push and
uploads a bundle with the jar and the BlueMap scripts.

## License

[Apache License 2.0](LICENSE). The Gradle build files are based on the NeoForge mod template, which is
MIT-licensed (see [TEMPLATE_LICENSE.txt](TEMPLATE_LICENSE.txt)).
