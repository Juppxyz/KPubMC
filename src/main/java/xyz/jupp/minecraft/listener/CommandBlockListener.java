package xyz.jupp.minecraft.listener;

import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.CommandLogRepository;
import xyz.jupp.minecraft.jail.Judge;
import xyz.jupp.minecraft.utils.JailHandler;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;

import java.util.Set;

public class CommandBlockListener implements Listener {

    // exact matches, the prefixes with arguments are checked in isAllowedForNormalPlayer
    private static final Set<String> ALLOWED_COMMANDS = Set.of(
            "/money", "/geld", "/schilling", "/config", "/hilfe", "/help", "/sc", "/slimechunk",
            "/einladungen", "/invites", "/team", "/ranking", "/warp", "/head", "/kopf", "/donate",
            "/spenden", "/spawn", "/regeln", "/rules", "/ec", "/enderchest", "/wanted", "/sit",
            "/removechunk", "/staatskasse", "/kasse", "/extrablatt", "/geruecht", "/ausgeben", "/spendieren"
    );
    /**
     * A word to a villager of the town is allowed with any text, under every name plugin.yml gives /sag: asked from the
     * command itself, so a new alias needs no second list here. A name another plugin took first is not ours.
     */
    private static boolean isTownTalk(String command) {
        if (command.length() < 2) return false;
        try {
            Command typed = Bukkit.getCommandMap().getCommand(command.substring(1));
            return typed instanceof PluginCommand ours && ours.getPlugin() == Main.getInstance() && ours.getName().equals("sag");
        } catch (RuntimeException e) {
            // an error here must refuse the command: an exception out of the listener would let it through
            return false;
        }
    }

    private static boolean isAllowedForNormalPlayer(String msg) {
        String command = msg.split(" ", 2)[0].toLowerCase(java.util.Locale.ROOT);
        return ALLOWED_COMMANDS.contains(msg)
                || isTownTalk(command)
                // the button under a keeper's words names the keeper
                || command.equals("/ausgeben") || command.equals("/spendieren")
                // the judge's menu: everybody may ask, JudgeCommand refuses who is not the judge
                || command.equals("/richter")
                || msg.startsWith("/team")
                || msg.startsWith("/msg")
                || msg.startsWith("/head")
                || msg.startsWith("/kopf");
    }

    @EventHandler
    public void onCommandExecute(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        String msg = event.getMessage();

        // every command is logged, also the blocked ones
        Tasks.async(() -> CommandLogRepository.log(player, msg));

        // the server takes command names literally ("/Sag" is unknown): a word to a villager works in any case
        String name = msg.split(" ", 2)[0];
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (!name.equals(lower) && isTownTalk(lower)) event.setMessage(lower + msg.substring(name.length()));

        if (PermissionsUtil.isPlayerAdmin(player)) return;

        if (JailHandler.isPlayerInJail(player)) {
            event.setCancelled(true);
            player.sendMessage(Main.getChatPrefix() + "§fIm Gefängnis kannst du keine Befehle ausführen.");
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 1f);
            return;
        }

        // the judge's two powers (JailCommand checks the office and the rest)
        if (Judge.isJudge(player) && msg.split(" ", 2)[0].equalsIgnoreCase("/bestrafung")) return;

        if (!isAllowedForNormalPlayer(msg)) {
            event.setCancelled(true);
            PermissionsUtil.sendNoPermMsg(player);
        }
    }

}
