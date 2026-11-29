package xyz.jupp.minecraft.commands;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.town.Resident;
import xyz.jupp.minecraft.town.Treat;
import xyz.jupp.minecraft.utils.JailHandler;

/**
 * {@code /ausgeben [Bewohner]}: a round, paid in cash, for the keeper named or the one the player just spoke with, if
 * that keeper is off duty.
 * Players reach it through the button under the keeper's words.
 */
public class TreatCommand implements CommandExecutor {

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) return true;
        if (JailHandler.isCaughtPrisoner(player)) return true;
        Treat.buy(player, args.length > 0 ? Resident.byId(args[0]) : null);
        return true;
    }

}
