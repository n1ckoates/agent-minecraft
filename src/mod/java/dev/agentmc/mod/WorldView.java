package dev.agentmc.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.components.PlayerTabOverlay;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.resources.server.DownloadedPackSource;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;

import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Camera, view, TAB, pack and block observations. Call only on the game thread. */
final class WorldView {
    private static final Method TAB_PLAYERS =
            Snapshot.method(PlayerTabOverlay.class, "getPlayerInfos");
    private static final Field TAB_HEADER = Snapshot.field(PlayerTabOverlay.class, "header");
    private static final Field TAB_FOOTER = Snapshot.field(PlayerTabOverlay.class, "footer");
    private static final Field TAB_VISIBLE = Snapshot.field(PlayerTabOverlay.class, "visible");
    private static final Field PACK_MANAGER = Snapshot.field(DownloadedPackSource.class, "manager");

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

    static JsonElement camera(Minecraft mc, View view) {
        if (view == null) return JsonNull.INSTANCE;
        Camera camera = view.camera();
        JsonObject out = new JsonObject();
        out.add("position", Snapshot.position(camera.position()));
        out.add("yaw", Snapshot.number(Mth.wrapDegrees(camera.yRot())));
        out.add("pitch", Snapshot.number(camera.xRot()));
        out.addProperty("perspective", mc.options.getCameraType().name().toLowerCase(Locale.ROOT));
        out.addProperty("detached", camera.isDetached());
        out.add("fov", Snapshot.number(camera.getFov()));
        Entity entity = camera.entity();
        if (entity != null) {
            out.addProperty("entityId", entity.getId());
            out.addProperty(
                    "entityType",
                    BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
            if (entity != mc.player) out.addProperty("spectating", true);
        }
        out.addProperty("frustumReady", view.frustum() != null);
        return out;
    }

    /** View fields for one entity. Raycasts and projection only; no rendering is triggered. */
    static void entityView(
            JsonObject out, Minecraft mc, Entity entity, LocalPlayer player, View view) {
        boolean lineOfSight = player.hasLineOfSight(entity);
        boolean hiddenByInvisibility = entity.isInvisibleTo(player);
        out.addProperty("visible", lineOfSight && !hiddenByInvisibility);
        out.addProperty("lineOfSight", lineOfSight);
        out.addProperty("invisibleToPlayer", hiddenByInvisibility);
        if (entity.isCurrentlyGlowing()) out.addProperty("glowing", true);
        if (entity == mc.crosshairPickEntity) out.addProperty("crosshair", true);
        PlayerTeam team = entity.getTeam();
        if (team != null) out.addProperty("team", team.getName());
        if (view == null) return;
        if (view.frustum() != null) {
            boolean inFrustum;
            try {
                inFrustum =
                        mc.getEntityRenderDispatcher()
                                .shouldRender(
                                        entity,
                                        view.frustum(),
                                        view.origin().x,
                                        view.origin().y,
                                        view.origin().z,
                                        view.partialTick());
            } catch (RuntimeException failed) {
                inFrustum = view.frustum().isVisible(entity.getBoundingBox());
            }
            out.addProperty("inFrustum", inFrustum);
        }
        JsonObject screen = project(view, entity.getBoundingBox().getCenter());
        if (screen != null) out.add("screen", screen);
    }

    /**
     * Normalised position of a world point on the last frame, origin top-left, or null behind the
     * camera. Ignores view bobbing and hurt shake. Values outside 0..1 are off screen.
     */
    static JsonObject project(View view, Vec3 point) {
        Vec3 rel = point.subtract(view.origin());
        Vector4f clip =
                view.viewProjection()
                        .transform(new Vector4f((float) rel.x, (float) rel.y, (float) rel.z, 1));
        if (!(clip.w > 1e-4f)) return null;
        double x = (clip.x / clip.w + 1) / 2, y = (1 - clip.y / clip.w) / 2;
        JsonObject out = new JsonObject();
        out.add("x", Snapshot.number(x, 4));
        out.add("y", Snapshot.number(y, 4));
        out.addProperty("onScreen", x >= 0 && x <= 1 && y >= 0 && y <= 1);
        return out;
    }

    // Crosshair

    static JsonElement crosshair(Minecraft mc) {
        HitResult hit = mc.hitResult;
        if (hit == null || mc.level == null) return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        out.addProperty("type", hit.getType().name().toLowerCase(Locale.ROOT));
        out.add("location", Snapshot.position(hit.getLocation()));
        if (mc.player != null) {
            out.add(
                    "distance",
                    Snapshot.number(mc.player.getEyePosition().distanceTo(hit.getLocation())));
        }
        if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = block.getBlockPos();
            out.add("block", block(mc, pos.getX(), pos.getY(), pos.getZ()));
            out.addProperty("face", block.getDirection().getSerializedName());
            if (block.isInside()) out.addProperty("inside", true);
        } else if (hit instanceof EntityHitResult target) {
            out.add("entity", entityRef(target.getEntity()));
        }
        return out;
    }

    static JsonObject entityRef(Entity entity) {
        JsonObject out = new JsonObject();
        out.addProperty("id", entity.getId());
        out.addProperty("uuid", entity.getStringUUID());
        out.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
        Snapshot.string(out, "name", Snapshot.text(entity.getName()));
        return out;
    }

    // TAB list

    static JsonElement tabList(Minecraft mc, Hud hud) {
        ClientPacketListener connection = mc.getConnection();
        if (connection == null || hud == null) return JsonNull.INSTANCE;
        PlayerTabOverlay overlay = hud.getTabList();
        JsonObject out = new JsonObject();
        if (Snapshot.read(TAB_VISIBLE, overlay) instanceof Boolean open)
            out.addProperty("open", open);
        Snapshot.string(out, "header", Snapshot.longText(Snapshot.read(TAB_HEADER, overlay)));
        Snapshot.string(out, "footer", Snapshot.longText(Snapshot.read(TAB_FOOTER, overlay)));

        List<PlayerInfo> players = displayOrder(overlay);
        boolean ordered = players != null;
        if (players == null) players = new ArrayList<>(connection.getListedOnlinePlayers());
        out.addProperty("ordered", ordered);

        Scoreboard scoreboard = mc.level == null ? null : mc.level.getScoreboard();
        Objective objective =
                scoreboard == null ? null : scoreboard.getDisplayObjective(DisplaySlot.LIST);
        if (objective != null) {
            JsonObject value = new JsonObject();
            value.addProperty("name", objective.getName());
            Snapshot.string(value, "displayName", Snapshot.text(objective.getDisplayName()));
            out.add("objective", value);
        }

        JsonArray entries = new JsonArray();
        for (PlayerInfo info : players) {
            JsonObject entry = new JsonObject();
            Snapshot.string(entry, "name", info.getProfile().name());
            entry.addProperty("uuid", info.getProfile().id().toString());
            Snapshot.string(entry, "display", Snapshot.text(overlay.getNameForDisplay(info)));
            if (info.getGameMode() != null)
                entry.addProperty("gameMode", info.getGameMode().getName());
            entry.addProperty("latency", info.getLatency());
            if (info.getTabListOrder() != 0) entry.addProperty("order", info.getTabListOrder());
            PlayerTeam team = info.getTeam();
            if (team != null) entry.addProperty("team", team.getName());
            if (objective != null) {
                ReadOnlyScoreInfo score =
                        scoreboard.getPlayerScoreInfo(
                                ScoreHolder.fromGameProfile(info.getProfile()), objective);
                if (score != null) entry.addProperty("score", score.value());
            }
            entries.add(entry);
        }
        out.add("entries", entries);
        return out;
    }

    /** The overlay's own sorted and capped list, or null if this client build moved it. */
    @SuppressWarnings("unchecked")
    private static List<PlayerInfo> displayOrder(PlayerTabOverlay overlay) {
        if (TAB_PLAYERS == null) return null;
        try {
            return (List<PlayerInfo>) TAB_PLAYERS.invoke(overlay);
        } catch (ReflectiveOperationException | RuntimeException failed) {
            return null;
        }
    }

    // Resource packs

    static JsonObject packs(Minecraft mc) {
        JsonObject out = new JsonObject();
        out.addProperty("reloading", mc.gui != null && mc.gui.overlay() instanceof LoadingOverlay);
        JsonArray selected = new JsonArray();
        PackRepository repository = mc.getResourcePackRepository();
        if (repository != null) {
            // Lowest priority first, as the game stacks them.
            for (Pack pack : repository.getSelectedPacks()) {
                JsonObject value = new JsonObject();
                value.addProperty("id", pack.getId());
                Snapshot.string(value, "title", Snapshot.text(pack.getTitle()));
                if (pack.isRequired()) value.addProperty("required", true);
                selected.add(value);
            }
        }
        out.add("selected", selected);
        out.add("server", serverPacks(mc));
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
    private static JsonElement serverPacks(Minecraft mc) {
        Object manager = Snapshot.read(PACK_MANAGER, mc.getDownloadedPackSource());
        if (manager == null) return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        Object prompt =
                Snapshot.read(Snapshot.field(manager.getClass(), "packPromptStatus"), manager);
        if (prompt instanceof Enum<?> status)
            out.addProperty("prompt", status.name().toLowerCase(Locale.ROOT));
        JsonArray entries = new JsonArray();
        if (Snapshot.read(Snapshot.field(manager.getClass(), "packs"), manager)
                instanceof List<?> packs) {
            for (Object pack : packs) {
                JsonObject entry = new JsonObject();
                Class<?> type = pack.getClass();
                for (String name :
                        new String[] {
                            "id",
                            "hash",
                            "downloadStatus",
                            "activationStatus",
                            "removalReason",
                            "promptAccepted"
                        }) {
                    Object value = Snapshot.read(Snapshot.field(type, name), pack);
                    if (value == null) continue;
                    if (value instanceof Enum<?> e)
                        entry.addProperty(name, e.name().toLowerCase(Locale.ROOT));
                    else if (value instanceof Boolean b) entry.addProperty(name, b);
                    else entry.addProperty(name, value.toString());
                }
                entries.add(entry);
            }
        }
        out.add("entries", entries);
        return out;
    }

    // Blocks

    static JsonObject block(Minecraft mc, int x, int y, int z) {
        JsonObject out = new JsonObject();
        out.addProperty("x", x);
        out.addProperty("y", y);
        out.addProperty("z", z);
        ClientLevel level = mc.level;
        if (level == null) {
            out.addProperty("loaded", false);
            out.addProperty("status", "no_world");
            return out;
        }
        if (level.isOutsideBuildHeight(y)) {
            out.addProperty("loaded", false);
            out.addProperty("status", "outside_build_height");
            return out;
        }
        if (!level.getChunkSource().hasChunk(x >> 4, z >> 4)) {
            out.addProperty("loaded", false);
            out.addProperty("status", "unloaded");
            return out;
        }
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = level.getBlockState(pos);
        out.addProperty("loaded", true);
        out.addProperty("status", "loaded");
        out.addProperty("id", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        out.addProperty("blockState", BlockStateParser.serialize(state));
        JsonObject properties = new JsonObject();
        for (Property<?> property : state.getProperties())
            properties.addProperty(property.getName(), valueName(state, property));
        out.add("state", properties);
        if (state.isAir()) out.addProperty("air", true);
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
        return out;
    }

    private static <T extends Comparable<T>> String valueName(
            BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    // Aiming

    static void lookAt(Minecraft mc, String[] args) {
        String usage = "Expected look-at X Y Z or look-at entity ID";
        if (args == null || args.length < 2 || !"look-at".equals(args[0]))
            throw new IllegalArgumentException(usage);
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null)
            throw new IllegalStateException("No player in a world");
        Vec3 target;
        if (args.length == 4) {
            double x = coordinate(args[1], usage),
                    y = coordinate(args[2], usage),
                    z = coordinate(args[3], usage);
            target = new Vec3(x, y, z);
        } else if (args.length == 3 && args[1].equals("entity")) {
            Entity entity = findEntity(mc.level, args[2]);
            if (entity == null) throw new IllegalArgumentException("No tracked entity " + args[2]);
            if (entity == player) throw new IllegalArgumentException("Cannot look at yourself");
            target = entity.getBoundingBox().getCenter();
        } else {
            throw new IllegalArgumentException(usage);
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

    private static double coordinate(String value, String usage) {
        try {
            double parsed = Double.parseDouble(value);
            if (Double.isFinite(parsed)) return parsed;
        } catch (NumberFormatException ignored) {
            // Fall through to the usage error.
        }
        throw new IllegalArgumentException(usage);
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
