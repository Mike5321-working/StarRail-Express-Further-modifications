package com.habitrain.core.scene.client.replay;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pixel relief for the six outer parts of a replay player's vanilla skin. */
public final class ReplaySkinLayers {
    private static final int SIZE = 64;
    private static final float SURFACE_OFFSET = 0.5f / 16;
    private static final float SIDE_DEPTH = 1.05f / 16;
    private static final int CACHE_LIMIT = 48;
    private static final int[] PACK_PARAMETERS = {
            GL11.GL_PACK_ALIGNMENT, GL11.GL_PACK_ROW_LENGTH, GL11.GL_PACK_SKIP_ROWS, GL11.GL_PACK_SKIP_PIXELS
    };
    private static final Map<SkinKey, CachedSkin> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<SkinKey, CachedSkin> eldest) {
            return size() > CACHE_LIMIT;
        }
    };

    private ReplaySkinLayers() {}

    static void clear() {
        CACHE.clear();
    }

    public static void render(PlayerModel<?> model, ResourceLocation texture, boolean slim,
                              PoseStack stack, VertexConsumer vertices, int light, int overlay, int tint,
                              Runnable renderBaseModel) {
        List<List<Quad>> mesh = mesh(model, texture, slim);
        if (mesh == null) {
            renderBaseModel.run();
            return;
        }

        List<ModelPart> parts = outerParts(model);
        int visibleParts = 0;
        for (int i = 0; i < parts.size(); i++) {
            ModelPart part = parts.get(i);
            if (part.visible && !part.skipDraw && !mesh.get(i).isEmpty()) {
                visibleParts |= 1 << i;
                part.visible = false;
            }
        }
        try {
            renderBaseModel.run();
        } finally {
            for (int i = 0; i < parts.size(); i++) {
                if ((visibleParts & (1 << i)) != 0) parts.get(i).visible = true;
            }
        }
        for (int i = 0; i < parts.size(); i++) {
            if ((visibleParts & (1 << i)) == 0) continue;
            stack.pushPose();
            try {
                parts.get(i).translateAndRotate(stack);
                PoseStack.Pose pose = stack.last();
                for (Quad face : mesh.get(i)) face.render(pose, vertices, light, overlay, tint);
            } finally {
                stack.popPose();
            }
        }
    }

    private static @Nullable List<List<Quad>> mesh(PlayerModel<?> model, ResourceLocation texture, boolean slim) {
        var loaded = Minecraft.getInstance().getTextureManager().getTexture(texture, null);
        if (loaded == null) return null;
        int textureId = loaded.getId();
        SkinKey key = new SkinKey(texture, slim);
        CachedSkin cached = CACHE.get(key);
        if (cached != null && cached.textureId == textureId
                && (cached.mesh != null || System.nanoTime() < cached.retryAt)) {
            return cached.mesh;
        }
        byte[] alpha = readAlpha(textureId);
        List<List<Quad>> mesh = alpha == null ? null : bake(model, alpha);
        CACHE.put(key, new CachedSkin(textureId, mesh, System.nanoTime() + 1_000_000_000L));
        return mesh;
    }

    private static byte @Nullable [] readAlpha(int textureId) {
        int oldTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
        try {
            if (GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH) != SIZE
                    || GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT) != SIZE) {
                return null;
            }
            int packBuffer = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
            int[] packSettings = new int[PACK_PARAMETERS.length];
            try (MemoryStack memory = MemoryStack.stackPush()) {
                var pixels = memory.malloc(SIZE * SIZE * 4);
                for (int i = 0; i < PACK_PARAMETERS.length; i++) {
                    packSettings[i] = GL11.glGetInteger(PACK_PARAMETERS[i]);
                    GL11.glPixelStorei(PACK_PARAMETERS[i], i == 0 ? 1 : 0);
                }
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
                try {
                    GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
                } finally {
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, packBuffer);
                    for (int i = 0; i < PACK_PARAMETERS.length; i++) {
                        GL11.glPixelStorei(PACK_PARAMETERS[i], packSettings[i]);
                    }
                }
                byte[] alpha = new byte[SIZE * SIZE];
                for (int i = 0; i < alpha.length; i++) alpha[i] = pixels.get(4 * i + 3);
                return alpha;
            }
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, oldTexture);
        }
    }

    private static List<ModelPart> outerParts(PlayerModel<?> model) {
        return List.of(model.hat, model.jacket, model.rightSleeve, model.leftSleeve, model.rightPants, model.leftPants);
    }

    static List<List<Quad>> bake(PlayerModel<?> model, byte[] alpha) {
        PoseStack.Pose identity = new PoseStack().last();
        List<List<Quad>> mesh = new ArrayList<>(6);
        for (ModelPart part : outerParts(model)) {
            SurfaceBaker baker = new SurfaceBaker(alpha);
            // Compile each cube in part-local space. Vanilla supplies both the deformation and the UV winding.
            part.visit(new PoseStack(), (pose, path, index, cube) -> cube.compile(identity, baker, 0, 0, 0));
            mesh.add(baker.quads);
        }
        return mesh;
    }

    private record SkinKey(ResourceLocation texture, boolean slim) {}

    private record CachedSkin(int textureId, @Nullable List<List<Quad>> mesh, long retryAt) {}

    record Quad(Vector3f a, Vector3f b, Vector3f c, Vector3f d, Vector3f normal, float u, float v) {
        void render(PoseStack.Pose pose, VertexConsumer vertices, int light, int overlay, int tint) {
            vertex(pose, vertices, a, light, overlay, tint);
            vertex(pose, vertices, b, light, overlay, tint);
            vertex(pose, vertices, c, light, overlay, tint);
            vertex(pose, vertices, d, light, overlay, tint);
        }

        private void vertex(PoseStack.Pose pose, VertexConsumer vertices, Vector3f p, int light, int overlay, int tint) {
            vertices.addVertex(pose, p).setColor(tint).setUv(u, v).setOverlay(overlay).setLight(light)
                    .setNormal(pose, normal.x, normal.y, normal.z);
        }
    }

    private static final class SurfaceBaker implements VertexConsumer {
        final List<Quad> quads = new ArrayList<>();
        private final byte[] alpha;
        private final Vector3f[] corners = new Vector3f[4];
        private final int[] u = new int[4];
        private final int[] v = new int[4];
        private int received;

        SurfaceBaker(byte[] alpha) {
            this.alpha = alpha;
        }

        @Override
        public void addVertex(float x, float y, float z, int color, float u, float v,
                              int overlay, int light, float nx, float ny, float nz) {
            corners[received] = new Vector3f(x, y, z);
            this.u[received] = Math.round(u * SIZE);
            this.v[received] = Math.round(v * SIZE);
            if (++received == 4) {
                received = 0;
                bakeSurface(new Vector3f(nx, ny, nz));
            }
        }

        private void bakeSurface(Vector3f normal) {
            int minU = Math.min(Math.min(u[0], u[1]), Math.min(u[2], u[3]));
            int maxU = Math.max(Math.max(u[0], u[1]), Math.max(u[2], u[3]));
            int minV = Math.min(Math.min(v[0], v[1]), Math.min(v[2], v[3]));
            int maxV = Math.max(Math.max(v[0], v[1]), Math.max(v[2], v[3]));
            if (minU < 0 || minV < 0 || maxU > SIZE || maxV > SIZE || minU == maxU || minV == maxV) return;
            Vector3f origin = null, right = null, bottom = null;
            for (int i = 0; i < 4; i++) {
                if (u[i] == minU && v[i] == minV) origin = corners[i];
                if (u[i] == maxU && v[i] == minV) right = corners[i];
                if (u[i] == minU && v[i] == maxV) bottom = corners[i];
            }
            if (origin == null || right == null || bottom == null) return;
            Vector3f stepU = new Vector3f(right).sub(origin).div(maxU - minU);
            Vector3f stepV = new Vector3f(bottom).sub(origin).div(maxV - minV);
            int[] offsetU = new int[4];
            int[] offsetV = new int[4];
            for (int i = 0; i < 4; i++) {
                offsetU[i] = u[i] == minU ? 0 : 1;
                offsetV[i] = v[i] == minV ? 0 : 1;
            }
            Vector3f rightNormal = new Vector3f(stepU).normalize();
            Vector3f downNormal = new Vector3f(stepV).normalize();
            Vector3f[] front = new Vector3f[4];
            for (int y = minV; y < maxV; y++) {
                for (int x = minU; x < maxU; x++) {
                    if (alpha[y * SIZE + x] == 0) continue;
                    for (int i = 0; i < 4; i++) {
                        front[i] = new Vector3f(origin).fma(x - minU + offsetU[i], stepU)
                                .fma(y - minV + offsetV[i], stepV).fma(SURFACE_OFFSET, normal);
                    }
                    // Sample at the pixel center on every face, including its exposed sides.
                    float sampleU = (x + 0.5f) / SIZE;
                    float sampleV = (y + 0.5f) / SIZE;
                    quads.add(new Quad(front[0], front[1], front[2], front[3], normal, sampleU, sampleV));
                    for (int i = 0; i < 4; i++) {
                        int next = (i + 1) % 4;
                        int du = offsetU[i] + offsetU[next] - 1;
                        int dv = offsetV[i] + offsetV[next] - 1;
                        int nearU = x + du, nearV = y + dv;
                        if (nearU >= minU && nearU < maxU && nearV >= minV && nearV < maxV
                                && alpha[nearV * SIZE + nearU] != 0) continue;
                        Vector3f sideNormal = new Vector3f(rightNormal).mul(du).fma(dv, downNormal);
                        quads.add(new Quad(front[next], front[i], new Vector3f(front[i]).fma(-SIDE_DEPTH, normal),
                                new Vector3f(front[next]).fma(-SIDE_DEPTH, normal), sideNormal, sampleU, sampleV));
                    }
                }
            }
        }

        // ModelPart.Cube.compile supplies complete vertices through the overload above.
        @Override public VertexConsumer addVertex(float x, float y, float z) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv(float u, float v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv1(int u, int v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv2(int u, int v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setNormal(float x, float y, float z) { throw new UnsupportedOperationException(); }
    }
}
