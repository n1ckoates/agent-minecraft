package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/** Camera, view, target, pack and block observations. Call only on the game thread. */
final class WorldView {
    private WorldView() {}

    // Camera and per-entity view state

    /** Renderer-facing view state captured once per snapshot and reused for every entity. */
    record View(
            Camera camera,
            Frustum frustum,
            Matrix4f viewProjection,
            Vec3 origin,
            float partialTick) {
        static View of(Minecraft mc) {
            Camera camera = mc.gameRenderer == null ? null : mc.gameRenderer.mainCamera();
            if (camera == null || !camera.isInitialized()) return null;
            Frustum frustum = null;
            try {
                frustum = camera.getCullFrustum();
            } catch (RuntimeException notPrepared) {
                // Before the first world frame there is nothing to cull against.
            }
            Matrix4f matrix = camera.getViewRotationProjectionMatrix(new Matrix4f());
            float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
            return new View(camera, frustum, matrix, camera.position(), partial);
        }
    }

    /** How the frame is drawn. Position and angles appear only for a detached camera. */
    @SuppressWarnings("ReferenceEquality") // Entity.equals only compares network IDs.
    static JsonElement camera(Minecraft mc, View view) {
        if (view == null) return JsonNull.INSTANCE;
        Camera camera = view.camera();
        JsonObject out = new JsonObject();
        out.addProperty("perspective", mc.options.getCameraType().name().toLowerCase(Locale.ROOT));
        out.add("fov", Snapshot.number(camera.getFov()));
        if (camera.isDetached()) {
            out.add("position", Snapshot.position(camera.position()));
            out.add("yaw", Snapshot.number(Mth.wrapDegrees(camera.yRot())));
            out.add("pitch", Snapshot.number(camera.xRot()));
        }
        Entity entity = camera.entity();
        if (entity != null && entity != mc.player)
            out.addProperty("spectating", Refs.entity(mc, entity));
        JsonArray effects = Snapshot.postEffects(mc);
        if (!effects.isEmpty()) out.add("postEffects", effects);
        return out;
    }

    /** Whether the renderer would draw the entity this frame, or null before the first frame. */
    static Boolean inFrustum(Minecraft mc, Entity entity, View view) {
        if (view == null || view.frustum() == null) return null;
        try {
            return mc.getEntityRenderDispatcher()
                    .shouldRender(
                            entity,
                            view.frustum(),
                            view.origin().x,
                            view.origin().y,
                            view.origin().z,
                            view.partialTick());
        } catch (RuntimeException failed) {
            return view.frustum().isVisible(entity.getBoundingBox());
        }
    }

    /** Line of sight from the player's eyes and not hidden by invisibility. */
    static boolean visible(Entity entity, LocalPlayer player) {
        return player.hasLineOfSight(entity) && !entity.isInvisibleTo(player);
    }

    /**
     * The entity centre on the last frame, normalised with the origin top-left, when the renderer
     * draws the entity and the centre falls inside the frame. Otherwise null.
     */
    static JsonObject onScreen(Minecraft mc, Entity entity, View view) {
        if (!Boolean.TRUE.equals(inFrustum(mc, entity, view))) return null;
        double[] p = project(view, entity.getBoundingBox().getCenter());
        if (p == null || p[0] < 0 || p[0] > 1 || p[1] < 0 || p[1] > 1) return null;
        JsonObject out = new JsonObject();
        out.add("x", Snapshot.number(p[0], 4));
        out.add("y", Snapshot.number(p[1], 4));
        return out;
    }

    /** Every view fact {@code inspect} reports for an entity. */
    @SuppressWarnings("ReferenceEquality") // Entity.equals only compares network IDs.
    static void entityDetail(
            JsonObject out, Minecraft mc, Entity entity, LocalPlayer player, View view) {
        boolean lineOfSight = player.hasLineOfSight(entity);
        boolean hiddenByInvisibility = entity.isInvisibleTo(player);
        out.addProperty("visible", lineOfSight && !hiddenByInvisibility);
        out.addProperty("lineOfSight", lineOfSight);
        out.addProperty("invisibleToPlayer", hiddenByInvisibility);
        out.addProperty("invisible", entity.isInvisible());
        out.addProperty("glowing", entity.isCurrentlyGlowing());
        out.addProperty("targeted", entity == mc.crosshairPickEntity);
        PlayerTeam team = entity.getTeam();
        if (team != null) out.addProperty("team", team.getName());
        Boolean framed = inFrustum(mc, entity, view);
        if (framed != null) out.addProperty("inFrustum", framed);
        double[] p = view == null ? null : project(view, entity.getBoundingBox().getCenter());
        if (p != null) {
            JsonObject screen = new JsonObject();
            screen.add("x", Snapshot.number(p[0], 4));
            screen.add("y", Snapshot.number(p[1], 4));
            screen.addProperty("onScreen", p[0] >= 0 && p[0] <= 1 && p[1] >= 0 && p[1] <= 1);
            out.add("screen", screen);
        }
    }

    /**
     * Normalised position of a world point on the last frame, origin top-left, or null behind the
     * camera. Ignores view bobbing and hurt shake. Values outside 0..1 are off screen.
     */
    static double[] project(View view, Vec3 point) {
        Vec3 rel = point.subtract(view.origin());
        Vector4f clip =
                view.viewProjection()
                        .transform(new Vector4f((float) rel.x, (float) rel.y, (float) rel.z, 1));
        if (!(clip.w > 1e-4f)) return null;
        return new double[] {(clip.x / clip.w + 1) / 2, (1 - clip.y / clip.w) / 2};
    }

    // Crosshair target

    /** The block or entity under the crosshair, by ref, or null for a miss. */
    static JsonElement target(Minecraft mc) {
        HitResult hit = mc.hitResult;
        if (hit == null || mc.level == null || hit.getType() == HitResult.Type.MISS)
            return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        if (hit instanceof BlockHitResult block) {
            BlockPos pos = block.getBlockPos();
            out.addProperty("ref", Refs.block(mc, pos));
            out.addProperty(
                    "block",
                    BuiltInRegistries.BLOCK
                            .getKey(mc.level.getBlockState(pos).getBlock())
                            .toString());
            JsonObject at = new JsonObject();
            at.addProperty("x", pos.getX());
            at.addProperty("y", pos.getY());
            at.addProperty("z", pos.getZ());
            out.add("position", at);
            out.addProperty("face", block.getDirection().getSerializedName());
            if (block.isInside()) out.addProperty("inside", true);
        } else if (hit instanceof EntityHitResult target) {
            out.addProperty("ref", Refs.entity(mc, target.getEntity()));
        } else {
            return JsonNull.INSTANCE;
        }
        if (mc.player != null)
            out.add(
                    "distance",
                    Snapshot.number(mc.player.getEyePosition().distanceTo(hit.getLocation())));
        return out;
    }

    // Resource packs

    /** Selected pack IDs, lowest priority first, and server pack states. */
    static JsonObject packs(Minecraft mc) {
        JsonObject out = new JsonObject();
        JsonArray selected = new JsonArray();
        PackRepository repository = mc.getResourcePackRepository();
        if (repository != null)
            for (Pack pack : repository.getSelectedPacks()) selected.add(pack.getId());
        out.add("selected", selected);
        JsonArray server = new JsonArray();
        JsonElement state = serverPacks(mc);
        if (state.isJsonObject())
            for (JsonElement e : state.getAsJsonObject().getAsJsonArray("entries")) {
                JsonObject pack = e.getAsJsonObject().deepCopy();
                pack.remove("hash");
                server.add(pack);
            }
        out.add("server", server);
        return out;
    }

    // Joins can briefly look ready between receiving a server pack and the reload overlay.
    static boolean packLoading(Minecraft mc) {
        JsonElement server = serverPacks(mc);
        if (!server.isJsonObject()) return false;
        for (JsonElement e : server.getAsJsonObject().getAsJsonArray("entries")) {
            var pack = e.getAsJsonObject();
            if (!pack.has("removalReason")
                    && pack.has("activationStatus")
                    && pack.has("promptAccepted")
                    && pack.get("promptAccepted").getAsBoolean()
                    && !pack.get("activationStatus").getAsString().equals("active")) return true;
        }
        return false;
    }

    /** Per-pack download and activation state for server-pushed packs, read from private fields. */
    static JsonElement serverPacks(Minecraft mc) {
        Object manager = Access.PACK_MANAGER.get(mc.getDownloadedPackSource());
        if (manager == null) return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        if (Access.PACK_PROMPT.get(manager) instanceof Enum<?> status)
            out.addProperty("prompt", status.name().toLowerCase(Locale.ROOT));
        JsonArray entries = new JsonArray();
        for (Object pack : (List<?>) Access.PACK_LIST.get(manager)) {
            JsonObject entry = new JsonObject();
            for (var field : Access.PACK_FIELDS) {
                // Null is genuine state, such as a pack that has not been removed.
                Object value = field.get(pack);
                if (value == null) continue;
                if (value instanceof Enum<?> e)
                    entry.addProperty(field.name(), e.name().toLowerCase(Locale.ROOT));
                else if (value instanceof Boolean b) entry.addProperty(field.name(), b);
                else entry.addProperty(field.name(), value.toString());
            }
            entries.add(entry);
        }
        out.add("entries", entries);
        return out;
    }

    // Blocks

    /**
     * One block as the client knows it. {@code status} is loaded, or explains why not for a missing
     * world, an unloaded chunk or a position outside the build height, so air is never confused
     * with unknown.
     */
    static JsonObject block(Minecraft mc, int x, int y, int z) {
        JsonObject out = new JsonObject();
        out.addProperty("x", x);
        out.addProperty("y", y);
        out.addProperty("z", z);
        ClientLevel level = mc.level;
        if (level == null) {
            out.addProperty("status", "no_world");
            return out;
        }
        if (level.isOutsideBuildHeight(y)) {
            out.addProperty("status", "outside_build_height");
            return out;
        }
        if (!level.getChunkSource().hasChunk(x >> 4, z >> 4)) {
            out.addProperty("status", "unloaded");
            return out;
        }
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = level.getBlockState(pos);
        out.addProperty("status", "loaded");
        out.addProperty("id", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        if (!state.getProperties().isEmpty()) {
            JsonObject properties = new JsonObject();
            for (Property<?> property : state.getProperties())
                properties.addProperty(property.getName(), valueName(state, property));
            out.add("state", properties);
        }
        FluidState fluid = state.getFluidState();
        if (!fluid.isEmpty()) {
            out.addProperty("fluid", BuiltInRegistries.FLUID.getKey(fluid.getType()).toString());
        }
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (blockEntity != null) {
            out.addProperty(
                    "blockEntity",
                    String.valueOf(
                            BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(blockEntity.getType())));
        }
        JsonObject light = new JsonObject();
        light.addProperty("block", level.getBrightness(LightLayer.BLOCK, pos));
        light.addProperty("sky", level.getBrightness(LightLayer.SKY, pos));
        out.add("light", light);
        return out;
    }

    private static <T extends Comparable<T>> String valueName(
            BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    // Aiming

    /** Aims at {@code point}, or at the centre of the entity with network ID or UUID {@code id}. */
    @SuppressWarnings("ReferenceEquality") // Entity.equals only compares network IDs.
    static void lookAt(Minecraft mc, Vec3 point, String id) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null)
            throw new IllegalStateException("No player in a world");
        Vec3 target = point;
        if (target == null) {
            Entity found = findEntity(mc.level, id);
            if (found == null) throw new IllegalArgumentException("No tracked entity " + id);
            if (found == player) throw new IllegalArgumentException("Cannot look at yourself");
            target = found.getBoundingBox().getCenter();
        }
        Vec3 eye = player.getEyePosition();
        double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        if (horizontal < 1e-6 && Math.abs(dy) < 1e-6)
            throw new IllegalArgumentException("Target is at the eye position");
        float yaw = Mth.wrapDegrees((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90));
        float pitch = Math.clamp((float) -Math.toDegrees(Math.atan2(dy, horizontal)), -90f, 90f);
        player.setYRot(yaw);
        player.setXRot(pitch);
    }

    /** Integer network id, or a UUID among tracked entities. */
    private static Entity findEntity(ClientLevel level, String id) {
        try {
            return level.getEntity(Integer.parseInt(id));
        } catch (NumberFormatException notInteger) {
            UUID uuid;
            try {
                uuid = UUID.fromString(id);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Expected an entity id or UUID: " + id);
            }
            for (Entity entity : level.entitiesForRendering()) {
                if (entity != null && uuid.equals(entity.getUUID())) return entity;
            }
            return null;
        }
    }
}
