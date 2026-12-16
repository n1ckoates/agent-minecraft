package com.nickoates.agentminecraft.preview;

import java.util.List;
import java.util.Map;

/**
 * Shared block geometry in world units. Quad axes and state flags follow the original preview
 * baker.
 */
public record Baked(List<Texture> textures, List<List<Quad>> models, Map<String, State> states) {
    public record V(float x, float y, float z) {
        public float at(int i) {
            return i == 0 ? x : i == 1 ? y : z;
        }

        public V add(V b) {
            return new V(x + b.x, y + b.y, z + b.z);
        }

        public V sub(V b) {
            return new V(x - b.x, y - b.y, z - b.z);
        }

        public V mul(float s) {
            return new V(x * s, y * s, z * s);
        }

        public V mul(V b) {
            return new V(x * b.x, y * b.y, z * b.z);
        }

        public float dot(V b) {
            return x * b.x + y * b.y + z * b.z;
        }

        public V norm() {
            return mul(1f / (float) Math.sqrt(dot(this)));
        }
    }

    public record Texture(int w, int h, boolean partial, byte[] rgba) {}

    public record Quad(
            V p,
            V eu,
            V ev,
            V n,
            float u,
            float v,
            float uu,
            float uv,
            float vu,
            float vv,
            V tint,
            float shade,
            int tex,
            int cull,
            int glow,
            int ao,
            int fluid,
            int facing) {}

    public record Choice(int weight, int model) {}

    public record State(
            int name,
            int opaque,
            int block,
            int dims,
            int same,
            int emit,
            int fluid,
            int open,
            int full,
            List<List<Choice>> parts) {}
}
