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

import java.util.List;
import java.util.Locale;

/**
 * {@code /ping} shows the own ping, {@code /ping <Spieler>} that of another player. The value is the server's running
 * average of the keep-alive round trips, so it settles a few seconds after a join. A player hidden from the sender
 * (spec mode) counts as offline, so the command gives nobody away.
 */
public class PingCommand implements CommandExecutor, TabCompleter {

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (args.length > 1 || (args.length == 0 && !(sender instanceof Player))) {
            sender.sendMessage(Main.getChatPrefix() + "§fNutzung: §a/" + label + " [Spieler]");
            return true;
        }

        if (args.length == 0) {
            Player player = (Player) sender;
            player.sendMessage(Main.getChatPrefix() + "§fDein Ping: " + format(player.getPing()));
            return true;
        }

        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null || (sender instanceof Player player && !player.canSee(target))) {
            sender.sendMessage(Main.getChatPrefix() + "§a" + args[0] + " §fist gerade nicht online.");
            if (sender instanceof Player player) player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 2f, 2f);
            return true;
        }
        if (target == sender) {
            sender.sendMessage(Main.getChatPrefix() + "§fDein Ping: " + format(target.getPing()));
        } else {
            sender.sendMessage(Main.getChatPrefix() + "§fPing von §a" + target.getName() + "§f: " + format(target.getPing()));
        }
        return true;
    }

    // e.g. "§a23 ms §7(sehr gut)"
    private static String format(int ping) {
        String colour;
        String word;
        if (ping < 60) {
            colour = "§a";
            word = "sehr gut";
        } else if (ping < 120) {
            colour = "§e";
            word = "gut";
        } else if (ping < 250) {
            colour = "§6";
            word = "mittel";
        } else {
            colour = "§c";
            word = "hoch";
        }
        return colour + ping + " ms §7(" + word + ")";
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (args.length != 1) return List.of();
        String typed = args[0].toLowerCase(Locale.ROOT);
        return Bukkit.getOnlinePlayers().stream()
                .filter(online -> !(sender instanceof Player player) || player.canSee(online))
                .map(Player::getName)
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(typed)).sorted().toList();
    }

}
