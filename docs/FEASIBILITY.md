# Feasibility and architecture

Status: architecture notes for the 0.2.0 release. Target: Minecraft Java Edition 1.21.1, Fabric.

## 1. Can a dedicated server use Minecraft's normal world renderer?

No, not directly.

- Minecraft's world renderer (`net.minecraft.client.render.WorldRenderer` in Yarn 1.21.1) is client code. A dedicated server does not run it.
- The renderer draws through OpenGL. A normal dedicated server has no window, no graphics context and no GPU pipeline. Headless servers often have no usable GPU at all.
- Block models, block textures, language files and shaders are client resources. The server world stores block states and block entities, not the finished client visuals.
- Calling the vanilla client renderer therefore requires a client runtime, its resources and a graphics context. A second Minecraft client or bot player can provide all three, but then rendering depends on that client staying connected and near the camera.

**Decision:** do not depend on the vanilla client renderer for the server-side MVP.

## 2. Can a camera keep running with no players online?

Yes, if the camera area stays loaded.

- Player chunks stay loaded because of player tickets. When the last player leaves, those chunks unload.
- Vanilla `/forceload` uses forced chunk tickets. These persist in the world and keep chunks loaded while the server is running, with no player online.
- A camera should request only the chunks its view distance needs, and release them when the block is removed.
- Forced chunks keep the world data available. They do not make a camera depend on a single player's position or chunk view.

**Decision:** each camera keeps its own chunk and the chunks inside its view distance forced. The mod counts shared forced chunks so removing one camera does not unload another camera's view.

## 3. What are the practical rendering options?

| Option | How it works | Strengths | Limits |
| --- | --- | --- | --- |
| Server CPU voxel ray caster | Trace one ray per pixel through block positions, shade block map colors, encode JPEG, send to browser | Works on any headless server; no GPU; no client mod for viewers; small code base | Simplified look (no real block textures, entities or advanced lighting); CPU cost grows with pixels and view distance |
| Server CPU mesh renderer with client assets | Read vanilla models and textures, build meshes, rasterize in software | Much closer to vanilla visuals | Large asset and model pipeline; licensing and version work; slower to build |
| Browser WebGL renderer with world data | Stream block snapshots from server, draw them in the browser | GPU does the drawing; good visuals | More network data; textures/assets must be delivered; not a plain image stream; more complex client |
| Offscreen GPU rendering | Run a dedicated headless graphics stack, for example Vulkan with software fallback | High quality | Heavy deployment, platform-specific, poor fit for small servers |
| Bot player or second client | A real client or bot loads chunks and captures its view | Reuses vanilla rendering | Needs a connected client; fragile; not server-owned rendering |

**Decision for 0.1.0:** server CPU voxel ray caster, time-sliced on the server thread. It is the smallest design that gives a real, live, server-owned image with no GPU and no second Minecraft client.

## 4. Architecture

```
Minecraft server (Fabric 1.21.1)
  CctvCameraBlock + CctvCameraBlockEntity   camera ID, orientation, FOV, resolution, FPS, view distance
  CameraManager                             registry, forced-chunk reference counts, tick loop
  CameraRenderer                            time-budgeted voxel ray caster -> RGB pixels -> JPEG
  WebServer (JDK HttpServer)                login, session cookies, camera API, MJPEG stream
        |
        | HTTP on the local network (default port 8080)
        v
Web browser  --->  login page, camera list, live MJPEG image, settings form
```

### Rendering path

1. A browser requests a camera stream or a still frame. This marks the camera as in demand.
2. Once per server tick, `CameraManager` gives cameras in demand a shared time budget (default 2 ms total) and rotates which camera goes first, so the total render cost per tick is bounded.
3. `CameraRenderer` traces a few rows of rays using the Digital Differential Analyzer (DDA) voxel traversal. It reads block states only on the server thread, so there is no cross-thread world access.
4. A finished RGB frame is encoded as JPEG in a worker thread. The newest frame is kept in memory.
5. The HTTP stream handler sends new frames as a `multipart/x-mixed-replace` MJPEG stream. A plain `<img>` tag displays it in every modern browser.
6. When nobody is watching, no frames are rendered. Cameras stay registered and their chunks stay loaded, so the next request starts rendering again without a player online.

### Rendering simplifications in the MVP

- Colors come from Minecraft map colors, with face shading, a simple sky gradient, day/night tint, water blending and foliage colors.
- The camera block ignores itself in ray tests.
- Full opaque cubes and leaves are drawn. Non-full blocks such as fences, flowers, panes and most redstone parts are currently skipped. Water is blended.
- Entities, block entities, particles, clouds, real texture atlases, smooth lighting, fog and shadows are not drawn.
- Sky light and block light are not sampled. Day/night is a global tint. Dark caves can therefore look too bright.

These limits are acceptable for a first working prototype and define the next milestone: a textured or browser-rendered pipeline while keeping the same block, registry, streaming and authentication layers.

## 5. Streaming and security decisions

- **Transport:** HTTP MJPEG. It works in `<img>`, needs no JavaScript decoder, and is simpler than WebSocket or WebRTC. It is one-way, which matches a camera feed. WebRTC remains an option if lower latency or audio is needed later.
- **Image format:** JPEG. Every Java runtime can encode it without native libraries. WebP would need an extra encoder dependency.
- **Web server:** JDK `com.sun.net.httpserver.HttpServer`. No extra runtime dependency. The HTTP layer is isolated so it can later be replaced by Rust or another server if needed.
- **Authentication:** one 16-digit access key per server, generated with a secure random generator at first start. A successful login creates a random server-side session token stored in an HttpOnly, SameSite=Strict cookie. Scripts can use the `X-Access-Key` header. The key is not accepted in a URL query string, so it does not leak into browser history or logs. Keys are compared in constant time.
- **Brute-force control:** five failed key attempts within five minutes trigger a global 60-second lockout. The lockout is not based on client IP addresses, and the web server does not read, log or store them. A per-IP limit was rejected because it tracks viewers and is weak against attackers who change address.
- **Network scope:** the server binds to all interfaces by default so phones and other LAN devices can connect. The default setup is for a trusted private network. There is no TLS in the MVP. Do not expose the port to the internet without a TLS reverse proxy.
- **Telemetry and IP exposure:** none. The mod makes no outbound network calls. The viewer page loads only files from the Minecraft server; it uses no external fonts, scripts or analytics. Camera links contain the server's own LAN address (or `publicBaseUrl` if you set one), never a viewer address.

## 6. Performance controls

| Control | Default | Limit |
| --- | --- | --- |
| Render budget per server tick | 2 ms | Global config |
| Per-camera resolution | 320 x 180 | 64..640 x 36..360 |
| Per-camera update rate | 2 FPS target | 1..10 FPS |
| Per-camera view distance | 32 blocks | 8..64 blocks |
| Render on demand | Yes | No frames when nobody watches |

CPU cost is roughly proportional to `width * height * viewDistance * fps`, and the shared tick budget caps how much main-thread time rendering can take. The update rate is a target and an upper bound; actual throughput also depends on the configured budget and on how many cameras are watched at once.

Measured on the headless 1.21.1 test server (2 ms budget, one camera): a 320 x 180 frame at view distance 32 took about 2.0 to 2.4 seconds, and a 400 x 225 frame at view distance 24 took about 1.4 to 2.0 seconds. These are single-camera test measurements, not a general benchmark. Forced chunks are the other cost: a view distance of 32 blocks keeps a 5 x 5 chunk square loaded per camera. Overlapping cameras share the same forced chunks.

## 7. Sources

- Yarn 1.21.1 `WorldRenderer` (client package): https://maven.fabricmc.net/docs/yarn-1.21.1+build.3/net/minecraft/client/render/WorldRenderer.html
- Yarn 1.21.1 `ServerChunkManager` (tickets and forced chunks): https://maven.fabricmc.net/docs/yarn-1.21.1+build.3/net/minecraft/server/world/ServerChunkManager.html
- Minecraft Wiki, `/forceload`: https://minecraft.wiki/w/Commands/forceload
- Fabric documentation, rendering concepts: https://docs.fabricmc.net/develop/rendering
- Camera Obscura, an existing server-side software renderer: https://github.com/tomalbrc/camera-obscura
- Fabric example mod: https://github.com/FabricMC/fabric-example-mod
- JDK `HttpServer`: https://docs.oracle.com/en/java/javase/21/docs/api/jdk.httpserver/com/sun/net/httpserver/HttpServer.html

## 8. Open questions for later milestones

- Textured rendering: reuse the browser GPU (WebGL) with a block palette and mesh, or rasterize vanilla models on the server.
- Entity visibility and privacy: should cameras see players and mobs by default?
- Multi-user access: per-camera keys or read-only accounts.
- TLS and remote access without a VPN or reverse proxy.
