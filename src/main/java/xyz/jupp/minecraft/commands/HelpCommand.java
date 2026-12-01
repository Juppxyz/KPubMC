package xyz.jupp.minecraft.commands;

import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.guide.Guide;

/** /hilfe and /help: the guide as a menu window ({@link Guide}), with the rules, the commands and the server's features. */
public class HelpCommand implements CommandExecutor {

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (sender instanceof Player player) {
            Guide.open(player, Guide.HELP);
            player.playSound(player.getLocation(), Sound.ENTITY_EGG_THROW, 2f, 2f);
        }
        return true;
    }
}
