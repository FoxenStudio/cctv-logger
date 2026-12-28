# CCTV Logger

Private, local-network CCTV for Minecraft worlds. Place a camera block, watch the live view in any browser. Viewers need no Java, no Minecraft and no cloud account.

CCTV Logger is an open-source Fabric mod by **Foxen Studio**.

## Download

**[Download cctv-logger-0.2.0.jar](https://github.com/FoxenStudio/cctv-logger/releases/download/v0.2.0/cctv-logger-0.2.0.jar)**

- Minecraft **1.21.1**, Fabric
- Requires [Fabric Loader](https://fabricmc.net/use/server/) 0.16 or newer and [Fabric API](https://modrinth.com/mod/fabric-api) for 1.21.1
- Java 21 for the Minecraft server
- Any modern browser for viewing. The browser does not need Java or Minecraft.

## What works in 0.2.0

- A functional `cctv_logger:cctv_camera` block with a camera model, recipe and tooltip.
- Initial view direction from the block's facing, then adjustable yaw, pitch and field of view from the web page.
- Server-side rendering of the world from the camera position, with no GPU and no second Minecraft client.
- A private web address for each camera. The link is clickable in chat when the camera is placed, in `/cctv list`, in `/cctv url`, and in the web page.
- Live MJPEG feed in the browser, plus a JPEG still endpoint.
- Settings for name, resolution, update rate, view distance, direction, tilt, field of view and enabled/disabled.
- Camera operation with **no players online**. Camera chunks stay loaded through vanilla forced chunks.
- Camera IDs and settings persist in the world save and come back after a server restart.
- A 16-digit access key, server-side sessions, a global login lockout, no IP addresses logged or stored, and no telemetry or outbound calls.
- A terminal-style web page with the Foxen Studio boot intro, a camera list, live settings form and copy-link button.

## Requirements and install

Install the mod on **both** the Minecraft server and the Minecraft client used to place or break the block. A vanilla client cannot join a server that has a custom block registered. People who only watch in a browser need neither the mod nor Minecraft.

1. Download the jar from the link above.
2. Put `cctv-logger-0.2.0.jar` and Fabric API in the server's `mods/` folder. Start the server once.
3. Put `cctv-logger-0.2.0.jar` and Fabric API in your Minecraft client's `mods/` folder too.
4. On first start the server creates `config/cctv-logger.json`. It contains a random 16-digit `accessKey` and starts the web server on port `8080`, on all network interfaces. An older key is replaced with a new 16-digit key and saved on first start of 0.2.0.
5. In game, run `/give @s cctv_logger:cctv_camera` or craft one with four iron ingots around one glass block.
6. Place the camera. Its front faces the way you face when you place it. Right-click it to print its address again.
7. On a phone or computer on the same network, click the camera link in Minecraft chat (or open `http://<server-lan-ip>:8080/?camera=<camera-id>`) and enter the 16-digit access key from `config/cctv-logger.json`.

If the server has several network interfaces, use the address printed in chat or the one logged at startup. The access key is never printed in chat or in the web API. Only the server's own LAN address is shown. Viewer IP addresses are never shown, logged or stored.

To make sure the web port is reachable, allow TCP port `8080` in the server firewall on the private network only.

## Using it

- **Boot intro:** on page load the Foxen Studio ASCII fox glitches and changes to `FOXEN STUDIO`, then the login screen appears. The animation is skipped when the browser asks for reduced motion.
- **Cameras:** the left side lists every registered camera. Select one to watch it.
- **Live feed:** the large panel shows the selected camera. A red `LIVE` badge means the camera is enabled. `OFFLINE` means it is disabled in settings.
- **Camera link:** the address below the feed is a link. Click it to open the camera page in a new tab. In Minecraft chat, the camera link opens in your default browser when you click it.
- **Camera settings:** change the name, direction, tilt, field of view, view distance, width, height, target update rate and enabled state. Save applies live and persists in the world save.
- **Copy link:** copies the camera's private URL. The access key is still needed to sign in on a new device.

Direction values:

| Yaw | Camera looks |
| --- | --- |
| `0` | South (`+Z`) |
| `90` | West (`-X`) |
| `180` or `-180` | North (`-Z`) |
| `-90` | East (`+X`) |

Pitch is the tilt in degrees. `0` is level, positive values look up, negative values look down. The allowed range is `-80` to `80`.

Console and in-game helper commands (no operator permission needed):

```text
/cctv list
/cctv url <camera-id-or-first-8-characters>
```

## Configuration

Server settings live in `config/cctv-logger.json` and are read at server start. Restart after editing it.

| Field | Default | Meaning |
| --- | --- | --- |
| `port` | `8080` | Web interface TCP port. Values below 1024 are rejected. |
| `bindAddress` | `0.0.0.0` | Network interface to listen on. Use `127.0.0.1` for local access only. |
| `publicBaseUrl` | `""` | Optional URL to show in links, for example when a reverse proxy fronts the mod. No trailing slash. |
| `accessKey` | generated | Shared 16-digit login key. Replace it to rotate access. Leave blank, or use anything that is not exactly 16 digits after removing spaces and dashes, to generate a new one at startup. |
| `defaultWidth` | `320` | Default camera width in pixels (64 to 640). |
| `defaultHeight` | `180` | Default camera height in pixels (36 to 360). |
| `defaultFps` | `2` | Default target update rate (1 to 10). This is a cap, not a guarantee. |
| `defaultViewDistance` | `32` | Default ray distance in blocks (8 to 64). |
| `defaultFov` | `70` | Default vertical field of view in degrees (30 to 110). |
| `renderBudgetMs` | `2.0` | Total server-thread time for rendering per tick, in milliseconds (0.25 to 10). |

Defaults are copied into newly placed cameras. Existing cameras keep their own stored settings.

### Security

- All camera APIs and streams require either a valid session cookie or an `X-Access-Key` request header. The access key is not accepted in a URL query string, so it does not leak into browser history, bookmarks or logs.
- Login with the access key creates a random server-side session token in an `HttpOnly; SameSite=Strict` cookie with a 12-hour lifetime.
- Key comparison uses constant-time comparison. The key is 16 random digits from a secure random generator. Old non-numeric keys are replaced on start.
- Five failed key attempts within five minutes trigger a global 60-second lockout for all login and header-key requests. During the lockout the server answers `429` with the wait time in seconds.
- The web server does not read, log or store client IP addresses. The lockout is global, so it does not track who made the attempts.
- The web server speaks plain HTTP in this MVP. Use it only on a trusted local network. For access from outside, put a TLS reverse proxy or VPN in front of it; see [Security](docs/FEASIBILITY.md#5-streaming-and-security-decisions).
- The mod has no telemetry and makes no outbound network calls.

## How it works

A Minecraft dedicated server cannot call the normal client world renderer: that code needs a client, client assets and an OpenGL context. CCTV Logger therefore renders the world itself on the server.

1. Each camera block stores a UUID and its settings in a block entity.
2. The camera manager keeps the camera chunk and a square of chunks around it loaded with vanilla forced chunks. Shared chunks are reference-counted.
3. When a browser watches a camera, the manager gives the renderer a share of a **2 ms server-thread budget per tick**. The renderer traces rays through block positions with voxel traversal and builds an RGB image.
4. A worker thread encodes the image as JPEG. The newest frame is kept in memory.
5. The HTTP stream handler sends new frames as `multipart/x-mixed-replace` (MJPEG), which a plain `<img>` tag displays.
6. When nobody is watching, no frames are rendered. Cameras stay registered and their chunks stay loaded, so the next request works with no player online.

The full feasibility notes, alternatives and source links are in [docs/FEASIBILITY.md](docs/FEASIBILITY.md).

## Cameras after you leave

On a **dedicated server**, cameras keep working after you leave the world while the server stays open. Camera areas stay loaded with forced chunks, so no player needs to be online. This also holds after a server restart.

On a **singleplayer world opened to LAN**, leaving the world stops the integrated server, so the web page also stops. Keep the world open to keep the cameras running, or move the world to a dedicated server.

## Limits of 0.2.0

This is a working prototype with a deliberately small renderer.

- **Visuals are blocky colors, not textures.** Rays use Minecraft map colors, simple face shading, a sky gradient, a day/night tint, water blending and leaf blending. There are no block textures, entity models, block entities, particles, clouds or smooth lighting.
- **Some blocks are skipped.** Full opaque cubes, leaves, water and lava render. Non-full blocks such as fences, flowers, panes and most redstone parts are currently ignored. Light from torches and caves is not sampled, so caves can look too bright.
- **The update rate is a target.** On a small test server with the default 2 ms budget, a 320 x 180 frame at view distance 32 took about 2.0 to 2.4 seconds, and a 400 x 225 frame at view distance 24 took about 1.4 to 2.0 seconds. Lower the resolution, view distance or update target, or raise `renderBudgetMs`, if you need faster updates. Check CPU load before raising the budget.
- **Forced chunks have a cost.** A view distance of 32 blocks keeps a 5 x 5 chunk square loaded per camera; 64 blocks keeps 9 x 9. Overlapping cameras share forced chunks. Breaking a camera releases the forced chunks in its footprint, even if they were also force-loaded separately.
- **The web page shows one live feed at a time.** All registered cameras are listed and switching is instant, but a wall of several feeds at once is not in this version.
- **One shared access key.** There are no per-camera keys or read-only accounts. A global lockout also lets someone on your network block login for one minute by entering wrong keys; this is the trade-off for not tracking IP addresses.
- **No TLS in the mod.** Use a trusted LAN, a VPN or a TLS reverse proxy.
- **Minecraft clients need the mod.** Only browser viewers are mod-free.

## Development

Requirements: JDK 21, Gradle 8.11 or newer, and internet access for the first Gradle run.

```bash
gradle build
```

The remapped mod jar is written to `build/libs/cctv-logger-0.2.0.jar`. The build compiles against Minecraft 1.21.1 with Yarn mappings, Fabric Loader and Fabric API. Pushing to `main` runs the GitHub Actions workflow in `.github/workflows/build.yml`, which builds the jar and publishes the `v0.2.0` release asset.

```text
src/main/java/studio/foxen/cctvlogger/
  CctvLoggerMod.java              entry point and event wiring
  block/                          camera block, block entity, registration
  camera/                         settings, manager, forced chunks, CPU renderer
  command/                        /cctv list and /cctv url
  config/                         config file load and save
  web/                            HTTP server, auth, camera API, MJPEG stream
src/main/resources/
  assets/                         block model, textures, lang, icon
  data/                           recipe and loot table
  web/                            HTML, CSS and JavaScript viewer
docs/FEASIBILITY.md               research, architecture, limits and sources
.github/workflows/build.yml       CI build and release asset upload
```

The 0.2.0 jar was checked on a headless Fabric 1.21.1 dedicated server with no players: 16-digit key generation, global login lockout, forced-chunk camera restore after restart, settings persistence, login and logout, invalid-setting rejection, JPEG stills, the MJPEG stream, live browser settings update, block removal and forced-chunk release. The browser page was also inspected visually.

## Roadmap

- Textured rendering (server rasterizer or browser WebGL fed by a block snapshot).
- Entity and block-entity rendering.
- Multiple live feeds in one grid.
- Per-camera access keys and read-only viewers.
- TLS and reverse-proxy examples, plus a WebRTC option if low latency is needed.
- Ports to newer Minecraft versions.

## Contributing

Issues and pull requests are welcome. Keep changes small and focused, and explain any new server-thread cost.

## License

MIT. See [LICENSE](LICENSE).

CCTV Logger is not affiliated with Mojang or Microsoft.
