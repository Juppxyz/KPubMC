package xyz.jupp.minecraft.town;

import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.economy.Market;
import xyz.jupp.minecraft.economy.Nomad;
import xyz.jupp.minecraft.economy.TaxClass;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static xyz.jupp.minecraft.town.Goods.brew;
import static xyz.jupp.minecraft.town.Goods.crafted;
import static xyz.jupp.minecraft.town.Goods.effect;
import static xyz.jupp.minecraft.town.Goods.enchant;
import static xyz.jupp.minecraft.town.Goods.journal;
import static xyz.jupp.minecraft.town.Goods.named;
import static xyz.jupp.minecraft.town.Goods.plain;
import static xyz.jupp.minecraft.town.Goods.potion;
import static xyz.jupp.minecraft.town.Goods.stew;

/**
 * The catalogs of the town shops. Prices are net per bundle in Schilling, limits are bundles per day. The scale: an
 * active hour of play earns about 500 to 1.000, so a drink costs a few minutes and a master's boot an evening.
 * <p>
 * Tents sell tax free, the houses (saloon, shoemaker, bakery, butcher, print shop, doctor, smithy) with tax. Nothing here is a combat
 * upgrade beyond iron.
 * <p>
 * Plain goods are worth something elsewhere, so they are chosen with care: what the shop (the "Händler") has in its
 * catalog never costs less here than there ({@link Offer#net()}), so a town shop is at most a small second source.
 * What Nomad asks for in a contract and the shop does not sell is not offered at all (a tent would turn Schilling into
 * team points), nor are his adventure goods, except what the owner asked for ({@link #WANTED_ANYWAY}). The catalog
 * checks itself at startup and leaves out an offer that breaks this ({@link #guard}).
 */
public final class Shops {

    private Shops() {}

    private static final Map<String, Shop> SHOPS = new LinkedHashMap<>();

    // the trapper's rabbit foot is one of Nomad's adventure goods; the owner wants it there (at the shop's price, few a day)
    private static final Set<Material> WANTED_ANYWAY = EnumSet.of(Material.RABBIT_FOOT);

    public static @Nullable Shop get(@Nullable String key) {
        return key == null ? null : SHOPS.get(key);
    }

    public static Collection<Shop> all() {
        return SHOPS.values();
    }

    /** Main thread, in onEnable: builds the items of every catalog. */
    public static void load() {
        SHOPS.clear();
        saloon();
        tents();
        houses();
    }

    private static void register(String key, String title, Material icon, List<String> about, int minPicks, int maxPicks, Pool pool) {
        List<Offer> offers = new ArrayList<>();
        for (Offer offer : pool.offers) {
            String objection = guard(offer);
            if (objection == null) {
                offers.add(offer);
            } else {
                Main.getInstance().getSLF4JLogger().error("town shop {}: offer {} left out, {}", key, offer.key(), objection);
            }
        }
        SHOPS.put(key, new Shop(key, title, icon, about, minPicks, maxPicks, List.copyOf(offers)));
    }

    // why a plain offer must not be sold, null if it may: a slip in the lists below costs an offer, not the economy
    private static @Nullable String guard(Offer offer) {
        if (!offer.plain() || WANTED_ANYWAY.contains(offer.material())) return null;
        if (Nomad.needsAdventure(offer.material())) return "Nomad pays team points for it as an adventure good";
        if (Nomad.isTaskGood(offer.pricedAs()) && Market.get(offer.pricedAs()) == null) {
            return "Nomad asks for it in contracts and the shop has no price to hold it to";
        }
        // priced as something else (raw iron as iron ingots): the price holds, but the piece itself fills a contract
        // that could only be mined until now, and a team can collect it over several days
        if (offer.material() != offer.pricedAs() && Nomad.isTaskGood(offer.material()) && Market.get(offer.material()) == null) {
            return "Nomad asks for it in contracts and the shop does not sell it";
        }
        return null;
    }


    /*
     * The saloon: cheap drinks that mostly make things worse, taxed. Each of the two keepers has a beer on the board
     * every day (the owner: there has to be beer somewhere, always) and two drinks of the rotation.
     */

    private static void saloon() {
        register("saloon_wanda", "Saloon", Material.POTION, List.of("§7Bier und Wandas harte Sachen.", "§7Auf eigene Gefahr."), 3, 3,
                new Pool(TaxClass.STANDARD, 30, 5)
                        .always("helles", brew("§6Klotzscher Helles", 0xE3A72F, "Frisch gezapft. Geht immer.",
                                effect(PotionEffectType.NAUSEA, 6), effect(PotionEffectType.SLOWNESS, 10)), 10, 60, 6)
                        .add("korn", brew("§eKlotzscher Korn", 0xE8D9A0, "Brennt zweimal.",
                                effect(PotionEffectType.NAUSEA, 12), effect(PotionEffectType.SLOWNESS, 20)), 15)
                        .add("feuerwasser", brew("§6Feuerwasser", 0xD9541E, "Löscht den Durst, nicht das Feuer.",
                                effect(PotionEffectType.FIRE_RESISTANCE, 30), effect(PotionEffectType.NAUSEA, 8)), 30)
                        .add("sargnagel", brew("§7Sargnagel", 0x3B2F2F, "Kasimir empfiehlt.",
                                effect(PotionEffectType.BLINDNESS, 6), effect(PotionEffectType.SLOWNESS, 15, 2), effect(PotionEffectType.NAUSEA, 15)), 20)
                        .add("goldgraeber", brew("§6Goldgräber-Bier", 0xC98A1B, "Für den Durst nach der Schicht.",
                                effect(PotionEffectType.HASTE, 60), effect(PotionEffectType.HUNGER, 20), effect(PotionEffectType.NAUSEA, 5)), 25)
                        .add("absacker", brew("§dWandas Absacker", 0x6B3FA0, "Danach siehst du klarer. Irgendwann.",
                                effect(PotionEffectType.NIGHT_VISION, 60), effect(PotionEffectType.SLOWNESS, 25), effect(PotionEffectType.NAUSEA, 6)), 20));

        register("saloon_knut", "Saloon", Material.HONEY_BOTTLE, List.of("§7Bier und Knuts Mischungen.", "§7Jede ein Experiment."), 3, 3,
                new Pool(TaxClass.STANDARD, 30, 5)
                        .always("kellerbier", brew("§eKnuts Kellerbier", 0xB8791F, "Trüb, aber ehrlich.",
                                effect(PotionEffectType.NAUSEA, 6), effect(PotionEffectType.HUNGER, 12)), 10, 60, 6)
                        .add("huepfbrause", brew("§aHüpfbrause", 0x7ED957, "Kribbelt in den Beinen.",
                                effect(PotionEffectType.JUMP_BOOST, 45, 2), effect(PotionEffectType.NAUSEA, 5)), 25)
                        .add("schwebeschnaps", brew("§bSchwebeschnaps", 0xBFE9FF, "Hebt die Stimmung. Und dich.",
                                effect(PotionEffectType.LEVITATION, 3), effect(PotionEffectType.SLOW_FALLING, 15)), 30)
                        .add("dunkles", brew("§9Dunkles Geheimnis", 0x1B1B2F, "Frag nicht, was drin ist.",
                                effect(PotionEffectType.DARKNESS, 10), effect(PotionEffectType.NIGHT_VISION, 45)), 20)
                        .add("sumpfgeist", brew("§2Sumpfgeist", 0x4F7942, "Schmeckt, wie er heißt.",
                                effect(PotionEffectType.POISON, 5), effect(PotionEffectType.NAUSEA, 10), effect(PotionEffectType.GLOWING, 30)), 15)
                        .add("gluehwein", brew("§cGlühwein", 0x8E1B1B, "Wärmt von innen.",
                                effect(PotionEffectType.GLOWING, 45), effect(PotionEffectType.FIRE_RESISTANCE, 15)), 20)
                        .add("grog", brew("§3Seemannsgrog", 0x2E6F8E, "Für Landratten zu stark.",
                                effect(PotionEffectType.DOLPHINS_GRACE, 20), effect(PotionEffectType.NAUSEA, 12)), 25));
    }


    /* the tents: tax free, small things, a few bundles a day */

    private static void tents() {
        register("tinkturen", "Wundertinkturen", Material.BREWING_STAND,
                List.of("§7Schwache Tinkturen für den Alltag.", "§7Garantiert wirksam. Meistens."), 2, 3,
                new Pool(null, 12, 3)
                        .add("nachtaugen", brew("§9Nachtaugen-Tinktur", 0x2A2A8C, "Für alle, die im Dunkeln stolpern.", effect(PotionEffectType.NIGHT_VISION, 120)), 30)
                        .add("kiemensaft", brew("§bKiemensaft", 0x3F8FC4, "Riecht nach Teich.", effect(PotionEffectType.WATER_BREATHING, 90)), 30)
                        .add("federleicht", brew("§fFederleicht", 0xF2F2E9, "Fallen wie ein Blatt.", effect(PotionEffectType.SLOW_FALLING, 45)), 35)
                        .add("hasenfuss", brew("§aHasenfuß-Elixier", 0x8FD46B, "Nicht nach dem Essen.", effect(PotionEffectType.JUMP_BOOST, 90)), 25)
                        .add("flinkwasser", brew("§eFlinkwasser", 0xF0E05A, "Für eilige Leute.", effect(PotionEffectType.SPEED, 60)), 40)
                        .add("eilwasser", brew("§6Schürfer-Tropfen", 0xD9A441, "Die Hacke fliegt von selbst.", effect(PotionEffectType.HASTE, 90)), 40)
                        .add("gluecksschluck", brew("§aGlücksschluck", 0x59C106, "Ohne Gewähr.", effect(PotionEffectType.LUCK, 180)), 45)
                        .add("delfin", brew("§3Delfinsgunst", 0x4AA3B8, "Schwimmen wie ein Fisch.", effect(PotionEffectType.DOLPHINS_GRACE, 45)), 40)
                        .add("feuerschutz", brew("§cFeuerschutz-Tröpfchen", 0xE4713B, "Hält nur kurz. Beeil dich.", effect(PotionEffectType.FIRE_RESISTANCE, 30)), 50)
                        .rare("tarn", brew("§7Tarn-Probe", 0xBFC6CC, "Eine Kostprobe. Kurz weg, schnell wieder da.", effect(PotionEffectType.INVISIBILITY, 20)), 60, 5, 1));

        Pool plants = new Pool(null, 16, 4)
                .add("eiche", "Eichensetzling", plain(Material.OAK_SAPLING, 4), 16)
                .add("birke", "Birkensetzling", plain(Material.BIRCH_SAPLING, 4), 16)
                .add("fichte", "Fichtensetzling", plain(Material.SPRUCE_SAPLING, 4), 16)
                .add("akazie", "Akaziensetzling", plain(Material.ACACIA_SAPLING, 4), 16)
                .add("dunkeleiche", "Schwarzeichensetzling", plain(Material.DARK_OAK_SAPLING, 4), 20)
                .add("tropen", "Tropenbaumsetzling", plain(Material.JUNGLE_SAPLING, 4), 22)
                .add("mangrove", "Mangroven-Keimling", plain(Material.MANGROVE_PROPAGULE, 4), 22)
                .add("kirsche", "Kirschsetzling", plain(Material.CHERRY_SAPLING, 2), 30)
                .add("mohn", "Mohn", plain(Material.POPPY, 8), 12)
                .add("loewenzahn", "Löwenzahn", plain(Material.DANDELION, 8), 12)
                .add("kornblume", "Kornblume", plain(Material.CORNFLOWER, 8), 14)
                .add("tulpe_rot", "Rote Tulpe", plain(Material.RED_TULIP, 8), 14)
                .add("tulpe_rosa", "Rosa Tulpe", plain(Material.PINK_TULIP, 8), 14)
                .add("margerite", "Margerite", plain(Material.OXEYE_DAISY, 8), 14)
                .add("allium", "Sternlauch", plain(Material.ALLIUM, 8), 16)
                .add("maigloeckchen", "Maiglöckchen", plain(Material.LILY_OF_THE_VALLEY, 8), 16)
                .add("orchidee", "Blaue Orchidee", plain(Material.BLUE_ORCHID, 4), 18)
                .add("sonnenblume", "Sonnenblume", plain(Material.SUNFLOWER, 4), 16)
                .add("flieder", "Flieder", plain(Material.LILAC, 4), 16)
                .add("rosenstrauch", "Rosenstrauch", plain(Material.ROSE_BUSH, 4), 16)
                .add("pfingstrose", "Pfingstrose", plain(Material.PEONY, 4), 16)
                .add("farn", "Farn", plain(Material.FERN, 8), 10)
                .add("grosser_farn", "Großer Farn", plain(Material.LARGE_FERN, 4), 12)
                .add("moosteppich", "Moosteppich", plain(Material.MOSS_CARPET, 8), 14)
                .add("wurzeln", "Hängende Wurzeln", plain(Material.HANGING_ROOTS, 8), 12)
                .add("kleines_tropfblatt", "Kleines Tropfblatt", plain(Material.SMALL_DRIPLEAF, 2), 20)
                .add("azalee", "Blühende Azalee", plain(Material.FLOWERING_AZALEA, 2), 24)
                .add("tropfblatt", "Großes Tropfblatt", plain(Material.BIG_DRIPLEAF, 2), 24)
                .add("leuchtflechte", "Leuchtflechte", plain(Material.GLOW_LICHEN, 8), 18)
                .add("blueten", "Rosa Blütenblätter", plain(Material.PINK_PETALS, 8), 16)
                .add("kuerbiskerne", "Kürbiskerne", plain(Material.PUMPKIN_SEEDS, 4), 16)
                .add("melonenkerne", "Melonenkerne", plain(Material.MELON_SEEDS, 4), 16)
                .add("weizensaat", "Weizenkörner", plain(Material.WHEAT_SEEDS, 8), 8)
                .rare("sporenbluete", "Sporenblüte", plain(Material.SPORE_BLOSSOM, 1), 80, 3, 1)
                .rare("fackellilie", "Fackellilie", plain(Material.TORCHFLOWER, 2), 60, 3, 1);
        register("pflanzen", "Gärtnerei", Material.POPPY, List.of("§7Setzlinge, Blumen, Saatgut.", "§7Was gerade wächst."), 2, 3, plants);

        /*
         * The miner's stall. Every good has its own entry in the shop's catalog and the shop sells it, so it costs here
         * what it costs there (only without the tax). No raw ore: raw iron, copper and gold are contract goods of Nomad
         * the shop does not sell, a stall would turn Schilling into team points (a whole contract in one day's stock).
         * No lapis, gold, diamonds or emeralds: those are Hondo's, with his tax, his limits and no loan money. No ore
         * blocks (Fortune makes more of them than the price knows) and nothing from the Nether.
         */
        register("erzstand", "Erzstand", Material.IRON_PICKAXE, List.of("§7Kohle, Metall und Gestein aus dem Stollen.", "§7Was die Schicht hergab."), 2, 3,
                new Pool(null, 8, 2)
                        .add("kohle", "Kohle", plain(Material.COAL, 16), 50, 12, 3)
                        .add("eisen", "Eisenbarren", plain(Material.IRON_INGOT, 8), 160)
                        .add("kupfer", "Kupferbarren", plain(Material.COPPER_INGOT, 16), 80)
                        .add("redstone", "Redstone", plain(Material.REDSTONE, 16), 60)
                        .add("obsidian", "Obsidian", plain(Material.OBSIDIAN, 4), 80, 6, 2)
                        .add("tiefenschiefer", "Bruchtiefenschiefer", plain(Material.COBBLED_DEEPSLATE, 32), 20)
                        .add("tuff", "Tuffstein", plain(Material.TUFF, 32), 40)
                        .add("fackel", "Fackel", plain(Material.TORCH, 16), 15, 12, 3));

        // only what an animal leaves behind. The shop sells and buys all of it and Nomad takes it in contracts, so it costs
        // what it costs at the shop (only without the tax), and there is little of it
        register("trapper", "Trapperzelt", Material.LEATHER, List.of("§7Leder, Knochen, Felle, Eier.", "§7Was die Woche hergab."), 1, 2,
                new Pool(null, 20, 4)
                        .add("leder", "Leder", plain(Material.LEATHER, 8), 60)
                        .add("knochen", "Knochen", plain(Material.BONE, 16), 40)
                        .add("fell", "Kaninchenfell", plain(Material.RABBIT_HIDE, 8), 60)
                        .add("eier", "Ei", plain(Material.EGG, 16), 40)
                        .add("pfote", "Hasenpfote", plain(Material.RABBIT_FOOT, 1), 80, 6, 2));

        register("troedel", "Trödel", Material.SPYGLASS, List.of("§7Fundstücke mit Geschichte.", "§7Die Geschichte gibt es gratis dazu."), 2, 3,
                new Pool(null, 6, 2)
                        .add("fernrohr", "Fernrohr", plain(Material.SPYGLASS, 1), 70)
                        .add("notenblock", "Notenblock", plain(Material.NOTE_BLOCK, 2), 30)
                        .add("staender", "Rüstungsständer", plain(Material.ARMOR_STAND, 1), 25)
                        .add("horn", "Bockshorn", plain(Material.GOAT_HORN, 1), 90)
                        .add("leuchtrahmen", "Leuchtrahmen", plain(Material.GLOW_ITEM_FRAME, 1), 30)
                        .add("krug", "Verzierter Krug", plain(Material.DECORATED_POT, 1), 40)
                        .add("schnitzregal", "Gemeißeltes Bücherregal", plain(Material.CHISELED_BOOKSHELF, 1), 35)
                        .add("karte", "Leere Karte", plain(Material.MAP, 1), 20)
                        .add("schreibzeug", "Buch und Feder", plain(Material.WRITABLE_BOOK, 1), 25)
                        .add("zielscheibe", "Zielscheibe", plain(Material.TARGET, 1), 40)
                        .rare("platte_13", "Schallplatte", plain(Material.MUSIC_DISC_13, 1), 150, 2, 1)
                        .rare("platte_cat", "Schallplatte", plain(Material.MUSIC_DISC_CAT, 1), 150, 2, 1)
                        .rare("plattenspieler", "Plattenspieler", plain(Material.JUKEBOX, 1), 320, 2, 1));

        register("kerzen", "Kerzen & Licht", Material.CANDLE, List.of("§7Kerzen, Laternen, Fackeln.", "§7Für helle und für stille Stunden."), 2, 3,
                new Pool(null, 12, 3)
                        .add("kerze_weiss", "Weiße Kerze", plain(Material.WHITE_CANDLE, 4), 16)
                        .add("kerze_rot", "Rote Kerze", plain(Material.RED_CANDLE, 4), 16)
                        .add("kerze_gelb", "Gelbe Kerze", plain(Material.YELLOW_CANDLE, 4), 16)
                        .add("kerze_blau", "Blaue Kerze", plain(Material.BLUE_CANDLE, 4), 16)
                        .add("kerze_schwarz", "Schwarze Kerze", plain(Material.BLACK_CANDLE, 4), 16)
                        .add("kerze_gruen", "Grüne Kerze", plain(Material.GREEN_CANDLE, 4), 16)
                        .add("kerze_rosa", "Rosa Kerze", plain(Material.PINK_CANDLE, 4), 16)
                        .add("kerze_orange", "Orange Kerze", plain(Material.ORANGE_CANDLE, 4), 16)
                        .add("kerze_violett", "Violette Kerze", plain(Material.PURPLE_CANDLE, 4), 16)
                        .add("seelenlaterne", "Seelenlaterne", plain(Material.SOUL_LANTERN, 2), 30)
                        .add("seelenfackeln", "Seelenfackel", plain(Material.SOUL_TORCH, 8), 14)
                        .add("seelenfeuer", "Seelenlagerfeuer", plain(Material.SOUL_CAMPFIRE, 1), 22));

        Pool colours = new Pool(null, 12, 3);
        String[][] dyes = {{"RED", "Roter"}, {"YELLOW", "Gelber"}, {"GREEN", "Grüner"}, {"BLUE", "Blauer"}, {"PINK", "Rosa"},
                {"ORANGE", "Oranger"}, {"PURPLE", "Violetter"}, {"CYAN", "Türkiser"}, {"LIME", "Hellgrüner"},
                {"MAGENTA", "Magenta"}, {"LIGHT_BLUE", "Hellblauer"}};
        for (String[] dye : dyes) {
            colours.add("farbe_" + dye[0].toLowerCase(), dye[1] + " Farbstoff", plain(Material.valueOf(dye[0] + "_DYE"), 8), 14);
        }
        // white dye turns any wool white again, and white wool is worth something at the shop and to Nomad: coloured wool
        // costs more here than white wool there
        String[][] wools = {{"RED", "Rote"}, {"BLUE", "Blaue"}, {"GREEN", "Grüne"}, {"YELLOW", "Gelbe"}, {"BLACK", "Schwarze"}};
        for (String[] wool : wools) {
            colours.addAs(Material.WHITE_WOOL, "wolle_" + wool[0].toLowerCase(), wool[1] + " Wolle", plain(Material.valueOf(wool[0] + "_WOOL"), 8), 48);
        }
        colours.add("teppich_rot", "Roter Teppich", plain(Material.RED_CARPET, 8), 16)
                .add("teppich_blau", "Blauer Teppich", plain(Material.BLUE_CARPET, 8), 16)
                .add("teppich_gruen", "Grüner Teppich", plain(Material.GREEN_CARPET, 8), 16)
                .add("banner_weiss", "Weißes Banner", plain(Material.WHITE_BANNER, 1), 25)
                .add("banner_rot", "Rotes Banner", plain(Material.RED_BANNER, 1), 28)
                .add("banner_schwarz", "Schwarzes Banner", plain(Material.BLACK_BANNER, 1), 28)
                .rare("buendel", "Bündel", plain(Material.BUNDLE, 1), 80, 3, 1);
        register("farben", "Farben & Stoffe", Material.MAGENTA_DYE, List.of("§7Farbstoffe, Wolle, Banner.", "§7Grau gibt es woanders."), 2, 3, colours);

        register("fischer", "Fischstand", Material.FISHING_ROD, List.of("§7Frischer Fang und Angelzeug.", "§7Petri Heil."), 2, 3,
                new Pool(null, 10, 2)
                        .add("kabeljau", "Gebratener Kabeljau", plain(Material.COOKED_COD, 8), 45)
                        .add("floss", "Bambusfloß", plain(Material.BAMBOO_RAFT, 1), 15, 6, 1)
                        .add("koralle_blau", "Orgelkoralle", plain(Material.TUBE_CORAL, 2), 20, 6, 1)
                        .add("koralle_rot", "Feuerkoralle", plain(Material.FIRE_CORAL, 2), 20, 6, 1)
                        .add("angel", "Angel", plain(Material.FISHING_ROD, 1), 45, 6, 1)
                        .add("kahn", "Eichenholzboot", plain(Material.OAK_BOAT, 1), 15, 6, 1)
                        .add("fischeimer", "Kabeljaueimer", plain(Material.COD_BUCKET, 1), 40, 6, 1)
                        .add("lachseimer", "Lachseimer", plain(Material.SALMON_BUCKET, 1), 45, 6, 1)
                        .add("koederangel", crafted(Material.FISHING_ROD, "§3Tjarks Köderangel", "Die Fische beißen schneller.", null,
                                enchant(Enchantment.LURE, 1)), 160, 3, 1)
                        .add("gluecksangel", crafted(Material.FISHING_ROD, "§3Glücksangel", "Zieht öfter etwas Gutes aus dem Wasser.", null,
                                enchant(Enchantment.LUCK_OF_THE_SEA, 1)), 180, 3, 1)
                        .rare("axolotl", "Axolotleimer", plain(Material.AXOLOTL_BUCKET, 1), 300, 2, 1));
    }


    /* the houses: taxed */

    private static void houses() {
        // enchanted boots, leather and iron only; a master's work has its price and its tax class
        String workshop = "Aus Gustavs Werkstatt.";
        register("schuster", "Schuhmacher", Material.LEATHER_BOOTS, List.of("§7Stiefel nach Maß, Leder und Eisen.", "§7Qualität hat ihren Preis."), 2, 3,
                new Pool(TaxClass.LUXURY, 3, 1)
                        .add("wanderstiefel", crafted(Material.LEATHER_BOOTS, "§6Wanderstiefel", workshop, null,
                                enchant(Enchantment.UNBREAKING, 2)), 180)
                        .add("federsohlen", crafted(Material.LEATHER_BOOTS, "§fFedersohlen", workshop, 0xE8E4D8,
                                enchant(Enchantment.FEATHER_FALLING, 2)), 260)
                        .add("wattstiefel", crafted(Material.LEATHER_BOOTS, "§3Wattstiefel", workshop, 0x2F6F7A,
                                enchant(Enchantment.DEPTH_STRIDER, 1)), 240)
                        .add("tanzschuhe", crafted(Material.LEATHER_BOOTS, "§cTanzschuhe", workshop, 0xB3261E,
                                enchant(Enchantment.FEATHER_FALLING, 1), enchant(Enchantment.UNBREAKING, 1)), 200)
                        .add("sonntagsschuhe", crafted(Material.LEATHER_BOOTS, "§7Sonntagsschuhe", workshop, 0x1D1D21,
                                enchant(Enchantment.UNBREAKING, 3)), 280)
                        .add("arbeitsstiefel", crafted(Material.IRON_BOOTS, "§fArbeitsstiefel", workshop, null,
                                enchant(Enchantment.PROTECTION, 1), enchant(Enchantment.UNBREAKING, 1)), 420)
                        .add("stahlkappen", crafted(Material.IRON_BOOTS, "§fStahlkappen", workshop, null,
                                enchant(Enchantment.PROTECTION, 2)), 700)
                        .add("fallschirm", crafted(Material.IRON_BOOTS, "§fSpringerstiefel", workshop, null,
                                enchant(Enchantment.FEATHER_FALLING, 3)), 650)
                        .add("flusslaeufer", crafted(Material.IRON_BOOTS, "§3Flussläufer", workshop, null,
                                enchant(Enchantment.DEPTH_STRIDER, 2)), 600)
                        .rare("froststapfer", crafted(Material.LEATHER_BOOTS, "§bFroststapfer", workshop, 0xA8D8EA,
                                enchant(Enchantment.FROST_WALKER, 1)), 600, 1, 1)
                        .rare("eislaeufer", crafted(Material.IRON_BOOTS, "§bEisläufer", workshop, null,
                                enchant(Enchantment.FROST_WALKER, 2)), 1100, 1, 1)
                        .rare("seelenwanderer", crafted(Material.IRON_BOOTS, "§5Seelenwanderer", workshop, null,
                                enchant(Enchantment.SOUL_SPEED, 1)), 900, 1, 1)
                        .rare("meisterstueck", crafted(Material.IRON_BOOTS, "§eGustavs Meisterstück", workshop, null,
                                enchant(Enchantment.FEATHER_FALLING, 4), enchant(Enchantment.UNBREAKING, 3)), 1800, 1, 1));

        register("baeckerei", "Bäckerei", Material.BREAD, List.of("§7Frisch aus dem Ofen.", "§7Wer früh kommt, kriegt das meiste."), 2, 3,
                new Pool(TaxClass.BASIC, 24, 4)
                        .add("brot", "Brot", plain(Material.BREAD, 8), 23)
                        .add("kekse", "Keks", plain(Material.COOKIE, 8), 23)
                        .add("kuerbiskuchen", "Kürbiskuchen", plain(Material.PUMPKIN_PIE, 4), 30)
                        .add("ofenkartoffel", "Ofenkartoffel", plain(Material.BAKED_POTATO, 8), 23)
                        .add("brezel", named(Material.BREAD, 4, "§6Laugenbrezel", "Noch warm."), 14)
                        .add("apfeltasche", named(Material.PUMPKIN_PIE, 2, "§6Apfeltasche", "Rosas Rezept."), 16)
                        .add("honigkuchen", named(Material.COOKIE, 8, "§6Honigkuchen", "Klebt an den Fingern."), 24)
                        .add("torte", "Kuchen", plain(Material.CAKE, 1), 120, 6, 1)
                        .rare("sonntagstorte", named(Material.CAKE, 1, "§dRosas Sonntagstorte", "Gibt es nicht jeden Tag."), 130, 3, 1));

        /*
         * The butcher's, with two keepers at one counter (Resident: wenzel, lene). Plain meat costs what it costs at the
         * shop; raw meat is held to the cooked price (a smoker makes one of the other, and the shop has no price for
         * raw meat). A purchase here does not move the shop's price as a purchase there does, so there is less plain
         * meat than specialities. The specialities are named, so they have no price floor: they are only made of cooked
         * meat or bread, which nothing cooks or crafts into a plain good again. No rabbit (it crafts into the stew),
         * nothing an animal leaves behind (the trapper's).
         */
        register("fleischerei", "Fleischerei", Material.COOKED_BEEF, List.of("§7Fleisch und Wurst vom Meister.", "§7Was weg ist, ist weg."), 2, 3,
                new Pool(TaxClass.BASIC, 24, 4)
                        .add("bratwurst", named(Material.COOKED_PORKCHOP, 4, "§6Bratwurst", "Frisch vom Rost."), 34)
                        .add("mettbroetchen", named(Material.BREAD, 4, "§6Mettbrötchen", "Mit Zwiebeln, wie es sich gehört."), 16)
                        .add("leberkaese", named(Material.COOKED_BEEF, 4, "§6Leberkäse", "Weder Leber noch Käse."), 34)
                        .add("knacker", named(Material.COOKED_MUTTON, 8, "§6Knacker", "Knackt beim Reinbeißen."), 54)
                        .rare("raeucherschinken", named(Material.COOKED_PORKCHOP, 16, "§dRäucherschinken", "Drei Wochen im Rauch gehangen."), 144, 3, 1)
                        .rare("sauerbraten", named(Material.COOKED_BEEF, 8, "§dSauerbraten", "Drei Tage eingelegt."), 70, 3, 1)
                        .with(TaxClass.BASIC, 12, 2)
                        .add("steak", "Steak", plain(Material.COOKED_BEEF, 8), 60)
                        .add("schwein", "Gebratenes Schweinefleisch", plain(Material.COOKED_PORKCHOP, 8), 60)
                        .add("haehnchen", "Gebratenes Hühnchen", plain(Material.COOKED_CHICKEN, 8), 45)
                        .addAs(Material.COOKED_BEEF, "rind_roh", "Rohes Rindfleisch", plain(Material.BEEF, 8), 60)
                        .addAs(Material.COOKED_PORKCHOP, "schwein_roh", "Rohes Schweinefleisch", plain(Material.PORKCHOP, 8), 60));

        /*
         * The print shop of the town's paper: paper every day (the owner: "he offers paper"), two more things in turn,
         * all of it at the shop's price. No ink: the shop only has it on some days and Nomad asks for it in contracts,
         * a stall would be a steady source for them. The paper itself is a written book, nothing is crafted from it.
         */
        register("druckerei", "Druckerei", Material.PAPER, List.of("§7Papier, Bücher und Schreibzeug.", "§7Schwarz auf weiß."), 3, 3,
                new Pool(TaxClass.STANDARD, 12, 2)
                        .always("papier", "Papier", plain(Material.PAPER, 16), 25, 40, 4)
                        .add("buch", "Buch", plain(Material.BOOK, 4), 50)
                        .add("regal", "Bücherregal", plain(Material.BOOKSHELF, 2), 80, 6, 2)
                        .add("federn", "Feder", plain(Material.FEATHER, 16), 30)
                        .add("bote", journal("§fKlotzscher Bote", "Die Zeitung der Stadt.", "Klotzscher Bote", "Theobald", List.of(
                                "KLOTZSCHER BOTE\nZeitung für Stadt\nund Umland\n\nErscheint, sobald\ngenug passiert ist.\n\nHerausgeber:\nTheobald, Druckerei\n\nWas hier steht,\nist geprüft. Alles\nandere ist Gerede.",
                                "BEKANNTMACHUNG\n\nWer nachts vor die\nStadt geht, nimmt\nLicht und Schwert\nmit. Die Ärztin\ndankt.\n\nIN EIGENER SACHE\nWoher Fritzi ihr\nExtrablatt hat,\nfragt sich auch\ndie Druckerei.",
                                "KLEINANZEIGEN\n\nProf. Balduin:\nWundertinkturen.\nWirken garantiert.\nMeistens.\n\nGustav, Meister:\nStiefel nach Maß.\nPreis steht fest.\n\nHedda: Pflanzen\nnur in gute Hände.",
                                "Wanda, Saloon:\nAngeschrieben\nwird nicht.\n\nKasimir nimmt Maß,\nrein vorsorglich.\nBis bald.\n\nSPRUCH ZUM SCHLUSS\nGerüchte laufen,\nGedrucktes bleibt.")), 8, 24, 2));

        // healing and regeneration only here, a few a day; soups and the golden apple at the shop's price
        register("praxis", "Arztpraxis", Material.GLISTERING_MELON_SLICE, List.of("§7Was dich wieder auf die Beine bringt.", "§7Vorsicht wäre billiger gewesen."), 1, 3,
                new Pool(TaxClass.STANDARD, 8, 2)
                        .add("heiltrank", "Heiltrank", potion(Material.POTION, PotionType.HEALING), 70)
                        .add("heiltrank_stark", "Starker Heiltrank", potion(Material.POTION, PotionType.STRONG_HEALING), 140, 5, 1)
                        .add("regeneration", "Regenerationstrank", potion(Material.POTION, PotionType.REGENERATION), 120, 5, 1)
                        .add("wurfheilung", "Wurftrank der Heilung", potion(Material.SPLASH_POTION, PotionType.HEALING), 110, 5, 1)
                        .with(TaxClass.BASIC, 12, 2)
                        .add("pilzsuppe", "Pilzsuppe", plain(Material.MUSHROOM_STEW, 1), 15)
                        .add("eintopf", "Kanincheneintopf", plain(Material.RABBIT_STEW, 1), 40)
                        .add("kraftbruehe", stew("§aKraftbrühe", "Nach altem Hausrezept.", effect(PotionEffectType.REGENERATION, 8)), 28)
                        .add("milch", "Milcheimer", plain(Material.MILK_BUCKET, 1), 40)
                        .add("hustensaft", named(Material.HONEY_BOTTLE, 1, "§eHustensaft", "Hilft gegen Gift. Und gegen Husten."), 25)
                        .with(TaxClass.LUXURY, 3, 1)
                        .add("goldapfel", "Goldener Apfel", plain(Material.GOLDEN_APPLE, 1), 900));

        register("schmiede", "Schmiede", Material.ANVIL, List.of("§7Ehrliches Eisen. Kein Glitzerkram.", "§7Waffen, Rüstung, Tierpanzer."), 2, 3,
                new Pool(TaxClass.STANDARD, 4, 1)
                        .add("schwert", "Eisenschwert", plain(Material.IRON_SWORD, 1), 90, 6, 2)
                        .add("axt", "Eisenaxt", plain(Material.IRON_AXE, 1), 110, 6, 2)
                        .add("schild", "Schild", plain(Material.SHIELD, 1), 90, 6, 2)
                        .add("helm", "Eisenhelm", plain(Material.IRON_HELMET, 1), 190)
                        .add("brustpanzer", "Eisenbrustpanzer", plain(Material.IRON_CHESTPLATE, 1), 300)
                        .add("beinschutz", "Eisenbeinschutz", plain(Material.IRON_LEGGINGS, 1), 270)
                        .add("scharfes_schwert", crafted(Material.IRON_SWORD, "§fGeschärftes Eisenschwert", "Bruno hat nachgeschliffen.", null,
                                enchant(Enchantment.SHARPNESS, 1)), 220)
                        .add("holzfaelleraxt", crafted(Material.IRON_AXE, "§fHolzfälleraxt", "Geht durch Eiche wie durch Butter.", null,
                                enchant(Enchantment.EFFICIENCY, 2), enchant(Enchantment.UNBREAKING, 1)), 260)
                        .add("gehaertet", crafted(Material.IRON_CHESTPLATE, "§fGehärteter Brustpanzer", "Zweimal durchs Feuer gegangen.", null,
                                enchant(Enchantment.PROTECTION, 1)), 520)
                        .add("pferd_eisen", "Eiserne Pferderüstung", plain(Material.IRON_HORSE_ARMOR, 1), 500, 2, 1)
                        .add("pferd_gold", "Goldene Pferderüstung", plain(Material.GOLDEN_HORSE_ARMOR, 1), 800, 2, 1)
                        .add("hund", "Wolfspanzer", plain(Material.WOLF_ARMOR, 1), 600, 2, 1)
                        .rare("bowie", crafted(Material.IRON_SWORD, "§eBowiemesser", "Brunos Stolz.", null,
                                enchant(Enchantment.SHARPNESS, 2), enchant(Enchantment.UNBREAKING, 2)), 420, 1, 1));
    }


    /** Collects the offers of one shop; tax class and limits apply to every offer added after they were set. */
    private static final class Pool {

        private final List<Offer> offers = new ArrayList<>();
        private @Nullable TaxClass tax;
        private int stock;
        private int perPlayer;

        Pool(@Nullable TaxClass tax, int stock, int perPlayer) {
            with(tax, stock, perPlayer);
        }

        Pool with(@Nullable TaxClass tax, int stock, int perPlayer) {
            this.tax = tax;
            this.stock = stock;
            this.perPlayer = perPlayer;
            return this;
        }

        // an item with its own name: the label is that name
        Pool add(String key, ItemStack item, int price) {
            return add(key, label(item), item, price, stock, perPlayer);
        }

        Pool add(String key, ItemStack item, int price, int stock, int perPlayer) {
            return add(key, label(item), item, price, stock, perPlayer);
        }

        Pool add(String key, String label, ItemStack item, int price) {
            return add(key, label, item, price, stock, perPlayer);
        }

        Pool add(String key, String label, ItemStack item, int price, int stock, int perPlayer) {
            return put(Offer.of(key, label, item, price, stock, perPlayer, tax, false));
        }

        // on the board every day, in front of the rotating ones
        Pool always(String key, ItemStack item, int price, int stock, int perPlayer) {
            return put(Offer.of(key, label(item), item, price, stock, perPlayer, tax, false).everyDay());
        }

        // a plain good on the board every day: it has no name of its own, so the label is given
        Pool always(String key, String label, ItemStack item, int price, int stock, int perPlayer) {
            return put(Offer.of(key, label, item, price, stock, perPlayer, tax, false).everyDay());
        }

        // held to the catalog prices of another good (what it can be crafted into)
        Pool addAs(Material pricedAs, String key, String label, ItemStack item, int price) {
            return put(Offer.of(key, label, item, price, stock, perPlayer, tax, false).pricedAs(pricedAs));
        }

        Pool rare(String key, ItemStack item, int price, int stock, int perPlayer) {
            return put(Offer.of(key, label(item), item, price, stock, perPlayer, tax, true));
        }

        Pool rare(String key, String label, ItemStack item, int price, int stock, int perPlayer) {
            return put(Offer.of(key, label, item, price, stock, perPlayer, tax, true));
        }

        private Pool put(@NotNull Offer offer) {
            for (Offer other : offers) {
                if (other.key().equals(offer.key())) throw new IllegalStateException("duplicate town offer " + offer.key());
            }
            offers.add(offer);
            return this;
        }

        private static String label(ItemStack item) {
            return Text.strip(Text.legacy(item.getItemMeta().customName()));
        }
    }

}
