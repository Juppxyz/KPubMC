package xyz.jupp.minecraft.utils;

import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;

import java.util.Set;
import java.util.UUID;

public class PermissionsUtil {

    private static final Set<UUID> ADMINS = Set.of(
            UUID.fromString("520be392-80da-4e7c-8cb4-4f264701417f"),
            UUID.fromString("1a9a6f68-f6e7-4f5b-9c79-4c15fbae08d8"));

    /** One of the fixed admins, online or not (operators are the server's list, see Bukkit.getOperators). Any thread. */
    public static boolean isAdmin(@NotNull UUID uuid) {
        return ADMINS.contains(uuid);
    }

    public static boolean isPlayerAdmin(@NotNull Player player){
        return player.isOp() || ADMINS.contains(player.getUniqueId());
    }

    /** A player who is an admin (see {@link #isPlayerAdmin}), or the console and other senders with op. */
    public static boolean isSenderAdmin(@NotNull CommandSender sender) {
        return sender instanceof Player player ? isPlayerAdmin(player) : sender.isOp();
    }

    public static void sendNoPermMsg(@NotNull Player player){
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 2f,2f);
        player.sendMessage(Main.getChatPrefix() + "§cDas darfst du leider nicht.");

    }

}
