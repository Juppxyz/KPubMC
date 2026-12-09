package xyz.jupp.minecraft.utils;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.commands.SpecCommand;

import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The restart timer behind {@code /reboot} (admins and the console). It is set in one of two ways: for a fixed time
 * ({@code /reboot 30min}), or as the automatic ({@code /reboot auto}), which waits until fewer than
 * {@link #AUTO_BELOW} real players are online and then counts down {@link #AUTO_DELAY_SECONDS}. A countdown that has
 * started runs to its end, also when more players join again: it was announced, and a count that moves around the
 * limit would announce and call off the restart over and over. Only {@code /reboot abbrechen} stops it.
 * <p>
 * Players are warned in the chat at fixed remaining times, by a boss bar during the last ten minutes and by titles in
 * the last minute. At the end everybody is kicked with a German line and the server's own restart runs
 * ({@link org.bukkit.Server#restart()}, the same as {@code /restart}): the restart script of spigot.yml if that file
 * exists, otherwise the process ends and whatever runs the server (Docker's restart policy, systemd) starts it again.
 * <p>
 * Nothing is stored: a restart of any kind ends the timer. Main thread only.
 */
public final class Reboot {

    private Reboot() {}

    /** The automatic starts its countdown once fewer real players than this are online. */
    public static final int AUTO_BELOW = 5;
    /** The automatic's warning time before the restart. */
    public static final long AUTO_DELAY_SECONDS = 10 * 60;
    public static final long MIN_SECONDS = 10;
    public static final long MAX_SECONDS = 24 * 3600;

    // the boss bar is on screen for the last ten minutes
    private static final long BAR_SECONDS = 10 * 60;
    // a chat line at these remaining seconds; the last five seconds are a title only
    private static final long[] MARKS = {12 * 3600, 6 * 3600, 3 * 3600, 2 * 3600, 3600, 1800, 900, 600, 300, 180, 120,
            60, 30, 10, 5, 4, 3, 2, 1};
    private static final long TITLE_FROM = 60;
    private static final long TITLE_ONLY_FROM = 5;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    /** What {@link #cancel} ended. */
    public enum Cancelled {
        /** no timer was set (or the restart is already under way) */
        NOTHING,
        /** the automatic was still waiting: no player had heard of a restart */
        WAITING,
        /** a running countdown: the players were told that it is off */
        COUNTDOWN
    }

    private static boolean active;
    // set with /reboot auto
    private static boolean auto;
    // when the restart runs; 0 while the automatic still waits for the server to empty
    private static long deadlineMs;
    // the length of the running countdown and the seconds left at the last run
    private static long totalSeconds;
    private static long lastLeft;
    private static String setBy = "";
    private static BukkitTask task;
    private static BossBar bar;
    // the players are kicked, the server restarts within a second
    private static boolean restarting;

    public static boolean isActive() {
        return active;
    }

    /** The automatic is set (waiting or counting down). */
    public static boolean isAuto() {
        return active && auto;
    }

    /** {@code /reboot <Dauer>}: restart after this time; replaces a timer that is set. */
    public static void startFixed(long seconds, @NotNull String by) {
        if (restarting) return;
        reset();
        active = true;
        auto = false;
        setBy = by;
        Logger.console("reboot: restart in " + seconds + " s, set by " + by);
        begin(seconds);
        task = Bukkit.getScheduler().runTaskTimer(Main.getInstance(), Reboot::tick, 20L, 20L);
    }

    /**
     * {@code /reboot auto}: arms the automatic; replaces a timer that is set. True if few enough players are online
     * already and the countdown started at once.
     */
    public static boolean startAuto(@NotNull String by) {
        if (restarting) return false;
        boolean announced = active && deadlineMs > 0;
        reset();
        active = true;
        auto = true;
        setBy = by;
        Logger.console("reboot: automatic armed by " + by + " (countdown of " + AUTO_DELAY_SECONDS + " s below "
                + AUTO_BELOW + " players)");
        task = Bukkit.getScheduler().runTaskTimer(Main.getInstance(), Reboot::tick, 20L, 20L);
        if (realPlayers() < AUTO_BELOW) {
            begin(AUTO_DELAY_SECONDS);
            return true;
        }
        // a fixed time the players had been told is off the table now
        if (announced) broadcast("§fDer angekündigte Neustart ist §averschoben§f.");
        return false;
    }

    /** {@code /reboot abbrechen}. */
    public static @NotNull Cancelled cancel(@NotNull String by) {
        if (!active || restarting) return Cancelled.NOTHING;
        boolean announced = deadlineMs > 0;
        reset();
        Logger.console("reboot: cancelled by " + by);
        if (!announced) return Cancelled.WAITING;
        broadcast("§aDer Neustart ist abgesagt.");
        return Cancelled.COUNTDOWN;
    }

    /** One line for the admins: what is set right now. */
    public static @NotNull String status() {
        if (!active) return "§7Es ist kein Neustart angesetzt.";
        if (deadlineMs == 0) {
            return "§fAutomatik wartet §7(von " + setBy + ")§f: gerade §a" + realPlayers() + " §fSpieler online, der Countdown von §c"
                    + phrase(AUTO_DELAY_SECONDS) + " §fstartet unter §a" + AUTO_BELOW + "§f.";
        }
        return "§fNeustart in §c" + phrase(Math.max(0, secondsLeft())) + " §7(" + (auto ? "Automatik" : "fester Timer")
                + ", von " + setBy + ")";
    }

    /**
     * Who counts for the automatic: people a restart would interrupt. Not the bots (the sheriff's deputies) and not
     * the hidden accounts (admins in spec mode, the owner's second account).
     */
    public static int realPlayers() {
        int count = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!Bots.isBot(player) && !SpecCommand.isHidden(player)) count++;
        }
        return count;
    }

    /** onDisable: the bar must not stay on screen when the plugin is disabled without a server stop. */
    public static void shutdown() {
        reset();
    }

    private static void reset() {
        if (task != null) task.cancel();
        task = null;
        hideBar();
        active = false;
        auto = false;
        deadlineMs = 0;
    }

    // the countdown starts now: told to everybody at once, whatever the next mark is
    private static void begin(long seconds) {
        totalSeconds = seconds;
        lastLeft = seconds;
        deadlineMs = System.currentTimeMillis() + seconds * 1000L;
        String at = seconds < 300 ? "" : " §7(gegen " + LocalTime.now().plusSeconds(seconds).format(CLOCK) + " Uhr)";
        announce(seconds, at);
        showBar(seconds);
    }

    // every second
    private static void tick() {
        if (!active || restarting) return;
        if (deadlineMs == 0) {
            if (realPlayers() >= AUTO_BELOW) return;
            Logger.console("reboot: fewer than " + AUTO_BELOW + " players online, the automatic starts its countdown");
            begin(AUTO_DELAY_SECONDS);
            return;
        }
        long left = secondsLeft();
        if (left <= 0) {
            restart();
            return;
        }
        // the smallest mark passed since the last run: one line, also if a lagging server skipped several
        for (int i = MARKS.length - 1; i >= 0; i--) {
            if (MARKS[i] >= left && MARKS[i] < lastLeft) {
                announce(left, "");
                break;
            }
        }
        lastLeft = left;
        showBar(left);
    }

    // by the clock, not by ticks: a lagging server restarts at the announced time all the same
    private static long secondsLeft() {
        return Math.floorDiv(deadlineMs - System.currentTimeMillis() + 500L, 1000L);
    }

    private static void announce(long left, String at) {
        if (left > TITLE_ONLY_FROM) broadcast("§fDer Server startet in §c" + phrase(left) + " §fneu." + at);
        if (left > TITLE_FROM) return;
        boolean last = left <= TITLE_ONLY_FROM;
        Title title = Title.title(
                Text.section(last ? "§c" + left : "§cNeustart"),
                Text.section(last ? "§7Neustart" : "§fin " + phrase(left)),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(last ? 1100 : 2500), Duration.ofMillis(300)));
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.showTitle(title);
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, last ? 2f : 1f);
        }
    }

    private static void showBar(long left) {
        if (left > BAR_SECONDS) return;
        Component name = Text.section("§fNeustart in §c" + clock(left));
        float progress = Math.max(0f, Math.min(1f, left / (float) Math.min(totalSeconds, BAR_SECONDS)));
        BossBar.Color color = left <= TITLE_FROM ? BossBar.Color.RED : BossBar.Color.YELLOW;
        if (bar == null) {
            bar = BossBar.bossBar(name, progress, color, BossBar.Overlay.PROGRESS);
        } else {
            bar.name(name);
            bar.progress(progress);
            bar.color(color);
        }
        // every run: whoever joins during the countdown sees it too (a player who has the bar is skipped by the server)
        for (Player player : Bukkit.getOnlinePlayers()) player.showBossBar(bar);
    }

    private static void hideBar() {
        if (bar == null) return;
        for (Player player : Bukkit.getOnlinePlayers()) player.hideBossBar(bar);
        bar = null;
    }

    private static void restart() {
        restarting = true;
        if (task != null) task.cancel();
        task = null;
        hideBar();
        broadcast("§cDer Server startet jetzt neu.");
        Logger.console("reboot: restarting now (set by " + setBy + ")");
        Component reason = Text.section("§6§lKlotzscherPub\n§fDer Server startet neu.\n§7Gleich kannst du wieder rein.");
        for (Player player : List.copyOf(Bukkit.getOnlinePlayers())) {
            // a restart is no combat logout: nobody dies for it, whatever way the connection ends (CombatListener)
            CombatLock.untag(player.getUniqueId());
            // kicked here, while the plugin still listens: the quit handlers run, which a plain server stop skips
            player.kick(reason, PlayerKickEvent.Cause.RESTART_COMMAND);
        }
        // a second for what the quits started (tasks for the next tick, saves on workers) before onDisable cancels the rest
        Bukkit.getScheduler().runTaskLater(Main.getInstance(), () -> Bukkit.getServer().restart(), 20L);
    }

    private static void broadcast(String line) {
        Bukkit.broadcast(Text.section(Main.getChatPrefix() + line));
    }

    /** "2 Stunden", "1 Stunde 30 Minuten", "10 Minuten", "30 Sekunden" (reads well after "in"). */
    public static @NotNull String phrase(long seconds) {
        long hours = seconds / 3600;
        long minutes = seconds % 3600 / 60;
        long rest = seconds % 60;
        List<String> parts = new ArrayList<>(3);
        if (hours > 0) parts.add(hours + (hours == 1 ? " Stunde" : " Stunden"));
        if (minutes > 0) parts.add(minutes + (minutes == 1 ? " Minute" : " Minuten"));
        if (rest > 0 || parts.isEmpty()) parts.add(rest + (rest == 1 ? " Sekunde" : " Sekunden"));
        return String.join(" ", parts);
    }

    // "9:59" for the bar
    private static String clock(long seconds) {
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
}
