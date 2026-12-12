package xyz.jupp.minecraft.listener;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.cache.TeamCacheObject;
import xyz.jupp.minecraft.economy.HondoView;
import xyz.jupp.minecraft.economy.Vault;
import xyz.jupp.minecraft.commands.SpecCommand;
import xyz.jupp.minecraft.database.PlayerRepository;
import xyz.jupp.minecraft.inventory.Loading;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.JailHandler;
import xyz.jupp.minecraft.utils.LastSeen;
import xyz.jupp.minecraft.utils.Locations;
import xyz.jupp.minecraft.utils.TabListUtil;
import xyz.jupp.minecraft.economy.Bank;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.UUID;

public class JoinQuitListener implements Listener {

    // without the player loaded, every step on the main thread would wait for the database: no login then.
    // HIGHEST: after other plugins refused the login, so nothing is loaded or created for a login that never happens
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        UUID uuid = event.getUniqueId();
        boolean loaded;
        try {
            PlayerRepository.createIfAbsent(uuid);
            PlayerRepository.touch(uuid);
            loaded = CacheHandler.getInstance().preloadPlayer(uuid);
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().warn("Pre-login database access failed for {}: {}", uuid, e.getMessage());
            loaded = false;
        }
        if (!loaded) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    Component.text("Die Datenbank ist gerade nicht erreichbar, bitte versuch es gleich nochmal."));
        }
    }


    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        event.joinMessage(Component.empty());
        // a bot (PvpBot) is no visitor: no message, no first-join teleport, no jail or bank work
        if (Bots.isBot(player)) return;

        int activeState = LastSeen.getJoinState(player);
        applyTeamDisplayNames(player);
        TabListUtil.updateTabFor(player);
        // the owner's second account: always in spec mode, never a join message (first join: spawn and welcome all the same)
        boolean hidden = SpecCommand.isAlwaysHidden(player);

        if (activeState == 1) {
            teleportToSpawn(player);
            if (!hidden) Bukkit.broadcast(Text.section(
                    "§8§l[§a§l+§8§l] §a§l" + player.getName() + " §f§lhat den Server zum ersten Mal betreten."
            ));
            sendWelcome(player);

        } else if (activeState == 2) {
            teleportToSpawn(player);
            if (!hidden) Bukkit.broadcast(Text.section(
                    "§8§l[§a§l+§8§l] §a§l" + player.getName() + " §f§list nach langer Zeit wieder zurückgekehrt"
            ));

        } else if (!hidden) {
            Bukkit.broadcast(Text.section(
                    String.format("§8[§a+§8] %s §fhat den Server betreten.", Text.legacy(player.playerListName()))
            ));
        }

        for (UUID uuid : SpecCommand.getSpecMode()) {
            Player target = Bukkit.getPlayer(uuid);
            if (target != null && target.isOnline()) {
                player.hidePlayer(Main.getInstance(), target);
            }
        }
        if (hidden) SpecCommand.hideOnJoin(player);

        // jail handling, JailHandler.handleJoin can write to the database
        Tasks.async(() -> JailHandler.handleJoin(player));
        // goods from a Hondo trade the player left during
        HondoView.deliverPending(player);
        // a loan due soon
        Tasks.async(() -> Bank.remindAtJoin(player.getUniqueId()));
        // the opening of the End, in its last two days
        xyz.jupp.minecraft.end.EndOpening.joinLine(player);

    }


    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();

        CacheHandler.getInstance().removePlayerFromCache(player);
        Loading.forget(player.getUniqueId());
        Vault.forgetLater(player.getUniqueId());
        if (Bots.isBot(player)) {
            event.quitMessage(null);
            return;
        }

        if (SpecCommand.getSpecMode(player.getUniqueId())) {
            SpecCommand.changeSpecMode(player.getUniqueId());
            event.quitMessage(Component.empty());
            return;
        }

        event.quitMessage(Text.section(
                "§8[§c-§8] §a" + Text.legacy(player.playerListName()) + " §fhat den Server verlassen."));
    }


    // without the spawn world (e.g. a test server without world_MCWinter) the teleport used to throw
    // and the rest of the join (messages, jail, deliveries) was skipped
    private static void teleportToSpawn(Player player) {
        Location spawn = Locations.getCurrentSpawn();
        if (spawn.getWorld() == null) {
            Main.getInstance().getSLF4JLogger().warn("The spawn world is not loaded, {} stays where the server placed them", player.getName());
            return;
        }
        player.teleportAsync(spawn);
    }

    private void applyTeamDisplayNames(Player player) {
        TeamCacheObject team = CacheHandler.getInstance().getPlayerInCache(player).getTeamCacheObject();
        Component name = Text.section(teamPlayerName(player, team, false));
        player.playerListName(name);
        player.displayName(name);
    }

    /**
     * Team colour plus §l for the owner (not for a player alone) and §o for vices, "§a" without a team.
     * The join checks the vices first, the respawn the owner: ownerFirst keeps that order for a player listed as both.
     */
    static String teamPlayerName(@NotNull Player player, @Nullable TeamCacheObject team, boolean ownerFirst) {
        if (team == null) return "§a" + player.getName();
        String uuid = player.getUniqueId().toString();
        boolean owner = uuid.equals(team.getTeamOwner()) && !team.isSolo();
        boolean vice = team.getTeamVices().contains(uuid);
        String role = owner && (ownerFirst || !vice) ? "§l" : vice ? "§o" : "";
        return team.getTeamColor() + role + player.getName();
    }


    private void sendWelcome(Player p) {
        p.sendMessage(Text.section(Main.getChatPrefix() + "§a§lHerzlich Willkommen auf unserem Minecraft-Server!"));
        p.sendMessage(Text.section(Main.getChatPrefix() + "§fMelde dich bei Fragen oder Problemen einfach"));
        p.sendMessage(Text.section(Main.getChatPrefix() + "§fim Discord Channel §a§l#minecraft§f."));
        p.sendMessage(Text.section(Main.getChatPrefix() + "§fBitte lies einmal die Regeln: §e§n/regeln")
                .clickEvent(ClickEvent.runCommand("/regeln")).hoverEvent(HoverEvent.showText(Text.section("§fKlick öffnet die Regeln"))));
        p.sendMessage(Text.section(Main.getChatPrefix() + "§fDas Wichtigste zum Server erklärt dir §e§n/hilfe")
                .clickEvent(ClickEvent.runCommand("/hilfe")).hoverEvent(HoverEvent.showText(Text.section("§fKlick öffnet die Hilfe"))));
        p.sendMessage(Text.section(Main.getChatPrefix() + "§aViel Spaß!"));
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 2f);
    }
}
