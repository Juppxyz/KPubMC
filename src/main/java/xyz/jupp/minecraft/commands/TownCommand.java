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
import xyz.jupp.minecraft.town.SpotMarks;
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
 * /dorf platz [setzen &lt;Name&gt; [runde|nacht [&lt;Bewohner&gt;]|tagnacht|&lt;Bewohner&gt;]|art &lt;runde|nacht|tagnacht&gt; &lt;Name&gt; ...|entfernen &lt;Name&gt;|wechsel|zeigen]
 *                              the spots: of the round the townsfolk without a shop take turns at, of the evening (with a
 *                              resident's name: theirs alone at night), for day and night (of the round, and of the evening
 *                              while nobody of the round stands there), and a resident's own by day; "art" gives spots
 *                              another use where they are (also from the console); "zeigen"
 *                              marks them in the world for the admin while the town is set up (town/SpotMarks)
 * /dorf nacht [&lt;Bewohner&gt; an|aus]   who stands at an evening spot at night (in the game); a keeper closes for that
 * /dorf runde [&lt;Bewohner&gt; an|aus]   who of the townsfolk without a shop takes part in the round (out of it: where they were put)
 * /dorf nur [&lt;Bewohner&gt; [alle|&lt;Platz&gt; ...]]   the only spots of the round and of the evening a resident stands at
 * </pre>
 */
public class TownCommand implements CommandExecutor, TabCompleter {

    private static final List<String> ACTIONS = List.of("liste", "spawn", "entfernen", "angebot", "laeden", "ki", "texte", "vergessen", "extrablatt",
            "platz", "nacht", "runde", "nur", "menu");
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
            case "runde" -> round(sender, args);
            case "nur" -> only(sender, args);
            default -> say(sender, "§f/dorf §7(Menü) | §fliste §7| §fspawn <Name> §7| §fentfernen [Name] §7| §fangebot [Name] §7| §flaeden an|aus "
                    + "§7| §fki [an|aus|test] §7| §ftexte §7| §fvergessen <Spieler> §7| §fextrablatt §7| §fplatz §7| §fnacht §7| §frunde §7| §fnur");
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
                + " §7(/dorf platz). Pro Bewohner: §f/dorf runde§7, §f/dorf nacht§7, §f/dorf nur");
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
                : !TownNpcs.inRound(resident) ? " §7Das ist jetzt der feste Platz: " + resident.name() + " ist aus der Runde genommen (§f/dorf runde§7)."
                : TownNpcs.hasSpots() ? " §7Geht gleich an den Platz der laufenden Runde und wechselt dann alle zweieinhalb Stunden; bei zu wenigen "
                + "Plätzen setzt jede Runde jemand aus (§f/dorf platz§7)."
                : " §7Bleibt hier stehen, bis es Plätze zum Wechseln gibt: §f/dorf platz"));
        String crowded = xyz.jupp.minecraft.town.TownAdminView.sharedPlaceNote(resident);
        if (crowded != null) say(sender, crowded);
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

    // the uses a shared spot can be switched between (/dorf platz art)
    private static final List<String> SHARED = List.of(TownNpcs.Spot.ROUND, TownNpcs.Spot.NIGHT, TownNpcs.Spot.ALWAYS);

    private static String counted(int spots) {
        return spots + (spots == 1 ? " Platz" : " Plätze");
    }

    // what a spot is for, as the admin typed it: the round, the evening, or a resident's own spot; null if it is none of these
    private static @Nullable String use(CommandSender sender, String typed) {
        if (typed.isEmpty() || typed.equals(TownNpcs.Spot.ROUND)) return TownNpcs.Spot.ROUND;
        if (typed.equals(TownNpcs.Spot.NIGHT)) return TownNpcs.Spot.NIGHT;
        if (typed.equals(TownNpcs.Spot.ALWAYS)) return TownNpcs.Spot.ALWAYS;
        Resident owner = Resident.byId(typed);
        if (owner == null) {
            say(sender, "§cWofür ist der Platz? §frunde §7(Bewohner ohne Laden), §fnacht §7(Abend), §ftagnacht §7(Runde, nachts auch Abend) "
                    + "§coder der Name eines Bewohners.");
            return null;
        }
        if (owner.wanders()) {
            say(sender, "§f" + owner.name() + " §chat keinen Laden. §7Eigene Plätze haben Ladenbesitzer und Fritzi; für " + owner.name()
                    + " wählst du Plätze der Runde aus: §f/dorf nur " + owner.id() + " <Platz> ...");
            return null;
        }
        return owner.id();
    }

    private static String purpose(String use) {
        if (use.equals(TownNpcs.Spot.ROUND)) return "Runde der Bewohner ohne Laden";
        if (use.equals(TownNpcs.Spot.NIGHT)) return "Abend (Feierabend der Läden, und wer nachts woanders steht)";
        if (use.equals(TownNpcs.Spot.ALWAYS)) return "Tag und Nacht (Runde, nachts auch Abend, solange niemand aus der Runde dort steht)";
        Resident alone = TownNpcs.Spot.eveningOwnerOf(use);
        if (alone != null) return "Eigene Abend-Plätze von " + alone.name() + " (nachts steht nur " + alone.name() + " dort)";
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
                if (!name.matches("[a-z0-9äöüß_-]{1,48}")) {
                    say(sender, "§f/dorf platz setzen <Name> [runde|nacht [<Bewohner>]|tagnacht|<Bewohner>] §7(Name: kleine Buchstaben, auch ä ö ü ß, Ziffern, - und _, "
                            + "höchstens 48 Zeichen; schreib in Stichworten, wo der Platz liegt, etwa §fauf_der_straße_vor_bank§7)");
                    return;
                }
                String kind = args.length < 4 ? "" : args[3].toLowerCase(Locale.ROOT);
                String use;
                if (kind.equals(TownNpcs.Spot.NIGHT) && args.length >= 5) {
                    // "nacht <Bewohner>": a spot of the evening that is this resident's alone
                    Resident alone = Resident.byId(args[4].toLowerCase(Locale.ROOT));
                    if (alone == null) {
                        say(sender, "§cDen Bewohner §f" + args[4] + " §cgibt es nicht. §7/dorf liste");
                        return;
                    }
                    use = TownNpcs.Spot.eveningOf(alone);
                } else {
                    use = use(sender, kind);
                    if (use == null) return;
                }
                TownNpcs.Spot before = TownNpcs.spot(name);
                if (before != null && !before.use().equals(use)) {
                    say(sender, "§7Platz §e" + name + " §7war bisher: " + purpose(before.use()) + ". Er ist jetzt etwas anderes und damit aus jeder "
                            + "Auswahl von Bewohnern raus (§f/dorf nur§7)."
                            + (SHARED.contains(use) ? " Nur umstellen, ohne zu versetzen und mit Auswahl: §f/dorf platz art " + use + " " + name : ""));
                }
                TownNpcs.setSpot(name, use, player.getLocation());
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 2f);
                say(sender, "§fPlatz §e" + name + " §fist hier, mit deiner Blickrichtung. §7" + purpose(use) + ", jetzt " + counted(TownNpcs.spots().size())
                        + " insgesamt.");
                // the name is told to the villager standing there as a note about the place
                String told = Talk.placeNote(name);
                say(sender, told != null ? "§7Wer dort steht, bekommt als Ortsnotiz: §f" + told + "§7. Die Bewohner sagen das mit eigenen Worten."
                        : "§7Der Name sagt den Bewohnern nichts über den Ort. Soll er das, schreib in Stichworten, wo der Platz liegt, etwa "
                        + "§fam_brunnen §7oder §fauf_der_straße_vor_bank§7.");
                Resident owner = Resident.byId(use);
                if (owner != null) say(sender, "§7" + owner.name() + " steht nur noch an eigenen Plätzen; der Stand selbst gehört nicht dazu. "
                        + "Setz dort auch einen, wenn er einer der Plätze sein soll.");
                Resident alone = TownNpcs.Spot.eveningOwnerOf(use);
                if (alone != null) say(sender, "§7Nur " + alone.name() + " steht nachts dort, sonst wird niemand hingeschickt. §f/dorf nacht " + alone.id()
                        + " §7ist dafür eingeschaltet.");
                // two spots on one block would put two villagers into each other
                for (TownNpcs.Spot other : TownNpcs.spots()) {
                    if (!other.name().equals(name) && other.world().equals(player.getWorld().getName())
                            && Math.floor(other.x()) == player.getLocation().getBlockX() && Math.floor(other.z()) == player.getLocation().getBlockZ()
                            && Math.abs(other.y() - player.getLocation().getY()) < 2) {
                        say(sender, "§7Achtung: Platz §e" + other.name() + " §7liegt auf demselben Block. Einen davon entfernen: §f/dorf platz entfernen <Name>");
                    }
                }
            }
            case "art" -> {
                // the same place, another use; several spots at once, from the console too
                String use = name;
                if (args.length < 4 || !SHARED.contains(use)) {
                    say(sender, "§f/dorf platz art <runde|nacht|tagnacht> <Name> [<Name> ...] §7(stellt um, Stelle und Blickrichtung bleiben)");
                    return;
                }
                for (int i = 3; i < args.length; i++) {
                    String spot = args[i].toLowerCase(Locale.ROOT);
                    TownNpcs.UseChange change = TownNpcs.setUse(spot, use);
                    if (change == null) {
                        say(sender, "§cDen Platz §f" + spot + " §cgibt es nicht. §7/dorf platz");
                        continue;
                    }
                    List<String> notes = xyz.jupp.minecraft.town.TownAdminView.useNotes(spot, change, use);
                    say(sender, notes.getFirst());
                    notes.subList(1, notes.size()).forEach(sender::sendMessage);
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
            case "zeigen" -> {
                // for setting the town up: every spot marked in the world, for this admin only
                if (!(sender instanceof Player player)) {
                    say(sender, "§cNur im Spiel: Die Plätze werden in der Welt angezeigt.");
                    return;
                }
                say(sender, SpotMarks.told(SpotMarks.toggle(player)));
            }
            default -> spotList(sender);
        }
    }

    private void spotList(CommandSender sender) {
        List<TownNpcs.Spot> spots = TownNpcs.spots();
        if (spots.isEmpty()) {
            say(sender, "§fNoch keine Plätze. §7Stell dich hin und setz einen: §f/dorf platz setzen <Name> [runde|nacht [<Bewohner>]|tagnacht|<Bewohner>]");
            sender.sendMessage("§7runde: Die Bewohner ohne Laden (außer Fritzi) wechseln alle zweieinhalb Stunden reihum.");
            sender.sendMessage("§7nacht: Dort steht in der Nacht, wer dafür eingestellt ist (ein Laden schließt dann), siehe §f/dorf nacht§7.");
            sender.sendMessage("§7tagnacht: ein Platz der Runde, der nachts auch Abend-Platz ist, solange dort niemand aus der Runde steht.");
            sender.sendMessage("§7<Bewohner>: eigene Plätze eines Ladenbesitzers, zwischen denen er wechselt.");
            sender.sendMessage("§7nacht <Bewohner>: ein Abend-Platz, an dem nachts nur dieser Bewohner steht.");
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
        List<String> staying = new ArrayList<>();
        for (Resident resident : Resident.ALL) {
            if (resident.wanders() && !TownNpcs.inRound(resident)) staying.add(resident.name());
            if (!TownNpcs.choice(resident).isEmpty()) {
                sender.sendMessage("§7Nur an gewählten Plätzen: §f" + resident.name() + " §8» " + xyz.jupp.minecraft.town.TownAdminView.choiceText(resident));
            }
        }
        if (!staying.isEmpty()) sender.sendMessage("§7Aus der Runde genommen (fester Platz): §f" + String.join("§7, §f", staying));
        sender.sendMessage("§7/dorf platz art <runde|nacht|tagnacht> <Name> ... §7(umstellen, bleibt, wo er ist)");
        sender.sendMessage("§7/dorf platz setzen <Name> [runde|nacht [<Bewohner>]|tagnacht|<Bewohner>] §8| §7entfernen <Name> §8| §7wechsel §8| §7zeigen");
        sender.sendMessage("§7Pro Bewohner: §f/dorf runde §7(wechselt mit oder nicht), §f/dorf nacht §7(nachts woanders), §f/dorf nur §7(nur bestimmte Plätze)");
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
            TownNpcs.setChangesAtNight(resident, closes);
            if (resident.keeper()) {
                say(sender, resident.color() + resident.name() + (closes
                        ? " §fschließt jetzt nachts und steht dann an einem Abend-Platz. §7Plätze dafür: §f/dorf platz setzen <Name> nacht§7; "
                        + "ohne freien Platz ist der Bewohner über Nacht nicht in der Stadt."
                        : " §fhat wieder Tag und Nacht geöffnet."));
            } else {
                say(sender, resident.color() + resident.name() + (closes
                        ? " §fsteht jetzt nachts an einem Abend-Platz und am Morgen wieder wie am Tag. §7Plätze dafür: §f/dorf platz setzen <Name> nacht§7; "
                        + "ohne freien Platz ändert die Nacht nichts."
                        + (TownNpcs.inRound(resident) ? " Soll " + resident.name() + " nur nachts wechseln: §f/dorf runde " + resident.id() + " aus" : "")
                        : " §fsteht nachts wieder wie am Tag."));
            }
            return;
        }
        List<String> closing = new ArrayList<>();
        List<String> others = new ArrayList<>();
        for (Resident resident : Resident.ALL) {
            if (!TownNpcs.changesAtNight(resident)) continue;
            if (resident.keeper()) closing.add(resident.name() + (TownNpcs.offDuty(resident) ? " §7(hat gerade Feierabend)" : ""));
            else others.add(resident.name());
        }
        say(sender, "§fNachts geschlossen: " + (closing.isEmpty() ? "§7niemand" : "§f" + String.join("§7, §f", closing)));
        sender.sendMessage("§fNachts woanders, ohne Laden: " + (others.isEmpty() ? "§7niemand" : "§f" + String.join("§7, §f", others)));
        sender.sendMessage("§7Wer schließt, steht in der Nacht (im Spiel) an einem Abend-Platz und redet nur. Am Morgen ist der Laden wieder offen.");
        sender.sendMessage("§7Wer keinen Laden hat, steht in der Nacht an einem Abend-Platz und am Morgen wieder wie am Tag.");
        sender.sendMessage("§7/dorf nacht <Bewohner> an|aus");
    }

    private void round(CommandSender sender, String[] args) {
        if (args.length >= 3) {
            Resident resident = resident(sender, args[1]);
            if (resident == null) return;
            boolean in = args[2].equalsIgnoreCase("an");
            if (!in && !args[2].equalsIgnoreCase("aus")) {
                say(sender, "§f/dorf runde <Bewohner> an|aus");
                return;
            }
            if (!resident.wanders()) {
                say(sender, "§f" + resident.name() + " §cwechselt nicht in der Runde. §7Ladenbesitzer und Fritzi stehen am festen Platz oder an eigenen "
                        + "Plätzen: §f/dorf platz setzen <Name> " + resident.id());
                return;
            }
            TownNpcs.setInRound(resident, in);
            say(sender, resident.color() + resident.name() + (in
                    ? " §fwechselt wieder in der Runde mit, alle zweieinhalb Stunden."
                    : " §fist aus der Runde genommen und steht am festen Platz" + (TownNpcs.changesAtNight(resident) ? ", nachts an einem Abend-Platz."
                    : ". §7Soll " + resident.name() + " nur nachts woanders stehen: §f/dorf nacht " + resident.id() + " an")));
            if (!in) xyz.jupp.minecraft.town.TownAdminView.fixedPlaceNotes(resident).forEach(sender::sendMessage);
            return;
        }
        List<String> staying = new ArrayList<>();
        for (Resident resident : Resident.ALL) {
            if (resident.wanders() && !TownNpcs.inRound(resident)) staying.add(resident.name() + (TownNpcs.changesAtNight(resident) ? " §7(nachts woanders)" : ""));
        }
        say(sender, "§fAus der Runde genommen: " + (staying.isEmpty() ? "§7niemand" : "§f" + String.join("§7, §f", staying)));
        sender.sendMessage("§7Wer keinen Laden hat, wechselt sonst alle zweieinhalb Stunden reihum an den Plätzen der Runde.");
        sender.sendMessage("§7Aus der Runde genommen steht ein Bewohner am festen Platz; mit §f/dorf nacht <Bewohner> an §7nur nachts woanders.");
        sender.sendMessage("§7/dorf runde <Bewohner> an|aus");
    }

    private void only(CommandSender sender, String[] args) {
        if (args.length < 2) {
            say(sender, "§fAuswahl an Plätzen");
            boolean any = false;
            for (Resident resident : Resident.ALL) {
                if (TownNpcs.choice(resident).isEmpty()) continue;
                any = true;
                sender.sendMessage(" " + resident.color() + resident.name() + " §8» " + xyz.jupp.minecraft.town.TownAdminView.choiceText(resident));
            }
            if (!any) sender.sendMessage("§7Niemand hat eine Auswahl: Jeder steht an allen Plätzen der Runde und des Abends.");
            sender.sendMessage("§7Die Auswahl gilt je Art von Platz: Wer nur Plätze der Runde gewählt bekommt, steht abends weiter an jedem Abend-Platz.");
            sender.sendMessage("§7/dorf nur <Bewohner> <Platz> [<Platz> ...] §8| §7/dorf nur <Bewohner> alle");
            return;
        }
        Resident resident = resident(sender, args[1]);
        if (resident == null) return;
        if (args.length < 3) {
            java.util.Set<String> chosen = TownNpcs.choice(resident);
            // a choice of resting spots only limits nothing
            boolean counts = chosen.stream().anyMatch(name -> !TownNpcs.rests(resident, name));
            say(sender, resident.color() + resident.name() + (chosen.isEmpty() ? " §fhat keine Auswahl und steht an allen Plätzen."
                    : counts ? " §fsteht nur an gewählten Plätzen:" : " §fhat nur ruhende Plätze in der Auswahl und steht an allen Plätzen:"));
            if (!chosen.isEmpty()) choiceNotes(resident).forEach(sender::sendMessage);
            sender.sendMessage("§7/dorf nur " + resident.id() + " <Platz> [<Platz> ...] §8| §7/dorf nur " + resident.id() + " alle");
            return;
        }
        if (args.length == 3 && args[2].equalsIgnoreCase("alle")) {
            TownNpcs.setChoice(resident, List.of());
            say(sender, resident.color() + resident.name() + " §fsteht wieder an allen Plätzen.");
            return;
        }
        List<String> names = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            String name = args[i].toLowerCase(Locale.ROOT);
            if (name.equals("alle")) {
                say(sender, "§f/dorf nur " + resident.id() + " alle §7hebt die Auswahl auf, ohne weitere Namen dahinter.");
                return;
            }
            TownNpcs.Spot spot = TownNpcs.spot(name);
            if (spot == null) {
                say(sender, "§cDen Platz §f" + name + " §cgibt es nicht. §7/dorf platz");
                return;
            }
            if (!TownNpcs.choosable(resident, spot)) {
                say(sender, "§cPlatz §e" + name + " §ckommt für " + resident.name() + " nicht in Frage. §7Zur Auswahl stehen Plätze des Abends"
                        + (resident.wanders() ? " und der Runde." : "; ein Ladenbesitzer wechselt nicht in der Runde, und eigene Plätze gehören schon nur einem."));
                return;
            }
            if (!names.contains(name)) names.add(name);
        }
        TownNpcs.setChoice(resident, names);
        say(sender, resident.color() + resident.name() + " §fsteht jetzt nur noch an gewählten Plätzen §7(wirkt in ein paar Sekunden):");
        choiceNotes(resident).forEach(sender::sendMessage);
        sender.sendMessage("§7Alle wieder: §f/dorf nur " + resident.id() + " alle");
    }

    // what a resident's choice means right now, per kind of spot, and what keeps it from showing
    private static List<String> choiceNotes(Resident resident) {
        List<String> round = new ArrayList<>();
        List<String> evening = new ArrayList<>();
        for (String name : TownNpcs.choice(resident)) {
            TownNpcs.Spot spot = TownNpcs.spot(name);
            // a spot for day and night counts for both
            if (spot != null && spot.ofRound()) round.add(name);
            if (spot != null && spot.ofEvening()) evening.add(name);
        }
        List<String> notes = new ArrayList<>();
        // a kind of spot the resident does not use right now is said so, a choice among it is kept for later
        if (resident.wanders()) {
            boolean in = TownNpcs.inRound(resident);
            notes.add(" §7Runde: " + (!round.isEmpty() ? "§e" + String.join("§7, §e", round) : in ? "§falle Plätze" : "§fnimmt nicht teil")
                    + (!round.isEmpty() && !in ? " §7(wirkt erst mit §f/dorf runde " + resident.id() + " an§7)" : ""));
        }
        boolean night = TownNpcs.changesAtNight(resident);
        notes.add(" §7Abend: " + (!evening.isEmpty() ? "§e" + String.join("§7, §e", evening) : night ? "§falle Plätze" : "§fnachts nicht woanders")
                + (!evening.isEmpty() && !night ? " §7(wirkt erst mit §f/dorf nacht " + resident.id() + " an§7)" : ""));
        return notes;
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
                case "platz" -> Stream.of("liste", "setzen", "art", "entfernen", "wechsel", "zeigen");
                case "nacht", "nur" -> Resident.ALL.stream().map(Resident::id);
                case "runde" -> Resident.ALL.stream().filter(Resident::wanders).map(Resident::id);
                default -> Stream.empty();
            };
        } else if (args.length == 3 && (args[0].equalsIgnoreCase("nacht") || args[0].equalsIgnoreCase("runde"))) {
            options = Stream.of("an", "aus");
        } else if (args.length >= 3 && args[0].equalsIgnoreCase("nur")) {
            Resident resident = Resident.byId(args[1].toLowerCase(Locale.ROOT));
            List<String> typedBefore = List.of(args).subList(2, args.length - 1);
            Stream<String> names = resident == null ? Stream.empty() : TownNpcs.spots().stream()
                    .filter(spot -> TownNpcs.choosable(resident, spot)).map(TownNpcs.Spot::name).filter(name -> !typedBefore.contains(name));
            options = args.length == 3 ? Stream.concat(Stream.of("alle"), names) : names;
        } else if (args.length == 4 && args[0].equalsIgnoreCase("platz") && args[1].equalsIgnoreCase("setzen")) {
            options = Stream.concat(Stream.of(TownNpcs.Spot.ROUND, TownNpcs.Spot.NIGHT, TownNpcs.Spot.ALWAYS),
                    Resident.ALL.stream().filter(resident -> !resident.wanders()).map(Resident::id));
        } else if (args.length == 5 && args[0].equalsIgnoreCase("platz") && args[1].equalsIgnoreCase("setzen") && args[3].equalsIgnoreCase(TownNpcs.Spot.NIGHT)) {
            // a spot of the evening for one resident alone
            options = Resident.ALL.stream().map(Resident::id);
        } else if (args.length == 3 && args[0].equalsIgnoreCase("platz") && args[1].equalsIgnoreCase("art")) {
            options = SHARED.stream();
        } else if (args.length >= 4 && args[0].equalsIgnoreCase("platz") && args[1].equalsIgnoreCase("art")) {
            // the spots that would change, without the ones typed already
            String use = args[2].toLowerCase(Locale.ROOT);
            List<String> typedBefore = List.of(args).subList(3, args.length - 1);
            options = TownNpcs.spots().stream().filter(spot -> !spot.use().equals(use)).map(TownNpcs.Spot::name)
                    .filter(name -> !typedBefore.contains(name));
        } else if (args.length == 3 && args[0].equalsIgnoreCase("platz") && args[1].equalsIgnoreCase("entfernen")) {
            options = TownNpcs.spots().stream().map(TownNpcs.Spot::name);
        } else if (args.length == 3 && args[0].equalsIgnoreCase("ki") && args[1].equalsIgnoreCase("test")) {
            options = Resident.ALL.stream().map(Resident::id);
        }
        return options.filter(option -> option.toLowerCase(Locale.ROOT).startsWith(typed)).toList();
    }

}
