package me.cortex.nvidium.util;

import java.io.IOException;
import java.io.Reader;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import me.cortex.nvidium.backend.TextureSlot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;

/**
 * Turns a shader resource into one self-contained GLSL source. {@code #import <ns:path>} is nvidium's own
 * directive ({@code assets/<ns>/shaders/<path>}); {@code #include <ns:path>} is what Mojang's shaders use
 * among themselves ({@code assets/<ns>/shaders/include/<path>}), so its order-independent transparency
 * functions can be imported as they are. Mirrored offline by {@code bench/compile-vk-shaders.py}.
 */
public final class GlslPreprocessor {
    private GlslPreprocessor() {}

    private static final int MAX_DEPTH = 16;
    private static final Pattern IMPORT =
            Pattern.compile("^[ \\t]*#(import|include)[ \\t]*<([a-z0-9_.-]+):([^>]+)>[ \\t]*$", Pattern.MULTILINE);
    private static final Pattern VERSION = Pattern.compile("^#version.*$", Pattern.MULTILINE);
    private static final Pattern SAMPLER = Pattern.compile("^([ \\t]*)uniform sampler2D (\\w+);", Pattern.MULTILINE);

    private static final Identifier MOJANG_PROJECTION =
            Identifier.fromNamespaceAndPath("minecraft", "include/projection.glsl");
    private static final Identifier NVIDIUM_PROJECTION = Identifier.fromNamespaceAndPath("nvidium", "projection.glsl");

    public static String process(Identifier path, ShaderDefines defines) {
        String source = resolveImports(path, 0);
        source = adaptMojangIncludes(source);
        Matcher version = VERSION.matcher(source);
        if (!version.find()) {
            throw new IllegalStateException("Shader " + path + " has no #version");
        }
        return source.substring(0, version.end())
                + "\n"
                + defines.asSourceDirectives()
                + source.substring(version.end());
    }

    private static String resolveImports(Identifier path, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalStateException("Shader imports nested too deeply at " + path);
        }
        // The projection block has no fixed binding and is not bound for nvidium's draws.
        String source = read(path.equals(MOJANG_PROJECTION) ? NVIDIUM_PROJECTION : path);
        return IMPORT.matcher(source).replaceAll(m -> {
            String target = m.group(1).equals("include") ? "include/" + m.group(3) : m.group(3);
            return Matcher.quoteReplacement(
                    resolveImports(Identifier.fromNamespaceAndPath(m.group(2), target), depth + 1));
        });
    }

    private static String adaptMojangIncludes(String source) {
        // With 64-bit and small integer types enabled, clamp(float, int, float) has more than one overload.
        source = source.replace(", 0.0001)), 0, 4.0)", ", 0.0001)), 0.0, 4.0)");
        return SAMPLER.matcher(source).replaceAll(m -> {
            Integer slot = TextureSlot.MOJANG_SAMPLERS.get(m.group(2));
            return Matcher.quoteReplacement(
                    slot == null
                            ? m.group()
                            : m.group(1) + "layout(binding = " + slot + ") uniform sampler2D " + m.group(2) + ";");
        });
    }

    private static String read(Identifier path) {
        Resource resource = Minecraft.getInstance()
                .getResourceManager()
                .getResource(path.withPrefix("shaders/"))
                .orElseThrow(() -> new IllegalStateException("Failed to find shader " + path));
        try (Reader reader = resource.openAsReader()) {
            return reader.readAllAsString();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read shader " + path, e);
        }
    }
}
