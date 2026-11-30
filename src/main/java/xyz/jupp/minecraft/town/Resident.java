package xyz.jupp.minecraft.town;

import org.bukkit.entity.Villager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * A villager of the spawn town: the shopkeepers and the townsfolk who only talk. Who they are (looks, name, shop) is
 * fixed here; how they talk (persona, lines) comes from the town texts ({@link TownTexts}).
 *
 * @param color the § colour of the name
 * @param title the trade shown behind the name, null for townsfolk (their name only shows when a player looks at them)
 * @param shop  the key of their shop ({@link Shops}), null for townsfolk; two residents may keep the same shop
 * @param place where they belong in the town (only tells the admin where to put them, see /dorf liste)
 */
public record Resident(@NotNull String id, @NotNull String name, @NotNull String color, @Nullable String title,
                       @NotNull Villager.Profession profession, @NotNull Villager.Type type, boolean child,
                       @Nullable String shop, @NotNull Place place) {

    /** The parts of the town, in the order of {@link #ALL}. */
    public enum Place {
        SALOON("Saloon"), TENT("Zelte und Stände"), HOUSE("Häuser"), TOWN("Bewohner ohne Laden");

        private final String title;

        Place(String title) {
            this.title = title;
        }

        public String title() {
            return title;
        }
    }

    /** The name above the villager's head. */
    public String entityName() {
        return title == null ? color + name : color + "§l" + name + " §8· §7" + title;
    }

    /** In front of everything the villager says in the chat. */
    public String prefix() {
        return color + name + " §8» §f";
    }

    public boolean keeper() {
        return shop != null;
    }

    /**
     * The townsfolk without a shop stand somewhere else every few hours ({@link TownNpcs}, the admins' spots). Not the
     * newspaper girl: she has her corner, where she sells her Extrablatt.
     */
    public boolean wanders() {
        return shop == null && !id.equals(Rumours.SELLER);
    }

    public static final List<Resident> ALL = List.of(
            // the saloon
            // aprons, but not the butcher's: that look belongs to the two in the butcher's shop
            new Resident("wanda", "Wanda", "§c", "Saloon-Wirtin", Villager.Profession.LEATHERWORKER, Villager.Type.DESERT, false, "saloon_wanda", Place.SALOON),
            new Resident("knut", "Knut", "§6", "Barkeeper", Villager.Profession.TOOLSMITH, Villager.Type.SAVANNA, false, "saloon_knut", Place.SALOON),
            // the tents
            new Resident("balduin", "Professor Balduin", "§d", "Wundertinkturen", Villager.Profession.CLERIC, Villager.Type.SWAMP, false, "tinkturen", Place.TENT),
            new Resident("hedda", "Hedda", "§a", "Gärtnerin", Villager.Profession.FARMER, Villager.Type.PLAINS, false, "pflanzen", Place.TENT),
            new Resident("hinnerk", "Hinnerk", "§b", "Bergmann", Villager.Profession.MASON, Villager.Type.TAIGA, false, "erzstand", Place.TENT),
            new Resident("ole", "Ole", "§e", "Trödler", Villager.Profession.CARTOGRAPHER, Villager.Type.PLAINS, false, "troedel", Place.TENT),
            new Resident("lucia", "Lucia", "§f", "Kerzenzieherin", Villager.Profession.CLERIC, Villager.Type.SNOW, false, "kerzen", Place.TENT),
            new Resident("greta", "Greta", "§9", "Färberin", Villager.Profession.SHEPHERD, Villager.Type.JUNGLE, false, "farben", Place.TENT),
            new Resident("tjark", "Tjark", "§3", "Fischer", Villager.Profession.FISHERMAN, Villager.Type.PLAINS, false, "fischer", Place.TENT),
            // the shops
            new Resident("gustav", "Gustav", "§6", "Schuhmacher", Villager.Profession.LEATHERWORKER, Villager.Type.PLAINS, false, "schuster", Place.HOUSE),
            new Resident("rosa", "Rosa", "§e", "Bäckerin", Villager.Profession.FARMER, Villager.Type.TAIGA, false, "baeckerei", Place.HOUSE),
            new Resident("adelheid", "Doc Adelheid", "§c", "Ärztin", Villager.Profession.LIBRARIAN, Villager.Type.PLAINS, false, "praxis", Place.HOUSE),
            new Resident("bruno", "Bruno", "§7", "Schmied", Villager.Profession.WEAPONSMITH, Villager.Type.PLAINS, false, "schmiede", Place.HOUSE),
            // two at one counter: the master and his helper open the same shop (one stock, one limit per player)
            new Resident("wenzel", "Wenzel", "§4", "Fleischer", Villager.Profession.BUTCHER, Villager.Type.PLAINS, false, "fleischerei", Place.HOUSE),
            new Resident("lene", "Lene", "§c", "Gesellin", Villager.Profession.BUTCHER, Villager.Type.TAIGA, false, "fleischerei", Place.HOUSE),
            new Resident("theobald", "Theobald", "§9", "Zeitungsverleger", Villager.Profession.CARTOGRAPHER, Villager.Type.TAIGA, false, "druckerei", Place.HOUSE),
            // the townsfolk
            new Resident("alma", "Alma", "§f", null, Villager.Profession.NONE, Villager.Type.PLAINS, false, null, Place.TOWN),
            new Resident("jakob", "Jakob", "§f", null, Villager.Profession.TOOLSMITH, Villager.Type.DESERT, false, null, Place.TOWN),
            new Resident("fritzi", "Fritzi", "§f", null, Villager.Profession.NONE, Villager.Type.PLAINS, true, null, Place.TOWN),
            new Resident("kasimir", "Kasimir", "§f", null, Villager.Profession.NITWIT, Villager.Type.SWAMP, false, null, Place.TOWN),
            new Resident("ottokar", "Ottokar", "§f", null, Villager.Profession.ARMORER, Villager.Type.DESERT, false, null, Place.TOWN),
            new Resident("lola", "Lola", "§f", null, Villager.Profession.NITWIT, Villager.Type.JUNGLE, false, null, Place.TOWN),
            // ordinary citizens (the owner: no officials for now)
            new Resident("enno", "Enno", "§f", null, Villager.Profession.NONE, Villager.Type.SAVANNA, false, null, Place.TOWN),
            new Resident("konrad", "Konrad", "§f", null, Villager.Profession.FARMER, Villager.Type.DESERT, false, null, Place.TOWN),
            new Resident("piet", "Piet", "§f", null, Villager.Profession.NONE, Villager.Type.SAVANNA, true, null, Place.TOWN),
            new Resident("mathilde", "Mathilde", "§f", null, Villager.Profession.SHEPHERD, Villager.Type.SNOW, false, null, Place.TOWN),
            new Resident("elsbeth", "Elsbeth", "§f", null, Villager.Profession.LIBRARIAN, Villager.Type.TAIGA, false, null, Place.TOWN),
            // eight more of them, for a town with many spots: people who live there, none with a counter or a service
            new Resident("clara", "Clara", "§f", null, Villager.Profession.CARTOGRAPHER, Villager.Type.SNOW, false, null, Place.TOWN),
            new Resident("ferdinand", "Ferdinand", "§f", null, Villager.Profession.LIBRARIAN, Villager.Type.SAVANNA, false, null, Place.TOWN),
            new Resident("henriette", "Henriette", "§f", null, Villager.Profession.CARTOGRAPHER, Villager.Type.DESERT, false, null, Place.TOWN),
            new Resident("wilhelm", "Wilhelm", "§f", null, Villager.Profession.FLETCHER, Villager.Type.PLAINS, false, null, Place.TOWN),
            new Resident("anton", "Anton", "§f", null, Villager.Profession.MASON, Villager.Type.SWAMP, false, null, Place.TOWN),
            new Resident("trude", "Trude", "§f", null, Villager.Profession.FARMER, Villager.Type.SAVANNA, false, null, Place.TOWN),
            new Resident("mats", "Mats", "§f", null, Villager.Profession.NITWIT, Villager.Type.PLAINS, false, null, Place.TOWN),
            new Resident("gerda", "Gerda", "§f", null, Villager.Profession.CLERIC, Villager.Type.PLAINS, false, null, Place.TOWN),
            // the trapper had a tent until 2026-11-30; now she brings what her traps give to the butcher and the shoemaker
            new Resident("marit", "Marit", "§f", null, Villager.Profession.FLETCHER, Villager.Type.TAIGA, false, null, Place.TOWN),
            // four more ordinary citizens (2026-11-30), from the 37th on the /dorf menu turns pages
            new Resident("berta", "Berta", "§f", null, Villager.Profession.LEATHERWORKER, Villager.Type.SAVANNA, false, null, Place.TOWN),
            new Resident("leopold", "Leopold", "§f", null, Villager.Profession.NONE, Villager.Type.SNOW, false, null, Place.TOWN),
            new Resident("paula", "Paula", "§f", null, Villager.Profession.LIBRARIAN, Villager.Type.DESERT, false, null, Place.TOWN),
            new Resident("fiete", "Fiete", "§f", null, Villager.Profession.NITWIT, Villager.Type.SAVANNA, false, null, Place.TOWN));

    public static @Nullable Resident byId(@Nullable String id) {
        if (id == null) return null;
        for (Resident resident : ALL) {
            if (resident.id.equalsIgnoreCase(id)) return resident;
        }
        return null;
    }

}
