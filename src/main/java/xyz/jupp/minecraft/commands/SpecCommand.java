package xyz.jupp.minecraft.commands;

import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public class SpecCommand implements CommandExecutor {

    private static final ArrayList<UUID> specMode = new ArrayList<>();
    /**
     * Accounts that are always in spec mode (the owner's second account): no join or leave message, hidden from everyone
     * from the first tick, and /spec cannot turn it off. By name in lower case; the server checks names with Mojang, so
     * nobody else joins under it. A renamed account must be entered again here.
     */
    private static final Set<String> ALWAYS_HIDDEN = Set.of("juppsdummy");

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (sender instanceof Player player) {
            if (isAlwaysHidden(player)) {
                player.sendMessage(Main.getChatPrefix() + "§fBei diesem Account ist der SpectatorMode immer an.");
                return true;
            }
            if (PermissionsUtil.isPlayerAdmin(player)) {
                // always with the plugin key, like JoinQuitListener for players who join later:
                // hide and show only undo each other with the same key
                if (!specMode.contains(player.getUniqueId())){
                    for (Player online: Bukkit.getOnlinePlayers()){
                        online.hidePlayer(Main.getInstance(), player);
                    }
                    player.sendMessage(Main.getChatPrefix() + "§fDein SpectatorMode ist nun: §aAN");
                    player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f,2f);
                    specMode.add(player.getUniqueId());
                    Bukkit.broadcast(Text.section("§8[§c-§8] §a" + Text.legacy(player.playerListName()) + " §fhat den Server verlassen."));
                }else {
                    for (Player online: Bukkit.getOnlinePlayers()){
                        online.showPlayer(Main.getInstance(), player);
                    }
                    player.sendMessage(Main.getChatPrefix() + "§fDein SpectatorMode ist nun: §aAUS");
                    player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f,2f);
                    specMode.remove(player.getUniqueId());
                    Bukkit.broadcast(Text.section(String.format("§8[§a+§8] %s §fhat den Server betreten.", Text.legacy(player.playerListName()))));
                }
            }
        }
        // true: answered (false would add the usage line under it)
        return true;
    }

    public static boolean isAlwaysHidden(@NotNull Player player) {
        return ALWAYS_HIDDEN.contains(player.getName().toLowerCase(Locale.ROOT));
    }

    /**
     * Join of an always hidden account: in spec mode without a word, hidden from everyone online (players who join later
     * hide him in JoinQuitListener like every spec player). Called inside PlayerJoinEvent, before Paper shows him to
     * the others, so he never appears in the tab list.
     */
    public static void hideOnJoin(@NotNull Player player) {
        if (!specMode.contains(player.getUniqueId())) specMode.add(player.getUniqueId());
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online != player) online.hidePlayer(Main.getInstance(), player);
        }
    }

    /** In spec mode right now (null: no player, e.g. no killer). */
    public static boolean isHidden(@Nullable Player player) {
        return player != null && specMode.contains(player.getUniqueId());
    }

    public static boolean getSpecMode(@NotNull UUID playerUUID) {
        return specMode.contains(playerUUID);
    }

    // quit in spec mode: Paper clears the hide itself when the player leaves, a showPlayer here would reveal him for a moment
    public static void changeSpecMode(@NotNull UUID playerUUID) {
        specMode.remove(playerUUID);
    }

    public static ArrayList<UUID> getSpecMode() {
        return specMode;
    }

}
