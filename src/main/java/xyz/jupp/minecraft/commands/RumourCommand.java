package xyz.jupp.minecraft.commands;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.town.Rumours;
import xyz.jupp.minecraft.utils.JailHandler;

/**
 * {@code /extrablatt}: buys one rumour from Fritzi, the newspaper girl (only next to her). Players reach it through the
 * button under her words; it is an Easter egg and not in /help.
 */
public class RumourCommand implements CommandExecutor {

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) return true;
        if (JailHandler.isCaughtPrisoner(player)) return true;
        Rumours.buy(player);
        return true;
    }

}
