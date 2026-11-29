package xyz.jupp.minecraft.town;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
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

/**
 * The admins' menu of the town ({@code /dorf}): everyone at a glance, one page of settings per resident (place here,
 * remove, closed at night, spots of their own), and the spots. It only calls what the {@code /dorf} commands call;
 * a spot's name is asked for in the chat, because the villagers are told it as the name of the place.
 * Main thread; nothing here waits (what is stored goes to a worker in the classes behind it).
 */
public final class TownAdminView implements InventoryHolder {

    private static final int SIZE = 54;
    private static final String NAME_RULE = "[a-z0-9_-]{1,24}";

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
    private static final int LIST_FROM = 9;
    private static final int LIST_UNTIL = 44;
    // a resident's page
    private static final int SLOT_WHO = 4;
    private static final int SLOT_PLACE = 19;
    private static final int SLOT_VISIT = 20;
    private static final int SLOT_NIGHT = 21;
    private static final int SLOT_OFFERS = 22;
    private static final int SLOT_OWN_SPOT = 23;
    private static final int SLOT_REMOVE = 25;
    private static final int OWN_FROM = 28;
    private static final int OWN_UNTIL = 34;
    // the spots' page
    private static final int SLOT_ADD_ROUND = 0;
    private static final int SLOT_ADD_NIGHT = 1;

    private enum Page { MAIN, RESIDENT, SPOTS }

    private final Inventory inventory;
    private Page page = Page.MAIN;
    private @Nullable Resident resident;
    // what the slots of the page shown right now stand for
    private final Map<Integer, Resident> residents = new HashMap<>();
    private final Map<Integer, String> spots = new HashMap<>();
    private long ignoreClicksUntil;
    // what the resident's page showed, so a click on a view that is out of date does not do the opposite
    private boolean shownCloses;

    private TownAdminView() {
        this.inventory = Bukkit.createInventory(this, SIZE, Text.section("§8Dorf: Bewohner und Plätze"));
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }

    /** {@code /dorf} (main thread, admins). */
    public static void open(@NotNull Player player) {
        TownAdminView view = new TownAdminView();
        view.render();
        player.openInventory(view.inventory);
    }

    private static void reopen(Player player, Page page, @Nullable Resident resident) {
        if (!player.isOnline()) return;
        TownAdminView view = new TownAdminView();
        view.page = page;
        view.resident = resident;
        view.render();
        player.openInventory(view.inventory);
    }


    /* what is shown */

    private void render() {
        inventory.clear();
        residents.clear();
        spots.clear();
        inventory.setItem(SLOT_CLOSE, Items.named(Material.BARRIER, "§cSchließen", List.of()));
        switch (page) {
            case MAIN -> renderMain();
            case RESIDENT -> renderResident();
            case SPOTS -> renderSpots();
        }
    }

    private void renderMain() {
        boolean closed = TownRepository.closed();
        inventory.setItem(SLOT_SHOPS, Items.named(closed ? Material.BARRIER : Material.BELL, closed ? "§c§lGESTOPPT: §fStadtläden" : "§aStadtläden offen", List.of(
                "§7Alle Läden und Stände der Bewohner.", "§7(derselbe Schalter wie in /wirtschaft)", "",
                closed ? "§e» Klick: wieder freigeben" : "§e» Shift + Klick: stoppen")));
        int round = 0, night = 0, own = 0;
        for (TownNpcs.Spot spot : TownNpcs.spots()) {
            if (spot.use().equals(TownNpcs.Spot.ROUND)) round++;
            else if (spot.use().equals(TownNpcs.Spot.NIGHT)) night++;
            else own++;
        }
        inventory.setItem(SLOT_SPOTS, Items.named(Material.COMPASS, "§fPlätze", List.of(
                "§7Runde der Bewohner ohne Laden: §f" + round, "§7Feierabend der Ladenbesitzer: §f" + night, "§7Eigene Plätze: §f" + own, "",
                "§e» Klick: Plätze ansehen und setzen")));
        inventory.setItem(SLOT_ROUND, Items.named(Material.CLOCK, "§fRunde", List.of(
                "§7Die Bewohner ohne Laden und wer eigene Plätze", "§7hat, stehen alle zweieinhalb Stunden woanders.",
                "§7Nächster Wechsel in §f" + (TownNpcs.untilWanderMillis() / 60_000 + 1) + " Min", "", "§e» Shift + Klick: jetzt wechseln")));
        inventory.setItem(SLOT_ALL_OFFERS, Items.named(Material.CHEST, "§fAlle Angebote von heute", List.of(
                "§7Jeder Laden mit Ware, Preis und Verkauf.", "", "§e» Klick: Liste in den Chat")));
        inventory.setItem(SLOT_RUMOURS, Items.named(Material.PAPER, "§fExtrablatt", List.of(
                "§7Was Fritzi gerade für 10 Schilling erzählen", "§7würde, mit wahr, gelogen oder Klatsch.", "", "§e» Klick: acht Beispiele in den Chat")));
        List<String> ai = new ArrayList<>();
        // the status lines are written for the chat: cut to the width of a tooltip
        for (String line : TownAi.status()) {
            String plain = line.replaceAll("§.", "");
            for (int from = 0; from < plain.length(); from += 44) ai.add("§7" + plain.substring(from, Math.min(plain.length(), from + 44)));
        }
        ai.add("");
        ai.add("§7Schalten und testen: §f/dorf ki an|aus|test");
        inventory.setItem(SLOT_AI, Items.named(Material.ENCHANTED_BOOK, "§fGespräche mit KI", ai));
        inventory.setItem(SLOT_TEXTS, Items.named(Material.WRITABLE_BOOK, "§fTexte neu lesen", List.of(
                "§7Rollen, feste Sprüche, Wissen und Gerüchte", "§7aus plugins/kpub/town/ oder dem Plugin.", "", "§e» Klick: neu lesen")));

        int slot = LIST_FROM;
        for (Resident each : Resident.ALL) {
            if (slot > LIST_UNTIL) break;
            residents.put(slot, each);
            inventory.setItem(slot++, icon(each, "§e» Klick: einstellen"));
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
        if (resident.keeper()) lore.add("§7Nachts geschlossen: " + (TownNpcs.closesAtNight(resident) ? "§aja" : "§fnein"));
        if (resident.wanders()) lore.add(TownNpcs.hasSpots() ? "§7Wechselt in der Runde mit" : "§7Würde in der Runde wechseln (noch keine Plätze)");
        if (action != null) {
            lore.add("");
            lore.add(action);
        }
        return Items.named(material, resident.entityName(), lore);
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
        if (who.keeper()) {
            boolean closes = TownNpcs.closesAtNight(who);
            shownCloses = closes;
            inventory.setItem(SLOT_NIGHT, Items.named(closes ? Material.RED_BED : Material.LANTERN, "§fNachts geschlossen: " + (closes ? "§aja" : "§fnein"), List.of(
                    "§7In der Nacht (im Spiel) ist der Laden zu und", "§7" + who.name() + " steht an einem Feierabend-Platz und", "§7redet nur. Ohne freien Platz: nicht in der Stadt.",
                    "§7Am Morgen wieder am Stand.", "", "§e» Klick: umschalten §7(wirkt in ein paar Sekunden)")));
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
        if (who.wanders()) {
            inventory.setItem(SLOT_OWN_SPOT, Items.named(Material.OAK_SIGN, "§fWechselt in der Runde", List.of(
                    "§7" + who.name() + " steht alle zweieinhalb Stunden an", "§7einem anderen Platz der Runde.", "", "§e» Klick: Plätze ansehen und setzen")));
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
                inventory.setItem(slot++, spotIcon(spot, places));
            }
            if (more > 0) inventory.setItem(OWN_UNTIL + 1, Items.named(Material.GRAY_DYE, "§7+" + more + " weitere Plätze", List.of("§7Alle: §f/dorf platz")));
        }
        if (placed) {
            inventory.setItem(SLOT_REMOVE, Items.named(Material.TNT, "§cAus der Stadt nehmen", List.of(
                    "§7Entfernt " + who.name() + ". Plätze und", "§7Einstellungen bleiben erhalten.", "", "§e» Shift + Klick: entfernen")));
        }
    }

    private static ItemStack spotIcon(TownNpcs.Spot spot, Map<Resident, TownNpcs.Spot> places) {
        Material material = spot.use().equals(TownNpcs.Spot.ROUND) ? Material.OAK_SIGN : spot.use().equals(TownNpcs.Spot.NIGHT) ? Material.LANTERN : Material.NAME_TAG;
        Resident owner = Resident.byId(spot.use());
        List<String> lore = new ArrayList<>();
        lore.add("§7" + (spot.use().equals(TownNpcs.Spot.ROUND) ? "Runde der Bewohner ohne Laden" : spot.use().equals(TownNpcs.Spot.NIGHT) ? "Feierabend der Ladenbesitzer"
                : "Eigener Platz von " + (owner == null ? spot.use() : owner.name())));
        lore.add("§7" + spot.world() + " " + (int) Math.floor(spot.x()) + " " + (int) Math.floor(spot.y()) + " " + (int) Math.floor(spot.z()));
        for (Map.Entry<Resident, TownNpcs.Spot> place : places.entrySet()) {
            if (place.getValue().equals(spot)) lore.add("§7Gerade dran: §f" + place.getKey().name());
        }
        String told = Talk.placeName(spot.name());
        lore.add(told == null ? "§7Der Name sagt den Bewohnern nichts über den Ort." : "§7Die Bewohner erfahren als Ort: §f" + told);
        lore.add("");
        lore.add("§e» Klick: hingehen");
        lore.add("§e» Shift + Klick: Platz entfernen");
        return Items.named(material, "§e" + spot.name(), lore);
    }

    private void renderSpots() {
        inventory.setItem(SLOT_BACK, Items.named(Material.ARROW, "§7Zurück zur Übersicht", List.of()));
        inventory.setItem(SLOT_ADD_ROUND, Items.named(Material.OAK_SIGN, "§fPlatz der Runde hier setzen", List.of(
                "§7Für die Bewohner ohne Laden (außer Fritzi):", "§7Sie stehen reihum an diesen Plätzen. Bei zu", "§7wenigen setzt jede Runde jemand aus.", "",
                "§e» Klick: Namen im Chat eingeben")));
        inventory.setItem(SLOT_ADD_NIGHT, Items.named(Material.LANTERN, "§fFeierabend-Platz hier setzen", List.of(
                "§7Für Ladenbesitzer, die nachts schließen,", "§7zum Beispiel im Saloon.", "", "§e» Klick: Namen im Chat eingeben")));
        inventory.setItem(SLOT_ROUND, Items.named(Material.CLOCK, "§fRunde", List.of(
                "§7Nächster Wechsel in §f" + (TownNpcs.untilWanderMillis() / 60_000 + 1) + " Min", "", "§e» Shift + Klick: jetzt wechseln")));
        Map<Resident, TownNpcs.Spot> places = TownNpcs.places();
        List<TownNpcs.Spot> all = TownNpcs.spots();
        int slot = LIST_FROM;
        for (TownNpcs.Spot spot : all) {
            // the last slot says so if not everything fits
            if (slot == LIST_UNTIL && all.size() > LIST_UNTIL - LIST_FROM + 1) {
                inventory.setItem(slot, Items.named(Material.GRAY_DYE, "§7+" + (all.size() - (LIST_UNTIL - LIST_FROM)) + " weitere Plätze", List.of("§7Alle: §f/dorf platz")));
                break;
            }
            spots.put(slot, spot.name());
            inventory.setItem(slot++, spotIcon(spot, places));
        }
        if (slot == LIST_FROM) {
            inventory.setItem(22, Items.named(Material.GRAY_DYE, "§7Noch keine Plätze", List.of("§7Stell dich hin und setz oben einen.")));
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
            show(player, Page.MAIN, null);
            return;
        }
        String spot = spots.get(slot);
        if (spot != null) {
            spotClicked(player, spot, shift);
            return;
        }
        switch (page) {
            case MAIN -> mainClicked(player, slot, shift);
            case RESIDENT -> residentClicked(player, slot, shift);
            case SPOTS -> spotsClicked(player, slot, shift);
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
        }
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
                if (!who.keeper()) return;
                // the opposite of what the page showed; if someone else switched meanwhile, the page is just shown anew
                if (TownNpcs.closesAtNight(who) == shownCloses) TownNpcs.setClosesAtNight(who, !shownCloses);
                show(player, page, who);
            }
            case SLOT_OWN_SPOT -> {
                if (who.wanders()) {
                    show(player, Page.SPOTS, null);
                } else {
                    askName(player, who.id(), Page.RESIDENT, who);
                }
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

    // what happens next to someone who was just placed (the same cases as /dorf spawn)
    private static String placedNote(Resident who) {
        if (who.wanders()) {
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
        else if (slot == SLOT_ROUND) round(player, shift);
    }

    private void spotClicked(Player player, String name, boolean shift) {
        if (shift) {
            if (TownNpcs.removeSpot(name)) player.sendMessage(Main.getChatPrefix() + "§fPlatz §e" + name + " §fist weg.");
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
        for (TownNpcs.Spot spot : TownNpcs.spots()) {
            if (!spot.name().equals(name) || spot.use().equals(use)) continue;
            Resident owner = Resident.byId(spot.use());
            return spot.use().equals(TownNpcs.Spot.ROUND) ? "Runde" : spot.use().equals(TownNpcs.Spot.NIGHT) ? "Feierabend"
                    : "eigener Platz von " + (owner == null ? spot.use() : owner.name());
        }
        return null;
    }

    // a new spot where the admin stands right now; its name is typed into the chat
    private void askName(Player player, String use, Page back, @Nullable Resident backTo) {
        Location here = player.getLocation();
        Tasks.sync(player::closeInventory);
        ChatPrompt.ask(player, Main.getChatPrefix(), "§fWie soll der Platz heißen? §7Ein Wort wie §fsaloon2 §7oder §fbrunnen§7: Der Name sagt den "
                + "Bewohnern, wo sie stehen.", answer -> {
            String name = answer.toLowerCase(Locale.ROOT).trim();
            if (!PermissionsUtil.isPlayerAdmin(player)) return;
            if (!name.matches(NAME_RULE)) {
                player.sendMessage(Main.getChatPrefix() + "§cDer Name darf nur Buchstaben (a-z), Ziffern, - und _ haben, höchstens 24 Zeichen.");
            } else if (taken(name, use) != null) {
                player.sendMessage(Main.getChatPrefix() + "§cDen Platz §e" + name + " §cgibt es schon für etwas anderes (" + taken(name, use)
                        + "). §7Nimm einen anderen Namen oder entferne ihn zuerst.");
            } else {
                TownNpcs.setSpot(name, use, here);
                // two spots on one block would put two villagers into each other
                for (TownNpcs.Spot other : TownNpcs.spots()) {
                    if (!other.name().equals(name) && other.world().equals(here.getWorld().getName()) && Math.floor(other.x()) == here.getBlockX()
                            && Math.floor(other.z()) == here.getBlockZ() && Math.abs(other.y() - here.getY()) < 2) {
                        player.sendMessage(Main.getChatPrefix() + "§7Achtung: Platz §e" + other.name() + " §7liegt auf demselben Block. Entferne einen davon.");
                    }
                }
                String told = Talk.placeName(name);
                player.sendMessage(Main.getChatPrefix() + "§fPlatz §e" + name + " §fist gesetzt, wo du eben standest. §7"
                        + (told == null ? "Der Name sagt den Bewohnern nichts über den Ort." : "Die Bewohner erfahren als Ort: §f" + told));
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 2f);
            }
            reopen(player, back, backTo);
        });
    }

}
