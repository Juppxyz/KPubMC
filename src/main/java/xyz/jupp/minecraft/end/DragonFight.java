package xyz.jupp.minecraft.end;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.boss.DragonBattle;
import org.bukkit.entity.ComplexEntityPart;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.tag.DamageTypeTags;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.inventory.Items;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.Logger;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The Ender Dragon as a server event: 2500 health, three stages by the health it has lost (from two thirds and from one
 * third on; the crystals' healing gives no stage back), each stage hitting harder, and a boss bar for everybody outside
 * the End while somebody fights it. The server caps the maximum health (spigot.yml, 1024 by default in 26.3): under a
 * lower cap the dragon has the cap and takes damage and the crystals' healing in proportion, so it lasts as long as
 * 2500 would; the bar and the damage list count in points of 2500. Every player's damage (and every pillar crystal a
 * player destroyed) is written down for {@link DragonReward}, also over a restart (market_meta 'dragon_fights', saved
 * every 30 seconds and at shutdown).
 * <p>
 * The hits, measured against full netherite with Protection IV on Hard (the live server's difficulty): stage 1 kills
 * with four wing hits or three head hits, stage 2 with three or two, stage 3 with two of either. The dragon's acid and
 * fireballs are vanilla. Only players in survival or adventure count, no bots. Main thread only, apart from the save.
 * <p>
 * Once a season (owner, 2026-12-12): a dragon called back after the first one died is vanilla, without stages, bar,
 * announcement or reward.
 */
public final class DragonFight implements Listener {

    public static final double DRAGON_HEALTH = 2500.0;
    // the stages, by the lowest share of its health the dragon has had
    private static final double STAGE_2_AT = 2.0 / 3.0;
    private static final double STAGE_3_AT = 1.0 / 3.0;
    // a hit of the dragon from this much on is the head (on Hard 15 before armour), below it a wing (7.5); the
    // multipliers per stage give the hits named above
    private static final double HEAD_FROM = 9.0;
    private static final double[] HEAD = {3.0, 4.0, 4.5};
    private static final double[] WINGS = {4.5, 5.5, 7.0};
    // the bar is shown while somebody hit the dragon in the last ten minutes
    private static final long ACTIVE_MILLIS = 10 * 60_000L;
    private static final long SAVE_MILLIS = 30_000L;
    // a fight nobody touched for a week is forgotten (its dragon is gone, e.g. a new End)
    private static final long FORGET_MILLIS = 7 * 24 * 3_600_000L;
    // a bed or respawn anchor clicked in the End explodes in the same tick: its blast is that player's damage
    private static final int BLAST_TICKS = 1;
    static final String FIGHTS_KEY = "dragon_fights";

    /** One dragon's fight: who did how much damage, who destroyed pillar crystals. */
    static final class Fight {
        final UUID dragon;
        final Map<UUID, Double> damage = new LinkedHashMap<>();
        final Set<UUID> crystals = new LinkedHashSet<>();
        double lowest = 1.0;
        double health = DRAGON_HEALTH;
        double max = DRAGON_HEALTH;
        int stage = 1;
        long lastHit;
        boolean announced;

        Fight(UUID dragon) {
            this.dragon = dragon;
        }
    }

    private static final Map<UUID, Fight> fights = new HashMap<>();
    private static BossBar bar;
    private static boolean dirty;
    private static long savedAt;
    // saves run on workers: a later one is never overwritten by an earlier one that was slower
    private static final Object SAVE_LOCK = new Object();
    private static final AtomicLong saves = new AtomicLong();
    private static long written;
    private static UUID blastBy;
    private static Location blastAt;
    private static int blastTick = Integer.MIN_VALUE / 2;

    /** Blocking, in onEnable: the fights from before a restart. */
    public static void load() {
        fights.clear();
        String value = Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), FIGHTS_KEY);
        if (value == null) return;
        try {
            JsonElement root = JsonParser.parseString(value);
            if (!root.isJsonArray()) return;
            for (JsonElement element : root.getAsJsonArray()) {
                JsonObject json = element.getAsJsonObject();
                Fight fight = new Fight(UUID.fromString(json.get("dragon").getAsString()));
                fight.lowest = json.get("lowest").getAsDouble();
                fight.health = json.get("health").getAsDouble();
                fight.max = json.get("max").getAsDouble();
                fight.stage = json.get("stage").getAsInt();
                fight.lastHit = json.get("lastHit").getAsLong();
                fight.announced = json.get("announced").getAsBoolean();
                for (Map.Entry<String, JsonElement> entry : json.getAsJsonObject("damage").entrySet()) {
                    fight.damage.put(UUID.fromString(entry.getKey()), entry.getValue().getAsDouble());
                }
                for (JsonElement crystal : json.getAsJsonArray("crystals")) fight.crystals.add(UUID.fromString(crystal.getAsString()));
                fights.put(fight.dragon, fight);
            }
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().warn("dragon fights could not be read, starting empty: {}", e.toString());
            fights.clear();
        }
        Logger.console("loaded " + fights.size() + " dragon fights");
    }

    /** onEnable: the check every second (stages, the bar, the save). */
    public static void start() {
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), DragonFight::tick, 20L, 20L);
    }

    /**
     * onDisable, before the database closes: the bar goes, the fights are written, a payout still waiting is made.
     * Always written: a save of the last tick that was still waiting for a worker was cancelled with the tasks.
     */
    public static void shutdown() {
        hideBar();
        save(true);
        DragonReward.shutdown();
    }


    /* the dragon's strength */

    // the event is once a season (owner, 2026-12-12): a dragon called back after the first one died is vanilla
    @EventHandler
    public void onDragonSpawn(EntitySpawnEvent event) {
        if (event.getEntity() instanceof EnderDragon dragon && DragonReward.killed() == null) {
            AttributeInstance max = dragon.getAttribute(Attribute.MAX_HEALTH);
            if (max == null) return;
            max.setBaseValue(DRAGON_HEALTH);
            // the server's cap applies to the value (spigot.yml), not to the base
            dragon.setHealth(max.getValue());
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onDragonAttack(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof EnderDragon dragon) || !eventDragon(dragon)) return;
        int stage = stageOf(dragon);
        double[] factors = event.getDamage() >= HEAD_FROM ? HEAD : WINGS;
        event.setDamage(event.getDamage() * factors[stage - 1]);
    }

    /*
     * Under a cap below 2500 the dragon has the cap's health and takes damage in proportion: it lasts as long as 2500.
     * The half second after a hit lets only a stronger hit through, and only by what it is stronger. The server checks
     * that against the last hit as it was taken, so after the scaling: a weaker hit that is still above the scaled one
     * would land whole. That one is turned away here, as the server would have done without the scaling.
     */
    @EventHandler(ignoreCancelled = true)
    public void onDragonDamage(EntityDamageEvent event) {
        EnderDragon dragon = dragonOf(event.getEntity());
        if (dragon == null) return;
        double scale = scale(dragon);
        if (scale >= 1.0) return;
        if (dragon.getNoDamageTicks() > dragon.getMaximumNoDamageTicks() / 2.0
                && !DamageTypeTags.BYPASSES_COOLDOWN.isTagged(event.getDamageSource().getDamageType())
                && event.getDamage() <= dragon.getLastDamage() / scale) {
            event.setCancelled(true);
            return;
        }
        event.setDamage(event.getDamage() * scale);
    }

    // the crystals heal it in the same proportion
    @EventHandler(ignoreCancelled = true)
    public void onDragonHeal(EntityRegainHealthEvent event) {
        if (!(event.getEntity() instanceof EnderDragon dragon) || event.getRegainReason() != EntityRegainHealthEvent.RegainReason.ENDER_CRYSTAL) return;
        double scale = scale(dragon);
        if (scale < 1.0) event.setAmount(event.getAmount() * scale);
    }

    /**
     * The health the dragon really has per point of its 2500: 1 where the server allows that much, less under a lower
     * cap (spigot.yml settings.attribute.maxHealth.max, 1024 by default in 26.3).
     */
    private static double scale(EnderDragon dragon) {
        AttributeInstance max = dragon.getAttribute(Attribute.MAX_HEALTH);
        if (max == null || max.getBaseValue() != DRAGON_HEALTH || max.getValue() <= 0) return 1.0;
        return Math.min(1.0, max.getValue() / DRAGON_HEALTH);
    }

    /*
     * A dragon from before this plugin gets the health with the share it has. A dragon nobody has fought is whole: the
     * old code raised the base to 2500 and then failed to set the health above the server's cap, which left the dragon
     * with its vanilla 200 under the raised maximum.
     */
    private static void ensureHealth(EnderDragon dragon) {
        AttributeInstance max = dragon.getAttribute(Attribute.MAX_HEALTH);
        // a dying dragon keeps 1 health for its last ten seconds: never heal that one
        if (max == null || dragon.isDead() || dragon.getHealth() <= 0 || dragon.getPhase() == EnderDragon.Phase.DYING) return;
        if (max.getBaseValue() != DRAGON_HEALTH) {
            double share = dragon.getHealth() / max.getValue();
            max.setBaseValue(DRAGON_HEALTH);
            dragon.setHealth(Math.max(1.0, Math.min(max.getValue(), share * max.getValue())));
            Logger.console("dragon " + dragon.getUniqueId() + ": health raised to " + (int) DRAGON_HEALTH + " (" + Math.round(share * 100)
                    + " % kept, server cap " + (int) max.getValue() + ")");
        } else if (!fights.containsKey(dragon.getUniqueId()) && dragon.getHealth() < max.getValue()) {
            Logger.console("dragon " + dragon.getUniqueId() + ": nobody fought it yet, health " + Math.round(dragon.getHealth())
                    + " set to its maximum " + Math.round(max.getValue()));
            dragon.setHealth(max.getValue());
        }
    }

    // the season's event dragon (2500 health); one called back later is a vanilla dragon without stages, bar or reward
    private static boolean eventDragon(EnderDragon dragon) {
        AttributeInstance max = dragon.getAttribute(Attribute.MAX_HEALTH);
        return max != null && max.getBaseValue() == DRAGON_HEALTH;
    }

    private static int stageOf(EnderDragon dragon) {
        double share = share(dragon);
        Fight fight = fights.get(dragon.getUniqueId());
        if (fight != null) share = Math.min(share, fight.lowest);
        return stageAt(share);
    }

    private static int stageAt(double share) {
        return share <= STAGE_3_AT ? 3 : share <= STAGE_2_AT ? 2 : 1;
    }

    private static double share(EnderDragon dragon) {
        AttributeInstance max = dragon.getAttribute(Attribute.MAX_HEALTH);
        double total = max == null ? DRAGON_HEALTH : max.getValue();
        return total <= 0 ? 1.0 : Math.max(0.0, Math.min(1.0, dragon.getHealth() / total));
    }


    /* who fights */

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDragonHurt(EntityDamageEvent event) {
        EnderDragon dragon = dragonOf(event.getEntity());
        if (dragon == null || dragon.getWorld().getEnvironment() != World.Environment.THE_END || dying(dragon) || !eventDragon(dragon)) return;
        Player player = culprit(event);
        if (player == null) return;
        // in points of its 2500 (the shares do not depend on it, the bar does)
        double amount = Math.min(event.getFinalDamage(), Math.max(0.0, dragon.getHealth())) / scale(dragon);
        if (amount <= 0) return;
        Fight fight = fightOf(dragon);
        fight.damage.merge(player.getUniqueId(), amount, Double::sum);
        fight.lastHit = System.currentTimeMillis();
        dirty = true;
    }

    // a crystal on a pillar (a placed one shows no bedrock): who destroys it takes part in the fight of that End
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCrystalHit(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof EnderCrystal crystal) || !crystal.isShowingBottom()) return;
        World world = crystal.getWorld();
        if (world.getEnvironment() != World.Environment.THE_END) return;
        Player player = culprit(event);
        if (player == null) return;
        DragonBattle battle = world.getEnderDragonBattle();
        EnderDragon dragon = battle == null ? null : battle.getEnderDragon();
        // a beaten dragon flies to the portal with 1 health for some seconds: no new fight for it
        if (dragon == null || dying(dragon) || !eventDragon(dragon)) return;
        Fight fight = fightOf(dragon);
        if (fight.crystals.add(player.getUniqueId())) dirty = true;
        fight.lastHit = System.currentTimeMillis();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlastClick(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return;
        Block block = event.getClickedBlock();
        if (block == null || block.getWorld().getEnvironment() != World.Environment.THE_END) return;
        if (!Tag.BEDS.isTagged(block.getType()) && block.getType() != Material.RESPAWN_ANCHOR) return;
        blastBy = event.getPlayer().getUniqueId();
        blastAt = block.getLocation();
        blastTick = Bukkit.getCurrentTick();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDragonDeath(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof EnderDragon dragon) || dragon.getWorld().getEnvironment() != World.Environment.THE_END) return;
        if (DragonReward.killed() == null) {
            // vanilla gives an egg only for the first dragon that End ever lost
            DragonBattle battle = dragon.getWorld().getEnderDragonBattle();
            DragonEgg.dragonDied(dragon.getWorld(), battle == null || !battle.hasBeenPreviouslyKilled());
        }
        DragonReward.dragonDied();
        Fight fight = fights.remove(dragon.getUniqueId());
        dirty = true;
        save(false);
        if (fight == null) {
            Logger.console("dragon " + dragon.getUniqueId() + " died without a player fighting it");
            return;
        }
        DragonReward.finish(fight);
    }

    // dead, or beaten and on its way to the portal (the death event has already been)
    private static boolean dying(EnderDragon dragon) {
        return dragon.isDead() || dragon.getHealth() <= 0 || dragon.getPhase() == EnderDragon.Phase.DYING;
    }

    private static @Nullable EnderDragon dragonOf(Entity entity) {
        if (entity instanceof EnderDragon dragon) return dragon;
        if (entity instanceof ComplexEntityPart part && part.getParent() instanceof EnderDragon dragon) return dragon;
        return null;
    }

    // the player behind the damage: the hitter, the archer, who lit the TNT or blew a crystal, who clicked the bed
    private static @Nullable Player culprit(EntityDamageEvent event) {
        Player player = event.getDamageSource().getCausingEntity() instanceof Player causing ? causing : null;
        if (player == null && event instanceof EntityDamageByEntityEvent byEntity) {
            Entity damager = byEntity.getDamager();
            if (damager instanceof Player direct) player = direct;
            else if (damager instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) player = shooter;
        }
        if (player == null && event instanceof EntityDamageByBlockEvent byBlock && event.getCause() == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION) {
            player = blaster(byBlock);
        }
        if (player == null || Bots.isBot(player)) return null;
        return player.getGameMode() == GameMode.SURVIVAL || player.getGameMode() == GameMode.ADVENTURE ? player : null;
    }

    private static @Nullable Player blaster(EntityDamageByBlockEvent event) {
        if (blastBy == null || Bukkit.getCurrentTick() - blastTick > BLAST_TICKS) return null;
        Block block = event.getDamager();
        if (block != null && blastAt != null && (!block.getWorld().equals(blastAt.getWorld()) || block.getLocation().distanceSquared(blastAt) > 4)) {
            return null;
        }
        return Bukkit.getPlayer(blastBy);
    }

    // the fight of this dragon, started (and announced) by the first player who takes part
    private static Fight fightOf(EnderDragon dragon) {
        Fight fight = fights.computeIfAbsent(dragon.getUniqueId(), Fight::new);
        if (!fight.announced) {
            fight.announced = true;
            dirty = true;
            observe(fight, dragon, false);
            Logger.console("dragon " + dragon.getUniqueId() + ": the fight has begun");
            Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§fIm End hat der Kampf gegen den §5Enderdrachen §fbegonnen."
                    + (DragonReward.offered() ? " §7Wer mitkämpft, wird aus der Staatskasse belohnt." : "")));
        }
        return fight;
    }


    /* every second */

    private static void tick() {
        long now = System.currentTimeMillis();
        // the dragons of the End worlds, also before anybody fights them
        for (World world : Bukkit.getWorlds()) {
            if (world.getEnvironment() != World.Environment.THE_END) continue;
            DragonBattle battle = world.getEnderDragonBattle();
            EnderDragon dragon = battle == null ? null : battle.getEnderDragon();
            // only while the season's first dragon lives: one called back later stays vanilla
            if (dragon != null && dragon.isValid() && DragonReward.killed() == null) ensureHealth(dragon);
        }
        Fight shown = null;
        for (Iterator<Fight> it = fights.values().iterator(); it.hasNext(); ) {
            Fight fight = it.next();
            if (Bukkit.getEntity(fight.dragon) instanceof EnderDragon dragon && dragon.isValid() && !dragon.isDead()) {
                observe(fight, dragon, true);
            } else if (now - fight.lastHit > FORGET_MILLIS) {
                it.remove();
                dirty = true;
                continue;
            }
            if (now - fight.lastHit < ACTIVE_MILLIS && (shown == null || fight.lastHit > shown.lastHit)) shown = fight;
        }
        showBar(shown);
        if (dirty && now - savedAt >= SAVE_MILLIS) save(false);
    }

    // health and stage; a new stage is announced (not when the fight is only being started)
    private static void observe(Fight fight, EnderDragon dragon, boolean announce) {
        // in points of its 2500, whatever the server's cap
        AttributeInstance max = dragon.getAttribute(Attribute.MAX_HEALTH);
        double scale = scale(dragon);
        double health = dragon.getHealth() / scale;
        double total = (max == null ? DRAGON_HEALTH : max.getValue()) / scale;
        if (health != fight.health || total != fight.max) dirty = true;
        fight.health = health;
        fight.max = total;
        fight.lowest = Math.min(fight.lowest, share(dragon));
        int stage = stageAt(fight.lowest);
        if (stage <= fight.stage) return;
        fight.stage = stage;
        dirty = true;
        if (!announce) return;
        Logger.console("dragon " + dragon.getUniqueId() + ": stage " + stage);
        Bukkit.broadcast(Text.section(Main.getChatPrefix() + (stage == 2
                ? "§5Der Enderdrache §fwird wütend §7(Stufe 2 von 3)§f: Seine Treffer werden härter."
                : "§5Der Enderdrache §fist rasend §7(Stufe 3 von 3)§f: Zwei Treffer können jetzt tödlich sein.")));
        dragon.getWorld().playSound(dragon.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 6f, stage == 2 ? 0.9f : 0.75f);
    }

    private static void showBar(@Nullable Fight fight) {
        if (fight == null) {
            hideBar();
            return;
        }
        Component name = Text.section("§5Enderdrache §8· §fStufe " + fight.stage + " §8· §f"
                + Items.format((long) Math.ceil(fight.health)) + " §7/ §f" + Items.format(Math.round(fight.max)));
        float progress = (float) Math.max(0.0, Math.min(1.0, fight.max <= 0 ? 0.0 : fight.health / fight.max));
        BossBar.Color color = fight.stage == 1 ? BossBar.Color.PURPLE : fight.stage == 2 ? BossBar.Color.YELLOW : BossBar.Color.RED;
        if (bar == null) {
            bar = BossBar.bossBar(name, progress, color, BossBar.Overlay.PROGRESS);
        } else {
            bar.name(name);
            bar.progress(progress);
            bar.color(color);
        }
        // the players in the End see the dragon's own bar
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (Bots.isBot(player) || player.getWorld().getEnvironment() == World.Environment.THE_END) player.hideBossBar(bar);
            else player.showBossBar(bar);
        }
    }

    private static void hideBar() {
        if (bar == null) return;
        for (Player player : Bukkit.getOnlinePlayers()) player.hideBossBar(bar);
        bar = null;
    }


    /* storage */

    // the JSON is made here on the main thread, written on a worker (at shutdown right here)
    private static void save(boolean now) {
        JsonArray array = new JsonArray();
        for (Fight fight : fights.values()) {
            JsonObject json = new JsonObject();
            json.addProperty("dragon", fight.dragon.toString());
            json.addProperty("lowest", fight.lowest);
            json.addProperty("health", fight.health);
            json.addProperty("max", fight.max);
            json.addProperty("stage", fight.stage);
            json.addProperty("lastHit", fight.lastHit);
            json.addProperty("announced", fight.announced);
            JsonObject damage = new JsonObject();
            fight.damage.forEach((uuid, amount) -> damage.addProperty(uuid.toString(), amount));
            json.add("damage", damage);
            JsonArray crystals = new JsonArray();
            fight.crystals.forEach(uuid -> crystals.add(uuid.toString()));
            json.add("crystals", crystals);
            array.add(json);
        }
        String value = array.toString();
        dirty = false;
        savedAt = System.currentTimeMillis();
        long number = saves.incrementAndGet();
        Runnable write = () -> {
            synchronized (SAVE_LOCK) {
                if (number < written) return;
                try {
                    Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                            FIGHTS_KEY, value);
                    written = number;
                } catch (RuntimeException e) {
                    Main.getInstance().getSLF4JLogger().warn("dragon fights could not be saved: {}", e.toString());
                }
            }
        };
        if (now) write.run();
        else Tasks.async(write);
    }
}
