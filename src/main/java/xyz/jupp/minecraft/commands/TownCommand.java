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
 * {@code /dorf} (admins and the console): the villagers of the town. Without a word it opens the menu (town/TownAdminView)
 * with all of this to click; the commands stay for the console and for those who like to type.
 * <pre>
 * /dorf liste                  who there is (name for the commands, who that is, where they belong) and who stands in a loaded chunk
 * /dorf spawn &lt;Name&gt;           puts the villager where the admin stands, facing the same way (an old one moves)
 * /dorf entfernen [Name]       removes the villager by name, or the one the admin looks at
 * /dorf angebot [Name]         today's offers with price and stock
 * /dorf laeden an|aus          the emergency switch for all town shops (the same one as in /wirtschaft)
 * /dorf ki [an|aus|test [Name] [Anzahl]]   the smalltalk model: state and cost, switch, a live test
 * /dorf texte                  reads the town texts again (plugins/kpub/town/*.json or the built-in ones)
 * /dorf vergessen &lt;Spieler&gt;    the villagers forget what they know about the player
 * /dorf extrablatt             what Fritzi would tell right now for her 10 Schilling, with what is true and what is a lie
 * /dorf platz [setzen &lt;Name&gt; [runde|nacht|&lt;Bewohner&gt;]|entfernen &lt;Name&gt;|wechsel]   the spots: of the round the
 *                              townsfolk without a shop take turns at, of the evening, and a resident's own
 * /dorf nacht [&lt;Bewohner&gt; an|aus]   which keepers close at night (in the game) and stand at an evening spot then
 * </pre>
 */
public class TownCommand implements CommandExecutor, TabCompleter {

    private static final List<String> ACTIONS = List.of("liste", "spawn", "entfernen", "angebot", "laeden", "ki", "texte", "vergessen", "extrablatt",
            "platz", "nacht", "menu");
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacySection();

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (sender instanceof Player player && !PermissionsUtil.isPlayerAdmin(player)) {
            PermissionsUtil.sendNoPermMsg(player);
            return true;
        }
        // without a word: the menu for an admin in the game, the list for the console
        String action = args.length == 0 ? sender instanceof Player ? "menu" : "liste" : args[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "menu", "menü" -> {
                if (sender instanceof Player player) {
                    xyz.jupp.minecraft.town.TownAdminView.open(player);
                } else {
                    list(sender);
                }
            }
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
            case "extrablatt" -> xyz.jupp.minecraft.town.Rumours.preview(sender, 8);
            case "platz", "plaetze", "plätze" -> spots(sender, args);
            case "nacht" -> night(sender, args);
            default -> say(sender, "§f/dorf §7(Menü) | §fliste §7| §fspawn <Name> §7| §fentfernen [Name] §7| §fangebot [Name] §7| §flaeden an|aus "
                    + "§7| §fki [an|aus|test] §7| §ftexte §7| §fvergessen <Spieler> §7| §fextrablatt §7| §fplatz §7| §fnacht");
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
        sender.sendMessage("§7Wer wo steht, wechselt: " + (TownNpcs.spots().isEmpty() ? "§fnoch keine Plätze" : "§f" + counted(TownNpcs.spots().size()))
                + " §7(/dorf platz), nachts geschlossene Läden: §f/dorf nacht");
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
        if (TownNpcs.place(player.getLocation(), resident) == null) {
            say(sender, "§cHier lässt sich " + resident.name() + " gerade nicht aufstellen §7(zu viele Wesen an dieser Stelle?)§c.");
            return;
        }
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 2f);
        say(sender, resident.color() + resident.name() + " §fsteht jetzt hier."
                + (resident.keeper() ? "" : " §7(Der Name erscheint nur, wenn man hinschaut.)")
                + (!resident.wanders() ? TownNpcs.spots().stream().anyMatch(spot -> spot.use().equals(resident.id()))
                ? " §7Hat eigene Plätze und wechselt gleich wieder dorthin (§f/dorf platz§7); hier steht " + resident.name() + " erst, wenn es die nicht mehr gibt."
                : " §7Das ist jetzt der feste Platz, auch für den Morgen nach einem Feierabend."
                : TownNpcs.hasSpots() ? " §7Geht gleich an den Platz der laufenden Runde und wechselt dann alle zweieinhalb Stunden; bei zu wenigen "
                + "Plätzen setzt jede Runde jemand aus (§f/dorf platz§7)."
                : " §7Bleibt hier stehen, bis es Plätze zum Wechseln gibt: §f/dorf platz"));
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

    private static String counted(int spots) {
        return spots + (spots == 1 ? " Platz" : " Plätze");
    }

    // what a spot is for, as the admin typed it: the round, the evening, or a resident's own spot; null if it is none of these
    private static @Nullable String use(CommandSender sender, String typed) {
        if (typed.isEmpty() || typed.equals(TownNpcs.Spot.ROUND)) return TownNpcs.Spot.ROUND;
        if (typed.equals(TownNpcs.Spot.NIGHT)) return TownNpcs.Spot.NIGHT;
        Resident owner = Resident.byId(typed);
        if (owner == null) {
            say(sender, "§cWofür ist der Platz? §frunde §7(Bewohner ohne Laden), §fnacht §7(Feierabend) §coder der Name eines Bewohners.");
            return null;
        }
        if (owner.wanders()) {
            say(sender, "§f" + owner.name() + " §cwechselt in der Runde mit. §7Eigene Plätze haben Ladenbesitzer und Fritzi.");
            return null;
        }
        return owner.id();
    }

    private static String purpose(String use) {
        if (use.equals(TownNpcs.Spot.ROUND)) return "Runde der Bewohner ohne Laden";
        if (use.equals(TownNpcs.Spot.NIGHT)) return "Feierabend der Ladenbesitzer";
        Resident owner = Resident.byId(use);
        return "Eigene Plätze von " + (owner == null ? use : owner.name());
    }

    private void spots(CommandSender sender, String[] args) {
        String action = args.length < 2 ? "liste" : args[1].toLowerCase(Locale.ROOT);
        String name = args.length < 3 ? "" : args[2].toLowerCase(Locale.ROOT);
        switch (action) {
            case "setzen" -> {
                if (!(sender instanceof Player player)) {
                    say(sender, "§cNur im Spiel: der Platz ist da, wo du stehst.");
                    return;
                }
                if (!name.matches("[a-z0-9_-]{1,24}")) {
                    say(sender, "§f/dorf platz setzen <Name> [runde|nacht|<Bewohner>] §7(Name: Buchstaben, Ziffern, - und _)");
                    return;
                }
                String use = use(sender, args.length < 4 ? "" : args[3].toLowerCase(Locale.ROOT));
                if (use == null) return;
                TownNpcs.setSpot(name, use, player.getLocation());
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 2f);
                say(sender, "§fPlatz §e" + name + " §fist hier, mit deiner Blickrichtung. §7" + purpose(use) + ", jetzt " + counted(TownNpcs.spots().size())
                        + " insgesamt.");
                // the name is told to the villager standing there as a hint of the place
                String told = Talk.placeName(name);
                say(sender, told != null ? "§7Wer dort steht, erfährt als Ort: §f" + told + "§7."
                        : "§7Der Name sagt den Bewohnern nichts über den Ort. Soll er das, nimm ein Wort wie §fsaloon2 §7oder §fbrunnen§7.");
                Resident owner = Resident.byId(use);
                if (owner != null) say(sender, "§7" + owner.name() + " steht nur noch an eigenen Plätzen; der Stand selbst gehört nicht dazu. "
                        + "Setz dort auch einen, wenn er einer der Plätze sein soll.");
                // two spots on one block would put two villagers into each other
                for (TownNpcs.Spot other : TownNpcs.spots()) {
                    if (!other.name().equals(name) && other.world().equals(player.getWorld().getName())
                            && Math.floor(other.x()) == player.getLocation().getBlockX() && Math.floor(other.z()) == player.getLocation().getBlockZ()
                            && Math.abs(other.y() - player.getLocation().getY()) < 2) {
                        say(sender, "§7Achtung: Platz §e" + other.name() + " §7liegt auf demselben Block. Einen davon entfernen: §f/dorf platz entfernen <Name>");
                    }
                }
            }
            case "entfernen" -> {
                if (name.isEmpty()) {
                    say(sender, "§f/dorf platz entfernen <Name>");
                    return;
                }
                say(sender, TownNpcs.removeSpot(name) ? "§fPlatz §e" + name + " §fist weg." : "§cDen Platz §f" + name + " §cgibt es nicht. §7/dorf platz");
            }
            case "wechsel" -> {
                TownNpcs.wanderNow();
                say(sender, "§fNächste Runde: Wer einen Platz in einem geladenen Chunk hat, steht jetzt dort.");
                spotList(sender);
            }
            default -> spotList(sender);
        }
    }

    private void spotList(CommandSender sender) {
        List<TownNpcs.Spot> spots = TownNpcs.spots();
        if (spots.isEmpty()) {
            say(sender, "§fNoch keine Plätze. §7Stell dich hin und setz einen: §f/dorf platz setzen <Name> [runde|nacht|<Bewohner>]");
            sender.sendMessage("§7runde: Die Bewohner ohne Laden (außer Fritzi) wechseln alle zweieinhalb Stunden reihum.");
            sender.sendMessage("§7nacht: Dort stehen Ladenbesitzer nach Ladenschluss, siehe §f/dorf nacht§7.");
            sender.sendMessage("§7<Bewohner>: eigene Plätze eines Ladenbesitzers, zwischen denen er wechselt.");
            return;
        }
        java.util.Map<Resident, TownNpcs.Spot> places = TownNpcs.places();
        say(sender, "§fPlätze §7(nächster Wechsel in " + (TownNpcs.untilWanderMillis() / 60_000 + 1) + " Min; nachts wechselt der Feierabend)");
        String use = null;
        for (TownNpcs.Spot spot : spots) {
            if (!spot.use().equals(use)) {
                use = spot.use();
                sender.sendMessage("§7" + purpose(use) + ":");
            }
            String who = "";
            for (java.util.Map.Entry<Resident, TownNpcs.Spot> place : places.entrySet()) {
                if (place.getValue().equals(spot)) who = " §8· §f" + place.getKey().name();
            }
            sender.sendMessage(" §e" + spot.name() + " §8» §7" + spot.world() + " " + (int) Math.floor(spot.x()) + " " + (int) Math.floor(spot.y())
                    + " " + (int) Math.floor(spot.z()) + who);
        }
        List<String> without = new ArrayList<>();
        for (Resident resident : Resident.ALL) {
            if (TownNpcs.inTown(resident) && TownNpcs.away(resident)) without.add(resident.name());
        }
        if (!without.isEmpty()) sender.sendMessage("§7Gerade nicht in der Stadt (kein freier Platz), später wieder: §f" + String.join("§7, §f", without));
        sender.sendMessage("§7/dorf platz setzen <Name> [runde|nacht|<Bewohner>] §8| §7entfernen <Name> §8| §7wechsel");
    }

    private void night(CommandSender sender, String[] args) {
        if (args.length >= 3) {
            Resident resident = resident(sender, args[1]);
            if (resident == null) return;
            boolean closes = args[2].equalsIgnoreCase("an");
            if (!closes && !args[2].equalsIgnoreCase("aus")) {
                say(sender, "§f/dorf nacht <Bewohner> an|aus");
                return;
            }
            if (!resident.keeper()) {
                say(sender, "§f" + resident.name() + " §chat keinen Laden, der schließen könnte.");
                return;
            }
            TownNpcs.setClosesAtNight(resident, closes);
            say(sender, resident.color() + resident.name() + (closes
                    ? " §fschließt jetzt nachts und steht dann an einem Feierabend-Platz. §7Plätze dafür: §f/dorf platz setzen <Name> nacht§7; "
                    + "ohne freien Platz ist der Bewohner über Nacht nicht in der Stadt."
                    : " §fhat wieder Tag und Nacht geöffnet."));
            return;
        }
        List<String> closing = new ArrayList<>();
        for (Resident resident : Resident.ALL) {
            if (resident.keeper() && TownNpcs.closesAtNight(resident)) closing.add(resident.name() + (TownNpcs.offDuty(resident) ? " §7(hat gerade Feierabend)" : ""));
        }
        say(sender, "§fNachts geschlossen: " + (closing.isEmpty() ? "§7niemand" : "§f" + String.join("§7, §f", closing)));
        sender.sendMessage("§7Wer schließt, steht in der Nacht (im Spiel) an einem Feierabend-Platz und redet nur. Am Morgen ist der Laden wieder offen.");
        sender.sendMessage("§7/dorf nacht <Bewohner> an|aus");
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
                case "platz" -> Stream.of("liste", "setzen", "entfernen", "wechsel");
                case "nacht" -> Resident.ALL.stream().filter(Resident::keeper).map(Resident::id);
                default -> Stream.empty();
            };
        } else if (args.length == 3 && args[0].equalsIgnoreCase("nacht")) {
            options = Stream.of("an", "aus");
        } else if (args.length == 4 && args[0].equalsIgnoreCase("platz") && args[1].equalsIgnoreCase("setzen")) {
            options = Stream.concat(Stream.of(TownNpcs.Spot.ROUND, TownNpcs.Spot.NIGHT),
                    Resident.ALL.stream().filter(resident -> !resident.wanders()).map(Resident::id));
        } else if (args.length == 3 && args[0].equalsIgnoreCase("platz") && args[1].equalsIgnoreCase("entfernen")) {
            options = TownNpcs.spots().stream().map(TownNpcs.Spot::name);
        } else if (args.length == 3 && args[0].equalsIgnoreCase("ki") && args[1].equalsIgnoreCase("test")) {
            options = Resident.ALL.stream().map(Resident::id);
        }
        return options.filter(option -> option.toLowerCase(Locale.ROOT).startsWith(typed)).toList();
    }

}
