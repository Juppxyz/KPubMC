package xyz.jupp.minecraft.news;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.TextDialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.economy.Market;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.Logger;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * /nachrichten: the admins' news of the day. An admin writes the day's text in a window with a text box (or with
 * /nachrichten neu &lt;Text&gt;), everybody reads the newest text and the days before it in a window. One text per day
 * (Europe/Berlin): writing again on the same day replaces it. A new text is news: the players online get one line, and
 * whoever joins later and has not opened it yet gets one line at the join (only for a text of the last
 * {@link #HINT_DAYS} days). A text fixed later on the same day is no news again unless the admin ticks "Als neu melden".
 * Kept over a season reset. Main thread unless noted.
 */
public final class News implements Listener, CommandExecutor, TabCompleter {

    private static final String PREFIX = Main.getChatPrefix();
    // the windows' buttons: kpubmc:news/open, news/write, news/save/<day>, news/delete, news/delete/<day>
    private static final String KEY_PREFIX = "news/";
    private static final int MAX_LENGTH = 2000;
    // how many days are kept in memory and shown under the newest text
    private static final int SHOWN = 4;
    // a text older than this is no reason for a hint at the join
    private static final int HINT_DAYS = 7;
    private static final long HINT_DELAY_TICKS = 60L;
    private static final int TEXT_WIDTH = 320;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEEE, dd.MM.", Locale.GERMAN);
    private static final DateTimeFormatter SHORT_DAY = DateTimeFormatter.ofPattern("dd.MM.");
    // the last announce(): when, and for which text (its postedMs); a player who joined before it got the line already
    private static long announcedAt;
    private static long announcedPosted;
    // when the newest text a player opened became news (its postedMs), in the player's own data
    private static final NamespacedKey READ = new NamespacedKey(Main.getInstance(), "news_read");

    /** One day's text. postedMs: when it last counted as news (written new, or marked new again). */
    public record Entry(LocalDate day, String text, String author, long postedMs) {}

    // the newest days first, at most SHOWN; replaced as a whole (any thread reads it)
    private static volatile List<Entry> recent = List.of();


    /* loading and saving */

    /** onEnable, blocking: the newest days. */
    public static void load() {
        try {
            recent = List.copyOf(read());
            Logger.console("news: " + (recent.isEmpty() ? "none yet" : "newest from " + recent.getFirst().day()));
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().error("news could not be loaded", e);
        }
    }

    // worker or onEnable
    private static List<Entry> read() {
        return Database.query("SELECT day, text, author, posted_ms FROM news ORDER BY day DESC LIMIT " + SHOWN,
                row -> new Entry(row.getObject(1, LocalDate.class), row.getString(2), row.getString(3), row.getLong(4)));
    }

    /** The newest text, null if there is none. Any thread. */
    public static @Nullable Entry newest() {
        List<Entry> now = recent;
        return now.isEmpty() ? null : now.getFirst();
    }

    private static @Nullable Entry today() {
        Entry newest = newest();
        return newest != null && newest.day().equals(LocalDate.now(Market.ZONE)) ? newest : null;
    }

    /*
     * Writes the text of the day (today, or the day a writer window was opened for): a new one is always news, a replaced
     * one only if markNew. Tells the writer (a player or the console) and, for news, the players online.
     */
    private static void write(CommandSender writer, String raw, boolean markNew, LocalDate day) {
        String text = clean(raw);
        if (text.isEmpty()) {
            writer.sendMessage(PREFIX + "§cDie Nachricht ist leer.");
            return;
        }
        if (text.length() > MAX_LENGTH) {
            writer.sendMessage(PREFIX + "§cDie Nachricht ist zu lang §7(höchstens " + MAX_LENGTH + " Zeichen)§c.");
            return;
        }
        String author = writer.getName();
        long now = System.currentTimeMillis();
        Tasks.supplyAsync(() -> {
            try {
                Boolean news = Database.inTransaction(connection -> {
                    Long posted = Database.queryOne(connection, "SELECT posted_ms FROM news WHERE day = ? FOR UPDATE", row -> row.getLong(1), day);
                    boolean fresh = posted == null || markNew;
                    Database.update(connection, """
                            INSERT INTO news (day, text, author, posted_ms) VALUES (?, ?, ?, ?)
                            ON CONFLICT (day) DO UPDATE SET text = EXCLUDED.text, author = EXCLUDED.author,
                                posted_ms = EXCLUDED.posted_ms, updated_at = now()""",
                            day, text, author, fresh ? now : posted);
                    return fresh;
                });
                return new Saved(news, read());
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().error("news of {} could not be saved", day, e);
                return null;
            }
        }, saved -> {
            if (saved == null) {
                writer.sendMessage(PREFIX + "§cDie Nachricht ließ sich gerade nicht speichern. §7Bitte nochmal versuchen.");
                return;
            }
            recent = List.copyOf(saved.recent());
            Logger.console("news: " + author + " wrote the text of " + day + (saved.news() ? ", announced" : ", without a new hint"));
            writer.sendMessage(PREFIX + (day.equals(LocalDate.now(Market.ZONE)) ? "§aNachricht für heute gespeichert." : "§aNachricht vom " + day.format(SHORT_DAY) + " gespeichert.")
                    + (saved.news() ? "" : " §7(Kein neuer Hinweis an die Spieler.)"));
            if (writer instanceof Player admin) markRead(admin);
            if (saved.news()) {
                Entry newest = newest();
                if (newest != null) {
                    announcedAt = System.currentTimeMillis();
                    announcedPosted = newest.postedMs();
                }
                announce(writer);
            }
        });
    }

    private record Saved(boolean news, List<Entry> recent) {}

    private static void delete(CommandSender admin, LocalDate day) {
        Tasks.supplyAsync(() -> {
            try {
                Database.update("DELETE FROM news WHERE day = ?", day);
                return read();
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().error("news of {} could not be deleted", day, e);
                return null;
            }
        }, left -> {
            if (left == null) {
                admin.sendMessage(PREFIX + "§cDie Nachricht ließ sich gerade nicht löschen. §7Bitte nochmal versuchen.");
                return;
            }
            recent = List.copyOf(left);
            Logger.console("news: " + admin.getName() + " deleted the text of " + day);
            admin.sendMessage(PREFIX + "§fDie Nachricht vom §e" + day.format(SHORT_DAY) + " §fist gelöscht.");
        });
    }

    // line breaks as \n (the command's "\n" too), no colour codes of the client's own (§), &-codes stay for the display
    private static String clean(String raw) {
        String text = raw.replace("\r\n", "\n").replace('\r', '\n').replace("\\n", "\n").replace('§', '&');
        StringBuilder out = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            if (c == '\n' || !Character.isISOControl(c)) out.append(c);
        }
        // at most one empty line in a row, none at the start or the end
        return out.toString().replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").strip();
    }

    // the players online learn of it once, with a click into the window
    private static void announce(CommandSender writer) {
        var line = Text.section(PREFIX + "§fEs gibt eine neue Nachricht vom Server: §e§n/nachrichten")
                .clickEvent(ClickEvent.runCommand("/nachrichten"))
                .hoverEvent(HoverEvent.showText(Text.section("§fKlick öffnet die Nachrichten")));
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player == writer || Bots.isBot(player)) continue;
            player.sendMessage(line);
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 0.6f, 1.4f);
        }
    }


    /* read or not */

    private static void markRead(Player player) {
        Entry newest = newest();
        if (newest != null) player.getPersistentDataContainer().set(READ, PersistentDataType.LONG, newest.postedMs());
    }

    private static boolean unread(Player player, Entry entry) {
        Long read = player.getPersistentDataContainer().get(READ, PersistentDataType.LONG);
        return read == null || read < entry.postedMs();
    }

    // a little after the join messages, so the line is not lost among them
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (Bots.isBot(player)) return;
        long joinedAt = System.currentTimeMillis();
        Tasks.syncLater(HINT_DELAY_TICKS, () -> {
            Entry newest = newest();
            if (!player.isOnline() || newest == null || !unread(player, newest)) return;
            // the line of a text written while the player was here already reached them
            if (announcedPosted == newest.postedMs() && announcedAt >= joinedAt) return;
            if (newest.day().isBefore(LocalDate.now(Market.ZONE).minusDays(HINT_DAYS - 1))) return;
            player.sendMessage(Text.section(PREFIX + "§fNeue Nachricht vom §e" + newest.day().format(SHORT_DAY) + "§f: §e§n/nachrichten")
                    .clickEvent(ClickEvent.runCommand("/nachrichten"))
                    .hoverEvent(HoverEvent.showText(Text.section("§fKlick öffnet die Nachrichten"))));
        });
    }


    /* the windows */

    /** The news window: the newest text and the days before; admins also write and delete there. */
    public static void open(Player player) {
        boolean admin = PermissionsUtil.isPlayerAdmin(player);
        List<Entry> now = recent;
        List<DialogBody> body = new ArrayList<>();
        if (now.isEmpty()) {
            body.add(message("§7Noch keine Nachrichten."));
        } else {
            for (int i = 0; i < now.size(); i++) {
                Entry entry = now.get(i);
                String head = (i == 0 ? "§e§l" : "§7") + capitalize(entry.day().format(DAY));
                body.add(message(head + "\n§f" + display(entry.text())));
            }
        }
        List<ActionButton> buttons = new ArrayList<>();
        if (admin) {
            Entry today = today();
            buttons.add(button(today == null ? "Heute schreiben" : "Heute bearbeiten", "Die Nachricht für heute", "write"));
            if (!now.isEmpty()) buttons.add(button("Löschen", "Die oberste Nachricht löschen", "delete"));
        }
        DialogType type = buttons.isEmpty() ? DialogType.notice(close()) : DialogType.multiAction(buttons, close(), 2);
        player.showDialog(dialog("Nachrichten", body, List.of(), type));
        markRead(player);
    }

    private static void openWriter(Player admin) {
        Entry today = today();
        // the day goes with the button: a window opened before midnight and saved after it still writes that day
        LocalDate day = LocalDate.now(Market.ZONE);
        List<DialogBody> body = List.of(message("§fDie Nachricht für heute, §e" + capitalize(day.format(DAY))
                + "§f " + (today == null ? "Alle online sehen einen Hinweis, wer später kommt, beim Login."
                : "Speichern ersetzt den Text von heute.") + "\n§7Farben mit &, z. B. &e für Gelb, &f für Weiß."));
        List<DialogInput> inputs = new ArrayList<>();
        inputs.add(DialogInput.text("text", Text.section("§fNachricht")).width(TEXT_WIDTH).maxLength(MAX_LENGTH)
                .initial(today == null ? "" : today.text())
                // no line limit: the client leaves the box empty when today's text has more (wrapped) lines than that
                .multiline(TextDialogInput.MultilineOptions.create(null, 160)).build());
        if (today != null) {
            inputs.add(DialogInput.bool("new", Text.section("§fAls neu melden §7(alle bekommen wieder einen Hinweis)")).initial(false).build());
        }
        admin.showDialog(dialog("Nachricht schreiben", body, inputs,
                DialogType.confirmation(button("Speichern", null, "save/" + day), button("Zurück", null, "open"))));
    }

    private static void openDelete(Player admin) {
        Entry newest = newest();
        if (newest == null) {
            open(admin);
            return;
        }
        admin.showDialog(dialog("Nachricht löschen", List.of(message("§fDie Nachricht vom §e" + newest.day().format(SHORT_DAY)
                        + " §fwirklich löschen? §7Das lässt sich nicht rückgängig machen.")), List.of(),
                DialogType.confirmation(button("Löschen", null, "delete/" + newest.day()), button("Zurück", null, "open"))));
    }

    // a window's button; the key can come from any client, so every admin step checks the admin again
    @EventHandler
    public void onClick(PlayerCustomClickEvent event) {
        Key key = event.getIdentifier();
        if (!key.namespace().equals("kpubmc") || !key.value().startsWith(KEY_PREFIX)) return;
        if (!(event.getCommonConnection() instanceof PlayerGameConnection game)) return;
        Player player = game.getPlayer();
        String step = key.value().substring(KEY_PREFIX.length());
        DialogResponseView response = event.getDialogResponseView();
        String text = response == null ? null : response.getText("text");
        Boolean markNew = response == null ? null : response.getBoolean("new");
        Runnable work = () -> click(player, step, text, Boolean.TRUE.equals(markNew));
        if (Bukkit.isPrimaryThread()) work.run();
        else Tasks.sync(work);
    }

    private static void click(Player player, String step, @Nullable String text, boolean markNew) {
        if (!player.isOnline()) return;
        if (step.equals("open")) {
            open(player);
            return;
        }
        if (!PermissionsUtil.isPlayerAdmin(player)) return;
        switch (step) {
            case "write" -> openWriter(player);
            case "delete" -> openDelete(player);
            default -> {
                if (step.startsWith("save/")) {
                    LocalDate day;
                    try {
                        day = LocalDate.parse(step.substring("save/".length()));
                    } catch (RuntimeException e) {
                        return;
                    }
                    LocalDate today = LocalDate.now(Market.ZONE);
                    if (day.isBefore(today.minusDays(1)) || day.isAfter(today)) {
                        player.sendMessage(PREFIX + "§cDas Fenster ist zu alt. §7Bitte §f/nachrichten §7neu öffnen.");
                        return;
                    }
                    if (text != null) write(player, text, markNew, day);
                    return;
                }
                if (!step.startsWith("delete/")) return;
                try {
                    delete(player, LocalDate.parse(step.substring("delete/".length())));
                } catch (RuntimeException e) {
                    // not one of our keys
                }
            }
        }
    }


    /* the command: the window; admins and the console also write and delete with it */

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        boolean admin = sender instanceof Player player ? PermissionsUtil.isPlayerAdmin(player) : sender.isOp();
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        if (admin && sub.equals("neu")) {
            if (args.length < 2) {
                sender.sendMessage(PREFIX + "§f/" + label + " neu <Text> §7schreibt die Nachricht für heute. Eine von heute wird ersetzt, "
                        + "ohne neuen Hinweis an die Spieler (den gibt es im Fenster mit \"Als neu melden\"). Neue Zeile mit \\n, Farben mit &.");
                return true;
            }
            // like the window with "Als neu melden" unticked: the first text of the day is news, a fix of it is not
            write(sender, String.join(" ", List.of(args).subList(1, args.length)), false, LocalDate.now(Market.ZONE));
            return true;
        }
        if (admin && (sub.equals("löschen") || sub.equals("loeschen"))) {
            Entry newest = newest();
            if (newest == null) sender.sendMessage(PREFIX + "§7Es gibt keine Nachricht.");
            else delete(sender, newest.day());
            return true;
        }
        if (sender instanceof Player player) {
            open(player);
            return true;
        }
        // the console reads in the chat
        Entry newest = newest();
        if (newest == null) {
            sender.sendMessage(PREFIX + "§7Noch keine Nachrichten. §f/" + label + " neu <Text> §7schreibt eine.");
        } else {
            sender.sendMessage(PREFIX + "§e" + capitalize(newest.day().format(DAY)) + " §7(" + newest.author() + ")");
            for (String line : display(newest.text()).split("\n")) sender.sendMessage("§f" + line);
        }
        return true;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        boolean admin = sender instanceof Player player ? PermissionsUtil.isPlayerAdmin(player) : sender.isOp();
        if (!admin || args.length != 1) return List.of();
        String typed = args[0].toLowerCase(Locale.ROOT);
        return List.of("neu", "löschen").stream().filter(sub -> sub.startsWith(typed)).toList();
    }


    /* building blocks */

    // the admins' &-codes; every line starts white again
    private static String display(String text) {
        return Text.amp(text).replace("\n", "\n§f");
    }

    private static String capitalize(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private static Dialog dialog(String title, List<DialogBody> body, List<DialogInput> inputs, DialogType type) {
        return Dialog.create(factory -> factory.empty()
                .base(DialogBase.builder(Text.of(title)).canCloseWithEscape(true).body(body).inputs(inputs).build())
                .type(type));
    }

    private static DialogBody message(String text) {
        // section, not of: of() stops at the first line break
        return DialogBody.plainMessage(Text.section("§f" + text), TEXT_WIDTH);
    }

    private static ActionButton button(String label, @Nullable String tooltip, String step) {
        ActionButton.Builder button = ActionButton.builder(Text.of(label)).width(150)
                .action(DialogAction.customClick(Key.key("kpubmc", KEY_PREFIX + step), null));
        if (tooltip != null) button.tooltip(Text.of(tooltip));
        return button.build();
    }

    private static ActionButton close() {
        return ActionButton.builder(Text.of("Schließen")).width(150).build();
    }
}
