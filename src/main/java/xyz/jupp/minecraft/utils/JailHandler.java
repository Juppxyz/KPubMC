package xyz.jupp.minecraft.utils;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.building.Bauamt;
import xyz.jupp.minecraft.economy.Loans;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.cache.PlayerCacheObject;
import xyz.jupp.minecraft.cache.TeamCacheObject;
import xyz.jupp.minecraft.database.PlayerRepository;
import xyz.jupp.minecraft.jail.JailCells;
import xyz.jupp.minecraft.jail.Judge;
import xyz.jupp.minecraft.team.Relations;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Jail and wanted system. The public methods may be called from any thread: cache and database writes run
 * off the main thread, teleports, names and messages on it. Prisoners sit in the cells of JailCells.
 */
public final class JailHandler {

    // a wanted player who dies goes to jail for this long
    public static final int DEATH_SENTENCE_HOURS = 72;
    // no jail by an admin or the judge is shorter
    public static final int MIN_JAIL_MINUTES = 1;
    // a jail without end (admins: "unbegrenzt"), over until an admin lets the prisoner out; about 4000 years
    public static final int FOREVER_MINUTES = Integer.MAX_VALUE;

    private static final Set<UUID> wantedPlayers = ConcurrentHashMap.newKeySet();

    // players whose jail state is being written right now: no escape check and no second release meanwhile
    private static final Set<UUID> pendingPlayers = ConcurrentHashMap.newKeySet();
    // cache and database receive the jail changes in the same order
    private static final Object LOCK = new Object();
    // on the way into a cell: the teleport loads the chunk asynchronously, a step before it lands is no escape
    private static final Set<UUID> movingToCell = ConcurrentHashMap.newKeySet();


    private JailHandler() {
        // Utility-Klasse
    }

    public static boolean isPlayerWanted(@NotNull Player player) {
        return wantedPlayers.contains(player.getUniqueId());
    }

    public static boolean isPlayerInJail(@NotNull Player player) {
        return cache(player).isJail();
    }

    /** In jail and caught by a bounty hunter: locked in the cell without any interaction (PrisonListener). */
    public static boolean isCaughtPrisoner(@NotNull Player player) {
        PlayerCacheObject pco = cache(player);
        return pco.isJail() && pco.isCaught();
    }


    public static void setPlayerWanted(@NotNull Player player, boolean wanted) {
        PlayerCacheObject pco = cache(player);

        if (wanted) {
            wantedPlayers.add(player.getUniqueId());
        } else {
            wantedPlayers.remove(player.getUniqueId());
        }

        offMainThread(() -> {
            synchronized (LOCK) {
                pco.setWanted(wanted);
            }
            // an admin's warrant: paying Bauamt bills must not end it
            if (wanted) Bauamt.warrantShared(player.getUniqueId());
            refreshPlayerName(player, pco);
        });
    }


    /** Wanted for the given hours (e.g. caught at the black market), with the usual broadcast. */
    public static void markWanted(@NotNull Player player, int hours, @NotNull String reason) {
        PlayerCacheObject pco = cache(player);
        wantedPlayers.add(player.getUniqueId());
        long wantedEnd = System.currentTimeMillis() + hours * 60L * 60L * 1000L;
        offMainThread(() -> {
            boolean joined;
            synchronized (LOCK) {
                // "until caught" (jail_end 0, e.g. an unpaid loan) and a longer wanted (after an escape) stay as they are
                boolean keep = pco.isJail() || (pco.isWanted() && (pco.getJailEnd() == 0 || pco.getJailEnd() >= wantedEnd));
                if (!keep) pco.setWantedUntil(wantedEnd);
                joined = !pco.isJail() && pco.isWanted() && pco.getJailEnd() == 0;
            }
            // joined a running warrant until caught: paying the Bauamt bills behind it no longer ends it
            if (joined) Bauamt.warrantShared(player.getUniqueId());
            refreshPlayerName(player, pco);
        });
        playerWantedBroadcast(player, reason);
    }


    /**
     * Wanted until a player catches them (no end), e.g. for an unpaid fine; with the usual broadcast. false for a
     * prisoner: jail_end 0 would make the sentence endless, the caller tries again after the release.
     */
    public static boolean markWantedUntilCaught(@NotNull Player player, @NotNull String reason) {
        PlayerCacheObject pco = cache(player);
        if (pco.isJail()) return false;
        wantedPlayers.add(player.getUniqueId());
        offMainThread(() -> {
            synchronized (LOCK) {
                // jailed meanwhile: the sentence stays as it is
                if (!pco.isJail()) pco.setWantedUntil(0);
            }
            refreshPlayerName(player, pco);
        });
        playerWantedBroadcast(player, reason);
        return true;
    }

    /**
     * Like {@link #markWantedUntilCaught}, but only for a player who is neither in jail nor wanted already (a running
     * warrant stays as it is, the caller tries again later); false if nothing was set.
     */
    public static boolean markWantedUntilCaughtIfFree(@NotNull Player player, @NotNull String reason) {
        PlayerCacheObject pco = cache(player);
        if (pco.isWanted() && (pco.getJailEnd() == 0 || pco.getJailEnd() > System.currentTimeMillis())) return false;
        return markWantedUntilCaught(player, reason);
    }

    /**
     * Test mode (admins): wanted until caught, as if the warrant had run for days already (the sheriff's deputies and
     * the sighting go by its age); no broadcast. false for a prisoner.
     */
    public static boolean markWantedForTest(@NotNull Player player, int days) {
        PlayerCacheObject pco = cache(player);
        if (pco.isJail()) return false;
        wantedPlayers.add(player.getUniqueId());
        long since = System.currentTimeMillis() - days * 24L * 60L * 60L * 1000L;
        offMainThread(() -> {
            synchronized (LOCK) {
                // jailed meanwhile: the sentence stays as it is
                if (pco.isJail()) return;
                pco.setWantedUntil(0);
                pco.backdateWanted(since);
            }
            refreshPlayerName(player, pco);
        });
        return true;
    }

    /** Main thread: ends a warrant until caught (not a timed one, not a sentence); true if one was ended. */
    public static boolean clearWantedIfUntilCaught(@NotNull Player player) {
        PlayerCacheObject pco = cache(player);
        if (!pco.isWanted() || pco.isJail() || pco.getJailEnd() != 0) return false;
        clearWanted(player);
        return true;
    }

    /** No longer wanted (an admin's decision); a prisoner keeps the sentence. */
    public static void clearWanted(@NotNull Player player) {
        PlayerCacheObject pco = cache(player);
        wantedPlayers.remove(player.getUniqueId());
        offMainThread(() -> {
            synchronized (LOCK) {
                if (pco.isJail()) pco.setWanted(false);
                else pco.unsetJail(false);
            }
            refreshPlayerName(player, pco);
        });
    }

    /** The wanted broadcast for a player who is offline (their status is already in the database). */
    public static void broadcastWanted(@NotNull String name, @NotNull String reason) {
        String msg = Main.getChatPrefix() + "§4§lGESUCHT §c" + name + " §7(" + reason + "§7)";
        onMainThread(() -> Bukkit.getOnlinePlayers().forEach(p -> p.sendMessage(msg)));
        Logger.console("Wanted-Broadcast: " + name + " - " + reason);
    }

    // team name plus the jail/wanted prefix (or the judge's R), every name refresh has to go through here or the prefix is lost
    public static void refreshPlayerName(@NotNull Player player, @NotNull PlayerCacheObject pco) {
        onMainThread(() -> {
            // a judge who is jailed or wanted is out of office at once (the end refreshes the name again)
            if ((pco.isJail() || pco.isWanted()) && Judge.isActive(player) && Judge.end(player, Judge.End.LAW)) return;
            String finalName = teamFormattedName(player, pco);
            if (pco.isJail()) {
                finalName = Main.getInJailPrefix() + finalName;
            } else if (pco.isWanted()) {
                finalName = Main.getIsWantedPrefix() + finalName;
            } else {
                finalName = Judge.prefix(player) + finalName;
            }

            player.playerListName(Text.listName(finalName, player.getName()));
            player.setDisplayName(finalName);
        });
    }

    private static String teamFormattedName(@NotNull Player player, @NotNull PlayerCacheObject pco) {
        String baseName = player.getName();
        TeamCacheObject team = pco.getTeamCacheObject();
        if (pco.getTeamID() == null || team == null) {
            return pco.getTeamColor() + baseName;
        }

        String uuid = player.getUniqueId().toString();
        // a player alone is nobody's boss: just the title's colour
        if (team.getTeamOwner().equals(uuid) && !team.isSolo()) {
            return team.getTeamColor() + "§l" + baseName;
        }
        if (team.getTeamVices().contains(uuid)) {
            return team.getTeamColor() + "§o" + baseName;
        }
        return team.getTeamColor() + baseName;
    }



    /** Where the player is put in jail: their cell's spawn (any ready cell's without one), null if no cell is set up. */
    public static @Nullable Location cellSpawn(@NotNull PlayerCacheObject pco) {
        return JailCells.spawnFor(pco.getJailCell());
    }

    public static void handleJoin(@NotNull Player player) {
        PlayerCacheObject pco = cache(player);
        // a prisoner whose cell is gone (or who was jailed before there was one) gets one now
        JailCells.Cell ownCell = JailCells.get(pco.getJailCell());
        if (pco.isJail() && (ownCell == null || !ownCell.ready())) {
            Integer cell = JailCells.pickCell();
            if (cell != null) {
                synchronized (LOCK) {
                    pco.setJailCell(cell);
                }
            }
        }
        boolean loanDefault = false;
        if (pco.isWanted() && pco.getJailEnd() == 0) {
            try {
                // a default whose warrant was served already is not the reason for this one
                loanDefault = Loans.defaultUnserved(player.getUniqueId());
            } catch (RuntimeException ignored) {
                // only picks the message
            }
        }
        boolean defaulted = loanDefault;

        onMainThread(() -> {
            Location cell = cellSpawn(pco);
            if (!pco.isWanted() && pco.isJail() && cell != null && !JailCells.contains(player.getLocation())) {
                player.sendMessage(Main.getChatPrefix() + "Du wurdest verhaftet und deswegen ins Gefängnis teleportiert.");
                teleportToCell(player, cell);
                refreshPlayerName(player, pco);
                return;
            }

            if (pco.isWanted()) {
                long jailEnd = pco.getJailEnd();
                if (jailEnd > 0 && System.currentTimeMillis() >= jailEnd && !pco.isJail()) {
                    // ran out while offline: ends like in the watcher
                    wantedPlayers.remove(player.getUniqueId());
                    offMainThread(() -> {
                        synchronized (LOCK) {
                            pco.unsetJail(false);
                        }
                        refreshPlayerName(player, pco);
                    });
                    player.sendMessage(Main.getChatPrefix() + "§aDie Fahndung nach dir wurde eingestellt.");
                } else if (jailEnd > 0 && System.currentTimeMillis() >= jailEnd) {
                    releasePlayer(player, pco);
                } else if (defaulted) {
                    player.sendMessage(Main.getChatPrefix() + "§cDein Kredit bei Basil ist geplatzt, er hat sich genommen, was auf dem Konto war.");
                    player.sendMessage(Main.getChatPrefix() + "§cDu wirst gesucht, bis dich jemand fasst. §7Neue Kredite erst nach der Strafe und einer Entschuldigung.");
                    refreshPlayerName(player, pco);
                    wantedPlayers.add(player.getUniqueId());
                } else {
                    player.sendMessage(Main.getChatPrefix() + "§cDu bist weiterhin auf der Flucht und Gesucht!");
                    refreshPlayerName(player, pco);
                    wantedPlayers.add(player.getUniqueId());
                }
            } else {
                refreshPlayerName(player, pco);
            }
        });
    }


    /**
     * Broadcast, dass ein Spieler wanted ist – z.B. nach Flucht.
     */
    public static void playerWantedBroadcast(@NotNull Player wantedPlayer, @NotNull String reason) {
        String msg = Main.getChatPrefix()
                + "§4§lGESUCHT §c" + wantedPlayer.getName()
                + " §7(" + reason + "§7)";
        onMainThread(() -> Bukkit.getOnlinePlayers().forEach(p -> p.sendMessage(msg)));
        Logger.console("Wanted-Broadcast: " + wantedPlayer.getName() + " - " + reason);
    }


    /** "10 Minuten", "1 Stunde 30 Minuten", or "unbegrenzt" for FOREVER_MINUTES. */
    public static @NotNull String sentence(int minutes) {
        return minutes == FOREVER_MINUTES ? "unbegrenzt" : Reboot.phrase(minutes * 60L);
    }

    /** Jail for the given minutes (at least MIN_JAIL_MINUTES, the commands check that; FOREVER_MINUTES: no end). */
    public static void jailPlayer(@NotNull Player player, int minutes, @NotNull String reason) {
        PlayerCacheObject pco = cache(player);
        boolean wasWanted = pco.isWanted();
        pendingPlayers.add(player.getUniqueId());
        wantedPlayers.remove(player.getUniqueId());

        changeJailState(player, () -> {
            pco.setJail(minutes, JailCells.pickCell(), false);
            pco.setWanted(false);
            // a wanted player jailed by an admin: once the jail is written, the debts behind the warrant cap no later
            // bounty and the money players put on the head goes back (as after a catch)
            if (wasWanted) {
                try {
                    Loans.warrantServed(player.getUniqueId());
                } catch (RuntimeException e) {
                    Main.getInstance().getSLF4JLogger().warn("Warrant of {} could not be closed: {}", player.getName(), e.toString());
                }
            }
            return true;
        }, () -> {
            // the respawn point stays the player's own: a death in jail respawns in the cell anyway (DeathListener)
            Location cell = cellSpawn(pco);
            if (cell != null) teleportToCell(player, cell);
            player.sendMessage(Main.getChatPrefix()
                    + (minutes == FOREVER_MINUTES ? "§cDu wurdest §eauf unbestimmte Zeit§c inhaftiert. Grund: §f"
                    : "§cDu wurdest für §e" + sentence(minutes) + "§c inhaftiert. Grund: §f") + reason);
            refreshPlayerName(player, pco);
        });

        Logger.console("Jail: " + player.getName() + " für " + (minutes == FOREVER_MINUTES ? "unbegrenzt" : minutes + " min") + ". Grund: " + reason);
    }

    /**
     * A wanted player died: DEATH_SENTENCE_HOURS in jail, they respawn in the cell (DeathListener). caught: a bounty
     * hunter got them, they cannot escape this sentence.
     */
    public static void jailAfterDeath(@NotNull Player player, boolean caught) {
        PlayerCacheObject pco = cache(player);
        wantedPlayers.remove(player.getUniqueId());
        // pending until written: a move in between (respawned already) is no escape
        pendingPlayers.add(player.getUniqueId());
        changeJailState(player, () -> {
            pco.setJail(DEATH_SENTENCE_HOURS * 60, JailCells.pickCell(), caught);
            pco.setWanted(false);
            return true;
        }, () -> {
            // respawned before the sentence was written: into the cell now
            Location cell = cellSpawn(pco);
            if (cell != null && player.isOnline() && !player.isDead() && !JailCells.contains(player.getLocation())) teleportToCell(player, cell);
            refreshPlayerName(player, pco);
        });
    }



    public static void releasePlayer(@NotNull Player player) {
        releasePlayer(player, cache(player));
    }

    private static void releasePlayer(@NotNull Player player, @NotNull PlayerCacheObject pco) {
        if (!pco.isJail() || !pendingPlayers.add(player.getUniqueId())) return;

        changeJailState(player, () -> {
            if (!pco.isJail()) return false;
            pco.unsetJail(false);
            return true;
        }, () -> {
            player.teleportAsync(Locations.getCurrentSpawn());
            player.sendMessage(Main.getChatPrefix() + "§aDu bist wieder frei. Verhalte dich ab jetzt besser.");
            Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§fDer Spieler §2" + player.getName() + " §fwurde aus dem Gefängnis §aentlassen§f."));
            refreshPlayerName(player, pco);
        });
    }


    // PlayerMoveEvent (main thread): a prisoner outside every cell has escaped (written async); one a bounty hunter
    // caught goes back into the cell instead
    public static void handlePossibleEscape(@NotNull Player player) {
        PlayerCacheObject pco = cache(player);
        if (!pco.isJail()) return;

        UUID uuid = player.getUniqueId();
        // still being written, or on the way into the cell (the chunk loads off the main thread): no escape
        if (pendingPlayers.contains(uuid) || movingToCell.contains(uuid)) return;
        // without a ready cell there is no jail to escape from
        if (!JailCells.anyReady() || JailCells.contains(player.getLocation())) return;

        // jailed before there was a cell: put into one, that is no escape
        if (pco.getJailCell() == null) {
            if (!pendingPlayers.add(uuid)) return;
            changeJailState(player, () -> {
                Integer cell = JailCells.pickCell();
                if (cell == null || !pco.isJail()) return false;
                pco.setJailCell(cell);
                return true;
            }, () -> {
                Location spawn = cellSpawn(pco);
                if (spawn != null) teleportToCell(player, spawn);
            });
            return;
        }

        if (pco.isCaught()) {
            Location cell = cellSpawn(pco);
            if (cell == null) return;
            player.teleport(cell);
            player.sendMessage(Main.getChatPrefix() + "§cDich hat ein Kopfgeldjäger gefasst, diese Strafe sitzt du ab.");
            return;
        }

        if (!pendingPlayers.add(uuid)) return;
        changeJailState(player, () -> {
            if (!pco.isJail()) return false;
            pco.unsetJail(true);
            pco.setWanted(true);
            wantedPlayers.add(uuid);
            return true;
        }, () -> {
            playerWantedBroadcast(player, "Gefängnisflucht");
            player.sendMessage(Main.getChatPrefix() + "§cDu bist aus dem Gefängnis geflohen! Du bist nun §4§lGESUCHT§c.");
            Bukkit.broadcast(Text.section(Main.getChatPrefix() + "Der Spieler §4" + player.getName() + " §fist aus dem Gefängnis §cgeflohen §fund offiziell Vogelfrei."));
            Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§fMehr Infos gibts mit§8: §a/wanted"));
            refreshPlayerName(player, pco);
        });
    }


    private static final int WATCH_SECONDS = 30;

    public static void startJailWatcherTask() {
        Bukkit.getScheduler().runTaskTimerAsynchronously(Main.getInstance(), () -> {
            long now = System.currentTimeMillis();

            for (Player player : Bukkit.getOnlinePlayers()) {
                PlayerCacheObject pco = cache(player);

                // Wanted-Set in Sync mit Cache halten
                if (pco.isWanted()) {
                    wantedPlayers.add(player.getUniqueId());
                } else {
                    wantedPlayers.remove(player.getUniqueId());
                }

                // a wanted status ends when its time is over
                if (pco.isWanted() && !pco.isJail() && pco.getJailEnd() > 0 && now >= pco.getJailEnd()) {
                    synchronized (LOCK) {
                        pco.unsetJail(false);
                    }
                    wantedPlayers.remove(player.getUniqueId());
                    refreshPlayerName(player, pco);
                    onMainThread(() -> player.sendMessage(Main.getChatPrefix() + "§aDie Fahndung nach dir wurde eingestellt."));
                    continue;
                }

                if (pco.isJail()) {
                    long jailEnd = pco.getJailEnd();
                    if (jailEnd > 0 && now >= jailEnd) {
                        releasePlayer(player, pco);
                    }
                }
            }

        }, 20L, 20L * WATCH_SECONDS);
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), JailHandler::countTimeOnTheRun, 20L * WATCH_SECONDS, 20L * WATCH_SECONDS);
    }

    // main thread: the state's bounty grows with the time a wanted player is online where a hunter could get them
    private static void countTimeOnTheRun() {
        java.util.List<UUID> running = new java.util.ArrayList<>();
        for (UUID uuid : wantedPlayers) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null) continue;
            PlayerCacheObject pco = cache(player);
            if (pco.isWanted() && !pco.isJail() && reachable(player, pco)) running.add(uuid);
        }
        if (running.isEmpty()) return;
        Tasks.async(() -> {
            for (UUID uuid : running) {
                try {
                    PlayerRepository.addWantedSeconds(uuid, WATCH_SECONDS);
                } catch (RuntimeException e) {
                    Main.getInstance().getSLF4JLogger().warn("Time on the run of {} not counted: {}", uuid, e.toString());
                }
            }
        });
    }

    // not in the arena, at the spawn or in a claim of the own or a partner team (there nobody can catch them)
    private static boolean reachable(Player player, PlayerCacheObject pco) {
        Location at = player.getLocation();
        if (Locations.isInArena(at) || Locations.isLocationASpawn(at)) return false;
        TeamCacheObject claim = ClaimedAreaHelper.getClaimingTeam(at);
        if (claim == null) return true;
        String own = pco.getTeamID();
        return own == null || !(own.equals(claim.getTeamID()) || Relations.partners(own, claim.getTeamID()));
    }


    // Writes the new state off the main thread (under LOCK), then runs the Bukkit part on the main thread.
    // The caller has marked the player as pending, the mark is removed when everything is done.
    private static void changeJailState(@NotNull Player player, @NotNull BooleanSupplier stateChange, @NotNull Runnable bukkitPart) {
        UUID uuid = player.getUniqueId();
        offMainThread(() -> {
            boolean changed = false;
            try {
                synchronized (LOCK) {
                    changed = stateChange.getAsBoolean();
                }
            } finally {
                if (!changed) pendingPlayers.remove(uuid);
            }
            if (!changed) return;
            // a death or release during /stop: the state is written, the Bukkit part would get no tick any more
            if (!Main.getInstance().isEnabled()) {
                pendingPlayers.remove(uuid);
                return;
            }

            Tasks.sync(() -> {
                try {
                    bukkitPart.run();
                } finally {
                    pendingPlayers.remove(uuid);
                }
            });
        });
    }

    // main thread: into the cell without loading its chunk on the tick; the escape check waits until it landed
    private static void teleportToCell(@NotNull Player player, @NotNull Location cell) {
        UUID uuid = player.getUniqueId();
        movingToCell.add(uuid);
        player.teleportAsync(cell).whenComplete((done, error) -> movingToCell.remove(uuid));
    }

    private static void onMainThread(@NotNull Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            Tasks.sync(task);
        }
    }

    // cache and database writes block, so they never run on the main thread
    private static void offMainThread(@NotNull Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            Tasks.async(task);
        } else {
            task.run();
        }
    }

    private static PlayerCacheObject cache(@NotNull Player player) {
        return CacheHandler.getInstance().getPlayerInCache(player);
    }

}
