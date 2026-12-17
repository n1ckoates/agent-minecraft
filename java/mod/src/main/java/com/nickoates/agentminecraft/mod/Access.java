package com.nickoates.agentminecraft.mod;

import com.google.common.hash.HashCode;
import com.nickoates.agentminecraft.PrivateAccess;
import com.nickoates.agentminecraft.PrivateAccess.Member;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.components.BossHealthOverlay;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.gui.components.PlayerTabOverlay;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.client.resources.server.DownloadedPackSource;
import net.minecraft.client.resources.server.ServerPackManager;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemCooldowns;

/**
 * Every private game member the mod reads. Vanilla has no getters for these. The client ships
 * unobfuscated, so source names hold at runtime. {@link #require} runs before the control socket
 * opens and stops the client with one grouped report, naming the running version, if any member
 * moved. Mixin targets need no entry here: {@code defaultRequire} already fails them at load.
 */
final class Access {
    private static final PrivateAccess ACCESS = new PrivateAccess();

    private static final String CHAT = "chat history (wait chat)";
    private static final String TITLE = "title and action bar (snapshot.hud)";
    private static final String BOSS = "boss bars (snapshot.hud.bossBars)";
    private static final String SCREEN = "screen text and widgets (snapshot.screen)";
    private static final String BOOK = "books (snapshot.screen.book)";
    private static final String TAB = "TAB list (snapshot.hud.tab)";
    private static final String COOLDOWN = "item cooldowns (snapshot.player.cooldowns)";
    private static final String PACKS = "server packs (snapshot.packs.server, wait pack, ready)";

    static final Member CHAT_MESSAGES =
            ACCESS.field(CHAT, ChatComponent.class, "allMessages", List.class);

    static final Member TITLE_TEXT = ACCESS.field(TITLE, Hud.class, "title", Component.class);
    static final Member SUBTITLE = ACCESS.field(TITLE, Hud.class, "subtitle", Component.class);
    static final Member TITLE_TIME = ACCESS.field(TITLE, Hud.class, "titleTime", int.class);
    static final Member ACTION_BAR =
            ACCESS.field(TITLE, Hud.class, "overlayMessageString", Component.class);
    static final Member ACTION_BAR_TIME =
            ACCESS.field(TITLE, Hud.class, "overlayMessageTime", int.class);

    static final Member BOSS_EVENTS =
            ACCESS.field(BOSS, BossHealthOverlay.class, "events", Map.class);

    static final Member COOLDOWNS =
            ACCESS.field(COOLDOWN, ItemCooldowns.class, "cooldowns", Map.class);
    static final Member COOLDOWN_TICK =
            ACCESS.field(COOLDOWN, ItemCooldowns.class, "tickCount", int.class);
    static final Member COOLDOWN_END =
            ACCESS.field(
                    COOLDOWN,
                    ACCESS.nested(COOLDOWN, ItemCooldowns.class, "CooldownInstance"),
                    "endTime",
                    int.class);

    static final Member RENDERABLES = ACCESS.field(SCREEN, Screen.class, "renderables", List.class);
    static final Member DISCONNECT_DETAILS =
            ACCESS.field(SCREEN, DisconnectedScreen.class, "details", DisconnectionDetails.class);
    static final Member CONFIRM_MESSAGE =
            ACCESS.field(SCREEN, ConfirmScreen.class, "message", Component.class);
    static final Member PROGRESS_HEADER =
            ACCESS.field(SCREEN, ProgressScreen.class, "header", Component.class);
    static final Member PROGRESS_STAGE =
            ACCESS.field(SCREEN, ProgressScreen.class, "stage", Component.class);
    static final Member PROGRESS =
            ACCESS.field(SCREEN, ProgressScreen.class, "progress", int.class);
    static final Member SIGN_MESSAGES =
            ACCESS.field(SCREEN, AbstractSignEditScreen.class, "messages", String[].class);

    static final Member BOOK_ACCESS =
            ACCESS.field(BOOK, BookViewScreen.class, "bookAccess", BookViewScreen.BookAccess.class);
    static final Member BOOK_PAGE =
            ACCESS.field(BOOK, BookViewScreen.class, "currentPage", int.class);
    static final Member EDIT_PAGES = ACCESS.field(BOOK, BookEditScreen.class, "pages", List.class);
    static final Member EDIT_PAGE =
            ACCESS.field(BOOK, BookEditScreen.class, "currentPage", int.class);

    static final Member TAB_PLAYERS =
            ACCESS.method(TAB, PlayerTabOverlay.class, "getPlayerInfos", List.class);
    static final Member TAB_HEADER =
            ACCESS.field(TAB, PlayerTabOverlay.class, "header", Component.class);
    static final Member TAB_FOOTER =
            ACCESS.field(TAB, PlayerTabOverlay.class, "footer", Component.class);
    static final Member TAB_VISIBLE =
            ACCESS.field(TAB, PlayerTabOverlay.class, "visible", boolean.class);

    static final Member PACK_MANAGER =
            ACCESS.field(PACKS, DownloadedPackSource.class, "manager", ServerPackManager.class);
    static final Member PACK_PROMPT =
            ACCESS.field(PACKS, ServerPackManager.class, "packPromptStatus", Enum.class);
    static final Member PACK_LIST =
            ACCESS.field(PACKS, ServerPackManager.class, "packs", List.class);
    private static final Class<?> PACK_DATA =
            ACCESS.nested(PACKS, ServerPackManager.class, "ServerPackData");

    /** Fields of each server pack entry, in output order. Names double as JSON keys. */
    static final List<Member> PACK_FIELDS =
            List.of(
                    ACCESS.field(PACKS, PACK_DATA, "id", UUID.class),
                    ACCESS.field(PACKS, PACK_DATA, "hash", HashCode.class),
                    ACCESS.field(PACKS, PACK_DATA, "downloadStatus", Enum.class),
                    ACCESS.field(PACKS, PACK_DATA, "activationStatus", Enum.class),
                    ACCESS.field(PACKS, PACK_DATA, "removalReason", Enum.class),
                    ACCESS.field(PACKS, PACK_DATA, "promptAccepted", boolean.class));

    private Access() {}

    /** Throws with a {@link PrivateAccess#PREFIX} report naming every missing member. */
    static void require() {
        ACCESS.require(version());
    }

    private static String version() {
        try {
            return SharedConstants.getCurrentVersion().name();
        } catch (RuntimeException unknown) {
            return "(unknown version)";
        }
    }
}
