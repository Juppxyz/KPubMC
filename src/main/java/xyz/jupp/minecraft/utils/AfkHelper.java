package xyz.jupp.minecraft.utils;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.jetbrains.annotations.NotNull;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class AfkHelper {

    private static final long AFK_SECONDS = 30 * 60;
    private static final long WARN_SECONDS = 30;
    private static final long KICK_AFTER_MS = AFK_SECONDS * 1000L;
    private static final long WARN_AT_MS = (AFK_SECONDS - WARN_SECONDS) * 1000L;

    // thread-safe, the chat marks activity from the async chat thread
    private static final Map<UUID, Long> lastActivityMs = new ConcurrentHashMap<>();

    // degrees the view has to turn before the next click counts; a mouse that nobody touches sends the same values
    private static final float VIEW_STEP = 1f;
    // yaw and pitch at the last click that counted
    private static final Map<UUID, float[]> lastClickView = new ConcurrentHashMap<>();

    public static void removePlayer(UUID id) {
        lastActivityMs.remove(id);
        lastClickView.remove(id);
    }

    public static void markActivity(Player p) {
        lastActivityMs.put(p.getUniqueId(), System.currentTimeMillis());
    }

    /**
     * A click in the world. A held mouse button or an auto clicker clicks without end while nobody sits at the
     * computer (holding the use button on a block sends a click every four ticks), so a click only counts when the
     * player has looked somewhere else since the last click that counted. Main thread only.
     */
    public static void markClick(Player p) {
        Location at = p.getLocation();
        float yaw = at.getYaw();
        float pitch = at.getPitch();
        float[] last = lastClickView.get(p.getUniqueId());
        if (last != null && Math.abs(yaw - last[0]) < VIEW_STEP && Math.abs(pitch - last[1]) < VIEW_STEP) return;
        lastClickView.put(p.getUniqueId(), new float[]{yaw, pitch});
        markActivity(p);
    }

    public static @NotNull BukkitRunnable tickKickTask() {
        return new BukkitRunnable() {
            @Override
            public void run() {
                long now = System.currentTimeMillis();

                for (Player p : Bukkit.getOnlinePlayers()) {
                    // a bot never moves by packets, it would count as idle
                    if (Bots.isBot(p)) continue;
                    UUID id = p.getUniqueId();
                    // a player without an entry (plugin loaded while he was online) starts to count now;
                    // without the entry he would stay at zero for ever
                    Long last = lastActivityMs.putIfAbsent(id, now);
                    long idleMs = last == null ? 0 : now - last;

                    if (idleMs >= WARN_AT_MS && idleMs < KICK_AFTER_MS) {
                        long remainingSec = (KICK_AFTER_MS - idleMs + 999) / 1000;

                        ActionBar.show(p,
                                Component.text("Inaktiv: ", NamedTextColor.DARK_GRAY)
                                        .append(Component.text("Kick in ", NamedTextColor.RED))
                                        .append(Component.text(remainingSec + "s", NamedTextColor.YELLOW))
                                        .append(Component.text(" (bewegen um zu bleiben)", NamedTextColor.GRAY))
                        );
                        continue;
                    }

                    if (idleMs >= KICK_AFTER_MS) {
                        // the entry stays until the quit: if another plugin cancels the kick, the next run tries again
                        p.kick(
                                Component.text("KlotzscherPub", NamedTextColor.GOLD).decorate(TextDecoration.BOLD)
                                        .append(Component.newline())
                                        .append(Component.text("Du wurdest wegen Inaktivität gekickt.", NamedTextColor.RED))
                        );
                    }
                }

            }
        };
    }
}
