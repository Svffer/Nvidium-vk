"""Offline check of nvidium's Vulkan shaders with glslc.

Resolves `#import <ns:path>` and Mojang's `#include <ns:path>` the way GlslPreprocessor does, injects
the defines ShaderLoader would add for a given configuration, and compiles every entry point under
assets/nvidium/shaders/vk with glslc for Vulkan 1.2 / SPIR-V 1.5; the terrain fragment shader once per
layer mode. Needs the jars Gradle puts under build/ (`./gradlew createMinecraftArtifacts extractSodium`).
Exit status 1 if anything fails.

Usage: python3 -I bench/compile-vk-shaders.py [-D DEFINE ...] [--keep DIR] [--sodium JAR] [--minecraft JAR]
Default defines mirror NvidiumConfig defaults: RENDER_FOG, CULL_DEGENERATE_TRIANGLES,
TRANSLUCENCY_SORTING_SODIUM, USE_NV_FRAGMENT_SHADER_BARYCENTRIC, TEXTURE_MAX_SCALE.
"""

import argparse
import glob
import os
import re
import subprocess
import sys
import tempfile
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "src", "main", "resources", "assets")
VK_DIR = os.path.join(ASSETS, "nvidium", "shaders", "vk")

STAGES = {".task": "task", ".mesh": "mesh", ".frag": "frag", ".comp": "comp"}
DEFAULT_DEFINES = [
    "RENDER_FOG",
    "CULL_DEGENERATE_TRIANGLES",
    "TRANSLUCENCY_SORTING_SODIUM",
    "USE_NV_FRAGMENT_SHADER_BARYCENTRIC",
    "TEXTURE_MAX_SCALE=32768",
    "RENDERPEARL_DEPTH_IS_ZERO_TO_ONE",
]
# ShaderLoader, per TerrainVariant
OIT_DEFINES = [
    "TRANSLUCENT_PASS",
    "ALPHA_CUTOUT=0.01",
    "OIT",
    "OIT_TRANSMITTANCE_TARGET_COUNT=2",
    "OIT_NUMBER_OF_DEPTH_BINS=8",
]
LAYER_MODES = {
    "OPAQUE": ["ALPHA_CUTOUT=0.5"],
    "TRANSLUCENT": ["TRANSLUCENT_PASS", "ALPHA_CUTOUT=0.01"],
    "OIT_DEPTH_BOUNDS": [*OIT_DEFINES, "OIT_DEPTH_BOUNDS", "OIT_ALPHA_ONLY"],
    "OIT_TRANSMITTANCE": [*OIT_DEFINES, "OIT_TRANSMITTANCE", "OIT_ALPHA_ONLY"],
    "OIT_ACCUMULATE": [*OIT_DEFINES, "OIT_ACCUMULATE"],
}
FOG_TEXTURES = ["IMPROVED_FOG", "CLOUDS_IN_FOG"]
LAYER_MODES |= {
    "OPAQUE sky": [*LAYER_MODES["OPAQUE"], "IMPROVED_FOG"],
    "OPAQUE clouds": [*LAYER_MODES["OPAQUE"], *FOG_TEXTURES],
    "TRANSLUCENT mask": [*LAYER_MODES["TRANSLUCENT"], *FOG_TEXTURES, "CHECK_WATER_MASK"],
    "OIT_TRANSMITTANCE mask": [*LAYER_MODES["OIT_TRANSMITTANCE"], "CHECK_WATER_MASK"],
    "OIT_ACCUMULATE mask": [*LAYER_MODES["OIT_ACCUMULATE"], *FOG_TEXTURES, "CHECK_WATER_MASK"],
}
# TextureSlot.MOJANG_SAMPLERS
MOJANG_SAMPLERS = {
    "DepthBoundsSampler": 3,
    "Bins0": 4,
    "Bins1": 5,
    "WaterMaskSampler": 6,
    "SkySampler": 7,
    "CloudsSampler": 8,
    "CloudsDepthSampler": 9,
}
IMPORT_RE = re.compile(r"^[ \t]*#(import|include)[ \t]*<([a-z0-9_.-]+):([^>]+)>[ \t]*$", re.M)
SUBPASS_INPUT_RE = re.compile(
    r"layout\s*\(\s*input_attachment_index\s*=\s*(\d+)\s*\)\s*uniform\s+subpassInput\s+(\w+)\s*;"
)
SAMPLER_RE = re.compile(r"^([ \t]*)uniform sampler2D (\w+);", re.M)


def find_jar(explicit, *pattern):
    if explicit:
        return explicit
    jars = sorted(glob.glob(os.path.join(ROOT, "build", *pattern)))
    return jars[0] if jars else None


def resolve(ns, path, jars):
    if (ns, path) == ("minecraft", "include/projection.glsl"):
        ns, path = "nvidium", "projection.glsl"
    if ns == "nvidium":
        with open(os.path.join(ASSETS, "nvidium", "shaders", path), encoding="utf-8") as f:
            return f.read()
    if jars.get(ns):
        with zipfile.ZipFile(jars[ns]) as z:
            return z.read(f"assets/{ns}/shaders/{path}").decode("utf-8")
    raise FileNotFoundError(f"{ns}:{path}")


def resolve_imports(source, jars, depth=0):
    if depth > 16:
        raise RecursionError("import depth")

    def sub(m):
        path = "include/" + m.group(3) if m.group(1) == "include" else m.group(3)
        return resolve_imports(resolve(m.group(2), path, jars), jars, depth + 1)

    return IMPORT_RE.sub(sub, source)


def preprocess(source, jars):
    def bind(m):
        slot = MOJANG_SAMPLERS.get(m.group(2))
        return m.group(0) if slot is None else f"{m.group(1)}layout(binding = {slot}) uniform sampler2D {m.group(2)};"

    def bind_input(m):
        slot = MOJANG_SAMPLERS.get(m.group(2))
        if slot is None:
            return m.group(0)
        return f"layout(input_attachment_index = {m.group(1)}, binding = {slot}) uniform subpassInput {m.group(2)};"

    source = resolve_imports(source, jars)
    source = SUBPASS_INPUT_RE.sub(bind_input, source)
    source = source.replace(", 0.0001)), 0, 4.0)", ", 0.0001)), 0.0, 4.0)")
    return SAMPLER_RE.sub(bind, source)


def inject_defines(source, defines):
    # Like GlslPreprocessor.injectDefines: after the #version line.
    lines = source.split("\n")
    out = []
    injected = False
    for line in lines:
        out.append(line)
        if not injected and line.strip().startswith("#version"):
            for d in defines:
                name, _, value = d.partition("=")
                out.append(f"#define {name} {value}".rstrip())
            injected = True
    return "\n".join(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-D", dest="defines", action="append", default=None)
    ap.add_argument("--keep", help="directory to keep the preprocessed sources and SPIR-V in")
    ap.add_argument("--sodium", help="Sodium mod jar for sodium: imports")
    ap.add_argument("--minecraft", help="Minecraft jar for minecraft: imports")
    args = ap.parse_args()
    defines = args.defines if args.defines is not None else DEFAULT_DEFINES
    jars = {
        "sodium": find_jar(args.sodium, "sodium", "*.jar"),
        "minecraft": find_jar(args.minecraft, "moddev", "artifacts", "minecraft-patched-*-merged.jar"),
    }

    entries = sorted(
        p for p in glob.glob(os.path.join(VK_DIR, "**", "*"), recursive=True) if os.path.splitext(p)[1] in STAGES
    )
    if not entries:
        print(f"no shader entry points under {VK_DIR}", file=sys.stderr)
        return 1

    outdir = args.keep or tempfile.mkdtemp(prefix="nvidium-vk-shaders-")
    os.makedirs(outdir, exist_ok=True)
    failed = 0
    jobs = []
    for path in entries:
        rel = os.path.relpath(path, VK_DIR)
        modes = LAYER_MODES if rel == os.path.join("terrain", "frag.frag") else ["OPAQUE"]
        jobs += [(path, rel, mode) for mode in modes]
    for path, rel, mode in jobs:
        label = rel if mode == "OPAQUE" else f"{rel} {mode}"
        stage = STAGES[os.path.splitext(path)[1]]
        with open(path, encoding="utf-8") as f:
            src = inject_defines(preprocess(f.read(), jars), defines + LAYER_MODES[mode])
        pre = os.path.join(outdir, label.replace(os.sep, "__").replace(" ", "__") + ".glsl")
        spv = pre[:-5] + ".spv"
        with open(pre, "w", encoding="utf-8") as f:
            f.write(src)
        cmd = [
            "glslc",
            f"-fshader-stage={stage}",
            "--target-env=vulkan1.2",
            "--target-spv=spv1.5",
            "-O",
            "-o",
            spv,
            pre,
        ]
        res = subprocess.run(cmd, capture_output=True, text=True)
        status = "ok  " if res.returncode == 0 else "FAIL"
        print(f"{status} {label}")
        if res.returncode != 0:
            failed += 1
            # Map glslc's line numbers back to the preprocessed file we kept.
            print(res.stderr.replace(pre, f"  [{label} preprocessed: {pre}]").rstrip())
        elif res.stderr.strip():
            print(res.stderr.rstrip())
    print(f"{len(jobs) - failed}/{len(jobs)} compiled; defines: {' '.join(defines)}; output: {outdir}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
