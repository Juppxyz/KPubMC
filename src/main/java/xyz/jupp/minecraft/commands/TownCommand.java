package xyz.jupp.minecraft.commands;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.town.Offer;
import xyz.jupp.minecraft.town.Resident;
import xyz.jupp.minecraft.town.Shop;
import xyz.jupp.minecraft.town.Shops;
import xyz.jupp.minecraft.town.Talk;
import xyz.jupp.minecraft.town.TownAi;
import xyz.jupp.minecraft.town.TownNpcs;
import xyz.jupp.minecraft.town.TownRepository;
import xyz.jupp.minecraft.town.TownTexts;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * {@code /dorf} (admins and the console): the villagers of the town.
 * <pre>
 * /dorf liste                  who there is and who stands in a loaded chunk
 * /dorf spawn &lt;Name&gt;           puts the villager where the admin stands, facing the same way (an old one moves)
 * /dorf entfernen [Name]       removes the villager by name, or the one the admin looks at
 * /dorf angebot [Name]         today's offers with price and stock
 * /dorf laeden an|aus          the emergency switch for all town shops
 * /dorf ki [an|aus|test [Name] [Anzahl]]   the smalltalk model: state and cost, switch, a live test
 * /dorf texte                  reads the town texts again (plugins/kpub/town/*.json or the built-in ones)
 * /dorf vergessen &lt;Spieler&gt;    the villagers forget what they know about the player
 * </pre>
 */
public class TownCommand implements CommandExecutor, TabCompleter {

    private static final List<String> ACTIONS = List.of("liste", "spawn", "entfernen", "angebot", "laeden", "ki", "texte", "vergessen");

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (sender instanceof Player player && !PermissionsUtil.isPlayerAdmin(player)) {
            PermissionsUtil.sendNoPermMsg(player);
            return true;
        }
        String action = args.length == 0 ? "liste" : args[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "liste" -> list(sender);
            case "spawn" -> spawn(sender, args);
            case "entfernen" -> remove(sender, args);
            case "angebot" -> offers(sender, args);
            case "laeden", "läden" -> shops(sender, args);
            case "ki" -> ai(sender, args);
            case "texte" -> Tasks.async(() -> {
                String summary = TownTexts.load();
                Talk.textsChanged();
                Tasks.sync(() -> say(sender, "§fTexte neu gelesen: §7" + summary));
            });
            case "vergessen" -> forget(sender, args);
            default -> say(sender, "§f/dorf liste §7| §fspawn <Name> §7| §fentfernen [Name] §7| §fangebot [Name] §7| §flaeden an|aus "
                    + "§7| §fki [an|aus|test] §7| §ftexte §7| §fvergessen <Spieler>");
        }
        return true;
    }

    private static void say(CommandSender sender, String message) {
        sender.sendMessage(Main.getChatPrefix() + message);
    }

    private static @Nullable Resident resident(CommandSender sender, String id) {
        Resident resident = Resident.byId(id);
        if (resident == null) say(sender, "§cDen Bewohner §f" + id + " §cgibt es nicht. §7/dorf liste");
        return resident;
    }

    private void list(CommandSender sender) {
        List<Resident> loaded = TownNpcs.loaded();
        say(sender, "§fBewohner der Stadt §7(§agrün§7: steht in einem geladenen Chunk)");
        StringBuilder keepers = new StringBuilder("§7Läden: ");
        StringBuilder folk = new StringBuilder("§7Leute: ");
        for (Resident resident : Resident.ALL) {
            (resident.keeper() ? keepers : folk).append(loaded.contains(resident) ? "§a" : "§f").append(resident.id()).append("§7, ");
        }
        sender.sendMessage(keepers.substring(0, keepers.length() - 2));
        sender.sendMessage(folk.substring(0, folk.length() - 2));
        sender.sendMessage("§7Aufstellen: §f/dorf spawn <Name> §7an deinem Platz, mit deiner Blickrichtung.");
    }

    private void spawn(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            say(sender, "§cNur im Spiel: der Bewohner erscheint an deinem Platz.");
            return;
        }
        if (args.length < 2) {
            say(sender, "§f/dorf spawn <Name> §7(Namen: /dorf liste)");
            return;
        }
        Resident resident = resident(sender, args[1]);
        if (resident == null) return;
        if (TownNpcs.spawn(player.getLocation(), resident) == null) {
            say(sender, "§cHier lässt sich " + resident.name() + " gerade nicht aufstellen §7(zu viele Wesen an dieser Stelle?)§c.");
            return;
        }
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 2f);
        say(sender, resident.color() + resident.name() + " §fsteht jetzt hier."
                + (resident.keeper() ? "" : " §7(Der Name erscheint nur, wenn man hinschaut.)"));
    }

    private void remove(CommandSender sender, String[] args) {
        Resident resident;
        if (args.length >= 2) {
            resident = resident(sender, args[1]);
        } else {
            Entity target = sender instanceof Player player ? player.getTargetEntity(6) : null;
            resident = TownNpcs.of(target);
            if (resident == null) say(sender, "§f/dorf entfernen <Name>§7, oder schau den Bewohner an.");
        }
        if (resident == null) return;
        int removed = TownNpcs.remove(resident);
        say(sender, removed > 0 ? resident.color() + resident.name() + " §fist weg."
                : "§f" + resident.name() + " steht in keinem geladenen Chunk §7(falls doch irgendwo: verschwindet, sobald der Chunk lädt)§f.");
    }

    private void offers(CommandSender sender, String[] args) {
        Resident only = args.length >= 2 ? resident(sender, args[1]) : null;
        if (args.length >= 2 && only == null) return;
        say(sender, "§fHeutige Angebote" + (TownRepository.closed() ? " §c(Läden geschlossen)" : ""));
        for (Resident resident : Resident.ALL) {
            Shop shop = Shops.get(resident.shop());
            if (shop == null || (only != null && only != resident)) continue;
            List<String> parts = new ArrayList<>();
            for (Offer offer : shop.today()) {
                int net = offer.net();
                parts.add("§f" + offer.counted() + " §7" + (offer.tax() == null ? net : net + "+" + offer.taxOn(net))
                        + " (" + TownRepository.soldToday(shop, offer) + "/" + offer.stock() + ")" + (offer.rare() ? " §d✦" : ""));
            }
            sender.sendMessage(resident.color() + resident.name() + " §8» " + String.join("§7, ", parts));
        }
    }

    private void shops(CommandSender sender, String[] args) {
        if (args.length < 2 || !(args[1].equalsIgnoreCase("an") || args[1].equalsIgnoreCase("aus"))) {
            say(sender, "§fDie Läden der Stadt sind " + (TownRepository.closed() ? "§cgeschlossen" : "§aoffen") + "§f. §7/dorf laeden an|aus");
            return;
        }
        boolean close = args[1].equalsIgnoreCase("aus");
        Tasks.async(() -> {
            TownRepository.setClosed(close, sender.getName());
            Tasks.sync(() -> say(sender, "§fDie Läden der Stadt sind jetzt " + (close ? "§cgeschlossen" : "§aoffen") + "§f."));
        });
    }

    private void ai(CommandSender sender, String[] args) {
        String mode = args.length < 2 ? "" : args[1].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "an", "aus" -> {
                TownAi.switchOff(mode.equals("aus"));
                TownAi.status().forEach(line -> say(sender, line));
            }
            case "test" -> {
                Resident resident = args.length >= 3 ? resident(sender, args[2]) : Resident.byId("alma");
                if (resident == null) return;
                int count = 3;
                if (args.length >= 4) {
                    try {
                        count = Math.max(1, Math.min(10, Integer.parseInt(args[3])));
                    } catch (NumberFormatException e) {
                        say(sender, "§cDie Anzahl muss eine Zahl von 1 bis 10 sein.");
                        return;
                    }
                }
                say(sender, "§fFrage das Modell " + count + "-mal als " + resident.name() + " …");
                Talk.test(sender, resident, count);
            }
            default -> TownAi.status().forEach(line -> say(sender, line));
        }
    }

    private void forget(CommandSender sender, String[] args) {
        if (args.length < 2) {
            say(sender, "§f/dorf vergessen <Spieler>");
            return;
        }
        // no lookup on the main thread: only a player who is online or was here before
        OfflinePlayer target = Bukkit.getPlayerExact(args[1]);
        if (target == null) target = Bukkit.getOfflinePlayerIfCached(args[1]);
        if (target == null) {
            say(sender, "§cDen Spieler §f" + args[1] + " §ckennt der Server nicht.");
            return;
        }
        OfflinePlayer player = target;
        Tasks.async(() -> {
            int forgotten = Talk.forgetAll(player.getUniqueId());
            Tasks.sync(() -> say(sender, "§f" + forgotten + " Bewohner haben §e" + player.getName() + " §fvergessen."));
        });
    }

    @Override
    public @NotNull List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (sender instanceof Player player && !PermissionsUtil.isPlayerAdmin(player)) return List.of();
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        Stream<String> options = Stream.empty();
        if (args.length == 1) {
            options = ACTIONS.stream();
        } else if (args.length == 2) {
            options = switch (args[0].toLowerCase(Locale.ROOT)) {
                case "spawn", "entfernen", "angebot" -> Resident.ALL.stream().map(Resident::id);
                case "laeden" -> Stream.of("an", "aus");
                case "ki" -> Stream.of("an", "aus", "test");
                case "vergessen" -> Bukkit.getOnlinePlayers().stream().map(Player::getName);
                default -> Stream.empty();
            };
        } else if (args.length == 3 && args[0].equalsIgnoreCase("ki") && args[1].equalsIgnoreCase("test")) {
            options = Resident.ALL.stream().map(Resident::id);
        }
        return options.filter(option -> option.toLowerCase(Locale.ROOT).startsWith(typed)).toList();
    }

}
