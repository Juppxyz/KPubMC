package xyz.jupp.minecraft.listener;

import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.CommandLogRepository;
import xyz.jupp.minecraft.jail.Judge;
import xyz.jupp.minecraft.utils.JailHandler;
import xyz.jupp.minecraft.utils.Logger;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * What a normal player (no admin, see {@link PermissionsUtil#isPlayerAdmin}) may type: KPubMC's commands marked
 * {@code player: true} in plugin.yml, and the few commands of other plugins and of the game in {@link #FOREIGN}; every
 * other command is refused with "Das darfst du leider nicht.". A command is known by every name it has (aliases,
 * the namespaced form, any capital letters) and takes any arguments: the command itself decides about its parts (who
 * may use "/umfrage liste", "/nachrichten neu"). The client's command list (suggestions, tab) shows a normal player only
 * these commands. In jail nothing is allowed; the judge also has /bestrafung. Every typed command is logged.
 */
public class CommandBlockListener implements Listener {

    /**
     * Commands of other plugins and of the game that normal players may use, by their name (an alias of another plugin
     * resolves to its command's name). Their plugin still checks its own permissions for each part.
     */
    private static final Set<String> FOREIGN = Set.of(
            // the game's private messages (one command under three names)
            "msg", "tell", "w",
            "sit",
            // Simple Voice Chat: groups, invites and the join link in an invite
            "voicechat",
            // WildWestAddons: the western stalls, smoking, the Last Stand fort and the optional 3D weapon pack
            "westernshop", "cigarette", "cigar", "laststand", "weaponpack");

    // KPubMC's commands with "player: true" in plugin.yml, by their name in lower case; read once
    private static volatile Set<String> playerCommands;

    private static Set<String> playerCommands() {
        Set<String> known = playerCommands;
        if (known != null) return known;
        Set<String> names = new HashSet<>();
        try (InputStream in = Main.getInstance().getResource("plugin.yml")) {
            ConfigurationSection commands = in == null ? null
                    : YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8)).getConfigurationSection("commands");
            if (commands != null) {
                for (String name : commands.getKeys(false)) {
                    if (commands.getBoolean(name + ".player")) names.add(name.toLowerCase(Locale.ROOT));
                }
            }
        } catch (Exception e) {
            Main.getInstance().getSLF4JLogger().error("plugin.yml could not be read, normal players get no KPubMC command", e);
        }
        if (names.isEmpty()) Main.getInstance().getSLF4JLogger().error("plugin.yml marks no command with player: true");
        else Logger.console("commands for normal players: " + names.size());
        known = Set.copyOf(names);
        playerCommands = known;
        return known;
    }

    private static @Nullable Command resolve(String name) {
        try {
            return Bukkit.getCommandMap().getCommand(name);
        } catch (RuntimeException e) {
            // an error here must refuse the command: an exception out of the listener would let it through
            return null;
        }
    }

    /** Whether a normal player may call the command named so (without the slash, any case, maybe with a namespace). */
    static boolean isAllowedForNormalPlayer(String typed) {
        String name = typed.toLowerCase(Locale.ROOT);
        Command command = resolve(name);
        if (command == null) return false;
        if (command instanceof PluginCommand own && own.getPlugin() == Main.getInstance()) {
            return playerCommands().contains(own.getName().toLowerCase(Locale.ROOT));
        }
        return FOREIGN.contains(command.getName().toLowerCase(Locale.ROOT));
    }

    private static boolean isJudgeCommand(String typed) {
        Command command = resolve(typed.toLowerCase(Locale.ROOT));
        return command instanceof PluginCommand own && own.getPlugin() == Main.getInstance() && own.getName().equals("bestrafung");
    }

    // the name typed, without the slash and the arguments
    private static String nameOf(String message) {
        String first = message.split(" ", 2)[0];
        return first.startsWith("/") ? first.substring(1) : first;
    }

    @EventHandler
    public void onCommandExecute(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        String msg = event.getMessage();

        // every command is logged, also the blocked ones
        Tasks.async(() -> CommandLogRepository.log(player, msg));

        // the server takes command names literally ("/Umfrage" is unknown): a player's command works in any case
        String name = nameOf(msg);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!name.equals(lower) && isAllowedForNormalPlayer(lower)) {
            event.setMessage("/" + lower + msg.substring(name.length() + 1));
        }

        if (PermissionsUtil.isPlayerAdmin(player)) return;

        if (JailHandler.isPlayerInJail(player)) {
            event.setCancelled(true);
            player.sendMessage(Main.getChatPrefix() + "§fIm Gefängnis kannst du keine Befehle ausführen.");
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 1f);
            return;
        }

        // the judge's two powers (JailCommand checks the office and the rest)
        if (Judge.isJudge(player) && isJudgeCommand(name)) return;

        if (!isAllowedForNormalPlayer(name)) {
            event.setCancelled(true);
            PermissionsUtil.sendNoPermMsg(player);
        }
    }

    // the command list the client gets (suggestions, tab completion): a normal player sees what they may use
    @EventHandler
    public void onCommandsSent(PlayerCommandSendEvent event) {
        Player player = event.getPlayer();
        if (PermissionsUtil.isPlayerAdmin(player)) return;
        boolean judge = Judge.isJudge(player);
        event.getCommands().removeIf(command -> !isAllowedForNormalPlayer(command) && !(judge && isJudgeCommand(command)));
    }

}
