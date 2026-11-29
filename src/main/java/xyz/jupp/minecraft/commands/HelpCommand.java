package xyz.jupp.minecraft.commands;

import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;

public class HelpCommand implements CommandExecutor {

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (sender instanceof Player player) {
            // next tick, so the list still follows the usage line Bukkit sends for 'return false'
            Tasks.sync(() -> sendHelp(player));
        }
        return false;
    }

    private static void sendHelp(@NotNull Player player) {
        player.playSound(player.getLocation(), Sound.ENTITY_EGG_THROW, 2f,2f);
        player.sendMessage(Main.getChatPrefix() + "Hier siehst du alle Befehle§8:");
        player.sendMessage("§8§l» §a/regeln §8- §fZeigt das aktuelle Regelwerk an.");
        player.sendMessage("§8§l» §a/warp §8- §fZeigt dir das Warp Menü an.");
        player.sendMessage("§8§l» §a/team §8- §fZeigt dir euer Team Menü an.");
        player.sendMessage("§8§l» §a/ec §8- §fÖffnet die Enderchest.");
        player.sendMessage("§8§l» §a@ <Nachricht> §8- §fPrivater TeamChat");
        player.sendMessage("§8§l» §a/einladungen §8- §fZeigt deine offenen Team-Einladungen.");
        player.sendMessage("§8§l» §a/slimechunk §8- §fÜberprüft ob du in einem SlimeChunk bist.");
        player.sendMessage("§8§l» §a/money §8- §fRuft dein Konto auf.");
        player.sendMessage("§8§l» §a/staatskasse §8- §fZeigt Stand und Einnahmen der Staatskasse.");
        player.sendMessage("§8§l» §a/ranking §8- §fZeigt das Team Ranking an.");
        player.sendMessage("§8§l» §a/wanted §8- §fZeigt aktuell gesuchte Spieler an.");
        player.sendMessage("§8§l» §a/sit §8- §fErmöglicht es dir sich zu setzen.");
        player.sendMessage("§8§l» §a/head <Spielername> §8- §fKauft den Kopf des Spielers. (100 Schilling)");
        player.sendMessage("§8§l» §a/donate §8- §fZeigt dir den Link zum freiwilligen Spenden an.");
        player.sendMessage("§8§l» §a/spawn §8- §fTeleportiert dich zum Spawn.");
        player.sendMessage("§8§l» §a/sag <Text> §8- §fAntwortet dem Stadtbewohner, mit dem du zuletzt gesprochen hast. §7(auch /antworten, /reden)");

        if (PermissionsUtil.isPlayerAdmin(player)) {
            player.sendMessage(" ");
            player.sendMessage("§cAdmin§8» ");
            player.sendMessage("§8§l» §a/config §8- §fLade die Config neu. ");
            player.sendMessage("§8§l» §a/shopadmin §8- §fVerwaltet Katalog, Preise und Tagesangebote.");
            player.sendMessage("§8§l» §a/spec §8- §fSei Undercover!");
            player.sendMessage("§8§l» §a/hover <Text ..> §8- §fErstellt einen HoverText §7(/hover hilfe: Item, Größe, Hintergrund ...)");
            player.sendMessage("§8§l» §a/todestafel §8- §fKöpfe der 3 Spieler mit den meisten Toden §7(/todestafel <Platz>)");
            player.sendMessage("§8§l» §a/createshop §8- §fErstellt einen neuen Villager Händler.");
            player.sendMessage("§8§l» §a/createbankier §8- §fErstellt einen neuen Finanz Händler.");
            player.sendMessage("§8§l» §a/createdealer §8- §fErstellt einen neuen Schwarzmarkt Händler.");
            player.sendMessage("§8§l» §a/createbauamt §8- §fErstellt den Bauamt Villager.");
            player.sendMessage("§8§l» §a/createsheriff §8- §fErstellt den Sheriff (nimmt Köpfe von Gesuchten an).");
            player.sendMessage("§8§l» §a/bauamt §8- §fVerwaltet die Bauvorlagen der Bauförderung.");
            player.sendMessage("§8§l» §a/bestrafung §8- §fGefängnis, Fahndung, Zellen und Gesucht-Tafel §7(/bestrafung zelle, zellen, tafel)");
            player.sendMessage("§8§l» §a/ort §8- §fSpawnpunkt, Spawnbereiche und Arena der Karte §7(/ort liste)");
            player.sendMessage("§8§l» §a/dorf §8- §fBewohner der Stadt: aufstellen, Angebote, KI-Gespräche §7(/dorf liste, spawn, angebot, ki)");
        }
    }
}
