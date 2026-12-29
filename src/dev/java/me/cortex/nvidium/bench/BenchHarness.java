package me.cortex.nvidium.bench;

import com.mojang.blaze3d.systems.RenderSystem;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;
import me.cortex.nvidium.Nvidium;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Dev-only, fully automatic frame-time benchmark.
 *
 * Enabled with {@code -Dnvidium.bench=true}. Expects the game to be launched with
 * {@code --quickPlaySingleplayer <world>} so it lands directly in a world.
 *
 * Sequence: wait for the level → put the player in spectator at a fixed position/angle
 * (re-applied every second during warm-up so mouse drift cannot change the view) →
 * warm-up → measure frame times → append a JSON line to {@code bench-results.jsonl}
 * in the game directory → exit.
 *
 * Properties:
 *   nvidium.bench.label     free text identifying the configuration
 *   nvidium.bench.warmup    minimum seconds before measuring (default 45); measuring also
 *                           waits until the loaded-chunk count has been stable for 5 s
 *   nvidium.bench.maxWarmup upper bound for the warm-up in seconds (default 600)
 *   nvidium.bench.duration  seconds to measure (default 60)
 *   nvidium.bench.pos       "x,y,z,yaw,pitch" — default: spawn XZ, y=110, yaw 45, pitch 20
 *   nvidium.bench.f3        show the F3 overlay while measuring, so the screenshot carries the nvidium statistics
 *   nvidium.bench.travel    memory soak: while measuring, teleport 48 blocks along +X every 2 s (chunks stream in,
 *                           regions get evicted, the arena grows) and log nvidium's memory every 10 s
 *   nvidium.bench.stress    during warm-up: resize the window (5 s), restore it (9 s), toggle fullscreen on
 *                           (13 s) and off (17 s), reload resource packs (21 s) — swapchain and render-target
 *                           recreation plus a full shader/renderer reload; the value "windowed" leaves fullscreen out
 *
 * One second into measuring a screenshot of the main render target is written to
 * {@code screenshots/bench-<label>-rd<n>.png}, so runs on different backends can be compared visually.
 */
public final class BenchHarness {
    private static final long NS = 1_000_000_000L;

    private enum State {
        WAIT_LEVEL,
        WARMUP,
        MEASURE,
        DONE
    }

    private State state = State.WAIT_LEVEL;
    private long stateStartNs;
    private long lastTeleportNs;
    private long lastFrameNs;

    private final String label = System.getProperty("nvidium.bench.label", "unlabeled");
    private final long warmupNs = Long.getLong("nvidium.bench.warmup", 45) * NS;
    private final long maxWarmupNs = Long.getLong("nvidium.bench.maxWarmup", 600) * NS;
    private final long durationNs = Long.getLong("nvidium.bench.duration", 60) * NS;
    private final String stressMode = System.getProperty("nvidium.bench.stress", "");
    private final boolean stress = !stressMode.isEmpty();
    private final boolean stressFullscreen = !stressMode.equals("windowed");
    private final boolean f3 = Boolean.getBoolean("nvidium.bench.f3");
    private final boolean travel = Boolean.getBoolean("nvidium.bench.travel");
    private long lastTravelNs;
    private long lastMemoryLogNs;
    private int travelX;
    private boolean screenshotTaken;
    private int stressStep;
    private static final long STABLE_NS = 5 * NS;
    private int lastChunkCount = -1;
    private long chunkCountChangedNs;
    private String position; // "x y z yaw pitch", resolved on first level tick
    private long warmupTookNs;

    private long[] frameNs = new long[1 << 16];
    private int frameCount;

    public static void install() {
        var h = new BenchHarness();
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, h::onTick);
        NeoForge.EVENT_BUS.addListener(RenderFrameEvent.Post.class, h::onFrame);
        Nvidium.LOGGER.info(
                "[bench] harness installed, label='{}' warmup={}s duration={}s",
                h.label,
                h.warmupNs / NS,
                h.durationNs / NS);
    }

    private void onTick(ClientTickEvent.Post e) {
        var mc = Minecraft.getInstance();
        long now = System.nanoTime();
        switch (state) {
            case WAIT_LEVEL -> {
                if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) return;
                if (position == null) {
                    position = System.getProperty("nvidium.bench.pos", null);
                    if (position != null) {
                        position = position.replace(',', ' ');
                    } else {
                        var p = mc.player.blockPosition();
                        position = p.getX() + " 110 " + p.getZ() + " 45 20";
                    }
                }
                runCommands(
                        mc.getSingleplayerServer(),
                        "gamemode spectator @a",
                        "time set noon",
                        "weather clear",
                        "gamerule doDaylightCycle false",
                        "gamerule doWeatherCycle false",
                        "tp @a " + position);
                lastTeleportNs = now;
                enter(State.WARMUP, now);
                Nvidium.LOGGER.info("[bench] level ready, position '{}', warming up {}s", position, warmupNs / NS);
            }
            case WARMUP -> {
                if (stress) {
                    stressStep(mc, (now - stateStartNs) / NS);
                }
                if (now - lastTeleportNs > NS) {
                    runCommands(mc.getSingleplayerServer(), "tp @a " + position);
                    lastTeleportNs = now;
                }
                int chunks = mc.level.getChunkSource().getLoadedChunksCount();
                if (chunks != lastChunkCount) {
                    lastChunkCount = chunks;
                    chunkCountChangedNs = now;
                }
                boolean minElapsed = now - stateStartNs >= warmupNs;
                boolean stable = now - chunkCountChangedNs >= STABLE_NS;
                boolean capped = now - stateStartNs >= maxWarmupNs;
                if ((minElapsed && stable) || capped) {
                    frameCount = 0;
                    lastFrameNs = 0;
                    warmupTookNs = now - stateStartNs;
                    enter(State.MEASURE, now);
                    if (f3) {
                        mc.debugEntries.setOverlayVisible(true);
                    }
                    Nvidium.LOGGER.info(
                            "[bench] measuring {}s (warm-up took {}s, {} chunks loaded{}; focused={} paused={})",
                            durationNs / NS,
                            warmupTookNs / NS,
                            chunks,
                            capped ? ", HIT MAX WARMUP" : "",
                            mc.isWindowActive(),
                            mc.isPaused());
                }
            }
            case MEASURE -> {
                if (!screenshotTaken && now - stateStartNs >= NS) { // a frame or two after the overlay toggled
                    screenshotTaken = true;
                    screenshot(mc);
                }
                if (travel) {
                    if (now - lastTravelNs >= 2 * NS) {
                        lastTravelNs = now;
                        travelX += 48;
                        String[] p = position.split(" ");
                        runCommands(
                                mc.getSingleplayerServer(),
                                "tp @a " + (Integer.parseInt(p[0]) + travelX) + " " + p[1] + " " + p[2] + " " + p[3]
                                        + " " + p[4]);
                    }
                    if (now - lastMemoryLogNs >= 10 * NS) {
                        lastMemoryLogNs = now;
                        logMemory(mc);
                    }
                }
                if (now - stateStartNs >= durationNs) {
                    enter(State.DONE, now);
                    report(mc);
                    mc.stop();
                }
            }
            case DONE -> {}
        }
    }

    private void onFrame(RenderFrameEvent.Post e) {
        if (state != State.MEASURE) return;
        long now = System.nanoTime();
        if (lastFrameNs != 0) {
            if (frameCount == frameNs.length) frameNs = Arrays.copyOf(frameNs, frameNs.length * 2);
            frameNs[frameCount++] = now - lastFrameNs;
        }
        lastFrameNs = now;
    }

    /** One action per step at 5, 9, 13, 17 and 21 s of warm-up; `stressStep` counts the ones already done. */
    private void stressStep(Minecraft mc, long elapsedS) {
        long[] at = {5, 9, 13, 17, 21};
        if (stressStep >= at.length || elapsedS < at[stressStep]) return;
        if (!stressFullscreen && (stressStep == 2 || stressStep == 3)) {
            stressStep++;
            return;
        }
        var window = mc.getWindow();
        switch (stressStep++) {
            case 0 -> {
                Nvidium.LOGGER.info("[bench] stress: resize to 1200x700");
                window.setWindowed(1200, 700);
            }
            case 1 -> {
                Nvidium.LOGGER.info("[bench] stress: resize back to 1600x900");
                window.setWindowed(1600, 900);
            }
            case 2 -> {
                Nvidium.LOGGER.info("[bench] stress: fullscreen on");
                window.setFullscreen(true); // applied by Minecraft.updateFullscreenIfChanged on the next frame
            }
            case 3 -> {
                Nvidium.LOGGER.info("[bench] stress: fullscreen off");
                window.setFullscreen(false);
            }
            case 4 -> {
                Nvidium.LOGGER.info("[bench] stress: reload resource packs");
                mc.reloadResourcePacks();
            }
            default -> {}
        }
    }

    private void logMemory(Minecraft mc) {
        var renderer = ((me.cortex.nvidium.sodiumCompat.INvidiumWorldRendererGetter)
                        net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer.instance())
                .getRenderer();
        if (renderer == null || Nvidium.backend == null) {
            Nvidium.LOGGER.info("[bench] memory: nvidium inactive");
            return;
        }
        var arena = renderer.getSectionManager().terrainAreana;
        Nvidium.LOGGER.info(
                "[bench] memory: travelled {} blocks, chunks {}, regions {}, arena {}/{} MiB used/allocated (limit {} MiB), "
                        + "device free {} MiB, jvm {} MiB",
                travelX,
                mc.level.getChunkSource().getLoadedChunksCount(),
                renderer.getSectionManager().getRegionManager().regionCount(),
                arena.getUsedMB(),
                arena.getAllocatedMB(),
                renderer.getMaxGeometryMemory(),
                Nvidium.backend.getAvailableDeviceMemoryMB(),
                (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20);
    }

    private void screenshot(Minecraft mc) {
        String name = "bench-" + label.replaceAll("[^A-Za-z0-9._-]", "_") + "-rd"
                + mc.options.getEffectiveRenderDistance() + ".png";
        try {
            Screenshot.grab(mc.gameDirectory, name, mc.gameRenderer.mainRenderTarget(), 1, msg -> {});
            Nvidium.LOGGER.info("[bench] screenshot screenshots/{}", name);
        } catch (RuntimeException ex) {
            Nvidium.LOGGER.warn("[bench] screenshot failed", ex);
        }
    }

    private void enter(State s, long now) {
        state = s;
        stateStartNs = now;
    }

    private static void runCommands(MinecraftServer server, String... commands) {
        server.execute(() -> {
            var source = server.createCommandSourceStack().withSuppressedOutput();
            for (var c : commands) server.getCommands().performPrefixedCommand(source, c);
        });
    }

    private void report(Minecraft mc) {
        long[] t = Arrays.copyOf(frameNs, frameCount);
        Arrays.sort(t);
        double total = 0;
        for (long v : t) total += v;
        double avgMs = total / t.length / 1e6;
        double avgFps = t.length / (total / NS);
        double p50 = pct(t, 0.50), p99 = pct(t, 0.99), p999 = pct(t, 0.999);
        double mean = total / t.length, var = 0;
        for (long v : t) var += (v - mean) * (v - mean);
        double stddevMs = Math.sqrt(var / t.length) / 1e6;

        var info = RenderSystem.getDevice().getDeviceInfo();
        String backend = mc.options.preferredGraphicsBackend().get().toString();
        int rd = mc.options.getEffectiveRenderDistance();

        String json = String.format(
                Locale.ROOT,
                "{\"label\":\"%s\",\"backend\":\"%s\",\"nvidium\":%b,\"renderDistance\":%d,"
                        + "\"frames\":%d,\"seconds\":%.1f,\"avgFps\":%.1f,\"avgMs\":%.3f,\"p50Ms\":%.3f,"
                        + "\"p99Ms\":%.3f,\"p999Ms\":%.3f,\"low1pctFps\":%.1f,\"stddevMs\":%.3f,"
                        + "\"gpu\":\"%s\",\"driver\":\"%s\",\"width\":%d,\"height\":%d,"
                        + "\"warmupS\":%d,\"chunks\":%d,\"focused\":%b,\"paused\":%b}",
                label,
                backend,
                Nvidium.IS_ENABLED,
                rd,
                t.length,
                total / NS,
                avgFps,
                avgMs,
                p50 / 1e6,
                p99 / 1e6,
                p999 / 1e6,
                1e9 / p99,
                stddevMs,
                info.name().replace('"', '\''),
                info.driverInfo().replace('"', '\''),
                mc.getWindow().getWidth(),
                mc.getWindow().getHeight(),
                warmupTookNs / NS,
                lastChunkCount,
                mc.isWindowActive(),
                mc.isPaused());

        Nvidium.LOGGER.info("[bench] RESULT {}", json);
        try {
            Path out = mc.gameDirectory.toPath().resolve("bench-results.jsonl");
            Files.writeString(
                    out, json + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            Nvidium.LOGGER.error("[bench] failed to write results", ex);
        }
    }

    private static double pct(long[] sorted, double q) {
        int i = (int) Math.min(sorted.length - 1, Math.round(q * (sorted.length - 1)));
        return sorted[i];
    }
}
