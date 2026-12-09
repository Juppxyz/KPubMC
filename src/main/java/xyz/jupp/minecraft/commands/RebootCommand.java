package xyz.jupp.minecraft.commands;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Reboot;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * /reboot (alias /neustart; admins and the console): the restart timer, see {@link Reboot}.
 * {@code <Dauer>} (30min, 1h, 1h30m, 90s) · auto · abbrechen · status
 */
public class RebootCommand implements CommandExecutor, TabCompleter {

    // a number and its unit; the long names first, "s" alone would also match the start of "std"
    private static final Pattern PART = Pattern.compile("(\\d{1,6})(stunden?|std|h|minuten?|min|m|sekunden?|sek|sec|s)");

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (sender instanceof Player player && !PermissionsUtil.isPlayerAdmin(player)) {
            PermissionsUtil.sendNoPermMsg(player);
            return true;
        }
        String first = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        switch (first) {
            case "status" -> status(sender, label);
            case "auto" -> auto(sender, label);
            case "abbrechen", "stop", "aus", "cancel" -> cancel(sender);
            // anything else is a time, also in two words ("1h 30min")
            default -> fixed(sender, label, String.join("", args));
        }
        return true;
    }

    private void fixed(CommandSender sender, String label, String typed) {
        long seconds = parseSeconds(typed);
        if (seconds < 0) {
            send(sender, "§c\"" + typed + "\" ist keine Dauer, es wurde nichts angesetzt. §7Beispiele: §f30min§7, §f1h§7, §f1h30m§7, §f90s");
            return;
        }
        if (seconds < Reboot.MIN_SECONDS || seconds > Reboot.MAX_SECONDS) {
            send(sender, "§cDie Dauer muss zwischen " + Reboot.phrase(Reboot.MIN_SECONDS) + " und " + Reboot.phrase(Reboot.MAX_SECONDS)
                    + " liegen, es wurde nichts angesetzt.");
            return;
        }
        boolean replaced = Reboot.isActive();
        Reboot.startFixed(seconds, name(sender));
        send(sender, "§aNeustart angesetzt§f: in §c" + Reboot.phrase(seconds) + "§f." + (replaced ? " §7Der bisherige Timer ist ersetzt." : "")
                + " §7Abbrechen: §f/" + label + " abbrechen");
    }

    private void auto(CommandSender sender, String label) {
        if (Reboot.isAuto()) {
            send(sender, "§7Die Automatik ist schon an. " + Reboot.status());
            return;
        }
        boolean replaced = Reboot.isActive();
        boolean counting = Reboot.startAuto(name(sender));
        String wait = Reboot.phrase(Reboot.AUTO_DELAY_SECONDS);
        send(sender, (counting
                ? "§aAutomatik an§f: gerade sind weniger als §a" + Reboot.AUTO_BELOW + " §fSpieler online, der Countdown von §c" + wait + " §fläuft ab jetzt."
                : "§aAutomatik an§f: sobald weniger als §a" + Reboot.AUTO_BELOW + " §fSpieler online sind, startet der Server nach §c" + wait + " §fneu.")
                + (replaced ? " §7Der bisherige Timer ist ersetzt." : "") + " §7Abbrechen: §f/" + label + " abbrechen");
    }

    private void cancel(CommandSender sender) {
        switch (Reboot.cancel(name(sender))) {
            case NOTHING -> send(sender, "§7Es ist kein Neustart angesetzt.");
            case WAITING -> send(sender, "§aAutomatik aus. §7Der Countdown lief noch nicht, die Spieler haben nichts davon gesehen.");
            case COUNTDOWN -> send(sender, "§aNeustart abgebrochen. §7Die Spieler haben die Absage im Chat.");
        }
    }

    private void status(CommandSender sender, String label) {
        send(sender, Reboot.status());
        sender.sendMessage(Text.section("§f/" + label + " <Dauer> §8– §7fester Timer, z. B. §f30min§7, §f1h§7, §f1h30m§7, §f90s"));
        sender.sendMessage(Text.section("§f/" + label + " auto §8– §7sobald weniger als " + Reboot.AUTO_BELOW + " Spieler online sind, mit "
                + Reboot.phrase(Reboot.AUTO_DELAY_SECONDS) + " Vorlauf"));
        sender.sendMessage(Text.section("§f/" + label + " abbrechen §8– §7den Timer oder die Automatik stoppen"));
    }

    /** "1h", "30min", "1h30m", "90s" in seconds; -1 if the text is no such time (a number without a unit is none). */
    static long parseSeconds(@NotNull String text) {
        String input = text.toLowerCase(Locale.ROOT);
        Matcher matcher = PART.matcher(input);
        long seconds = 0;
        int end = 0;
        while (matcher.find()) {
            if (matcher.start() != end) return -1;
            String unit = matcher.group(2);
            long factor = unit.startsWith("h") || unit.startsWith("st") ? 3600 : unit.startsWith("m") ? 60 : 1;
            seconds += Long.parseLong(matcher.group(1)) * factor;
            end = matcher.end();
        }
        return end > 0 && end == input.length() ? seconds : -1;
    }

    private static String name(CommandSender sender) {
        return sender instanceof Player player ? player.getName() : "Konsole";
    }

    private static void send(CommandSender sender, String line) {
        sender.sendMessage(Text.section(Main.getChatPrefix() + line));
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (sender instanceof Player player && !PermissionsUtil.isPlayerAdmin(player)) return List.of();
        if (args.length != 1) return List.of();
        String typed = args[0].toLowerCase(Locale.ROOT);
        List<String> options = new ArrayList<>();
        // a typed number gets its units
        if (typed.matches("\\d{1,4}")) {
            for (String unit : List.of("min", "h", "s")) options.add(typed + unit);
        }
        options.addAll(List.of("auto", "5min", "10min", "15min", "30min", "1h", "2h", "abbrechen", "status"));
        return options.stream().filter(option -> option.startsWith(typed)).distinct().toList();
    }

}
