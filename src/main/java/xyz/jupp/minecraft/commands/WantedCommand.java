package xyz.jupp.minecraft.commands;

import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.jail.Bounties;
import xyz.jupp.minecraft.utils.Tasks;

import java.util.ArrayList;
import java.util.List;

public class WantedCommand implements CommandExecutor {

    // how many bounties on players who are not wanted the chat lists (anyone can put one on anyone); the Sheriff shows more
    private static final int CONTRACTS = 10;

    @Override
    public boolean onCommand(@NotNull CommandSender commandSender, @NotNull Command command, @NotNull String s, @NotNull String @NotNull [] strings) {
        if (commandSender instanceof Player player) {

            Tasks.supplyAsync(WantedCommand::loadWantedLines, lines -> {
                if (lines.isEmpty()) {
                    player.sendMessage(Main.getChatPrefix() + " ");
                    player.sendMessage(Main.getChatPrefix() + "§aAktuell werden §ckeine §aSpieler gesucht.");
                    player.sendMessage(Main.getChatPrefix() + " ");
                    player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 1f);
                    return;
                }

                player.playSound(player.getLocation(), Sound.BLOCK_ENDER_CHEST_OPEN, 1f, 1f);
                player.sendMessage("§8--=== §4§lWANTED §8===-- ");
                player.sendMessage("§7----------------------");
                lines.forEach(player::sendMessage);
            });

        }

        // true: answered (false would add the usage line under it)
        return true;
    }

    // blocking (database, names of offline players): the wanted players, then the bounties players put on someone who is
    // not wanted (the biggest CONTRACTS of them); empty if there is no bounty on anyone
    private static List<String> loadWantedLines() {
        List<String> lines = new ArrayList<>();
        int contracts = 0;
        for (Bounties.Target target : Bounties.targets(CONTRACTS + 1)) {
            if (target.contract() && ++contracts > CONTRACTS) {
                lines.add("§7Weitere Kopfgelder von Spielern zeigt der §9Sheriff§7.");
                break;
            }
            String name = Bukkit.getOfflinePlayer(target.uuid()).getName();
            if (name == null) name = "Unbekannt";

            if (target.contract()) {
                lines.add("§fName§8: §6" + name);
                lines.add("§7Nicht gesucht: nur Kopfgeld von Spielern");
                if (target.reason() != null) lines.add("§fGrund§8: §7" + target.reason());
                lines.add(" ");
                lines.add("§fBelohnung§8» §a" + target.pledged() + " " + Main.getCurrencyName() + " §7von Spielern");
                lines.add("§7Den Kopf zum §9Sheriff §7bringen. Kopfgeld erhöhen: beim §9Sheriff§7.");
                lines.add("§7----------------------");
                continue;
            }

            long diffMillis = target.jailEnd() - System.currentTimeMillis();
            String left = target.jailEnd() == 0 ? "bis gefasst" : Math.round(diffMillis / (1000d * 60d * 60d)) + "h";

            lines.add("§fName§8: §c" + name);
            lines.add("§fVerbleibende Zeit§8: §c§o" + left);
            lines.add(" ");
            lines.add("§fBelohnung§8» " + Main.getCurrencyName(target.stateBounty())
                    + (target.pledged() > 0 ? " §7+ §a" + target.pledged() + " §7von Spielern" : "") + " §7und §a" + Bounties.TEAM_POINTS + " Team-Punkte");
            lines.add("§7Den Kopf zum §9Sheriff §7bringen. Selbst Kopfgeld aussetzen: beim §9Sheriff§7.");
            lines.add("§7----------------------");
        }
        return lines;
    }
}
