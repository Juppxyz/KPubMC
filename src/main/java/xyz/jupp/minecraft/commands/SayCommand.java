package xyz.jupp.minecraft.commands;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.town.Talk;
import xyz.jupp.minecraft.utils.JailHandler;

/** {@code /sag <Text>}: says something to the town villager the player last spoke to (only that villager hears it). */
public class SayCommand implements CommandExecutor {

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) return true;
        if (JailHandler.isCaughtPrisoner(player)) return true;
        if (args.length == 0) {
            player.sendMessage(Main.getChatPrefix() + "§f/" + label + " <Text> §7· sagt es dem Bewohner, mit dem du zuletzt gesprochen hast.");
            return true;
        }
        Talk.answer(player, String.join(" ", args));
        return true;
    }

}
