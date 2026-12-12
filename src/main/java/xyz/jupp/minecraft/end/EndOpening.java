package xyz.jupp.minecraft.end;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.EndAccess;
import xyz.jupp.minecraft.utils.Logger;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * The opening of the End ("endUnlock" in the config), kept small on the owner's wish ("nicht übertreiben"): a boss bar
 * for the last half hour, and at the moment itself one title, one roar and one chat line. Before that a join line
 * names the time (only in the last two days), and Fritzi and the villagers know it ({@link #soon()},
 * {@link #whenWords()}, {@link #townFact()}).
 * <p>
 * The date is read from the config every second, so a changed {@code endUnlock} (/config) applies at once. Main
 * thread only, apart from the read-only helpers for the town (they read the config and the clock).
 */
public final class EndOpening {

    private EndOpening() {}

    private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
    private static final long BAR_SECONDS = 30 * 60;
    // the join line, Fritzi's rumour and the villagers' fact only shortly before the opening
    private static final long SOON_HOURS = 48;
    // a restart right around the opening still shows the moment (the server was down when it struck)
    private static final long LATE_SECONDS = 120;
    // market_meta: the unlock time whose moment was shown, so a restart right after it does not show it twice
    static final String OPENED_KEY = "end_opened";
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.", Locale.ROOT);

    private static BossBar bar;
    // the End was seen locked while this plugin ran: its opening is the moment
    private static boolean wasClosed;

    /** onEnable (blocking: reads whether the moment was already shown): the check every second. */
    public static void start() {
        LocalDateTime unlock = EndAccess.unlock();
        wasClosed = unlock != null && LocalDateTime.now(ZONE).isBefore(unlock.plusSeconds(LATE_SECONDS));
        if (wasClosed && !LocalDateTime.now(ZONE).isBefore(unlock)) {
            // already open: the moment comes late only if it was not shown before the restart
            String shown = Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), OPENED_KEY);
            wasClosed = !unlock.toString().equals(shown);
        }
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), EndOpening::tick, 20L, 20L);
    }

    /** onDisable: the bar must not stay on screen. */
    public static void shutdown() {
        hideBar();
    }

    private static void tick() {
        LocalDateTime unlock = EndAccess.unlock();
        if (unlock == null) {
            hideBar();
            wasClosed = false;
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZONE);
        if (now.isBefore(unlock)) {
            wasClosed = true;
            long left = Math.max(1, Duration.between(now, unlock).toMillis() / 1000L);
            if (left <= BAR_SECONDS) showBar(left);
            else hideBar();
            return;
        }
        hideBar();
        if (!wasClosed) return;
        wasClosed = false;
        if (now.isAfter(unlock.plusSeconds(LATE_SECONDS))) return;
        moment(unlock);
    }

    private static void moment(LocalDateTime unlock) {
        Logger.console("end: the End is open now");
        String mark = unlock.toString();
        Tasks.asyncOrNow(() -> {
            try {
                Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                        OPENED_KEY, mark);
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("the End's opening could not be marked: {}", e.toString());
            }
        });
        Title title = Title.title(Text.section("§5Das End ist offen"), Text.section("§fDer Enderdrache wartet."),
                Title.Times.times(Duration.ofMillis(500), Duration.ofMillis(4000), Duration.ofMillis(1000)));
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (Bots.isBot(player)) continue;
            player.showTitle(title);
            player.playSound(player.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 0.6f, 1f);
        }
        Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§5Das End ist offen! "
                + (DragonReward.offered() ? "§fWer beim ersten Drachen mitkämpft, wird aus der Staatskasse belohnt." : "§fDer Enderdrache wartet.")));
    }

    private static void showBar(long left) {
        Component name = Text.section("§5Das End öffnet in §f" + String.format(Locale.ROOT, "%d:%02d", left / 60, left % 60));
        float progress = Math.max(0f, Math.min(1f, left / (float) BAR_SECONDS));
        if (bar == null) {
            bar = BossBar.bossBar(name, progress, BossBar.Color.PURPLE, BossBar.Overlay.PROGRESS);
        } else {
            bar.name(name);
            bar.progress(progress);
        }
        // every run: whoever joins during the countdown sees it too (a player who has the bar is skipped by the server)
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!Bots.isBot(player)) player.showBossBar(bar);
        }
    }

    private static void hideBar() {
        if (bar == null) return;
        for (Player player : Bukkit.getOnlinePlayers()) player.hideBossBar(bar);
        bar = null;
    }

    /**
     * Whether a death of this player keeps their things (owner, 2026-12-12): in the End during the dragon event, from
     * the opening until five minutes after the season's first dragon died. Main thread.
     */
    public static boolean keepsInventory(@NotNull Player player) {
        return player.getWorld().getEnvironment() == org.bukkit.World.Environment.THE_END && EndAccess.isOpen() && DragonReward.eventRunning();
    }

    /** The End is still locked and opens within the next two days. Any thread. */
    public static boolean soon() {
        LocalDateTime unlock = EndAccess.unlock();
        if (unlock == null) return false;
        LocalDateTime now = LocalDateTime.now(ZONE);
        return now.isBefore(unlock) && !now.plusHours(SOON_HOURS).isBefore(unlock);
    }

    /** "heute um 18:00 Uhr", "morgen um 18:00 Uhr", "am Montag, 14.12. um 18:00 Uhr"; empty without a date. Any thread. */
    public static @NotNull String whenWords() {
        LocalDateTime unlock = EndAccess.unlock();
        if (unlock == null) return "";
        long days = ChronoUnit.DAYS.between(LocalDate.now(ZONE), unlock.toLocalDate());
        String day = days <= 0 ? "heute" : days == 1 ? "morgen" : days == 2 ? "übermorgen"
                : "am " + weekday(unlock.getDayOfWeek()) + ", " + unlock.format(DATE);
        return day + " um " + unlock.format(CLOCK) + " Uhr";
    }

    /** JoinQuitListener: one line while the opening is near. */
    public static void joinLine(@NotNull Player player) {
        if (!soon()) return;
        player.sendMessage(Text.section(Main.getChatPrefix() + "§5Das End §föffnet §e" + whenWords() + "§f."));
    }

    /** One sentence for the villagers' talk (Talk), null if the End is no topic now. Any thread. */
    public static @Nullable String townFact() {
        if (soon()) {
            return "Das End (die Dimension mit dem Enderdrachen) öffnet " + whenWords()
                    + "; bis dahin ist das Endportal gesperrt. Mehr weißt du darüber nicht.";
        }
        LocalDateTime unlock = EndAccess.unlock();
        if (unlock == null || LocalDateTime.now(ZONE).isBefore(unlock)) return null;
        if (DragonReward.killedRecently()) return "Der erste Enderdrache dieser Saison ist besiegt.";
        if (DragonReward.killed() == null && LocalDateTime.now(ZONE).isBefore(unlock.plusDays(3))) {
            return "Das End ist seit Kurzem offen; der Enderdrache ist noch nicht besiegt.";
        }
        return null;
    }

    private static String weekday(DayOfWeek day) {
        return switch (day) {
            case MONDAY -> "Montag";
            case TUESDAY -> "Dienstag";
            case WEDNESDAY -> "Mittwoch";
            case THURSDAY -> "Donnerstag";
            case FRIDAY -> "Freitag";
            case SATURDAY -> "Samstag";
            case SUNDAY -> "Sonntag";
        };
    }
}
