package xyz.jupp.minecraft.commands;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.listener.OpinionBoardListener;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Polls;
import xyz.jupp.minecraft.utils.Tasks;

import java.util.List;

/**
 * /umfrage start|ende|löschen while looking at a sign, /umfrage liste; admins only. The question is what the admin
 * wrote in the sign's top three lines; the last line shows the count (see {@link Polls}).
 */
public class PollCommand implements CommandExecutor, TabCompleter {

    private static final String PREFIX = Main.getChatPrefix();
    private static final List<String> SUBCOMMANDS = List.of("start", "ende", "löschen", "liste");
    private static final int REACH = 6;

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (sender instanceof Player player ? !PermissionsUtil.isPlayerAdmin(player) : !sender.isOp()) {
            sender.sendMessage(PREFIX + "§cDafür hast du keine Berechtigung.");
            return true;
        }
        String sub = args.length == 0 ? "" : args[0].toLowerCase();
        if (sub.equals("liste")) {
            list(sender);
            return true;
        }
        if (!SUBCOMMANDS.contains(sub) && !sub.equals("loeschen")) {
            help(sender, label);
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage(PREFIX + "§cUmfragen startet man im Spiel, mit Blick auf ein Schild.");
            return true;
        }
        Block block = player.getTargetBlockExact(REACH);
        if (block == null || !OpinionBoardListener.isSign(block) || !(block.getState() instanceof Sign sign)) {
            player.sendMessage(PREFIX + "§cSchau auf ein Schild §7(höchstens " + REACH + " Blöcke weit)§c.");
            return true;
        }
        Polls.Pos pos = Polls.Pos.of(block);
        switch (sub) {
            case "start" -> start(player, block, sign, pos);
            case "ende" -> Tasks.supplyAsync(() -> java.util.Optional.ofNullable(Polls.end(pos)), poll -> {
                if (poll.isEmpty()) {
                    player.sendMessage(PREFIX + "§cAn diesem Schild läuft keine Umfrage.");
                    return;
                }
                Polls.draw(block, poll.get());
                player.sendMessage(PREFIX + "§fUmfrage beendet: §a" + poll.get().yes() + " Ja§f, §c" + poll.get().no() + " Nein§f.");
            });
            default -> Tasks.supplyAsync(() -> java.util.Optional.ofNullable(Polls.delete(pos)), poll -> {
                if (poll.isEmpty()) {
                    player.sendMessage(PREFIX + "§cAn diesem Schild läuft keine Umfrage.");
                    return;
                }
                Polls.draw(block, null);
                player.sendMessage(PREFIX + "§fUmfrage gelöscht §7(" + poll.get().yes() + " Ja, " + poll.get().no()
                        + " Nein)§f. Das Schild bleibt und lässt sich jetzt abbauen.");
            });
        }
        return true;
    }

    private void start(Player player, Block block, Sign sign, Polls.Pos pos) {
        if (Polls.at(block) != null) {
            player.sendMessage(PREFIX + "§cAn diesem Schild läuft schon eine Umfrage.");
            return;
        }
        SignSide front = sign.getSide(Side.FRONT);
        StringBuilder question = new StringBuilder();
        for (int line = 0; line < Polls.COUNT_LINE; line++) {
            String text = PlainTextComponentSerializer.plainText().serialize(front.line(line)).trim();
            if (!text.isEmpty()) question.append(question.isEmpty() ? "" : " ").append(text);
        }
        if (question.isEmpty()) {
            player.sendMessage(PREFIX + "§cSchreib die Frage zuerst in die oberen drei Zeilen des Schilds; die unterste zeigt dann die Stimmen.");
            return;
        }
        String text = question.toString();
        Tasks.supplyAsync(() -> java.util.Optional.ofNullable(Polls.start(pos, text, player.getName())), poll -> {
            if (poll.isEmpty()) {
                player.sendMessage(PREFIX + "§cAn diesem Schild läuft schon eine Umfrage.");
                return;
            }
            Polls.draw(block, poll.get());
            player.sendMessage(PREFIX + "§fUmfrage gestartet: §e" + text);
            player.sendMessage(PREFIX + "§7Rechtsklick aufs Schild stimmt mit Ja, Linksklick mit Nein; ändern geht jederzeit.");
        });
    }

    private void list(CommandSender sender) {
        List<Polls.Poll> polls = Polls.all();
        if (polls.isEmpty()) {
            sender.sendMessage(PREFIX + "§7Keine Umfragen.");
            return;
        }
        sender.sendMessage(PREFIX + "§fUmfragen§8:");
        for (Polls.Poll poll : polls) {
            Polls.Pos pos = poll.pos();
            sender.sendMessage("§8» §f" + poll.question() + " §a" + poll.yes() + " Ja §c" + poll.no() + " Nein "
                    + (poll.ended() ? "§7(beendet)" : "§a(läuft)") + " §7" + pos.world() + " " + pos.x() + " " + pos.y() + " " + pos.z());
        }
    }

    private void help(CommandSender sender, String label) {
        sender.sendMessage("§8§m------------§r §6Umfragen §8§m------------");
        sender.sendMessage("§7Frage in die oberen drei Zeilen eines Schilds schreiben, draufschauen, dann:");
        sender.sendMessage("§e/" + label + " start §7- Umfrage starten (Rechtsklick Ja, Linksklick Nein)");
        sender.sendMessage("§e/" + label + " ende §7- keine Stimmen mehr, Ergebnis bleibt stehen");
        sender.sendMessage("§e/" + label + " löschen §7- Umfrage und Stimmen weg, das Schild bleibt");
        sender.sendMessage("§e/" + label + " liste §7- alle Umfragen");
        sender.sendMessage("§8§m----------------------------------");
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (sender instanceof Player player && !PermissionsUtil.isPlayerAdmin(player)) return List.of();
        if (args.length != 1) return List.of();
        String current = args[0].toLowerCase();
        return SUBCOMMANDS.stream().filter(option -> option.startsWith(current)).toList();
    }

}
