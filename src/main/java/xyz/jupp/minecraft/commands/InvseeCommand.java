package xyz.jupp.minecraft.commands;

import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.inventory.InvseeView;
import xyz.jupp.minecraft.utils.PermissionsUtil;

import java.util.List;
import java.util.Locale;

/**
 * {@code /inventar <Spieler>} (alias {@code /invsee}, admins only): a live, read-only look into an online player's
 * inventory, ender chest and shulker boxes (inventory/InvseeView). The player is not told.
 */
public class InvseeCommand implements CommandExecutor, TabCompleter {

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Nur im Spiel: das Inventar öffnet sich als Menü.");
            return true;
        }
        if (!PermissionsUtil.isPlayerAdmin(player)) {
            PermissionsUtil.sendNoPermMsg(player);
            return true;
        }
        if (args.length != 1) {
            player.sendMessage(Main.getChatPrefix() + "§fNutzung: §a/" + label + " <Spieler>");
            return true;
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            player.sendMessage(Main.getChatPrefix() + "§a" + args[0] + " §fist gerade nicht online.");
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 2f, 2f);
            return true;
        }
        InvseeView.open(player, target);
        return true;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (!(sender instanceof Player player) || !PermissionsUtil.isPlayerAdmin(player) || args.length != 1) return List.of();
        String typed = args[0].toLowerCase(Locale.ROOT);
        return Bukkit.getOnlinePlayers().stream().map(Player::getName)
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(typed)).sorted().toList();
    }

}
