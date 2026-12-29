# Nvidium-vk

[![Patreon](https://img.shields.io/badge/Patreon-support%20the%20fork-f96854?logo=patreon)](https://www.patreon.com/cw/svfr)
[![License: LGPL-3.0](https://img.shields.io/badge/license-LGPL--3.0-blue)](LICENSE.txt)
[![check](https://github.com/Svffer/Nvidium-vk/actions/workflows/check.yml/badge.svg)](https://github.com/Svffer/Nvidium-vk/actions/workflows/check.yml)

## What it is

Nvidium, the GPU-driven terrain renderer for Sodium on NVIDIA cards, ported to **NeoForge 26.4** and
taught to run on **Minecraft's Vulkan backend**.

A fork of [MCRcortex/nvidium](https://github.com/MCRcortex/nvidium) (branch `26.4`) that

- runs on **NeoForge 26.4** instead of Fabric, and
- renders on **Minecraft's Vulkan backend** as well as on OpenGL.

Nvidium is an alternative terrain renderer for Sodium. It keeps the whole world's geometry on the GPU, culls
it there (mesh shaders, GPU occlusion culling, one indirect draw for the terrain) and renders large render
distances at frame rates vanilla Sodium cannot reach. Upstream is OpenGL-only and uses NVIDIA extensions;
since Minecraft 26.x can run on Vulkan, where those extensions do not exist, this fork adds a second backend
built on `VK_EXT_mesh_shader` and buffer device addresses on top of Mojang's own Vulkan renderer.

## Requirements

- An **NVIDIA GPU, Turing (GTX 16xx / RTX 20xx) or newer**, with a current driver. Both backends need
  mesh shaders; the OpenGL backend additionally needs `GL_NV_*` extensions that only NVIDIA ships. Other
  vendors are out of scope.
- Minecraft **26.4** or **26.4.1** with **NeoForge 26.4.1.7-beta** (the Vulkan backend hooks private parts of Mojang's
  Vulkan code and is pinned to this version).
- **Sodium 0.9.4+mc26.4** (NeoForge build).
- On Vulkan: Mojang's Vulkan backend selected in *Video Settings* (`preferredGraphicsBackend`). If the
  game fails to start on Vulkan with NeoForge's early loading screen, set `earlyWindowControl = false`
  in `config/fml.toml`.

## Installation

Drop the jar from the [releases page](https://github.com/Svffer/Nvidium-vk/releases) into
`mods/` next to Sodium. Nothing else to configure: when the game starts, nvidium checks the GPU and the
active graphics backend and logs either `Enabling Nvidium` or the missing requirement. In F3, the right
column shows `Renderer: Nvidium-vk <version>` and the GPU time of each nvidium pass. Nvidium's own
options (memory limit, fog, translucency sorting, statistics) are on the *Nvidium* page of Sodium's video
settings.

## Performance

RTX 3070 Laptop, driver 620.85.02, 1600×900, vsync off, same world and camera for every row, 30 s per
run (`bench/`). Vanilla Sodium on each backend is the baseline.

| render distance | OpenGL Sodium | OpenGL Nvidium | Vulkan Sodium | Vulkan Nvidium |
|---:|---:|---:|---:|---:|
| 16 | 791 FPS | 938 FPS | 1500 FPS | 1418 FPS |
| 24 | 573 FPS | 796 FPS | 1036 FPS | 1151 FPS |
| 32 | 418 FPS | 693 FPS | 754 FPS | 948 FPS |

On Vulkan at render distance 16 the frame is under a millisecond and nvidium's fixed per-frame work does not
pay off; the mod is for large render distances. Raw data of every run, with 1 % lows and percentiles: `docs/bench-results.jsonl`
(`bench/summary.py` prints the table).

| OpenGL | Vulkan |
|---|---|
| ![OpenGL, F3 with nvidium timings](docs/img/gl-nvidium-rd32.jpg) | ![Vulkan, F3 with nvidium timings](docs/img/vk-nvidium-rd32.jpg) |

## How the Vulkan backend works

Everything GPU-related goes through `me.cortex.nvidium.backend.IRenderBackend`, with one implementation per
graphics API (`backend/gl`, `backend/vk`). The Vulkan one records into Mojang's single command buffer
and draws into the render pass Mojang has open for terrain: it owns a VMA allocator with buffer device
addresses (Mojang's buffers cannot carry them), steps out of the pass for the culling compute work and
resumes it on the same attachments, and keeps the upstream frame structure (draw with last frame's visibility,
occlusion raster, command build, temporal draw) unchanged. The GLSL shaders exist in two dialects:
upstream's `GL_NV_mesh_shader` sources and a `GL_EXT_mesh_shader` / `GL_EXT_buffer_reference2`
translation under `assets/nvidium/shaders/vk/`, compiled at runtime with shaderc. Minecraft's "improved
transparency", "improved fog" and the water mask are supported on both backends.

The class-level Javadoc under `backend/vk` describes how each piece fits into Mojang's frame (one
submit per frame, timeline-semaphore completion, deferred destruction, push descriptors).

## Building

```sh
./gradlew build          # jar in build/libs/
./gradlew runClient      # dev client; add -PvkValidation=true for the Khronos validation layers
```

Java 25 is required (the Gradle toolchain plugin downloads one). The quality gate used for every change
is `mise run check` (formatting, Error Prone, lint rules, an offline compile of every Vulkan shader with
`glslc`, secret scan); the tools are pinned in `mise.toml`. Benchmark scripts live under `bench/`.

## Known limitations

- NVIDIA only, by design.
- Pinned to NeoForge 26.4.1.7-beta / Sodium 0.9.4 (mixins into Mojang's Vulkan backend and Sodium internals).
- Tested on one machine (Linux, Wayland, RTX 3070). Windows is expected to work on both backends but was
  not run here.
- Changing the statistics level needs a renderer reload (same as upstream).

## License and credits

[LGPL-3.0](LICENSE.txt), the same license as the original repository. Nvidium is by
[Cortex](https://github.com/MCRcortex). The NeoForge port and the Vulkan backend in this fork are by
Vladimir Filatov ([Svffer](https://github.com/Svffer), [Patreon](https://www.patreon.com/cw/svfr)) and Claude (Anthropic) as co-authors. Sodium is
by the CaffeineMC team.
