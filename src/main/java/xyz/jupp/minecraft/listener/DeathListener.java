package xyz.jupp.minecraft.listener;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import xyz.jupp.minecraft.team.Teams;
import xyz.jupp.minecraft.team.Relations;
import xyz.jupp.minecraft.economy.Taxes;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.economy.Loans;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.cache.PlayerCacheObject;
import xyz.jupp.minecraft.cache.TeamCacheObject;
import xyz.jupp.minecraft.commands.DeathBoardCommand;
import xyz.jupp.minecraft.commands.SpecCommand;
import xyz.jupp.minecraft.database.PlayerRepository;
import xyz.jupp.minecraft.items.KeepInventoryItem;
import xyz.jupp.minecraft.jail.Bounties;
import xyz.jupp.minecraft.jail.JudgeWarrants;
import xyz.jupp.minecraft.jail.Deputies;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.JailHandler;
import xyz.jupp.minecraft.utils.Locations;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.UUID;
import java.util.function.Consumer;


// The database work after a death runs on a worker thread, everything that touches players runs on the main thread.
public class DeathListener implements Listener {

    // the listener is created in onEnable, so the plugin instance exists here
    private static final KeepInventoryItem KEEP_INVENTORY_ITEM = new KeepInventoryItem();

    static boolean isPlayerInArena(Player player) {
        return Locations.isInArena(player.getLocation());
    }

    private static void keepInventory(PlayerDeathEvent event) {
        event.setKeepInventory(true);
        event.setKeepLevel(true);
        event.getDrops().clear();
        event.setDroppedExp(0);
    }

    private static boolean isKeepInventoryItem(ItemMeta meta) {
        return meta.getPersistentDataContainer().has(KEEP_INVENTORY_ITEM.getKey(), PersistentDataType.BYTE);
    }

    // from a worker: a death during /stop still finishes its database work, only the main-thread part is dropped
    private static void sync(Runnable task) {
        if (Main.getInstance().isEnabled()) Tasks.sync(task);
    }

    // main thread only
    private static void forEachOnlineTeamMember(String teamID, Consumer<Player> action) {
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (teamID.equals(CacheHandler.getInstance().getPlayerInCache(online).getTeamID())) {
                action.accept(online);
            }
        }
    }


    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void atDying(PlayerDeathEvent event) {
        Player player = event.getEntity();
        // a bot (PvpBot) is nobody: no tax, no jail, no team points (Deputies clears a deputy's drops)
        if (Bots.isBot(player)) return;

        Player killedBy = player.getKiller();
        // a bot is no hunter: no head, no bounty for anyone; the sheriff's deputies catch like one (no escape)
        boolean deputyCatch = Deputies.isDeputy(killedBy);
        Player killer = Bots.isBot(killedBy) ? null : killedBy;

        if (isPlayerInArena(player)) {
            event.setShowDeathMessages(false);
            keepInventory(event);

            String msg;
            if (killedBy != null) {
                msg = Main.getChatPrefix() + "§a" + player.getName() + " §fwurde von §c" + killedBy.getName() + " §fin der Arena besiegt!";
            } else {
                msg = Main.getChatPrefix() + "§a" + player.getName() + " §fist in der Arena gestorben.";
            }
            // a player in spec mode is not given away (SpecSilenceListener does the same for the normal death message)
            if (!SpecCommand.isHidden(player) && !SpecCommand.isHidden(killedBy)) Bukkit.broadcast(Text.section(msg));
            player.sendMessage(Main.getChatPrefix() + "§aDu bist in der Arena gestorben und behältst daher deine Items und Level.");
            return;
        }

        // the dragon event: in the End nobody loses their things (the keep-inventory box is not used up for it); the
        // death tax and everything below stay as always
        if (xyz.jupp.minecraft.end.EndOpening.keepsInventory(player)) {
            keepInventory(event);
            player.sendMessage(Main.getChatPrefix() + "§fWährend des Drachen-Events behältst du im End deine Items und Level.");
        } else {
            for (ItemStack item : player.getInventory().getContents()) {
                if (item == null || item.getType() != Material.CHEST) continue;

                ItemMeta meta = item.getItemMeta();
                if (meta == null) continue;

                if (isKeepInventoryItem(meta)) {
                    keepInventory(event);
                    // one box per death, the rest of a stack stays
                    item.setAmount(item.getAmount() - 1);
                    break;
                }
            }
        }


        Location deathLoc = player.getLocation();
        player.sendMessage(Main.getChatPrefix() + "§fDein Todesort » §7x: §a" + Math.round(deathLoc.getX()) + " §7y: §a" + Math.round(deathLoc.getY()) + " §7z: §a" + Math.round(deathLoc.getZ()));

        // a wanted player killed by someone outside their team drops the head, the Sheriff pays the bounty for it
        PlayerCacheObject playerCacheObject = CacheHandler.getInstance().getPlayerInCache(player);
        boolean wanted = playerCacheObject.isWanted();
        // read before the jail sentence replaces it: 0 = wanted until caught
        long wantedEnd = playerCacheObject.getJailEnd();
        String playerTeamID = playerCacheObject.getTeamID();
        String killerTeamID = killer == null ? null : CacheHandler.getInstance().getPlayerInCache(killer).getTeamID();
        boolean outsider = killer != null && killer != player && (playerTeamID == null || !playerTeamID.equals(killerTeamID));
        boolean bounty = wanted && outsider;
        // players' money on someone who is not wanted (a contract): the head drops too, nobody is jailed
        boolean contract = !wanted && outsider && Bounties.hasContract(player.getUniqueId());
        UUID bountyID = bounty || contract ? UUID.randomUUID() : null;
        // a warrant the judge started: the judge and their team get nothing for it (JudgeWarrants)
        JudgeWarrants.Warrant judgeWarrant = wanted ? JudgeWarrants.matching(player.getUniqueId(), playerCacheObject.getWantedSince(), wantedEnd) : null;
        if (bountyID != null) event.getDrops().add(Bounties.head(bountyID, player, playerTeamID, killer.getName(), judgeWarrant));

        Tasks.async(() -> {
            try {
                PlayerRepository.addDeath(player.getUniqueId());
                DeathBoardCommand.BOARD.refresh();
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().error("Death of {} could not be counted", player.getName(), e);
            }
            try {
                chargeDeathTax(player);
            } catch (RuntimeException e) {
                // the jail below must not depend on the tax
                Main.getInstance().getSLF4JLogger().error("Death tax of {} failed", player.getName(), e);
            }

            if (wanted) {
                jailWanted(player, killer, bountyID, playerTeamID, killerTeamID, wantedEnd, deputyCatch, judgeWarrant);
                return;
            }
            if (killer == null) return;
            if (contract) recordContract(player, killer, bountyID, playerTeamID);
            settleTeamKill(player, killer, playerCacheObject, CacheHandler.getInstance().getPlayerInCache(killer));
        });
    }

    // worker thread: the contract on a player who is not wanted went with the head; only the players' money is on it
    private static void recordContract(Player player, Player killer, UUID bountyID, String playerTeamID) {
        try {
            Bounties.record(bountyID, player.getUniqueId(), player.getName(), playerTeamID, killer.getUniqueId(), 0, true);
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().error("Contract on {} could not be fixed", player.getName(), e);
            return;
        }
        sync(() -> {
            killer.sendMessage(Main.getChatPrefix() + "§fAuf §c" + player.getName() + " §fwar ein Kopfgeld von Spielern ausgesetzt. Bring den Kopf zum §9Sheriff§f.");
            killer.playSound(killer.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1, 1);
            player.sendMessage(Main.getChatPrefix() + "§cAuf dich war ein Kopfgeld ausgesetzt, §f" + killer.getName() + " §chat es sich geholt.");
        });
    }

    // worker thread
    private static void chargeDeathTax(Player player) {
        Taxes.BalanceTax tax = Taxes.chargeDeathTax(player.getUniqueId());

        String message;
        if (tax.tax() == 0) {
            message = Main.getChatPrefix() + "Dir wurde §ckeine §fTodes-Steuer berechnet.";
        } else {
            message = String.format(
                    "%sDir wurden §a%s §7(§2%.0f%%§7) §fals Todes-Steuer berechnet.",
                    Main.getChatPrefix(),
                    Main.getCurrencyName(tax.tax()),
                    Taxes.deathRate() * 100
            );
        }
        sync(() -> player.sendMessage(message));
    }

    // worker thread: the wanted player goes to jail; with a bounty (bountyID) the head dropped and a hunter caught them;
    // deputyCatch: the sheriff's deputies got them (no head, the money players put on it goes back with warrantServed)
    private static void jailWanted(Player player, Player killer, UUID bountyID, String playerTeamID, String killerTeamID, long wantedEnd,
                                   boolean deputyCatch, JudgeWarrants.Warrant judgeWarrant) {
        // jailed first, whatever the database says below
        JailHandler.jailAfterDeath(player, bountyID != null || deputyCatch);
        // the bounty is fixed before the debts behind the warrant count as served (each caps only its own warrant);
        // a failure pays nothing rather than creating money
        int bounty = 0;
        String judgeNote = null;
        try {
            if (bountyID != null) {
                bounty = Loans.bounty(player.getUniqueId(), wantedEnd, judgeWarrant != null);
                // a warrant of the judge: nothing from the state for the judge's own circle, and nothing (also no team
                // points) before the wanted player was on the run for a while (Loans.bounty is 0 then)
                boolean noPoints = false;
                if (judgeWarrant != null && JudgeWarrants.ownCircle(judgeWarrant, killer.getUniqueId(), killerTeamID)) {
                    bounty = 0;
                    noPoints = true;
                    judgeNote = "§7Für eine Fahndung des Richters zahlt der Staat weder dem Richter noch seinem Team.";
                } else if (judgeWarrant != null && bounty == 0) {
                    noPoints = true;
                    judgeNote = "§7Der Staat zahlt für eine Fahndung des Richters erst, wenn der Gesuchte "
                            + JudgeWarrants.WAIT_SECONDS / 60 + " Minuten auf der Flucht war.";
                }
                // the money players put on the head goes with it
                Bounties.record(bountyID, player.getUniqueId(), player.getName(), playerTeamID, killer.getUniqueId(), bounty, false, noPoints);
                // the loan part of the bounty becomes debt of the defaulter (garnished like the rest)
                Loans.chargeBounty(player.getUniqueId(), bounty);
            }
            Loans.warrantServed(player.getUniqueId());
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().error("Bounty of {} could not be fixed", player.getName(), e);
        }
        String sentence = Main.getChatPrefix() + "§6Deine Haft wurde auf §c" + JailHandler.DEATH_SENTENCE_HOURS + "h §6festgesetzt.";
        if (deputyCatch) {
            sync(() -> {
                player.playSound(player.getLocation(), Sound.BLOCK_IRON_DOOR_CLOSE, 1, 1);
                player.sendMessage(Main.getChatPrefix() + "§cDie Gehilfen des Sheriffs haben dich gefasst.");
                player.sendMessage(sentence + " §7(Diesmal ohne Flucht.)");
            });
            return;
        }
        if (killer == null) {
            sync(() -> {
                player.playSound(player.getLocation(), Sound.BLOCK_DEADBUSH_IDLE, 1, 1);
                player.sendMessage(Main.getChatPrefix() + "§cManchmal hat man eben einfach Unglück.");
                player.sendMessage(sentence);
            });
            return;
        }
        if (bountyID == null) {
            sync(() -> {
                killer.sendMessage(Main.getChatPrefix() + "§cFür deinen Teamkollegen gibt es kein Kopfgeld.");
                player.sendMessage(sentence);
            });
            return;
        }
        // catching a wanted enemy is a kill in a war as well
        if (killerTeamID != null && playerTeamID != null) Relations.warKill(killerTeamID, playerTeamID);
        String note = judgeNote;
        sync(() -> {
            killer.sendMessage(Main.getChatPrefix() + "§aDu hast den gesuchten Spieler §6" + player.getName() + " §agefasst!");
            killer.sendMessage(Main.getChatPrefix() + "§fBring den Kopf zum §9Sheriff§f, dort gibt es das Kopfgeld.");
            if (note != null) killer.sendMessage(Main.getChatPrefix() + note);
            killer.playSound(killer.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1, 1);
            player.playSound(player.getLocation(), Sound.BLOCK_DEADBUSH_IDLE, 1, 1);
            player.sendMessage(Main.getChatPrefix() + "§cWenn dich das Gesetz nicht holt, §a" + Main.getCurrencyName() + "e §ctun es.");
            player.sendMessage(sentence + " §7(Diesmal ohne Flucht.)");
        });
    }

    // worker thread
    private static void settleTeamKill(Player player, Player killer, PlayerCacheObject playerCacheObject, PlayerCacheObject killerPlayerCacheObject) {
        String killerTeamID = killerPlayerCacheObject.getTeamID();
        String playerTeamID = playerCacheObject.getTeamID();
        if (killerTeamID == null || playerTeamID == null) return;

        TeamCacheObject killerTeam = killerPlayerCacheObject.getTeamCacheObject();
        TeamCacheObject playerTeam = playerCacheObject.getTeamCacheObject();
        if (killerTeam == null || playerTeam == null) return;

        // a member killed by the own team costs it nothing (owner, 2026-12-07); partners never fight: a death between
        // them (TNT, a wolf, ...) moves nothing either
        if (killerTeamID.equals(playerTeamID) || Relations.partners(killerTeamID, playerTeamID)) return;
        // the dead member's team pays; without enough points it sells a level back; the killer's team gets what was paid
        Teams.Penalty penalty = Teams.deathPenalty(playerTeam, killerTeamID);
        if (penalty == null) return;
        // a kill keeps a war between the two teams going
        String war = Relations.warKill(killerTeamID, playerTeamID) ? " §7(Krieg)" : "";
        sync(() -> {
            forEachOnlineTeamMember(killerTeamID, online ->
                    online.sendMessage(Main.getChatPrefix() + "§a+" + penalty.taken() + " Team-Punkte §ffür den Kill an " + player.getDisplayName() + war));
            forEachOnlineTeamMember(playerTeamID, online -> {
                online.sendMessage(Main.getChatPrefix() + "§c-" + penalty.taken() + " Team-Punkte §fwegen dem Tod durch " + killer.getDisplayName() + war);
                if (penalty.levelsLost() > 0) {
                    online.sendMessage(Main.getChatPrefix() + "§cDie Punkte reichten nicht: euer Team ist jetzt Level " + penalty.newLevel()
                            + "§c. §7(Die Stufe brachte " + penalty.refunded() + " Punkte zurück.)");
                }
            });
        });
    }

    @EventHandler
    public void atRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        PlayerCacheObject cache = CacheHandler.getInstance().getPlayerInCache(player);

        TeamCacheObject team = cache.getTeamID() == null ? null : cache.getTeamCacheObject();
        String name = JoinQuitListener.teamPlayerName(player, team, true);

        // a wanted player who died is on the way to jail (JailHandler.jailAfterDeath), prisoners stay in their cell;
        // a death in the arena jails nobody (atDying), so a wanted player respawns at the spawn from there
        boolean arena = isPlayerInArena(player);
        if (cache.isJail() || cache.isWanted()) name = (cache.isJail() ? Main.getInJailPrefix() : Main.getIsWantedPrefix()) + name;
        if (cache.isJail() || (cache.isWanted() && !arena)) {
            Location cell = JailHandler.cellSpawn(cache);
            if (cell != null) event.setRespawnLocation(cell);
        } else if (arena) {
            event.setRespawnLocation(Locations.getCurrentSpawn());
        }

        player.playerListName(Text.listName(name, player.getName()));
        player.setDisplayName(name);

    }


}
