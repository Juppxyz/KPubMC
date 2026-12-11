package xyz.jupp.minecraft.commands;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.jail.Judge;
import xyz.jupp.minecraft.jail.JudgeView;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.PermissionsUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * /richter: the judge opens the office menu (JudgeView). Admins open it too, and name the judge there or with
 * /richter ernennen &lt;Spieler&gt; and /richter absetzen (the console as well).
 */
public class JudgeCommand implements CommandExecutor, TabCompleter {

    private static final String PREFIX = Main.getChatPrefix();
    private static final List<String> ADMIN_ACTIONS = List.of("ernennen", "absetzen", "wer");

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        boolean admin = !(sender instanceof Player player) || PermissionsUtil.isPlayerAdmin(player);
        if (args.length > 0 && admin) {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "ernennen" -> {
                    if (args.length < 2) {
                        sender.sendMessage(PREFIX + "§fNutze: §e/" + label + " ernennen <Spieler>");
                        return true;
                    }
                    OfflinePlayer target = Bukkit.getPlayerExact(args[1]);
                    if (target == null) target = Bukkit.getOfflinePlayerIfCached(args[1]);
                    if (target == null || target.getName() == null) {
                        sender.sendMessage(PREFIX + "§cDen Spieler §f" + args[1] + " §ckenne ich nicht. §7(Er muss schon einmal hier gewesen sein.)");
                        return true;
                    }
                    JudgeView.appoint(sender, target.getUniqueId(), target.getName());
                }
                case "absetzen" -> JudgeView.appoint(sender, null, null);
                case "wer" -> sender.sendMessage(PREFIX + (Judge.name() == null ? "§fEs gibt keinen Richter."
                        : "§fRichter: §e" + Judge.name()));
                default -> sender.sendMessage(PREFIX + "§fNutze: §e/" + label + " §7(Menü)§f, §e/" + label
                        + " ernennen <Spieler>§f, §e/" + label + " absetzen §foder §e/" + label + " wer");
            }
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage(PREFIX + "§fNutze: §e/" + label + " ernennen <Spieler>§f, §e/" + label + " absetzen §foder §e/" + label + " wer");
            return true;
        }
        // a judge who was replaced while the swap failed can still lay the office down
        if (!admin && !Judge.isJudge(player) && !Judge.wearsRobe(player)) {
            player.sendMessage(PREFIX + "§fDas Richteramt hat nur der Richter. §7(Den Richter bestimmen die Admins.)");
            return true;
        }
        JudgeView.open(player);
        return true;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (sender instanceof Player player && !PermissionsUtil.isPlayerAdmin(player)) return List.of();
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (String action : ADMIN_ACTIONS) if (action.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(action);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("ernennen")) {
            String typed = args[1].toLowerCase(Locale.ROOT);
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (!Bots.isBot(online) && online.getName().toLowerCase(Locale.ROOT).startsWith(typed)) out.add(online.getName());
            }
        }
        return out;
    }
}
