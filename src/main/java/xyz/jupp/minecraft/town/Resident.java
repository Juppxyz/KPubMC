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
 * @param shop  the key of their shop ({@link Shops}), null for townsfolk
 */
public record Resident(@NotNull String id, @NotNull String name, @NotNull String color, @Nullable String title,
                       @NotNull Villager.Profession profession, @NotNull Villager.Type type, boolean child,
                       @Nullable String shop) {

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

    public static final List<Resident> ALL = List.of(
            // the saloon
            new Resident("wanda", "Wanda", "§c", "Saloon-Wirtin", Villager.Profession.BUTCHER, Villager.Type.PLAINS, false, "saloon_wanda"),
            new Resident("knut", "Knut", "§6", "Barkeeper", Villager.Profession.BUTCHER, Villager.Type.SAVANNA, false, "saloon_knut"),
            // the tents
            new Resident("balduin", "Professor Balduin", "§d", "Wundertinkturen", Villager.Profession.CLERIC, Villager.Type.SWAMP, false, "tinkturen"),
            new Resident("hedda", "Hedda", "§a", "Gärtnerin", Villager.Profession.FARMER, Villager.Type.PLAINS, false, "pflanzen"),
            new Resident("hinnerk", "Hinnerk", "§2", "Trapper", Villager.Profession.FLETCHER, Villager.Type.TAIGA, false, "trapper"),
            new Resident("ole", "Ole", "§e", "Trödler", Villager.Profession.CARTOGRAPHER, Villager.Type.PLAINS, false, "troedel"),
            new Resident("lucia", "Lucia", "§f", "Kerzenzieherin", Villager.Profession.CLERIC, Villager.Type.SNOW, false, "kerzen"),
            new Resident("greta", "Greta", "§9", "Färberin", Villager.Profession.SHEPHERD, Villager.Type.JUNGLE, false, "farben"),
            new Resident("tjark", "Tjark", "§3", "Fischer", Villager.Profession.FISHERMAN, Villager.Type.PLAINS, false, "fischer"),
            // the shops
            new Resident("gustav", "Gustav", "§6", "Schuhmacher", Villager.Profession.LEATHERWORKER, Villager.Type.PLAINS, false, "schuster"),
            new Resident("rosa", "Rosa", "§e", "Bäckerin", Villager.Profession.FARMER, Villager.Type.TAIGA, false, "baeckerei"),
            new Resident("adelheid", "Doc Adelheid", "§c", "Ärztin", Villager.Profession.LIBRARIAN, Villager.Type.PLAINS, false, "praxis"),
            new Resident("bruno", "Bruno", "§7", "Schmied", Villager.Profession.WEAPONSMITH, Villager.Type.PLAINS, false, "schmiede"),
            // the townsfolk
            new Resident("alma", "Alma", "§f", null, Villager.Profession.NONE, Villager.Type.PLAINS, false, null),
            new Resident("jakob", "Jakob", "§f", null, Villager.Profession.TOOLSMITH, Villager.Type.DESERT, false, null),
            new Resident("fritzi", "Fritzi", "§f", null, Villager.Profession.NONE, Villager.Type.PLAINS, true, null),
            new Resident("kasimir", "Kasimir", "§f", null, Villager.Profession.NITWIT, Villager.Type.SWAMP, false, null),
            new Resident("ottokar", "Ottokar", "§f", null, Villager.Profession.ARMORER, Villager.Type.DESERT, false, null),
            new Resident("lola", "Lola", "§f", null, Villager.Profession.NITWIT, Villager.Type.JUNGLE, false, null));

    public static @Nullable Resident byId(@Nullable String id) {
        if (id == null) return null;
        for (Resident resident : ALL) {
            if (resident.id.equalsIgnoreCase(id)) return resident;
        }
        return null;
    }

}
