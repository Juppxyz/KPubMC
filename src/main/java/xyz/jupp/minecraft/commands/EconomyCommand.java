package xyz.jupp.minecraft.commands;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.economy.AdminView;
import xyz.jupp.minecraft.economy.OfferFrames;
import xyz.jupp.minecraft.utils.PermissionsUtil;

/**
 * /wirtschaft (admins, in game): the economy menu with its switches. {@code /wirtschaft rahmen} is what the button in
 * the chat runs after marking frames: it ends the marking and opens the menu's page of the frames.
 */
public class EconomyCommand implements CommandExecutor {

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Main.getChatPrefix() + "§fDas Wirtschafts-Menü gibt es nur im Spiel.");
            return true;
        }
        if (!PermissionsUtil.isPlayerAdmin(player)) {
            PermissionsUtil.sendNoPermMsg(player);
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("rahmen")) {
            OfferFrames.endMarking(player);
            AdminView.openFrames(player);
            return true;
        }
        AdminView.open(player);
        return true;
    }

}
