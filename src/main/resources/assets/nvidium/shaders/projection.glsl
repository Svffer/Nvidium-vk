// Stands in for minecraft:include/projection.glsl (see GlslPreprocessor). Mojang's order-independent
// transparency includes only need ProjMat, to turn device depth into view-space depth; nvidium's draws take
// it from the scene block, so it is by construction the matrix their own depth was produced with. Import the
// scene block first.
#ifndef NVIDIUM_PROJECTION_GLSL
#define NVIDIUM_PROJECTION_GLSL

#define ProjMat projectionMatrix

#endif
