package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.components.PlayerTabOverlay;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.network.chat.numbers.StyledFormat;
import net.minecraft.world.BossEvent;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;

/** Text the in-game HUD shows: titles, boss bars, the sidebar and the TAB list. */
final class HudView {
    /** Vanilla draws at most this many sidebar lines. */
    private static final int SIDEBAR_LINES = 15;

    private static final Comparator<PlayerScoreEntry> SIDEBAR_ORDER =
            Comparator.comparingInt(PlayerScoreEntry::value)
                    .reversed()
                    .thenComparing(PlayerScoreEntry::owner, String.CASE_INSENSITIVE_ORDER);

    private HudView() {}

    /** The HUD in a world, or null outside one. Absent parts are omitted. */
    static JsonElement capture(Minecraft mc) {
        Hud hud = mc.gui == null ? null : mc.gui.hud;
        if (hud == null || mc.level == null) return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        if (Access.TITLE_TIME.get(hud) instanceof Integer time
                && time > 0
                && Access.TITLE_TEXT.get(hud) instanceof Component title) {
            out.addProperty("title", Snapshot.text(title));
            if (Access.SUBTITLE.get(hud) instanceof Component subtitle)
                out.addProperty("subtitle", Snapshot.text(subtitle));
        }
        if (Access.ACTION_BAR_TIME.get(hud) instanceof Integer time
                && time > 0
                && Access.ACTION_BAR.get(hud) instanceof Component message) {
            out.addProperty("actionBar", Snapshot.text(message));
        }
        JsonArray bars = bossBars(hud);
        if (!bars.isEmpty()) out.add("bossBars", bars);
        JsonElement sidebar = sidebar(mc);
        if (!sidebar.isJsonNull()) out.add("sidebar", sidebar);
        JsonElement tab = tab(mc, hud);
        if (!tab.isJsonNull()) out.add("tab", tab);
        return out;
    }

    private static JsonArray bossBars(Hud hud) {
        JsonArray out = new JsonArray();
        if (!(Access.BOSS_EVENTS.get(hud.getBossOverlay()) instanceof Map<?, ?> events)) return out;
        for (Object value : events.values()) {
            if (!(value instanceof BossEvent bar)) continue;
            JsonObject row = new JsonObject();
            row.addProperty("name", Snapshot.text(bar.getName()));
            row.add("progress", Snapshot.number(bar.getProgress()));
            row.addProperty("color", bar.getColor().name().toLowerCase(Locale.ROOT));
            out.add(row);
        }
        return out;
    }

    /** The sidebar objective as vanilla draws it, including the player's team colour slot. */
    private static JsonElement sidebar(Minecraft mc) {
        Scoreboard scoreboard = mc.level.getScoreboard();
        Objective objective = null;
        if (mc.player != null) {
            PlayerTeam team = scoreboard.getPlayersTeam(mc.player.getScoreboardName());
            if (team != null && team.getColor().isPresent())
                objective = scoreboard.getDisplayObjective(team.getColor().get().displaySlot());
        }
        if (objective == null) objective = scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (objective == null) return JsonNull.INSTANCE;
        NumberFormat format = objective.numberFormatOrDefault(StyledFormat.SIDEBAR_DEFAULT);
        JsonObject out = new JsonObject();
        out.addProperty("title", Snapshot.text(objective.getDisplayName()));
        JsonArray lines = new JsonArray();
        List<PlayerScoreEntry> entries =
                scoreboard.listPlayerScores(objective).stream()
                        .filter(e -> !e.isHidden())
                        .sorted(SIDEBAR_ORDER)
                        .limit(SIDEBAR_LINES)
                        .toList();
        for (PlayerScoreEntry entry : entries) {
            JsonObject line = new JsonObject();
            line.addProperty(
                    "text",
                    Snapshot.text(
                            PlayerTeam.formatNameForTeam(
                                    scoreboard.getPlayersTeam(entry.owner()), entry.ownerName())));
            String score = Snapshot.text(entry.formatValue(format));
            if (score != null && !score.isEmpty()) line.addProperty("score", score);
            lines.add(line);
        }
        out.add("lines", lines);
        return out;
    }

    /** TAB list contents, in the overlay's order. {@code open} is set while it is drawn. */
    private static JsonElement tab(Minecraft mc, Hud hud) {
        ClientPacketListener connection = mc.getConnection();
        if (connection == null) return JsonNull.INSTANCE;
        PlayerTabOverlay overlay = hud.getTabList();
        JsonObject out = new JsonObject();
        if (Boolean.TRUE.equals(Access.TAB_VISIBLE.get(overlay))) out.addProperty("open", true);
        optional(out, "header", Snapshot.longText(Access.TAB_HEADER.get(overlay)));
        optional(out, "footer", Snapshot.longText(Access.TAB_FOOTER.get(overlay)));

        // The overlay's own sorted and capped list. Access checks it at startup.
        @SuppressWarnings("unchecked")
        List<PlayerInfo> players = (List<PlayerInfo>) Access.TAB_PLAYERS.invoke(overlay);
        Scoreboard scoreboard = mc.level.getScoreboard();
        Objective objective = scoreboard.getDisplayObjective(DisplaySlot.LIST);
        if (objective != null)
            out.addProperty("objective", Snapshot.text(objective.getDisplayName()));

        JsonArray entries = new JsonArray();
        for (PlayerInfo info : players) {
            JsonObject entry = new JsonObject();
            String name = info.getProfile().name();
            entry.addProperty("name", name);
            String display = Snapshot.text(overlay.getNameForDisplay(info));
            if (display != null && !display.equals(name)) entry.addProperty("display", display);
            if (info.getGameMode() != null) entry.addProperty("mode", info.getGameMode().getName());
            entry.addProperty("latency", info.getLatency());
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
        out.add("players", entries);
        return out;
    }

    private static void optional(JsonObject out, String key, String value) {
        if (value != null && !value.isEmpty()) out.addProperty(key, value);
    }
}
