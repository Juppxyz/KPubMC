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
import xyz.jupp.minecraft.utils.ChatPrompt;
import xyz.jupp.minecraft.utils.Locations;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Polls;
import xyz.jupp.minecraft.utils.Tasks;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * /umfrage. A player asks a question in the chat (a yes/no question, not checked) and hangs a sign for it on the opinion
 * board: one poll at a time, gone after {@link Polls#PLAYER_DAYS} days; /umfrage löschen ends it earlier. Admins also
 * start polls on any sign with the question on it (/umfrage start|ende while looking at it) and see every poll there
 * was with its result (/umfrage liste).
 */
public class PollCommand implements CommandExecutor, TabCompleter {

    private static final String PREFIX = Main.getChatPrefix();
    private static final List<String> PLAYER_SUBCOMMANDS = List.of("neu", "löschen");
    private static final List<String> ADMIN_SUBCOMMANDS = List.of("neu", "start", "ende", "löschen", "liste");
    private static final int REACH = 6;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.").withZone(ZoneId.of("Europe/Berlin"));

    private static boolean isAdmin(CommandSender sender) {
        return sender instanceof Player player ? PermissionsUtil.isPlayerAdmin(player) : sender.isOp();
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        boolean admin = isAdmin(sender);
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("loeschen")) sub = "löschen";
        if (sub.equals("liste")) {
            if (!admin) return noPermission(sender);
            list(sender, args.length > 1 ? args[1] : "1");
            return true;
        }
        boolean known = sub.isEmpty() || ADMIN_SUBCOMMANDS.contains(sub);
        if (!(sender instanceof Player player)) {
            help(sender, label, admin);
            return true;
        }
        if (!known || (admin && sub.isEmpty())) {
            help(sender, label, admin);
            return true;
        }
        switch (sub) {
            case "", "neu" -> ask(player);
            case "löschen" -> remove(player, admin);
            default -> {
                if (!admin) return noPermission(sender);
                adminOnSign(player, sub);
            }
        }
        return true;
    }

    private static boolean noPermission(CommandSender sender) {
        sender.sendMessage(PREFIX + "§cDafür hast du keine Berechtigung.");
        return true;
    }


    /* a player's poll */

    private void ask(Player player) {
        if (!Locations.anyReady(Locations.Kind.BOARD)) {
            player.sendMessage(PREFIX + "§cEs gibt noch keine Meinungstafel.");
            return;
        }
        Polls.Poll own = Polls.ofOwner(player.getUniqueId());
        if (own != null) {
            player.sendMessage(PREFIX + "§fDu hast schon eine Umfrage: §e" + own.question());
            player.sendMessage(PREFIX + "§a" + own.yes() + " Ja§f, §c" + own.no() + " Nein§f, " + (own.ended() ? "beendet" : "noch " + left(own.expiresAt()))
                    + ". §7Mit §f/umfrage löschen §7beendest du sie früher.");
            return;
        }
        if (!PermissionsUtil.isPlayerAdmin(player) && OpinionBoardListener.signsOf(player) >= OpinionBoardListener.MAX_SIGNS) {
            player.sendMessage(PREFIX + "§fDu hast schon §e" + OpinionBoardListener.MAX_SIGNS + " Schilder §fan der Meinungstafel. "
                    + "§7Bau eins ab, dann ist Platz für deine Umfrage.");
            return;
        }
        ChatPrompt.ask(player, PREFIX, "§fWas willst du fragen? §7Stell es als Ja/Nein-Frage, z. B. §f„Soll der Markt größer werden?“",
                answer -> answered(player, answer));
    }

    private void answered(Player player, String answer) {
        List<String> lines = Polls.wrap(answer);
        if (lines == null) {
            ChatPrompt.ask(player, PREFIX, "§cDas passt nicht aufs Schild §7(3 Zeilen, je etwa " + Polls.LINE_CHARS
                    + " Zeichen)§c. Schreib die Frage kürzer.", again -> answered(player, again));
            return;
        }
        OpinionBoardListener.draft(player, answer.trim().replaceAll("\\s+", " "), lines);
        player.sendMessage(PREFIX + "§fJetzt häng ein Schild an die Meinungstafel §7(" + OpinionBoardListener.DRAFT_MINUTES
                + " Minuten)§f, daraus wird deine Umfrage.");
    }

    // the poll the player looks at if they may remove it, else their own
    private void remove(Player player, boolean admin) {
        Block block = player.getTargetBlockExact(REACH);
        Polls.Poll target = block != null && OpinionBoardListener.isSign(block) ? Polls.at(block) : null;
        if (target != null && !admin && !player.getUniqueId().equals(target.owner())) target = null;
        if (target == null) target = Polls.ofOwner(player.getUniqueId());
        if (target == null) {
            player.sendMessage(PREFIX + (admin ? "§cSchau auf ein Schild mit Umfrage §7(höchstens " + REACH + " Blöcke weit)§c."
                    : "§cDu hast keine laufende Umfrage."));
            return;
        }
        OpinionBoardListener.close(target.pos(), poll -> {
            if (poll == null) {
                player.sendMessage(PREFIX + "§cDiese Umfrage gibt es nicht mehr.");
                return;
            }
            player.sendMessage(PREFIX + "§fUmfrage beendet: §a" + poll.yes() + " Ja§f, §c" + poll.no() + " Nein§f. "
                    + (poll.owner() != null ? "§7Das Schild ist abgehängt." : "§7Das Schild bleibt und lässt sich jetzt abbauen."));
        });
    }


    /* an admin's poll on any sign */

    private void adminOnSign(Player player, String sub) {
        Block block = player.getTargetBlockExact(REACH);
        if (block == null || !OpinionBoardListener.isSign(block) || !(block.getState() instanceof Sign sign)) {
            player.sendMessage(PREFIX + "§cSchau auf ein Schild §7(höchstens " + REACH + " Blöcke weit)§c.");
            return;
        }
        Polls.Pos pos = Polls.Pos.of(block);
        if (sub.equals("start")) {
            start(player, block, sign, pos);
            return;
        }
        Tasks.supplyAsync(() -> Optional.ofNullable(Polls.end(pos)), poll -> {
            if (poll.isEmpty()) {
                player.sendMessage(PREFIX + "§cAn diesem Schild läuft keine Umfrage.");
                return;
            }
            Polls.draw(block, poll.get());
            player.sendMessage(PREFIX + "§fUmfrage beendet: §a" + poll.get().yes() + " Ja§f, §c" + poll.get().no() + " Nein§f. "
                    + "§7Das Ergebnis bleibt stehen, bis du §f/umfrage löschen §7machst.");
        });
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
        Tasks.supplyAsync(() -> Optional.ofNullable(Polls.start(pos, text, player.getName())), poll -> {
            if (poll.isEmpty()) {
                player.sendMessage(PREFIX + "§cAn diesem Schild läuft schon eine Umfrage.");
                return;
            }
            Polls.draw(block, poll.get());
            player.sendMessage(PREFIX + "§fUmfrage gestartet: §e" + text);
            player.sendMessage(PREFIX + "§7Rechtsklick aufs Schild stimmt mit Ja, Linksklick mit Nein; ändern geht jederzeit.");
        });
    }


    /* the admins' list */

    private void list(CommandSender sender, String pageArg) {
        int page;
        try {
            page = Math.max(1, Integer.parseInt(pageArg)) - 1;
        } catch (NumberFormatException e) {
            page = 0;
        }
        int shown = page;
        Tasks.supplyAsync(() -> Polls.history(shown), result -> {
            if (result.total() == 0) {
                sender.sendMessage(PREFIX + "§7Noch keine Umfragen.");
                return;
            }
            int pages = (result.total() + Polls.PAGE_SIZE - 1) / Polls.PAGE_SIZE;
            if (result.entries().isEmpty()) {
                sender.sendMessage(PREFIX + "§cEs gibt nur " + pages + (pages == 1 ? " Seite." : " Seiten."));
                return;
            }
            sender.sendMessage(PREFIX + "§fUmfragen §7(Seite " + (shown + 1) + " von " + pages + ", die neuesten zuerst)");
            for (Polls.Entry entry : result.entries()) {
                sender.sendMessage("§8» §7#" + entry.id() + " §f" + entry.question() + " §a" + entry.yes() + " Ja §c" + entry.no() + " Nein");
                sender.sendMessage("   §7" + entry.startedBy() + (entry.byPlayer() ? "" : " (Admin)") + ", " + dates(entry) + " " + state(entry));
            }
            if (shown + 1 < pages) sender.sendMessage(PREFIX + "§7Weiter: §f/umfrage liste " + (shown + 2));
        });
    }

    private static String dates(Polls.Entry entry) {
        Instant end = entry.removed() != null ? entry.removed() : entry.ended();
        return DAY.format(entry.started()) + (end == null ? "" : "–" + DAY.format(end));
    }

    private static String state(Polls.Entry entry) {
        if (entry.removed() == null) {
            if (entry.ended() != null) return "§7(beendet, Schild hängt noch)";
            return entry.expires() == null ? "§a(läuft)" : "§a(läuft, noch " + left(entry.expires().toEpochMilli()) + ")";
        }
        if (!entry.byPlayer()) return "§7(abgeschlossen)";
        return entry.expires() != null && !entry.removed().isBefore(entry.expires()) ? "§7(abgelaufen)" : "§7(früher beendet)";
    }

    private static String left(long until) {
        long minutes = Math.max(0, (until - System.currentTimeMillis()) / 60_000);
        long days = minutes / 1440, hours = minutes % 1440 / 60;
        if (days > 0) return days + (days == 1 ? " Tag " : " Tage ") + hours + " Std.";
        if (hours > 0) return hours + " Std. " + minutes % 60 + " Min.";
        return minutes + " Min.";
    }


    private void help(CommandSender sender, String label, boolean admin) {
        sender.sendMessage("§8§m------------§r §6Umfragen §8§m------------");
        sender.sendMessage("§e/" + label + (admin ? " neu" : "") + " §7- eigene Ja/Nein-Frage an die Meinungstafel (" + Polls.PLAYER_DAYS + " Tage)");
        sender.sendMessage("§e/" + label + " löschen §7- deine Umfrage früher beenden");
        if (admin) {
            sender.sendMessage("§7Admins: Frage in die oberen drei Zeilen eines Schilds schreiben, draufschauen, dann:");
            sender.sendMessage("§e/" + label + " start §7- Umfrage starten (Rechtsklick Ja, Linksklick Nein)");
            sender.sendMessage("§e/" + label + " ende §7- keine Stimmen mehr, Ergebnis bleibt stehen");
            sender.sendMessage("§e/" + label + " löschen §7- Umfrage vorbei, Ergebnis bleibt in der Liste");
            sender.sendMessage("§e/" + label + " liste [Seite] §7- alle Umfragen mit Ergebnis");
        }
        sender.sendMessage("§8§m----------------------------------");
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (args.length != 1) return List.of();
        String current = args[0].toLowerCase(Locale.ROOT);
        return (isAdmin(sender) ? ADMIN_SUBCOMMANDS : PLAYER_SUBCOMMANDS).stream().filter(option -> option.startsWith(current)).toList();
    }

}
