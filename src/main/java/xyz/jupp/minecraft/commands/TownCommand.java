package xyz.jupp.minecraft.commands;

import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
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
 * /dorf liste                  who there is (name for the commands, who that is, where they belong) and who stands in a loaded chunk
 * /dorf spawn &lt;Name&gt;           puts the villager where the admin stands, facing the same way (an old one moves)
 * /dorf entfernen [Name]       removes the villager by name, or the one the admin looks at
 * /dorf angebot [Name]         today's offers with price and stock
 * /dorf laeden an|aus          the emergency switch for all town shops (the same one as in /wirtschaft)
 * /dorf ki [an|aus|test [Name] [Anzahl]]   the smalltalk model: state and cost, switch, a live test
 * /dorf texte                  reads the town texts again (plugins/kpub/town/*.json or the built-in ones)
 * /dorf vergessen &lt;Spieler&gt;    the villagers forget what they know about the player
 * </pre>
 */
public class TownCommand implements CommandExecutor, TabCompleter {

    private static final List<String> ACTIONS = List.of("liste", "spawn", "entfernen", "angebot", "laeden", "ki", "texte", "vergessen");
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacySection();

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

    /**
     * One line per resident: the name for the commands and who that is ("rosa » Rosa, die Bäckerin"), grouped by where
     * they belong. A player gets the rest (character, shop) as a hover text and the spawn command by a click; the
     * console gets it all in the line.
     */
    private void list(CommandSender sender) {
        List<Resident> loaded = TownNpcs.loaded();
        boolean inGame = sender instanceof Player;
        say(sender, "§fBewohner der Stadt §7(§agrün§7: steht in einem geladenen Chunk)");
        Resident.Place place = null;
        for (Resident resident : Resident.ALL) {
            if (resident.place() != place) {
                place = resident.place();
                sender.sendMessage("§7" + place.title() + ":");
            }
            // the town texts describe everyone as "Rosa, die Bäckerin: warmherzig, ..."
            String about = TownTexts.persona(resident).about().trim();
            int colon = about.indexOf(':');
            String who = colon > 0 ? about.substring(0, colon).trim()
                    : !about.isEmpty() ? about
                    : resident.title() == null ? resident.name() : resident.name() + ", " + resident.title();
            String character = colon > 0 ? about.substring(colon + 1).trim() : "";
            Shop shop = Shops.get(resident.shop());
            String trade = shop == null ? "kein Laden, nur zum Reden"
                    : "Laden „" + shop.title() + "“, " + (shop.minPicks() == shop.maxPicks() ? "" : shop.minPicks() + "–") + shop.maxPicks()
                    + " Angebote am Tag, " + (shop.offers().stream().anyMatch(offer -> offer.tax() != null) ? "versteuert" : "steuerfrei");
            boolean stands = loaded.contains(resident);
            String line = " " + (stands ? "§a" : "§f") + resident.id() + " §8» §7" + who;
            if (!inGame) {
                sender.sendMessage(line + (character.isEmpty() ? "" : " §8· §7" + character) + " §8· §7" + trade);
                continue;
            }
            String hover = resident.entityName()
                    + (character.isEmpty() ? "" : "\n§7" + character)
                    + "\n§7" + Character.toUpperCase(trade.charAt(0)) + trade.substring(1) + "."
                    + (resident.keeper() ? "" : "\n§7Der Name erscheint nur, wenn man hinschaut.")
                    + "\n" + (stands ? "§aSteht in einem geladenen Chunk." : "§7Steht in keinem geladenen Chunk.")
                    + "\n§7Klick: §f/dorf spawn " + resident.id();
            sender.sendMessage(LEGACY.deserialize(line)
                    .hoverEvent(HoverEvent.showText(LEGACY.deserialize(hover)))
                    .clickEvent(ClickEvent.suggestCommand("/dorf spawn " + resident.id())));
        }
        sender.sendMessage("§7Aufstellen: §f/dorf spawn <Name> §7an deinem Platz, mit deiner Blickrichtung."
                + (inGame ? " §7Maus über eine Zeile zeigt mehr, ein Klick schreibt den Befehl vor." : ""));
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
        List<Shop> shown = new ArrayList<>();
        for (Resident resident : Resident.ALL) {
            Shop shop = Shops.get(resident.shop());
            if (shop == null || (only != null && only != resident) || shown.contains(shop)) continue;
            // a shop with two keepers is listed once, under both names
            shown.add(shop);
            StringBuilder keepers = new StringBuilder(resident.color() + resident.name());
            for (Resident other : Resident.ALL) {
                if (only == null && other != resident && shop.key().equals(other.shop())) keepers.append("§7, ").append(other.color()).append(other.name());
            }
            List<String> parts = new ArrayList<>();
            for (Offer offer : shop.today()) {
                int net = offer.net();
                parts.add("§f" + offer.counted() + " §7" + (offer.tax() == null ? net : net + "+" + offer.taxOn(net))
                        + " (" + TownRepository.soldToday(shop, offer) + "/" + offer.stock() + ")" + (offer.rare() ? " §d✦" : ""));
            }
            sender.sendMessage(keepers + " §8» " + String.join("§7, ", parts));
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
