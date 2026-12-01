package xyz.jupp.minecraft.town;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.inventory.Items;
import xyz.jupp.minecraft.utils.ChatPrompt;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The admins' menu of the town ({@code /dorf}): everyone at a glance, one page of settings per resident (place here,
 * remove, somewhere else at night, in the round or not, spots of their own, the choice of spots), and the spots. It only
 * calls what the {@code /dorf} commands call;
 * a spot's name is asked for in the chat, because the villagers are told it as the name of the place.
 * Main thread; nothing here waits (what is stored goes to a worker in the classes behind it).
 */
public final class TownAdminView implements InventoryHolder {

    private static final int SIZE = 54;
    private static final String NAME_RULE = "[a-z0-9äöüß_-]{1,48}";

    // clicks right after a new layout are ignored: the second click of a double click would hit the new page's button
    private static final long CLICK_COOLDOWN_MILLIS = 300;
    // the bottom row of every page
    private static final int SLOT_BACK = 45;
    private static final int SLOT_CLOSE = 53;
    // main page
    private static final int SLOT_SHOPS = 0;
    private static final int SLOT_SPOTS = 2;
    private static final int SLOT_ROUND = 3;
    private static final int SLOT_ALL_OFFERS = 4;
    private static final int SLOT_RUMOURS = 5;
    private static final int SLOT_AI = 6;
    private static final int SLOT_TEXTS = 7;
    private static final int SLOT_FORGET = 8;
    private static final int LIST_FROM = 9;
    private static final int LIST_UNTIL = 44;
    // more residents than fit on the main page: the bottom row turns the pages
    private static final int SLOT_PREV_RESIDENTS = 48;
    private static final int SLOT_NEXT_RESIDENTS = 50;
    // a resident's page
    private static final int SLOT_WHO = 4;
    private static final int SLOT_PLACE = 19;
    private static final int SLOT_VISIT = 20;
    private static final int SLOT_NIGHT = 21;
    private static final int SLOT_OFFERS = 22;
    private static final int SLOT_OWN_SPOT = 23;
    private static final int SLOT_CHOICE = 24;
    private static final int SLOT_REMOVE = 25;
    private static final int SLOT_TEST = 49;
    private static final int OWN_FROM = 28;
    private static final int OWN_UNTIL = 34;
    // a row of its own: the resident's own spots of the evening
    private static final int SLOT_OWN_EVENING = 37;
    private static final int EVENING_FROM = 38;
    private static final int EVENING_UNTIL = 43;
    // the spots' page
    private static final int SLOT_ADD_ROUND = 0;
    private static final int SLOT_ADD_NIGHT = 1;
    private static final int SLOT_ADD_ALWAYS = 2;
    private static final int SLOT_MARKS = 5;
    // a resident's choice of spots
    private static final int SLOT_HELP = 0;
    private static final int SLOT_CLEAR = 8;

    private enum Page { MAIN, RESIDENT, SPOTS, CHOICE }

    private final Inventory inventory;
    // whose menu this is: some of it is per admin (the marks of the spots)
    private final Player viewer;
    private Page page = Page.MAIN;
    private @Nullable Resident resident;
    // which page of the residents the main page shows; kept while the admin goes into a resident and back
    private int residentsPage;
    // what the slots of the page shown right now stand for
    private final Map<Integer, Resident> residents = new HashMap<>();
    private final Map<Integer, String> spots = new HashMap<>();
    // the use each listed spot had when the page was drawn: a right click only does what the page offered
    private final Map<String, String> shownUses = new HashMap<>();
    // the spots to choose from on the page of a resident's choice
    private final Map<Integer, String> choices = new HashMap<>();
    private long ignoreClicksUntil;
    // what the resident's page showed, so a click on a view that is out of date does not do the opposite
    private boolean shownCloses;
    private boolean shownInRound;
    private Set<String> shownChoice = Set.of();

    private TownAdminView(Player viewer) {
        this.viewer = viewer;
        this.inventory = Bukkit.createInventory(this, SIZE, Text.section("§8Dorf: Bewohner und Plätze"));
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }

    /** {@code /dorf} (main thread, admins). */
    public static void open(@NotNull Player player) {
        TownAdminView view = new TownAdminView(player);
        view.render();
        player.openInventory(view.inventory);
    }

    // after a question in the chat: the same page again, and the same page of the residents behind it
    private void reopen(Player player, Page page, @Nullable Resident resident) {
        if (!player.isOnline()) return;
        TownAdminView view = new TownAdminView(player);
        view.page = page;
        view.resident = resident;
        view.residentsPage = residentsPage;
        view.render();
        player.openInventory(view.inventory);
    }


    /* what is shown */

    private void render() {
        inventory.clear();
        residents.clear();
        spots.clear();
        shownUses.clear();
        choices.clear();
        inventory.setItem(SLOT_CLOSE, Items.named(Material.BARRIER, "§cSchließen", List.of()));
        switch (page) {
            case MAIN -> renderMain();
            case RESIDENT -> renderResident();
            case SPOTS -> renderSpots();
            case CHOICE -> renderChoice();
        }
    }

    private void renderMain() {
        boolean closed = TownRepository.closed();
        inventory.setItem(SLOT_SHOPS, Items.named(closed ? Material.BARRIER : Material.BELL, closed ? "§c§lGESTOPPT: §fStadtläden" : "§aStadtläden offen", List.of(
                "§7Alle Läden und Stände der Bewohner.", "§7(derselbe Schalter wie in /wirtschaft)", "",
                closed ? "§e» Klick: wieder freigeben" : "§e» Shift + Klick: stoppen")));
        int round = 0, night = 0, always = 0, own = 0;
        for (TownNpcs.Spot spot : TownNpcs.spots()) {
            if (spot.use().equals(TownNpcs.Spot.ROUND)) round++;
            else if (spot.use().equals(TownNpcs.Spot.NIGHT)) night++;
            else if (spot.use().equals(TownNpcs.Spot.ALWAYS)) always++;
            else own++;
        }
        inventory.setItem(SLOT_SPOTS, Items.named(Material.COMPASS, "§fPlätze", List.of(
                "§7Runde der Bewohner ohne Laden: §f" + round, "§7Abend-Plätze: §f" + night, "§7Für Tag und Nacht: §f" + always,
                "§7Eigene Plätze: §f" + own, "", "§e» Klick: Plätze ansehen und setzen")));
        inventory.setItem(SLOT_ROUND, Items.named(Material.CLOCK, "§fRunde", List.of(
                "§7Die Bewohner ohne Laden und wer eigene Plätze", "§7hat, stehen alle zweieinhalb Stunden woanders.",
                "§7Nächster Wechsel in §f" + (TownNpcs.untilWanderMillis() / 60_000 + 1) + " Min", "", "§e» Shift + Klick: jetzt wechseln")));
        inventory.setItem(SLOT_ALL_OFFERS, Items.named(Material.CHEST, "§fAlle Angebote von heute", List.of(
                "§7Jeder Laden mit Ware, Preis und Verkauf.", "", "§e» Klick: Liste in den Chat")));
        inventory.setItem(SLOT_RUMOURS, Items.named(Material.PAPER, "§fExtrablatt", List.of(
                "§7Was Fritzi gerade für 10 Schilling erzählen", "§7würde, mit wahr, gelogen oder Klatsch.", "", "§e» Klick: acht Beispiele in den Chat")));
        List<String> ai = new ArrayList<>();
        // the status lines are written for the chat: wrapped to the width of a tooltip
        for (String line : TownAi.status()) {
            StringBuilder row = new StringBuilder();
            for (String word : line.replaceAll("§.", "").split(" ")) {
                if (!row.isEmpty() && row.length() + 1 + word.length() > 44) {
                    ai.add("§7" + row);
                    row.setLength(0);
                }
                if (!row.isEmpty()) row.append(' ');
                row.append(word);
            }
            if (!row.isEmpty()) ai.add("§7" + row);
        }
        boolean off = TownAi.switchedOff();
        ai.add("");
        ai.add(off ? "§e» Klick: wieder einschalten" : "§e» Shift + Klick: ausschalten §7(bis zum Neustart)");
        ai.add("§7Testen: auf der Seite eines Bewohners.");
        inventory.setItem(SLOT_AI, Items.named(Material.ENCHANTED_BOOK, "§fGespräche mit KI" + (off ? " §c(ausgeschaltet)" : ""), ai));
        inventory.setItem(SLOT_FORGET, Items.named(Material.SPONGE, "§fSpieler vergessen", List.of(
                "§7Alle Bewohner vergessen, was sie aus", "§7Gesprächen über einen Spieler wissen.", "", "§e» Klick: Namen im Chat eingeben")));
        inventory.setItem(SLOT_TEXTS, Items.named(Material.WRITABLE_BOOK, "§fTexte neu lesen", List.of(
                "§7Rollen, feste Sprüche, Wissen und Gerüchte", "§7aus plugins/kpub/town/ oder dem Plugin.", "", "§e» Klick: neu lesen")));

        int perPage = LIST_UNTIL - LIST_FROM + 1;
        int pages = residentPages();
        residentsPage = Math.clamp(residentsPage, 0, pages - 1);
        int slot = LIST_FROM;
        for (Resident each : Resident.ALL.subList(residentsPage * perPage, Math.min(Resident.ALL.size(), (residentsPage + 1) * perPage))) {
            residents.put(slot, each);
            inventory.setItem(slot++, icon(each, "§e» Klick: einstellen"));
        }
        if (pages > 1) {
            String at = "§7Seite §f" + (residentsPage + 1) + "§7 von §f" + pages;
            if (residentsPage > 0) {
                inventory.setItem(SLOT_PREV_RESIDENTS, Items.named(Material.ARROW, "§fVorige Bewohner", List.of(at, "", "§e» Klick: zurückblättern")));
            }
            if (residentsPage < pages - 1) {
                inventory.setItem(SLOT_NEXT_RESIDENTS, Items.named(Material.ARROW, "§fWeitere Bewohner", List.of(at, "", "§e» Klick: weiterblättern")));
            }
        }
    }

    // a resident as an item: who that is and how things stand
    private static ItemStack icon(Resident resident, @Nullable String action) {
        Shop shop = Shops.get(resident.shop());
        Material material = shop != null ? shop.icon() : resident.id().equals(Rumours.SELLER) ? Material.PAPER
                : resident.child() ? Material.EGG : Material.VILLAGER_SPAWN_EGG;
        String about = TownTexts.persona(resident).about();
        int colon = about.indexOf(':');
        List<String> lore = new ArrayList<>();
        lore.add("§7" + (colon > 0 ? about.substring(0, colon) : about.isEmpty() ? resident.name() : about));
        if (shop != null) lore.add("§7Laden: §f" + shop.title());
        lore.add("");
        lore.add(state(resident));
        String spot = TownNpcs.spotOf(resident);
        if (spot != null) lore.add("§7Steht am Platz §e" + spot);
        if (resident.keeper()) lore.add("§7Nachts geschlossen: " + (TownNpcs.changesAtNight(resident) ? "§aja" : "§fnein"));
        else if (TownNpcs.changesAtNight(resident)) lore.add("§7Nachts woanders: §aja");
        if (resident.wanders()) {
            lore.add(!TownNpcs.inRound(resident) ? "§7Aus der Runde genommen: fester Platz"
                    : TownNpcs.hasSpots() ? "§7Wechselt in der Runde mit" : "§7Würde in der Runde wechseln (noch keine Plätze)");
        }
        // a chosen spot that rests (a keeper's, now a spot of the round) limits nothing
        Set<String> counts = new TreeSet<>();
        for (String name : TownNpcs.choice(resident)) {
            TownNpcs.Spot chosen = TownNpcs.spot(name);
            if (chosen != null && TownNpcs.choosable(resident, chosen)) counts.add(name);
        }
        if (!counts.isEmpty()) lore.add("§7Nur an: " + listed(counts));
        // two at one fixed place: only one of them can stand there
        // a keeper's stall counts too: of two put into each other only one stands there (and only that one closes at night)
        Resident shares = !resident.wanders() || !TownNpcs.inRound(resident) ? TownNpcs.sharesHome(resident) : null;
        if (shares != null) lore.add("§cFester Platz doppelt belegt (mit " + shares.name() + ")");
        if (action != null) {
            lore.add("");
            lore.add(action);
        }
        return Items.named(material, resident.entityName(), lore);
    }

    // a few names, and how many more there are
    private static String listed(Set<String> names) {
        List<String> shown = new ArrayList<>(names);
        int more = Math.max(0, shown.size() - 3);
        return "§e" + String.join("§7, §e", shown.subList(0, shown.size() - more)) + (more > 0 ? " §7+" + more : "");
    }

    // what the resident's choice says about the round or the evening: all spots, or the chosen ones (a spot for day and night is in both)
    private static String chosenOf(Resident resident, boolean round) {
        Set<String> here = new TreeSet<>();
        for (String name : TownNpcs.choice(resident)) {
            TownNpcs.Spot spot = TownNpcs.spot(name);
            if (spot != null && (round ? spot.ofRound() : spot.ofEvening())) here.add(name);
        }
        return here.isEmpty() ? "§falle" : listed(here);
    }

    private static String state(Resident resident) {
        if (!TownNpcs.inTown(resident)) return "§7Nicht aufgestellt";
        if (TownNpcs.away(resident)) return TownNpcs.offDuty(resident) ? "§eFeierabend, über Nacht nicht in der Stadt" : "§eDiese Runde nicht in der Stadt";
        if (TownNpcs.offDuty(resident)) return "§eHat Feierabend";
        return TownNpcs.find(resident) != null ? "§aSteht in der Stadt" : "§aAufgestellt §7(Chunk gerade nicht geladen)";
    }

    private void renderResident() {
        Resident who = resident;
        if (who == null) return;
        inventory.setItem(SLOT_BACK, Items.named(Material.ARROW, "§7Zurück zur Übersicht", List.of()));
        inventory.setItem(SLOT_WHO, icon(who, null));
        boolean placed = TownNpcs.inTown(who);
        inventory.setItem(SLOT_PLACE, Items.named(Material.ARMOR_STAND, placed ? "§fHierher versetzen" : "§fHier aufstellen", List.of(
                "§7" + who.name() + " steht dann, wo du jetzt stehst,", "§7mit deiner Blickrichtung. Das ist der", "§7feste Platz (der Stand eines Ladenbesitzers).",
                "§7Wer Plätze hat, geht danach wieder dorthin.", "",
                placed ? "§e» Shift + Klick: versetzen §7(der alte Platz ist dann weg)" : "§e» Klick: aufstellen")));
        inventory.setItem(SLOT_VISIT, Items.named(Material.ENDER_PEARL, "§fHingehen", List.of(
                "§7Bringt dich zu " + who.name() + " oder an den festen Platz.", "", "§e» Klick: teleportieren")));
        Shop shop = Shops.get(who.shop());
        boolean closes = TownNpcs.changesAtNight(who);
        shownCloses = closes;
        if (who.keeper()) {
            inventory.setItem(SLOT_NIGHT, Items.named(closes ? Material.RED_BED : Material.LANTERN, "§fNachts geschlossen: " + (closes ? "§aja" : "§fnein"), List.of(
                    "§7In der Nacht (im Spiel) ist der Laden zu und", "§7" + who.name() + " steht an einem Abend-Platz und", "§7redet nur. Ohne freien Platz: nicht in der Stadt.",
                    "§7Am Morgen wieder am Stand.", "", "§e» Klick: umschalten §7(wirkt in ein paar Sekunden)")));
        } else {
            List<String> lore = new ArrayList<>(List.of(
                    "§7In der Nacht (im Spiel) steht " + who.name() + " an", "§7einem Abend-Platz, am Morgen wieder wie am Tag.",
                    "§7Ohne freien Abend-Platz ändert die Nacht nichts."));
            if (who.wanders()) lore.add("§7Nur nachts wechseln: das hier an, Runde aus.");
            lore.add("");
            lore.add("§e» Klick: umschalten §7(wirkt in ein paar Sekunden)");
            inventory.setItem(SLOT_NIGHT, Items.named(closes ? Material.RED_BED : Material.LANTERN, "§fNachts woanders: " + (closes ? "§aja" : "§fnein"), lore));
        }
        if (shop != null) {
            List<String> lore = new ArrayList<>();
            for (Offer offer : shop.today()) {
                int net = offer.net();
                lore.add("§f" + offer.counted() + " §7" + (offer.tax() == null ? net : net + "+" + offer.taxOn(net)) + " Schilling, verkauft "
                        + TownRepository.soldToday(shop, offer) + "/" + offer.stock() + (offer.always() ? " §7(jeden Tag)" : offer.rare() ? " §d(selten)" : ""));
            }
            if (lore.isEmpty()) lore.add("§7Heute nichts.");
            if (TownRepository.closed()) lore.add("§cDie Stadtläden sind gestoppt.");
            inventory.setItem(SLOT_OFFERS, Items.named(shop.icon(), "§fAngebot heute: " + shop.title(), lore));
        }
        List<String> choice = new ArrayList<>();
        choice.add("§7An welchen Plätzen " + who.name() + " stehen darf.");
        if (who.wanders()) choice.add("§7Runde: " + chosenOf(who, true));
        choice.add("§7Abend: " + chosenOf(who, false));
        choice.add("");
        choice.add("§e» Klick: Plätze auswählen");
        inventory.setItem(SLOT_CHOICE, Items.named(Material.MAP, "§fNur bestimmte Plätze", choice));
        if (who.wanders()) {
            boolean in = TownNpcs.inRound(who);
            shownInRound = in;
            Location home = TownNpcs.homeOf(who);
            inventory.setItem(SLOT_OWN_SPOT, Items.named(in ? Material.OAK_SIGN : Material.OAK_FENCE, "§fWechselt in der Runde: " + (in ? "§aja" : "§fnein"), List.of(
                    "§7Mit ja steht " + who.name() + " alle zweieinhalb", "§7Stunden an einem anderen Platz der Runde.",
                    "§7Mit nein am festen Platz (wo aufgestellt):", home == null ? "§7noch keiner, bleibt stehen wie jetzt"
                            : "§f" + home.getWorld().getName() + " " + home.getBlockX() + " " + home.getBlockY() + " " + home.getBlockZ(),
                    "", "§e» Klick: umschalten §7(wirkt in ein paar Sekunden)")));
        } else {
            inventory.setItem(SLOT_OWN_SPOT, Items.named(Material.OAK_SIGN, "§fEigenen Platz hier setzen", List.of(
                    "§7Mit eigenen Plätzen wechselt " + who.name(), "§7alle zweieinhalb Stunden zwischen ihnen.", "§7Der Stand selbst gehört nicht dazu: Setz",
                    "§7dort auch einen, wenn er dabei sein soll.", "", "§e» Klick: Namen im Chat eingeben")));
            Map<Resident, TownNpcs.Spot> places = TownNpcs.places();
            int slot = OWN_FROM;
            int more = 0;
            for (TownNpcs.Spot spot : TownNpcs.spots()) {
                if (!spot.use().equals(who.id())) continue;
                if (slot > OWN_UNTIL) {
                    more++;
                    continue;
                }
                spots.put(slot, spot.name());
                shownUses.put(spot.name(), spot.use());
                inventory.setItem(slot++, spotIcon(spot, places));
            }
            if (more > 0) inventory.setItem(OWN_UNTIL + 1, Items.named(Material.GRAY_DYE, "§7+" + more + " weitere Plätze", List.of("§7Alle: §f/dorf platz")));
        }
        inventory.setItem(SLOT_OWN_EVENING, Items.named(Material.SOUL_LANTERN, "§fEigenen Abend-Platz hier setzen", List.of(
                "§7Nur " + who.name() + " steht nachts dort, sonst", "§7wird niemand hingeschickt. Mit mehreren ist", "§7es jede Nacht der nächste.",
                "§7Schaltet dabei „" + (who.keeper() ? "Nachts geschlossen" : "Nachts woanders") + "“ ein.", "", "§e» Klick: Namen im Chat eingeben")));
        Map<Resident, TownNpcs.Spot> standing = TownNpcs.places();
        String evening = TownNpcs.Spot.eveningOf(who);
        int at = EVENING_FROM;
        int beyond = 0;
        for (TownNpcs.Spot spot : TownNpcs.spots()) {
            if (!spot.use().equals(evening)) continue;
            if (at > EVENING_UNTIL) {
                beyond++;
                continue;
            }
            spots.put(at, spot.name());
            shownUses.put(spot.name(), spot.use());
            inventory.setItem(at++, spotIcon(spot, standing));
        }
        if (beyond > 0) inventory.setItem(EVENING_UNTIL + 1, Items.named(Material.GRAY_DYE, "§7+" + beyond + " weitere Abend-Plätze", List.of("§7Alle: §f/dorf platz")));
        inventory.setItem(SLOT_TEST, Items.named(Material.ENCHANTED_BOOK, "§fGespräch testen", List.of(
                "§7Fragt das Sprachmodell dreimal als " + who.name(), "§7und zeigt Antworten, Dauer und Kosten im Chat.",
                TownAi.ready() ? "§7Die Gespräche mit KI sind bereit." : "§cDie Gespräche mit KI sind gerade nicht bereit.", "",
                "§e» Klick: testen")));
        if (placed) {
            inventory.setItem(SLOT_REMOVE, Items.named(Material.TNT, "§cAus der Stadt nehmen", List.of(
                    "§7Entfernt " + who.name() + ". Plätze und", "§7Einstellungen bleiben erhalten.", "", "§e» Shift + Klick: entfernen")));
        }
    }

    private static ItemStack spotIcon(TownNpcs.Spot spot, Map<Resident, TownNpcs.Spot> places) {
        Resident alone = spot.eveningOwner();
        boolean always = spot.use().equals(TownNpcs.Spot.ALWAYS);
        Material material = spot.use().equals(TownNpcs.Spot.ROUND) ? Material.OAK_SIGN : spot.use().equals(TownNpcs.Spot.NIGHT) ? Material.LANTERN
                : always ? Material.DAYLIGHT_DETECTOR : alone != null ? Material.SOUL_LANTERN : Material.NAME_TAG;
        Resident owner = Resident.byId(spot.use());
        List<String> lore = new ArrayList<>();
        lore.add("§7" + (spot.use().equals(TownNpcs.Spot.ROUND) ? "Runde der Bewohner ohne Laden" : spot.use().equals(TownNpcs.Spot.NIGHT) ? "Abend-Platz"
                : always ? "Für Tag und Nacht: Runde, nachts auch Abend" : alone != null ? "Eigener Abend-Platz von " + alone.name()
                : "Eigener Platz von " + (owner == null ? spot.use() : owner.name())));
        lore.add("§7" + spot.world() + " " + (int) Math.floor(spot.x()) + " " + (int) Math.floor(spot.y()) + " " + (int) Math.floor(spot.z()));
        for (Map.Entry<Resident, TownNpcs.Spot> place : places.entrySet()) {
            if (place.getValue().equals(spot)) lore.add("§7Gerade dran: §f" + place.getKey().name());
        }
        List<String> chosenBy = new ArrayList<>();
        for (Resident each : Resident.ALL) {
            if (TownNpcs.choice(each).contains(spot.name())) chosenBy.add(each.name() + (TownNpcs.choosable(each, spot) ? "" : " §7(ruht)§f"));
        }
        if (!chosenBy.isEmpty()) {
            int more = Math.max(0, chosenBy.size() - 3);
            lore.add("§7Ausgewählt für: §f" + String.join("§7, §f", chosenBy.subList(0, chosenBy.size() - more)) + (more > 0 ? " §7+" + more : ""));
        }
        String told = Talk.placeNote(spot.name());
        lore.add(told == null ? "§7Der Name sagt den Bewohnern nichts über den Ort." : "§7Ortsnotiz für die Bewohner: §f" + told);
        lore.add("");
        lore.add("§e» Klick: hingehen");
        String next = nextShared(spot.use());
        if (next != null) lore.add("§e» Rechtsklick: wird " + kindOf(next) + " §7(bleibt, wo er ist)");
        lore.add("§e» Shift + Klick: Platz entfernen");
        return Items.named(material, "§e" + spot.name(), lore);
    }

    private void renderSpots() {
        inventory.setItem(SLOT_BACK, Items.named(Material.ARROW, "§7Zurück zur Übersicht", List.of()));
        inventory.setItem(SLOT_ADD_ROUND, Items.named(Material.OAK_SIGN, "§fPlatz der Runde hier setzen", List.of(
                "§7Für die Bewohner ohne Laden (außer Fritzi):", "§7Sie stehen reihum an diesen Plätzen. Bei zu", "§7wenigen setzt jede Runde jemand aus.", "",
                "§e» Klick: Namen im Chat eingeben")));
        inventory.setItem(SLOT_ADD_NIGHT, Items.named(Material.LANTERN, "§fAbend-Platz hier setzen", List.of(
                "§7Für Ladenbesitzer, die nachts schließen, und", "§7alle, die nachts woanders stehen sollen,", "§7zum Beispiel im Saloon.", "",
                "§e» Klick: Namen im Chat eingeben")));
        inventory.setItem(SLOT_ADD_ALWAYS, Items.named(Material.DAYLIGHT_DETECTOR, "§fPlatz für Tag und Nacht hier setzen", List.of(
                "§7Ein Platz der Runde, der nachts auch", "§7Abend-Platz ist: Steht dort nachts niemand", "§7aus der Runde, kommt jemand vom Abend hin.",
                "§7Wer aus der Runde nachts woanders steht,", "§7macht ihn dafür frei.", "",
                "§e» Klick: Namen im Chat eingeben")));
        inventory.setItem(SLOT_ROUND, Items.named(Material.CLOCK, "§fRunde", List.of(
                "§7Nächster Wechsel in §f" + (TownNpcs.untilWanderMillis() / 60_000 + 1) + " Min", "", "§e» Shift + Klick: jetzt wechseln")));
        boolean marks = SpotMarks.shows(viewer);
        inventory.setItem(SLOT_MARKS, Items.named(marks ? Material.ENDER_EYE : Material.ENDER_PEARL, "§fPlätze in der Welt anzeigen: " + (marks ? "§aan" : "§7aus"), List.of(
                "§7Zum Einrichten: Über jedem Platz schwebt ein", "§7leuchtender Block mit Name, Zweck und wer", "§7gerade dort steht. Nur du siehst das.",
                "§aGrün §7Runde, §bBlau §7Abend, §fWeiß §7Tag und Nacht,", "§6Orange §7eigener Platz, §dLila §7eigener Abend-Platz.", "§7Geht nach " + SpotMarks.minutes() + " Minuten von selbst aus.", "",
                marks ? "§e» Klick: ausschalten" : "§e» Klick: einschalten")));
        Map<Resident, TownNpcs.Spot> places = TownNpcs.places();
        // by name, so a spot keeps its slot when a right click gives it another use (the icon shows the use)
        List<TownNpcs.Spot> all = new ArrayList<>(TownNpcs.spots());
        all.sort(java.util.Comparator.comparing(TownNpcs.Spot::name));
        int slot = LIST_FROM;
        for (TownNpcs.Spot spot : all) {
            // the last slot says so if not everything fits
            if (slot == LIST_UNTIL && all.size() > LIST_UNTIL - LIST_FROM + 1) {
                inventory.setItem(slot, Items.named(Material.GRAY_DYE, "§7+" + (all.size() - (LIST_UNTIL - LIST_FROM)) + " weitere Plätze", List.of("§7Alle: §f/dorf platz")));
                break;
            }
            spots.put(slot, spot.name());
            shownUses.put(spot.name(), spot.use());
            inventory.setItem(slot++, spotIcon(spot, places));
        }
        if (slot == LIST_FROM) {
            inventory.setItem(22, Items.named(Material.GRAY_DYE, "§7Noch keine Plätze", List.of("§7Stell dich hin und setz oben einen.")));
        }
    }

    // the spots the resident can be limited to: click one, and they only stand at the chosen ones
    private void renderChoice() {
        Resident who = resident;
        if (who == null) return;
        inventory.setItem(SLOT_BACK, Items.named(Material.ARROW, "§7Zurück zu " + who.name(), List.of()));
        inventory.setItem(SLOT_WHO, icon(who, null));
        inventory.setItem(SLOT_HELP, Items.named(Material.BOOK, "§fNur bestimmte Plätze", who.wanders() ? List.of(
                "§7Klick einen Platz an, und " + who.name() + " steht", "§7nur noch an den ausgewählten.", "§7Die Auswahl gilt je Art von Platz: Ohne",
                "§7Auswahl bei den Plätzen der Runde bleiben", "§7dort alle, dasselbe für den Abend. Ein Platz", "§7für Tag und Nacht zählt bei beiden.") : List.of(
                "§7Klick einen Abend-Platz an, und " + who.name(), "§7steht nachts nur noch an den ausgewählten.", "§7Ohne Auswahl bleiben es alle Abend-Plätze.")));
        Set<String> chosen = TownNpcs.choice(who);
        shownChoice = chosen;
        if (!chosen.isEmpty()) {
            inventory.setItem(SLOT_CLEAR, Items.named(Material.BUCKET, "§fAuswahl aufheben", List.of(
                    "§7" + who.name() + " steht dann wieder an allen Plätzen.", "", "§e» Shift + Klick: aufheben")));
        }
        // the round first, then the spots for day and night, then the evening
        List<TownNpcs.Spot> all = new ArrayList<>();
        boolean roundChosen = false, nightChosen = false;
        for (String use : List.of(TownNpcs.Spot.ROUND, TownNpcs.Spot.ALWAYS, TownNpcs.Spot.NIGHT)) {
            for (TownNpcs.Spot spot : TownNpcs.spots()) {
                if (!spot.use().equals(use) || !TownNpcs.choosable(who, spot)) continue;
                all.add(spot);
                if (chosen.contains(spot.name())) {
                    if (spot.ofRound()) roundChosen = true;
                    if (spot.ofEvening()) nightChosen = true;
                }
            }
        }
        int slot = LIST_FROM;
        for (TownNpcs.Spot spot : all) {
            // the last slot says so if not everything fits
            if (slot == LIST_UNTIL && all.size() > LIST_UNTIL - LIST_FROM + 1) {
                inventory.setItem(slot, Items.named(Material.GRAY_DYE, "§7+" + (all.size() - (LIST_UNTIL - LIST_FROM)) + " weitere Plätze",
                        List.of("§7Auswählen: §f/dorf nur " + who.id() + " <Platz> ...")));
                break;
            }
            // which of the two the spot counts for with this resident: a keeper never takes turns in the round
            boolean ofRound = spot.ofRound() && who.wanders();
            boolean ofEvening = spot.ofEvening();
            boolean selected = chosen.contains(spot.name());
            // shut out of the round or the evening: there is a choice there, and this spot is not part of it
            boolean outOfRound = ofRound && roundChosen && !selected;
            boolean outOfEvening = ofEvening && nightChosen && !selected;
            boolean never = (!ofRound || outOfRound) && (!ofEvening || outOfEvening);
            boolean shut = outOfRound || outOfEvening;
            List<String> lore = new ArrayList<>();
            lore.add(ofRound && ofEvening ? "§7Platz für Tag und Nacht (Runde und Abend)" : ofRound ? "§7Platz der Runde"
                    : spot.ofRound() ? "§7Platz für Tag und Nacht, hier als Abend-Platz" : "§7Abend-Platz");
            lore.add("§7" + spot.world() + " " + (int) Math.floor(spot.x()) + " " + (int) Math.floor(spot.y()) + " " + (int) Math.floor(spot.z()));
            if (selected) {
                lore.add("§aAusgewählt: §7" + who.name() + " steht hier.");
            } else if (never) {
                lore.add("§7Nicht ausgewählt: " + who.name() + " steht hier nie.");
            } else if (outOfRound) {
                lore.add("§7Nicht ausgewählt: In der Runde nie hier,");
                lore.add("§7nachts schon (keine Auswahl beim Abend).");
            } else if (outOfEvening) {
                lore.add("§7Nicht ausgewählt: Nachts nie hier, in der");
                lore.add("§7Runde schon (keine Auswahl bei der Runde).");
            } else {
                lore.add("§7Keine Auswahl bei " + (ofRound && ofEvening ? "Runde und Abend:" : ofRound ? "den Plätzen der Runde:" : "den Abend-Plätzen:"));
                lore.add("§7" + who.name() + " steht an allen, auch hier.");
            }
            // a choice among spots the resident does not use right now is kept for later
            boolean round = ofRound && TownNpcs.inRound(who);
            boolean night = ofEvening && TownNpcs.changesAtNight(who);
            if (!round && !night) {
                if (ofRound) lore.add("§7(" + who.name() + " ist gerade aus der Runde genommen.)");
                if (ofEvening) lore.add(who.keeper() ? "§7(Nachts geschlossen ist gerade aus.)" : "§7(Nachts woanders ist gerade aus.)");
            }
            lore.add("");
            lore.add(selected ? "§e» Klick: abwählen" : shut ? "§e» Klick: auswählen" : "§e» Klick: nur noch hier (und wo du sonst auswählst)");
            choices.put(slot, spot.name());
            inventory.setItem(slot++, Items.named(selected ? Material.LIME_DYE : shut ? Material.GRAY_DYE : Material.PAPER,
                    (selected ? "§a✔ " : shut ? "§7✘ " : "") + "§e" + spot.name(), lore));
        }
        if (slot == LIST_FROM) {
            inventory.setItem(22, Items.named(Material.GRAY_DYE, "§7Noch keine Plätze zur Auswahl", List.of(
                    who.wanders() ? "§7Setz zuerst Plätze der Runde oder des Abends:" : "§7Setz zuerst Abend-Plätze:", "§7Übersicht, dann Plätze.")));
        }
    }


    /* clicks (main thread) */

    public void handleClick(@NotNull InventoryClickEvent event, @NotNull Player player) {
        event.setCancelled(true);
        if (event.getClickedInventory() != inventory || !PermissionsUtil.isPlayerAdmin(player)) return;
        if (System.currentTimeMillis() < ignoreClicksUntil) return;
        boolean shift = event.getClick() == ClickType.SHIFT_LEFT || event.getClick() == ClickType.SHIFT_RIGHT;
        if (!shift && event.getClick() != ClickType.LEFT && event.getClick() != ClickType.RIGHT) return;
        int slot = event.getRawSlot();
        if (slot == SLOT_CLOSE) {
            Tasks.sync(player::closeInventory);
            return;
        }
        if (slot == SLOT_BACK && page != Page.MAIN) {
            // from a resident's choice back to the resident
            if (page == Page.CHOICE) show(player, Page.RESIDENT, resident);
            else show(player, Page.MAIN, null);
            return;
        }
        String spot = spots.get(slot);
        if (spot != null) {
            spotClicked(player, spot, shift, event.getClick() == ClickType.RIGHT);
            return;
        }
        switch (page) {
            case MAIN -> mainClicked(player, slot, shift);
            case RESIDENT -> residentClicked(player, slot, shift);
            case SPOTS -> spotsClicked(player, slot, shift);
            case CHOICE -> choiceClicked(player, slot, shift);
        }
    }

    private void show(Player player, Page page, @Nullable Resident resident) {
        this.page = page;
        this.resident = resident;
        render();
        ignoreClicksUntil = System.currentTimeMillis() + CLICK_COOLDOWN_MILLIS;
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
    }

    private void mainClicked(Player player, int slot, boolean shift) {
        Resident clicked = residents.get(slot);
        if (clicked != null) {
            show(player, Page.RESIDENT, clicked);
        } else if (slot == SLOT_SPOTS) {
            show(player, Page.SPOTS, null);
        } else if (slot == SLOT_ROUND) {
            round(player, shift);
        } else if (slot == SLOT_SHOPS) {
            // the click says what is wanted, whatever the view showed: shift stops (no accident), a plain click releases
            boolean close = shift;
            if (TownRepository.closed() == close) {
                show(player, page, resident);
                return;
            }
            String name = player.getName();
            ignoreClicksUntil = System.currentTimeMillis() + 2_000;
            Tasks.async(() -> {
                boolean stored;
                try {
                    TownRepository.setClosed(close, name);
                    stored = true;
                } catch (RuntimeException e) {
                    stored = false;
                }
                boolean done = stored;
                Tasks.sync(() -> {
                    if (!done) player.sendMessage(Main.getChatPrefix() + "§cDas ging gerade nicht, versuch es gleich nochmal.");
                    if (player.getOpenInventory().getTopInventory().getHolder(false) == this) show(player, page, resident);
                });
            });
        } else if (slot == SLOT_ALL_OFFERS) {
            Tasks.sync(() -> {
                player.closeInventory();
                player.performCommand("dorf angebot");
            });
        } else if (slot == SLOT_RUMOURS) {
            Tasks.sync(player::closeInventory);
            Rumours.preview(player, 8);
        } else if (slot == SLOT_TEXTS) {
            Tasks.async(() -> {
                String summary = TownTexts.load();
                Talk.textsChanged();
                Tasks.sync(() -> player.sendMessage(Main.getChatPrefix() + "§fTexte neu gelesen: §7" + summary));
            });
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
        } else if (slot == SLOT_AI) {
            // the click says what is wanted, whatever the view showed: shift switches off (no accident), a plain click on
            boolean off = shift;
            if (TownAi.switchedOff() != off) {
                TownAi.switchOff(off);
                player.sendMessage(Main.getChatPrefix() + "§fGespräche mit KI sind jetzt " + (off ? "§caus §7(bis zum Neustart, oder bis du sie hier "
                        + "wieder einschaltest)§f. Die Bewohner reden solange mit ihren festen Sprüchen." : "§aan§f."));
            }
            show(player, page, resident);
        } else if (slot == SLOT_FORGET) {
            askForget(player);
        } else if (slot == SLOT_PREV_RESIDENTS || slot == SLOT_NEXT_RESIDENTS) {
            int to = residentsPage + (slot == SLOT_NEXT_RESIDENTS ? 1 : -1);
            if (to >= 0 && to < residentPages()) residentsPage = to;
            show(player, page, resident);
        }
    }

    // the residents fill the main page from LIST_FROM to LIST_UNTIL; more of them go on further pages
    private static int residentPages() {
        int perPage = LIST_UNTIL - LIST_FROM + 1;
        return Math.max(1, (Resident.ALL.size() + perPage - 1) / perPage);
    }

    // whom the villagers shall forget is typed into the chat
    private void askForget(Player player) {
        Tasks.sync(player::closeInventory);
        ChatPrompt.ask(player, Main.getChatPrefix(), "§fWen sollen die Bewohner vergessen? §7Der Name eines Spielers.", answer -> {
            if (!PermissionsUtil.isPlayerAdmin(player)) return;
            String name = answer.trim();
            // no lookup on the main thread: only a player who is online or was here before
            OfflinePlayer online = Bukkit.getPlayerExact(name);
            OfflinePlayer target = online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
            if (target == null) {
                player.sendMessage(Main.getChatPrefix() + "§cDen Spieler §f" + name + " §ckennt der Server nicht.");
                reopen(player, Page.MAIN, null);
                return;
            }
            Tasks.async(() -> {
                int forgotten = Talk.forgetAll(target.getUniqueId());
                Tasks.sync(() -> {
                    player.sendMessage(Main.getChatPrefix() + "§f" + forgotten + " Bewohner haben §e" + target.getName() + " §fvergessen.");
                    reopen(player, Page.MAIN, null);
                });
            });
        });
    }

    private void round(Player player, boolean shift) {
        if (!shift) return;
        TownNpcs.wanderNow();
        show(player, page, resident);
        player.sendMessage(Main.getChatPrefix() + "§fNächste Runde: Wer einen Platz in einem geladenen Chunk hat, steht jetzt dort.");
    }

    private void residentClicked(Player player, int slot, boolean shift) {
        Resident who = resident;
        if (who == null) return;
        switch (slot) {
            case SLOT_PLACE -> {
                // moving someone who stands already takes their old place away for good: not by a slip of the finger
                if (TownNpcs.inTown(who) && !shift) return;
                if (TownNpcs.place(player.getLocation(), who) == null) {
                    player.sendMessage(Main.getChatPrefix() + "§cHier lässt sich " + who.name() + " gerade nicht aufstellen.");
                    return;
                }
                player.sendMessage(Main.getChatPrefix() + who.color() + who.name() + " §fsteht jetzt hier." + placedNote(who));
                String crowded = sharedPlaceNote(who);
                if (crowded != null) player.sendMessage(Main.getChatPrefix() + crowded);
                show(player, page, who);
            }
            case SLOT_VISIT -> {
                Villager villager = TownNpcs.find(who);
                Location to = villager != null ? villager.getLocation() : TownNpcs.homeOf(who);
                if (to == null) {
                    player.sendMessage(Main.getChatPrefix() + "§f" + who.name() + " §7steht gerade nirgends, wo ich dich hinbringen könnte.");
                    return;
                }
                Tasks.sync(() -> {
                    player.closeInventory();
                    player.teleport(to);
                });
            }
            case SLOT_NIGHT -> {
                // the opposite of what the page showed; if someone else switched meanwhile, the page is just shown anew
                if (TownNpcs.changesAtNight(who) == shownCloses) TownNpcs.setChangesAtNight(who, !shownCloses);
                show(player, page, who);
            }
            case SLOT_OWN_SPOT -> {
                if (who.wanders()) {
                    if (TownNpcs.inRound(who) == shownInRound) {
                        TownNpcs.setInRound(who, !shownInRound);
                        if (shownInRound) fixedPlaceNotes(who).forEach(note -> player.sendMessage(Main.getChatPrefix() + note));
                    }
                    show(player, page, who);
                } else {
                    askName(player, who.id(), Page.RESIDENT, who);
                }
            }
            case SLOT_OWN_EVENING -> askName(player, TownNpcs.Spot.eveningOf(who), Page.RESIDENT, who);
            case SLOT_CHOICE -> show(player, Page.CHOICE, who);
            case SLOT_TEST -> {
                Tasks.sync(player::closeInventory);
                player.sendMessage(Main.getChatPrefix() + "§fFrage das Modell 3-mal als " + who.name() + " …");
                Talk.test(player, who, 3);
            }
            case SLOT_REMOVE -> {
                if (!shift || !TownNpcs.inTown(who)) return;
                TownNpcs.remove(who);
                player.sendMessage(Main.getChatPrefix() + who.color() + who.name() + " §fist aus der Stadt genommen.");
                show(player, page, who);
            }
            default -> { }
        }
    }

    /**
     * What an admin should know about the place a resident stands at once they are out of the round: where it is, and
     * what is in the way there (the same notes for the menu and for /dorf runde).
     */
    public static List<String> fixedPlaceNotes(@NotNull Resident who) {
        List<String> notes = new ArrayList<>();
        if (!TownNpcs.inTown(who)) {
            notes.add("§7" + who.name() + " ist noch nicht aufgestellt: §f/dorf spawn " + who.id());
            return notes;
        }
        Location home = TownNpcs.homeOf(who);
        if (home == null) {
            notes.add("§7Einen festen Platz gibt es für " + who.name() + " noch nicht: " + who.name() + " bleibt stehen wie jetzt. Festlegen: §f/dorf spawn "
                    + who.id() + " §7oder im Menü „Hierher versetzen“.");
            return notes;
        }
        notes.add("§7Fester Platz von " + who.name() + ": §f" + home.getWorld().getName() + " " + home.getBlockX() + " " + home.getBlockY() + " "
                + home.getBlockZ() + " §7(ändern: §f/dorf spawn " + who.id() + " §7oder im Menü „Hierher versetzen“)");
        TownNpcs.Spot spot = TownNpcs.spotAtHome(who);
        if (spot != null) {
            notes.add("§7Dort liegt auch der Platz §e" + spot.name() + "§7: Solange " + who.name() + " da steht, kommt dort niemand anderes hin.");
        }
        Resident other = TownNpcs.sharesHome(who);
        if (other != null) {
            notes.add("§cAchtung: §7" + other.name() + " hat denselben festen Platz. Dort kann nur einer von beiden stehen; wer ihn nicht bekommt, "
                    + "bleibt stehen wie jetzt oder fehlt ganz. Stell einen von beiden neu auf.");
        }
        return notes;
    }

    // what happens next to someone who was just placed (the same cases as /dorf spawn)
    private static String placedNote(Resident who) {
        if (who.wanders()) {
            if (!TownNpcs.inRound(who)) return " §7Das ist jetzt der feste Platz (aus der Runde genommen).";
            return TownNpcs.hasSpots() ? " §7Geht gleich an den Platz der laufenden Runde; bei zu wenigen Plätzen setzt jede Runde jemand aus."
                    : " §7Bleibt hier stehen, bis es Plätze der Runde gibt.";
        }
        for (TownNpcs.Spot spot : TownNpcs.spots()) {
            if (spot.use().equals(who.id())) return " §7Hat eigene Plätze und wechselt gleich wieder dorthin.";
        }
        return " §7Das ist jetzt der feste Platz.";
    }

    private void spotsClicked(Player player, int slot, boolean shift) {
        if (slot == SLOT_ADD_ROUND) askName(player, TownNpcs.Spot.ROUND, Page.SPOTS, null);
        else if (slot == SLOT_ADD_NIGHT) askName(player, TownNpcs.Spot.NIGHT, Page.SPOTS, null);
        else if (slot == SLOT_ADD_ALWAYS) askName(player, TownNpcs.Spot.ALWAYS, Page.SPOTS, null);
        else if (slot == SLOT_ROUND) round(player, shift);
        else if (slot == SLOT_MARKS) {
            player.sendMessage(Main.getChatPrefix() + SpotMarks.told(SpotMarks.toggle(player)));
            show(player, Page.SPOTS, null);
        }
    }

    private void choiceClicked(Player player, int slot, boolean shift) {
        Resident who = resident;
        if (who == null) return;
        if (slot == SLOT_CLEAR) {
            if (!shift || TownNpcs.choice(who).isEmpty()) return;
            TownNpcs.setChoice(who, List.of());
            show(player, page, who);
            return;
        }
        String name = choices.get(slot);
        if (name == null) return;
        TownNpcs.Spot spot = TownNpcs.spot(name);
        Set<String> chosen = new TreeSet<>(TownNpcs.choice(who));
        boolean shown = shownChoice.contains(name);
        // the opposite of what the page showed; a spot that is gone meanwhile, or a choice someone else changed, is just shown anew
        if (spot != null && TownNpcs.choosable(who, spot) && chosen.contains(name) == shown) {
            if (shown) chosen.remove(name);
            else chosen.add(name);
            TownNpcs.setChoice(who, chosen);
        }
        show(player, page, who);
    }

    private void spotClicked(Player player, String name, boolean shift, boolean right) {
        if (shift) {
            if (TownNpcs.removeSpot(name)) player.sendMessage(Main.getChatPrefix() + "§fPlatz §e" + name + " §fist weg.");
            show(player, page, resident);
            return;
        }
        // a right click on a shared spot gives it the use the icon offered, where it is; if the spot got another use
        // meanwhile (someone else, /dorf platz art), the page is just shown anew
        String shown = shownUses.get(name);
        String next = right && shown != null ? nextShared(shown) : null;
        if (next != null) {
            TownNpcs.Spot now = TownNpcs.spot(name);
            if (now != null && now.use().equals(shown)) {
                TownNpcs.UseChange change = TownNpcs.setUse(name, next);
                if (change != null) {
                    for (String note : useNotes(name, change, next)) player.sendMessage(Main.getChatPrefix() + note);
                }
            }
            show(player, page, resident);
            return;
        }
        for (TownNpcs.Spot spot : TownNpcs.spots()) {
            if (!spot.name().equals(name)) continue;
            Location to = spot.location();
            if (to == null) break;
            Tasks.sync(() -> {
                player.closeInventory();
                player.teleport(to);
            });
            return;
        }
        // removed meanwhile, or its world is not loaded
        player.sendMessage(Main.getChatPrefix() + "§7Den Platz §e" + name + " §7gibt es nicht mehr, oder seine Welt ist nicht geladen.");
        show(player, page, resident);
    }

    // what a spot of that name is used for if it is another use than the one asked for (a new spot would replace it), else null
    private static @Nullable String taken(String name, String use) {
        TownNpcs.Spot spot = TownNpcs.spot(name);
        return spot == null || spot.use().equals(use) ? null : kindOf(spot.use());
    }

    /**
     * How a spot of that name gets the use asked for where it is, if there is such a way: only a shared use can be
     * given (/dorf platz art), the right click only works on a shared spot. Empty if neither helps.
     */
    public static @NotNull String switchHint(@NotNull String name, @NotNull String use) {
        TownNpcs.Spot spot = TownNpcs.spot(name);
        if (spot == null || nextShared(use) == null) return "";
        return " §7Nur umstellen, wo er ist: §f/dorf platz art " + use + " " + name
                + (nextShared(spot.use()) != null ? " §7oder Rechtsklick auf den Platz in der Liste." : "§7.");
    }

    // whether this spot is the only one of the round (or of the evening) in the resident's choice
    private static boolean onlyChosen(Resident resident, String name, boolean round) {
        for (String other : TownNpcs.choice(resident)) {
            TownNpcs.Spot spot = TownNpcs.spot(other);
            if (!other.equals(name) && spot != null && (round ? spot.ofRound() : spot.ofEvening())) return false;
        }
        return true;
    }

    /** A resident's choice of spots as a line of names; one that rests (no spot they can use as it is now) says so. */
    public static @NotNull String choiceText(@NotNull Resident resident) {
        List<String> names = new ArrayList<>();
        for (String name : TownNpcs.choice(resident)) names.add("§e" + name + (TownNpcs.rests(resident, name) ? " §7(ruht)" : ""));
        return String.join("§7, ", names);
    }

    /**
     * A warning after a resident was placed into another one's fixed place (closer than a villager is wide): only one of
     * them can stand there. Null if the place is free. For {@code /dorf spawn} and the menu.
     */
    public static @Nullable String sharedPlaceNote(@NotNull Resident who) {
        Resident other = TownNpcs.sharesHome(who);
        if (other == null) return null;
        return "§cAchtung: §7" + other.name() + " steht fast genau hier. Nur einer von beiden kann dort stehen; stell " + who.name()
                + " einen Schritt weiter weg (Seite an Seite geht, ineinander nicht).";
    }

    /** What a spot is for, in a few words. */
    public static @NotNull String kindOf(@NotNull String use) {
        Resident owner = Resident.byId(use);
        Resident alone = TownNpcs.Spot.eveningOwnerOf(use);
        return use.equals(TownNpcs.Spot.ROUND) ? "Runde" : use.equals(TownNpcs.Spot.NIGHT) ? "Abend" : use.equals(TownNpcs.Spot.ALWAYS) ? "Tag und Nacht"
                : alone != null ? "eigener Abend-Platz von " + alone.name() : "eigener Platz von " + (owner == null ? use : owner.name());
    }

    // the use a right click gives a shared spot: round, evening, day and night, round again (no choice of spots loses it)
    private static @Nullable String nextShared(String use) {
        return use.equals(TownNpcs.Spot.ROUND) ? TownNpcs.Spot.NIGHT : use.equals(TownNpcs.Spot.NIGHT) ? TownNpcs.Spot.ALWAYS
                : use.equals(TownNpcs.Spot.ALWAYS) ? TownNpcs.Spot.ROUND : null;
    }

    /** What the admin is told after a spot got another use ({@code /dorf platz art} and the menu say the same). */
    public static @NotNull List<String> useNotes(@NotNull String name, @NotNull TownNpcs.UseChange change, @NotNull String use) {
        List<String> notes = new ArrayList<>();
        if (change.before().use().equals(use)) {
            notes.add("§7Platz §e" + name + " §7ist schon: §f" + kindOf(use) + "§7.");
            return notes;
        }
        TownNpcs.Spot before = change.before();
        TownNpcs.Spot now = TownNpcs.spot(name);
        notes.add("§fPlatz §e" + name + " §fist jetzt: " + kindOf(use) + " §7(bisher " + kindOf(before.use())
                + "; Stelle und Blickrichtung bleiben)");
        if (use.equals(TownNpcs.Spot.ALWAYS)) notes.add(" §7Nachts ist er nur frei, wenn dort niemand aus der Runde steht.");
        // what the choice of whoever has it means now; a pool the spot just came into is limited by it alone if the
        // choice had no spot of that pool before: then the resident stands only here there (and with several, by turns)
        List<String> roundOnlyHere = new ArrayList<>();
        for (Resident each : change.counting()) {
            notes.add(" §7Ausgewählt bei §f" + each.name() + "§7: " + (each.wanders() ? "Runde " + chosenOf(each, true) + "§7, " : "")
                    + "Abend " + chosenOf(each, false));
            boolean round = each.wanders() && now != null && now.ofRound() && !before.ofRound() && onlyChosen(each, name, true);
            boolean evening = now != null && now.ofEvening() && !before.ofEvening() && onlyChosen(each, name, false);
            if (round) roundOnlyHere.add(each.name());
            if (round || evening) {
                notes.add(" §cAchtung: §f" + each.name() + " §7steht jetzt " + (round && evening ? "in der Runde und nachts" : round ? "in der Runde" : "nachts")
                        + " nur noch hier (vorher an allen). Ändern: §f/dorf nur " + each.id());
            }
        }
        if (roundOnlyHere.size() > 1) {
            notes.add(" §7" + String.join(", ", roundOnlyHere) + " teilen sich damit diesen einen Platz: Jede Runde steht einer hier, die anderen "
                    + "sind dann nicht in der Stadt.");
        }
        // a pool that is empty now
        if (before.ofRound() && !TownNpcs.hasSpots()) {
            notes.add(" §cAchtung: §7Kein Platz der Runde mehr: Die Bewohner ohne Laden stehen, wo sie aufgestellt wurden.");
        }
        if (before.ofEvening() && !TownNpcs.hasEveningSpots()) {
            notes.add(" §cAchtung: §7Kein gemeinsamer Abend-Platz mehr: Wer nachts schließt, ist über Nacht nicht in der Stadt "
                    + "(außer mit eigenem Abend-Platz).");
        }
        if (!change.resting().isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Resident each : change.resting()) names.add(each.name());
            notes.add(" §7Ruht in der Auswahl von §f" + String.join("§7, §f", names) + " §7(nicht in der Runde): zählt wieder, sobald der Platz "
                    + "Abend oder Tag und Nacht ist.");
        }
        return notes;
    }

    // a new spot where the admin stands right now; its name is typed into the chat
    private void askName(Player player, String use, Page back, @Nullable Resident backTo) {
        Location here = player.getLocation();
        Tasks.sync(player::closeInventory);
        ChatPrompt.ask(player, Main.getChatPrefix(), "§fWie soll der Platz heißen? §7Klein geschrieben, Wörter mit §f_ §7getrennt. Schreib in "
                + "Stichworten, wo er liegt, etwa §fam_brunnen §7oder §fauf_der_straße_vor_bank§7. Die Bewohner bekommen das als Notiz und sagen "
                + "den Ort mit eigenen Worten; eine Ziffer zählt nur durch (§fsitzplatz_1§7, §fsitzplatz_2§7).", answer -> {
            String name = answer.toLowerCase(Locale.ROOT).trim();
            if (!PermissionsUtil.isPlayerAdmin(player)) return;
            if (!name.matches(NAME_RULE)) {
                player.sendMessage(Main.getChatPrefix() + "§cDer Name darf nur kleine Buchstaben (a-z, ä ö ü ß), Ziffern, - und _ haben, höchstens 48 Zeichen.");
            } else if (taken(name, use) != null) {
                player.sendMessage(Main.getChatPrefix() + "§cDen Platz §e" + name + " §cgibt es schon für etwas anderes (" + taken(name, use)
                        + "). §7Nimm einen anderen Namen oder entferne ihn zuerst." + switchHint(name, use));
            } else {
                TownNpcs.setSpot(name, use, here);
                // two spots on one block would put two villagers into each other
                for (TownNpcs.Spot other : TownNpcs.spots()) {
                    if (!other.name().equals(name) && other.world().equals(here.getWorld().getName()) && Math.floor(other.x()) == here.getBlockX()
                            && Math.floor(other.z()) == here.getBlockZ() && Math.abs(other.y() - here.getY()) < 2) {
                        player.sendMessage(Main.getChatPrefix() + "§7Achtung: Platz §e" + other.name() + " §7liegt auf demselben Block. Entferne einen davon.");
                    }
                }
                String told = Talk.placeNote(name);
                player.sendMessage(Main.getChatPrefix() + "§fPlatz §e" + name + " §fist gesetzt, wo du eben standest. §7"
                        + (told == null ? "Der Name sagt den Bewohnern nichts über den Ort." : "Die Bewohner bekommen als Ortsnotiz: §f" + told));
                Resident alone = TownNpcs.Spot.eveningOwnerOf(use);
                if (alone != null) {
                    player.sendMessage(Main.getChatPrefix() + "§7Nur " + alone.name() + " steht nachts dort. „" + (alone.keeper() ? "Nachts geschlossen"
                            : "Nachts woanders") + "“ ist dafür eingeschaltet.");
                }
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 2f);
            }
            reopen(player, back, backTo);
        });
    }

}
