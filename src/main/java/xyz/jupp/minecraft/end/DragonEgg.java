package xyz.jupp.minecraft.end;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.boss.DragonBattle;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.commands.SpecCommand;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.economy.AdminSettings;
import xyz.jupp.minecraft.economy.Bank;
import xyz.jupp.minecraft.economy.Bankruptcy;
import xyz.jupp.minecraft.economy.Market;
import xyz.jupp.minecraft.economy.Treasury;
import xyz.jupp.minecraft.inventory.Items;
import xyz.jupp.minecraft.jail.Judge;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.Logger;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The season's dragon egg as a Wanderpokal, by the owner's rules (2026-12-12):
 * <ul>
 *     <li>it is only ever carried in a player's inventory or placed as a block: never into a container of any kind (ender
 *     chest, chest, shulker box, bundle, hopper, item frame, armour stand, pot, shelf, an animal), never thrown away;</li>
 *     <li>team areas do not protect it: anybody takes a placed egg with a click, also in a team area with access locked,
 *     and whoever carries it fights with PvP on in every team area (TeamAreaListener);</li>
 *     <li>whoever kills its carrier gets it, also when the carrier keeps their inventory (arena, the keep-inventory box,
 *     the End during the dragon event); without a killer it drops where they died;</li>
 *     <li>a logout keeps it with the player (the others are told once);</li>
 *     <li>once a day at 12 o'clock everybody learns where it is, with the exact coordinates, and whoever has it then
 *     (carries it while online, or placed it) gets the daily prize from the treasury, never below the broke line;</li>
 *     <li>its carrier glows; it is never lost: an egg item that is destroyed or falls out of the world goes back onto the
 *     End portal.</li>
 * </ul>
 * Players in creative mode (the admins) may put it anywhere, for the cases that need a hand. Where it is lives in
 * market_meta 'dragon_egg', the last noon in 'dragon_egg_noon' (both belong to the season). Main thread only, apart from
 * the saves and the noon's payout.
 */
public final class DragonEgg implements Listener, CommandExecutor {

    static final String STATE_KEY = "dragon_egg";
    static final String NOON_KEY = "dragon_egg_noon";
    private static final LocalTime NOON = LocalTime.NOON;
    private static final long SAVE_MILLIS = 60_000L;
    private static final long RETRY_MILLIS = 60_000L;
    private static final long WARN_MILLIS = 3_000L;
    // the dragon's death takes 200 ticks after its death event (and its flight to the portal before): the egg comes later
    private static final long HOME_CHECK_TICKS = 30 * 20L;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.");

    enum Where { HOME, BLOCK, CARRIED, ITEM }

    /**
     * Where the egg was last seen: on the End portal (HOME), placed (BLOCK; holder: who placed it), carried (CARRIED;
     * online false after a logout, the place is where they left) or lying as an item (ITEM, after a death without a
     * killer). born: when it came into the world; a noon before that has nothing to tell.
     */
    record State(Where where, @Nullable UUID holder, @Nullable String name, String world, int x, int y, int z, boolean online, long born) {}

    /** The last noon: the day, where the egg was, who got the daily prize and how much (0: nobody). */
    record Noon(LocalDate day, String text, @Nullable String name, long prize) {}

    // Fritzi's rough idea of it: the dimension (0 overworld, 1 Nether, 2 End), the direction from the world's spawn (0
    // north, then clockwise in eighths) and how far out
    private record Area(int dimension, int direction, int band) {}

    private record Told(boolean already, long prize) {}

    private static final String[] DIRECTIONS = {"Norden", "Nordosten", "Osten", "Südosten", "Süden", "Südwesten", "Westen", "Nordwesten"};
    private static final String[] BANDS = {"nicht weit von der Stadt", "ein gutes Stück draußen", "weit draußen"};

    private static volatile @Nullable State state;
    private static volatile @Nullable Noon noon;
    private static volatile @Nullable Area area;
    // the egg item lying around, to follow it when water or a fall moves it (main thread)
    private static @Nullable Item lying;
    private static boolean dirty;
    private static long savedAt;
    private static boolean announcing;
    private static long retryAt;
    // the players this made glow
    private static final Set<UUID> LIT = new HashSet<>();
    private static final Map<UUID, Long> WARNED = new HashMap<>();
    // saves run on workers: a later one is never overwritten by an earlier one that was slower
    private static final Object SAVE_LOCK = new Object();
    private static final AtomicLong saves = new AtomicLong();
    private static long written;


    /* lifecycle */

    /** Blocking, in onEnable: where the egg was, the last noon. */
    public static void load() {
        state = null;
        noon = null;
        area = null;
        dirty = false;
        announcing = false;
        retryAt = 0;
        String value = Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), STATE_KEY);
        if (value != null) {
            try {
                JsonObject json = JsonParser.parseString(value).getAsJsonObject();
                // a carrier counts as offline until they are seen again
                state = new State(Where.valueOf(json.get("where").getAsString()),
                        json.has("holder") ? UUID.fromString(json.get("holder").getAsString()) : null,
                        json.has("name") ? json.get("name").getAsString() : null,
                        json.get("world").getAsString(), json.get("x").getAsInt(), json.get("y").getAsInt(), json.get("z").getAsInt(),
                        false, json.get("born").getAsLong());
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("dragon egg: where it is could not be read: {}", e.toString());
            }
        }
        value = Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), NOON_KEY);
        if (value != null) {
            try {
                JsonObject json = JsonParser.parseString(value).getAsJsonObject();
                noon = new Noon(LocalDate.parse(json.get("day").getAsString()), json.get("text").getAsString(),
                        json.has("name") ? json.get("name").getAsString() : null, json.get("prize").getAsLong());
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("dragon egg: the last noon could not be read: {}", e.toString());
            }
        }
        State known = state;
        Logger.console(known == null ? "dragon egg: not in the world yet" : "dragon egg: " + known.where() + " " + known.world() + " "
                + known.x() + " " + known.y() + " " + known.z() + (known.name() == null ? "" : " (" + known.name() + ")"));
    }

    /** onEnable: the check every second (carriers, glow, the noon). */
    public static void start() {
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), DragonEgg::tick, 20L, 20L);
    }

    /** onDisable, before the database closes: where it is, written right here. */
    public static void shutdown() {
        save(true);
    }

    /**
     * Main thread, DragonFight: the season's first dragon died. Vanilla puts the egg onto the End portal when the dragon
     * is gone, but only for the first dragon that End ever lost: in an End whose dragon was killed before (a test), it
     * is put there here, after the dragon's last moments (in ticks, so after vanilla's whatever the server's speed).
     */
    static void dragonDied(World end, boolean vanillaEgg) {
        if (state != null) return;
        state = homeState(end, 0, 0, 0, System.currentTimeMillis());
        save(false);
        Logger.console("dragon egg: the first dragon died, its egg comes onto the End portal" + (vanillaEgg ? "" : " (put there by the plugin)"));
        if (vanillaEgg) return;
        try {
            Tasks.syncLater(HOME_CHECK_TICKS, () -> {
                State known = state;
                if (known != null && known.where() == Where.HOME) returnHome("the first dragon's egg");
            });
        } catch (RuntimeException ignored) {
            // the plugin is stopping
        }
    }


    // the JSON is made here on the main thread, written on a worker (at shutdown right here)
    private static void save(boolean now) {
        State known = state;
        if (known == null) return;
        JsonObject json = new JsonObject();
        json.addProperty("where", known.where().name());
        if (known.holder() != null) json.addProperty("holder", known.holder().toString());
        if (known.name() != null) json.addProperty("name", known.name());
        json.addProperty("world", known.world());
        json.addProperty("x", known.x());
        json.addProperty("y", known.y());
        json.addProperty("z", known.z());
        json.addProperty("born", known.born());
        String value = json.toString();
        dirty = false;
        savedAt = System.currentTimeMillis();
        long number = saves.incrementAndGet();
        Runnable write = () -> {
            synchronized (SAVE_LOCK) {
                if (number < written) return;
                try {
                    Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                            STATE_KEY, value);
                    written = number;
                } catch (RuntimeException e) {
                    Main.getInstance().getSLF4JLogger().warn("dragon egg: where it is could not be saved: {}", e.toString());
                    dirty = true;
                }
            }
        };
        if (now) write.run();
        else Tasks.asyncOrNow(write);
    }


    /* every second */

    private static void tick() {
        long now = System.currentTimeMillis();
        Player carrier = null;
        for (Player player : Bukkit.getOnlinePlayers()) {
            boolean carries = !Bots.isBot(player) && carries(player);
            glow(player, carries);
            if (carries && carrier == null) carrier = player;
        }
        State known = state;
        if (carrier != null) {
            State seen = carried(carrier, true, known);
            state = seen;
            if (known == null || known.where() != Where.CARRIED || !carrier.getUniqueId().equals(known.holder()) || !known.online()) {
                Logger.console("dragon egg: carried by " + carrier.getName());
                save(false);
            } else if (known.x() != seen.x() || known.y() != seen.y() || known.z() != seen.z() || !known.world().equals(seen.world())) {
                dirty = true;
            }
        } else if (known != null && known.where() == Where.ITEM && lying != null && lying.isValid()) {
            Location at = lying.getLocation();
            if (known.x() != at.getBlockX() || known.y() != at.getBlockY() || known.z() != at.getBlockZ() || !known.world().equals(at.getWorld().getName())) {
                state = new State(Where.ITEM, null, null, at.getWorld().getName(), at.getBlockX(), at.getBlockY(), at.getBlockZ(), false, known.born());
                dirty = true;
            }
        }
        if (state == null || state.where() != Where.ITEM) lying = null;
        area = areaOf(state);
        if (dirty && now - savedAt >= SAVE_MILLIS) save(false);
        noonCheck(now);
    }

    /** Whether the player has the egg: anywhere in their inventory, on the cursor or in their own crafting grid. */
    public static boolean carries(@Nullable Player player) {
        if (player == null) return false;
        for (ItemStack item : player.getInventory().getContents()) {
            if (isEgg(item)) return true;
        }
        if (isEgg(player.getItemOnCursor())) return true;
        Inventory top = player.getOpenInventory().getTopInventory();
        if (top.getType() == InventoryType.CRAFTING) {
            for (ItemStack item : top.getContents()) {
                if (isEgg(item)) return true;
            }
        }
        return false;
    }

    private static boolean isEgg(@Nullable ItemStack item) {
        return item != null && item.getType() == Material.DRAGON_EGG;
    }

    private static void glow(Player player, boolean carries) {
        if (carries) {
            if (!player.isGlowing()) player.setGlowing(true);
            LIT.add(player.getUniqueId());
        } else if (LIT.remove(player.getUniqueId())) {
            player.setGlowing(false);
        }
    }

    private static State carried(Player player, boolean online, @Nullable State before) {
        Location at = player.getLocation();
        return new State(Where.CARRIED, player.getUniqueId(), player.getName(), at.getWorld().getName(), at.getBlockX(), at.getBlockY(),
                at.getBlockZ(), online, born(before));
    }

    private static long born(@Nullable State before) {
        return before == null ? System.currentTimeMillis() : before.born();
    }

    private static State homeState(World end, int x, int y, int z, long born) {
        return new State(Where.HOME, null, null, end.getName(), x, y, z, false, born);
    }


    /* taking and placing */

    // a click on a placed egg takes it, wherever it stands (team areas included); never the vanilla teleport
    @EventHandler(priority = EventPriority.LOWEST)
    public void onEggClick(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (block == null || block.getType() != Material.DRAGON_EGG) return;
        if (event.getAction() != Action.LEFT_CLICK_BLOCK && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        event.setCancelled(true);
        Player player = event.getPlayer();
        if (event.getHand() != EquipmentSlot.HAND || player.getGameMode() == GameMode.SPECTATOR || Bots.isBot(player)) return;
        // the judge's inventory is put away when the office ends, and nobody can attack the judge
        if (Judge.isActive(player)) {
            warn(player, "§cIm Richteramt kannst du das Drachenei nicht nehmen.");
            return;
        }
        if (!player.getInventory().addItem(new ItemStack(Material.DRAGON_EGG)).isEmpty()) {
            warn(player, "§cKein Platz im Inventar für das Drachenei.");
            return;
        }
        block.setType(Material.AIR);
        state = carried(player, true, state);
        save(false);
        glow(player, true);
        Logger.console("dragon egg: taken by " + player.getName() + " at " + block.getWorld().getName() + " " + block.getX() + " "
                + block.getY() + " " + block.getZ());
        player.playSound(player.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1f, 0.6f);
        player.sendMessage(Text.section(Main.getChatPrefix() + "§fDu hast das §5Drachenei§f. §7Solange du es trägst, leuchtest du und "
                + "kannst überall angegriffen werden, auch in Teamgebieten. Es geht nur ins Inventar oder hingestellt."));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        Block block = event.getBlockPlaced();
        if (block.getType() != Material.DRAGON_EGG) return;
        Player player = event.getPlayer();
        state = new State(Where.BLOCK, player.getUniqueId(), player.getName(), block.getWorld().getName(), block.getX(), block.getY(),
                block.getZ(), false, born(state));
        save(false);
        Logger.console("dragon egg: placed by " + player.getName() + " at " + block.getWorld().getName() + " " + block.getX() + " "
                + block.getY() + " " + block.getZ());
        player.sendMessage(Text.section(Main.getChatPrefix() + "§7Das §5Drachenei §7steht jetzt hier. Jeder kann es mit einem Klick "
                + "nehmen, auch in einem Teamgebiet."));
    }

    // a placed egg stays where it is: it does not fall, is not pushed, blown up, broken or carried off by a mob
    @EventHandler(ignoreCancelled = true)
    public void onEggChange(EntityChangeBlockEvent event) {
        if (event.getBlock().getType() == Material.DRAGON_EGG) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEggTeleport(BlockFromToEvent event) {
        if (event.getBlock().getType() == Material.DRAGON_EGG) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEggBreak(BlockBreakEvent event) {
        if (event.getBlock().getType() == Material.DRAGON_EGG) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonPush(BlockPistonExtendEvent event) {
        if (moves(event.getBlocks())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonPull(BlockPistonRetractEvent event) {
        if (moves(event.getBlocks())) event.setCancelled(true);
    }

    private static boolean moves(List<Block> blocks) {
        for (Block block : blocks) {
            if (block.getType() == Material.DRAGON_EGG) return true;
        }
        return false;
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(block -> block.getType() == Material.DRAGON_EGG);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(block -> block.getType() == Material.DRAGON_EGG);
    }


    /* never into a container */

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || player.getGameMode() == GameMode.CREATIVE) return;
        ItemStack cursor = event.getCursor();
        ItemStack current = event.getCurrentItem();
        // never into a bundle, also not in the player's own inventory
        if ((isEgg(cursor) && isBundle(current)) || (isBundle(cursor) && isEgg(current))) {
            deny(event, player);
            return;
        }
        Inventory top = event.getView().getTopInventory();
        // the player's own inventory (with its crafting grid): anything else goes
        if (top.getType() == InventoryType.CRAFTING) return;
        Inventory clicked = event.getClickedInventory();
        if (clicked == null) return;
        boolean intoTop;
        if (clicked.equals(top)) {
            ItemStack hotbar = event.getClick() == ClickType.NUMBER_KEY && event.getHotbarButton() >= 0
                    ? player.getInventory().getItem(event.getHotbarButton()) : null;
            ItemStack offhand = event.getClick() == ClickType.SWAP_OFFHAND ? player.getInventory().getItemInOffHand() : null;
            intoTop = isEgg(cursor) || isEgg(hotbar) || isEgg(offhand);
        } else {
            intoTop = event.isShiftClick() && isEgg(current);
        }
        if (intoTop) deny(event, player);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || player.getGameMode() == GameMode.CREATIVE || !isEgg(event.getOldCursor())) return;
        Inventory top = event.getView().getTopInventory();
        if (top.getType() == InventoryType.CRAFTING) return;
        for (int raw : event.getRawSlots()) {
            if (raw < top.getSize()) {
                deny(event, player);
                return;
            }
        }
    }

    private static boolean isBundle(@Nullable ItemStack item) {
        return item != null && item.getType().name().endsWith("BUNDLE");
    }

    @EventHandler(ignoreCancelled = true)
    public void onHopperMove(InventoryMoveItemEvent event) {
        if (isEgg(event.getItem())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onHopperPickup(InventoryPickupItemEvent event) {
        if (isEgg(event.getItem().getItemStack())) event.setCancelled(true);
    }

    // only players pick it up (no mob, no bot)
    @EventHandler(ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (!isEgg(event.getItem().getItemStack())) return;
        if (event.getEntity() instanceof Player player && !Bots.isBot(player) && player.getGameMode() != GameMode.SPECTATOR
                && !Judge.isActive(player)) return;
        event.setCancelled(true);
    }

    // an egg item stays in this world: through a portal it would land in a chunk nobody loads, away from its last known place
    @EventHandler(ignoreCancelled = true)
    public void onItemPortal(EntityPortalEvent event) {
        if (event.getEntity() instanceof Item item && isEgg(item.getItemStack())) event.setCancelled(true);
    }

    /*
     * Not thrown away. Dying, leaving, or a full inventory when an egg on the cursor goes back: then it lands on the
     * ground (and is protected there), a cancel would have nowhere to put it.
     */
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onDrop(PlayerDropItemEvent event) {
        Player player = event.getPlayer();
        if (!isEgg(event.getItemDrop().getItemStack()) || player.getGameMode() == GameMode.CREATIVE) return;
        if (player.isDead() || !player.isOnline() || player.getInventory().firstEmpty() == -1) return;
        event.setCancelled(true);
        warn(player, "§cDas Drachenei kannst du nicht wegwerfen. §7Stell es hin oder behalte es.");
    }

    // item frames, armour stands, allays, animals: nothing takes it from the hand
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onEntityClick(PlayerInteractEntityEvent event) {
        if (holds(event.getPlayer(), event.getHand())) deny(event, event.getPlayer());
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onEntityClickAt(PlayerInteractAtEntityEvent event) {
        if (holds(event.getPlayer(), event.getHand())) deny(event, event.getPlayer());
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onArmorStand(PlayerArmorStandManipulateEvent event) {
        if (event.getPlayer().getGameMode() != GameMode.CREATIVE && isEgg(event.getPlayerItem())) deny(event, event.getPlayer());
    }

    private static boolean holds(Player player, EquipmentSlot hand) {
        return player.getGameMode() != GameMode.CREATIVE && isEgg(player.getInventory().getItem(hand));
    }

    // blocks that take an item with a click (no menu): a pot, a shelf (which swaps the hotbar), bookshelf, jukebox, lectern
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onHolderClick(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || block == null) return;
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.CREATIVE) return;
        Material type = block.getType();
        boolean shelf = type.name().endsWith("_SHELF");
        if (!shelf && type != Material.DECORATED_POT && type != Material.CHISELED_BOOKSHELF && type != Material.JUKEBOX
                && type != Material.LECTERN) return;
        boolean egg = isEgg(event.getItem());
        PlayerInventory inventory = player.getInventory();
        if (shelf) {
            for (int slot = 0; slot < 9 && !egg; slot++) egg = isEgg(inventory.getItem(slot));
            egg = egg || isEgg(inventory.getItemInOffHand());
        }
        if (egg) deny(event, player);
    }

    private static void deny(Cancellable event, Player player) {
        event.setCancelled(true);
        warn(player, "§cDas Drachenei passt in keinen Behälter. §7Es geht nur ins Inventar oder hingestellt.");
    }

    private static void warn(Player player, String text) {
        long now = System.currentTimeMillis();
        Long last = WARNED.get(player.getUniqueId());
        if (last != null && now - last < WARN_MILLIS) return;
        WARNED.put(player.getUniqueId(), now);
        player.sendActionBar(Text.section(text));
    }


    /* an egg on the ground: protected, and never lost */

    @EventHandler(priority = EventPriority.MONITOR)
    public void onItemSpawn(ItemSpawnEvent event) {
        Item item = event.getEntity();
        if (!isEgg(item.getItemStack())) return;
        if (event.isCancelled()) {
            later(() -> returnHome("its item was not allowed to appear"));
            return;
        }
        item.setInvulnerable(true);
        item.setUnlimitedLifetime(true);
        item.setCanMobPickup(false);
        item.setGlowing(true);
        Location at = item.getLocation();
        state = new State(Where.ITEM, null, null, at.getWorld().getName(), at.getBlockX(), at.getBlockY(), at.getBlockZ(), false, born(state));
        lying = item;
        save(false);
        Logger.console("dragon egg: lies at " + at.getWorld().getName() + " " + at.getBlockX() + " " + at.getBlockY() + " " + at.getBlockZ());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onItemGone(EntityRemoveEvent event) {
        if (!(event.getEntity() instanceof Item item) || !isEgg(item.getItemStack())) return;
        switch (event.getCause()) {
            case PICKUP, MERGE, UNLOAD, PLAYER_QUIT -> {
                return;
            }
            default -> {
            }
        }
        String why = "its item was removed (" + event.getCause() + ")";
        later(() -> returnHome(why));
    }

    private static void later(Runnable task) {
        try {
            Bukkit.getScheduler().runTask(Main.getInstance(), task);
        } catch (RuntimeException e) {
            // the plugin is stopping: the egg's last place is saved as it is
        }
    }

    /*
     * The egg seems gone: back onto the End portal, unless it is still somewhere (a carrier, an offline carrier, an item
     * lying around, e.g. one that went through a portal, or the egg already on the portal).
     */
    private static void returnHome(String why) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!Bots.isBot(player) && carries(player)) return;
        }
        State known = state;
        if (known != null && known.where() == Where.CARRIED && !known.online()) return;
        for (World world : Bukkit.getWorlds()) {
            for (Item item : world.getEntitiesByClass(Item.class)) {
                if (item.isValid() && isEgg(item.getItemStack())) {
                    Location at = item.getLocation();
                    state = new State(Where.ITEM, null, null, world.getName(), at.getBlockX(), at.getBlockY(), at.getBlockZ(), false, born(known));
                    save(false);
                    return;
                }
            }
        }
        World end = endWorld();
        if (end == null) {
            Main.getInstance().getSLF4JLogger().warn("dragon egg: {}, but there is no End to put it back into", why);
            return;
        }
        Block top = homeTop(end);
        Block spot = top.getType() == Material.DRAGON_EGG ? top : top.getRelative(0, 1, 0);
        if (spot.getType() != Material.DRAGON_EGG) {
            spot.setType(Material.DRAGON_EGG, false);
            Logger.console("dragon egg: " + why + ", put back onto the End portal at " + spot.getX() + " " + spot.getY() + " " + spot.getZ());
        }
        state = homeState(end, spot.getX(), spot.getY(), spot.getZ(), born(known));
        save(false);
    }

    private static @Nullable World endWorld() {
        for (World world : Bukkit.getWorlds()) {
            if (world.getEnvironment() == World.Environment.THE_END) return world;
        }
        return null;
    }

    // the highest block above the exit portal (its bedrock pillar, or the egg on it)
    private static Block homeTop(World end) {
        DragonBattle battle = end.getEnderDragonBattle();
        Location portal = battle == null ? null : battle.getEndPortalLocation();
        int x = portal == null ? 0 : portal.getBlockX();
        int z = portal == null ? 0 : portal.getBlockZ();
        int y = end.getMaxHeight() - 2;
        while (y > end.getMinHeight() && end.getBlockAt(x, y, z).getType().isAir()) y--;
        return end.getBlockAt(x, y, z);
    }


    /* death and logout */

    /*
     * The egg goes to whoever killed its carrier, also when the carrier keeps their inventory (arena, the keep-inventory
     * box, the End during the dragon event). Without a killer it drops where they died, out of the world it goes home.
     * Last, so it sees the inventory as it is kept.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        int eggs = take(event.getDrops()) + take(event.getItemsToKeep());
        if (event.getKeepInventory()) {
            PlayerInventory inventory = player.getInventory();
            for (int slot = 0; slot < inventory.getSize(); slot++) {
                ItemStack item = inventory.getItem(slot);
                if (isEgg(item)) {
                    eggs += item.getAmount();
                    inventory.setItem(slot, null);
                }
            }
        }
        if (isEgg(player.getItemOnCursor())) {
            eggs += player.getItemOnCursor().getAmount();
            player.setItemOnCursor(null);
        }
        // the own crafting grid is not part of the death drops
        Inventory grid = player.getOpenInventory().getTopInventory();
        if (grid.getType() == InventoryType.CRAFTING) {
            for (int slot = 0; slot < grid.getSize(); slot++) {
                ItemStack item = grid.getItem(slot);
                if (isEgg(item)) {
                    eggs += item.getAmount();
                    grid.setItem(slot, null);
                }
            }
        }
        if (eggs == 0) return;
        ItemStack egg = new ItemStack(Material.DRAGON_EGG, eggs);
        Player killer = player.getKiller();
        if (killer == player || Bots.isBot(killer) || (killer != null && !killer.isOnline())) killer = null;
        Location at = player.getLocation();
        if (killer != null) {
            Player taker = killer;
            taker.getInventory().addItem(egg).values().forEach(rest -> taker.getWorld().dropItem(taker.getLocation(), rest));
            state = carried(taker, true, state);
            save(false);
            glow(taker, true);
            Logger.console("dragon egg: " + taker.getName() + " took it from " + player.getName());
            taker.sendMessage(Text.section(Main.getChatPrefix() + "§fDu hast §e" + player.getName() + " §fdas §5Drachenei §fabgenommen. "
                    + "§7Solange du es trägst, leuchtest du und kannst überall angegriffen werden, auch in Teamgebieten."));
            player.sendMessage(Text.section(Main.getChatPrefix() + "§fDein §5Drachenei §fhat jetzt §e" + taker.getName() + "§f."));
        } else if (at.getY() < at.getWorld().getMinHeight()) {
            later(() -> returnHome(player.getName() + " died with it in the void"));
            player.sendMessage(Text.section(Main.getChatPrefix() + "§fDein §5Drachenei §fist zurück auf dem Endportal."));
        } else {
            // ItemSpawnEvent protects it and notes where it lies
            at.getWorld().dropItem(at, egg);
            player.sendMessage(Text.section(Main.getChatPrefix() + "§fDein §5Drachenei §fliegt da, wo du gestorben bist."));
        }
    }

    private static int take(List<ItemStack> items) {
        int eggs = 0;
        for (Iterator<ItemStack> it = items.iterator(); it.hasNext(); ) {
            ItemStack item = it.next();
            if (isEgg(item)) {
                eggs += item.getAmount();
                it.remove();
            }
        }
        return eggs;
    }

    // a logout keeps it with the player; the others are told once (not of a hidden admin)
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        LIT.remove(player.getUniqueId());
        WARNED.remove(player.getUniqueId());
        if (Bots.isBot(player) || !carries(player)) return;
        state = carried(player, false, state);
        save(false);
        Logger.console("dragon egg: " + player.getName() + " left with it");
        if (SpecCommand.isHidden(player)) return;
        var line = Text.section(Main.getChatPrefix() + "§7Das §5Drachenei §7ist mit §f" + player.getName() + " §7offline gegangen.");
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online != player) online.sendMessage(line);
        }
    }

    // a glow saved with a player who no longer has the egg (someone took it from their inventory while they were away)
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (player.isGlowing() && !carries(player)) player.setGlowing(false);
    }


    /* the noon */

    private static void noonCheck(long nowMillis) {
        State known = state;
        if (known == null || announcing || nowMillis < retryAt) return;
        ZonedDateTime now = ZonedDateTime.now(Market.ZONE);
        if (now.toLocalTime().isBefore(NOON)) return;
        LocalDate today = now.toLocalDate();
        Noon last = noon;
        if (last != null && !last.day().isBefore(today)) return;
        // the egg came after today's noon: its first noon is tomorrow
        if (known.born() >= today.atTime(NOON).atZone(Market.ZONE).toInstant().toEpochMilli()) return;
        // whoever has it now: carries it while online, or placed it
        UUID had = (known.where() == Where.CARRIED && known.online()) || known.where() == Where.BLOCK ? known.holder() : null;
        // a carrier is checked again: only who really has it now gets the prize
        UUID holder = had != null && known.where() == Where.CARRIED && !carries(Bukkit.getPlayer(had)) ? null : had;
        String name = holder == null ? null : known.name();
        String text = describe(known);
        long wanted = holder == null ? 0 : AdminSettings.eggPrize();
        announcing = true;
        try {
            Tasks.supplyAsync(() -> record(today, text, holder, name, wanted), told -> {
                announcing = false;
                if (told == null) {
                    retryAt = System.currentTimeMillis() + RETRY_MILLIS;
                    return;
                }
                noon = new Noon(today, text, name, told.prize());
                if (told.already()) return;
                Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§5Drachenei §7(12 Uhr) §8» " + text));
                if (told.prize() > 0) {
                    Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§7Tagesprämie für §f" + name + "§7: §a+"
                            + Items.format(told.prize()) + " Schilling"));
                }
            });
        } catch (RuntimeException e) {
            // the plugin is stopping
            announcing = false;
        }
    }

    // worker: the day's noon and its prize in one transaction under the treasury's payout lock; null if it failed
    private static @Nullable Told record(LocalDate day, String text, @Nullable UUID holder, @Nullable String name, long wanted) {
        try {
            Told told = Database.inTransaction(connection -> {
                Database.queryOne(connection, "SELECT pg_advisory_xact_lock(?)", row -> 1, Bank.INTEREST_LOCK);
                String value = Database.queryOne(connection, "SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), NOON_KEY);
                if (value != null) {
                    LocalDate done = LocalDate.parse(JsonParser.parseString(value).getAsJsonObject().get("day").getAsString());
                    if (!done.isBefore(day)) return new Told(true, 0);
                }
                long prize = 0;
                if (holder != null && wanted > 0) {
                    Bankruptcy.Level level = Bankruptcy.level(connection);
                    Long bonds = Database.queryOne(connection, "SELECT COALESCE(SUM(payout), 0) FROM state_bonds WHERE NOT repaid", row -> row.getLong(1));
                    long free = level.free() - (bonds == null ? 0 : bonds);
                    // never below the broke line
                    prize = Math.max(0, Math.min(wanted, free - level.brokeBelow()));
                    if (prize > 0 && !DragonReward.credit(connection, holder, prize, "Drachenei")) prize = 0;
                }
                JsonObject json = new JsonObject();
                json.addProperty("day", day.toString());
                json.addProperty("text", text);
                if (name != null) json.addProperty("name", name);
                json.addProperty("prize", prize);
                Database.update(connection, "INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                        NOON_KEY, json.toString());
                return new Told(false, prize);
            });
            if (!told.already() && told.prize() > 0) Treasury.committed(-told.prize());
            if (!told.already()) Logger.console("dragon egg: noon told" + (told.prize() > 0 ? ", " + told.prize() + " Schilling to " + name : ""));
            return told;
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().warn("dragon egg: the noon could not be recorded, next try in a minute: {}", e.toString());
            return null;
        }
    }

    // main thread: where it is, in words, with the exact place
    private static String describe(State known) {
        return switch (known.where()) {
            case CARRIED -> "§e" + known.name() + (known.online() ? " §fträgt es, gerade " : " §fhat es und ist offline, zuletzt ")
                    + place(known.world(), known.x(), known.y(), known.z()) + "§f.";
            case BLOCK -> "§fEs steht " + place(known.world(), known.x(), known.y(), known.z()) + "§f.";
            case ITEM -> "§fEs liegt " + place(known.world(), known.x(), known.y(), known.z()) + " §fauf dem Boden.";
            case HOME -> {
                World end = Bukkit.getWorld(known.world());
                Block top = end == null ? null : homeTop(end);
                yield "§fEs steht auf dem Endportal" + (top == null ? "." : ", " + place(known.world(), top.getX(), top.getY()
                        + (top.getType() == Material.DRAGON_EGG ? 0 : 1), top.getZ()) + "§f.");
            }
        };
    }

    private static String place(String worldName, int x, int y, int z) {
        World world = Bukkit.getWorld(worldName);
        String where = world == null ? "in " + worldName : switch (world.getEnvironment()) {
            case NETHER -> "im Nether";
            case THE_END -> "im End";
            default -> "in der Oberwelt";
        };
        return where + " §fbei §e" + x + " " + y + " " + z;
    }


    /* for the others */

    /** For the AI market review: the daily prize, which is the admins' rule; null while there is no egg or no prize. */
    public static @Nullable String reviewNote() {
        int prize = AdminSettings.eggPrize();
        if (state == null || prize <= 0) return null;
        return "Wer das Drachenei hat (trägt es online oder hat es hingestellt), bekommt nach der Regel der Admins jeden Tag um 12 Uhr "
                + prize + " Schilling Tagesprämie aus der Staatskasse, nie unter die Pleite-Grenze (gebucht als Drachenprämie, Notiz "
                + "\"Drachenei\"). Diese Auszahlung ist gewollt.";
    }

    /**
     * For Fritzi (any thread): where the egg is, roughly ("irgendwo im Nordosten, weit draußen", "im End"); as a lie
     * somewhere it is not. Null while there is no egg.
     */
    public static @Nullable String rumour(boolean lie) {
        Area known = area;
        if (known == null) return null;
        Area told = known;
        if (lie) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            if (known.dimension() != 0 || random.nextInt(4) == 0) {
                told = new Area((known.dimension() + 1 + random.nextInt(2)) % 3, random.nextInt(8), random.nextInt(3));
            } else {
                // at least a quarter turn off
                told = new Area(0, (known.direction() + 2 + random.nextInt(5)) % 8, known.band());
            }
        }
        return switch (told.dimension()) {
            case 1 -> "irgendwo im Nether";
            case 2 -> "im End";
            default -> "irgendwo im " + DIRECTIONS[told.direction()] + ", " + BANDS[told.band()];
        };
    }

    private static @Nullable Area areaOf(@Nullable State known) {
        if (known == null) return null;
        World world = Bukkit.getWorld(known.world());
        if (world == null) return null;
        return switch (world.getEnvironment()) {
            case NETHER -> new Area(1, 0, 0);
            case THE_END -> new Area(2, 0, 0);
            default -> {
                Location spawn = world.getSpawnLocation();
                double dx = known.x() - spawn.getX();
                double dz = known.z() - spawn.getZ();
                double distance = Math.sqrt(dx * dx + dz * dz);
                int direction = Math.floorMod((int) Math.round(Math.toDegrees(Math.atan2(dx, -dz)) / 45.0), 8);
                yield new Area(0, direction, distance < 1_000 ? 0 : distance < 4_000 ? 1 : 2);
            }
        };
    }

    /** {@code /ei}: the last noon's news; admins also see where it is right now. */
    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        String prefix = Main.getChatPrefix();
        State known = state;
        if (known == null) {
            sender.sendMessage(Text.section(prefix + "§fDas §5Drachenei §fgibt es erst, wenn der erste Enderdrache besiegt ist."));
            return true;
        }
        LocalDate today = LocalDate.now(Market.ZONE);
        String next = LocalTime.now(Market.ZONE).isBefore(NOON) ? "heute um 12 Uhr" : "morgen um 12 Uhr";
        Noon last = noon;
        if (last == null) {
            sender.sendMessage(Text.section(prefix + "§fWo das §5Drachenei §fist, wird jeden Tag um 12 Uhr gemeldet. §7Die erste Meldung kommt "
                    + next + "."));
        } else {
            String when = last.day().equals(today) ? "heute" : last.day().equals(today.minusDays(1)) ? "gestern" : "am " + last.day().format(DATE);
            sender.sendMessage(Text.section(prefix + "§5Drachenei §7(" + when + " 12 Uhr) §8» " + last.text()));
            if (last.prize() > 0 && last.name() != null) {
                sender.sendMessage(Text.section("§7Tagesprämie für §f" + last.name() + "§7: §a+" + Items.format(last.prize()) + " Schilling"));
            }
            sender.sendMessage(Text.section("§7Nächste Meldung " + next + ". Wer das Ei trägt, leuchtet."));
        }
        if (!(sender instanceof Player player) || PermissionsUtil.isPlayerAdmin(player)) {
            sender.sendMessage(Text.section("§7Jetzt (nur für Admins): " + describe(known)));
        }
        return true;
    }
}
