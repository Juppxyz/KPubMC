package xyz.jupp.minecraft.commands;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.economy.Loans;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.cache.PlayerCacheObject;
import xyz.jupp.minecraft.inventory.MainThread;
import xyz.jupp.minecraft.jail.Deputies;
import xyz.jupp.minecraft.jail.JailCells;
import xyz.jupp.minecraft.jail.Judge;
import xyz.jupp.minecraft.jail.JudgeWarrants;
import xyz.jupp.minecraft.jail.WantedBoard;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.HeadBoard;
import xyz.jupp.minecraft.utils.JailHandler;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class JailCommand implements CommandExecutor, TabCompleter {

    private static final String PREFIX = Main.getChatPrefix();
    private static final List<String> SUBCOMMANDS = List.of("jail", "unjail", "frei", "wanted", "testgesucht", "zelle", "zellen", "tafel");
    private static final List<String> WANTED_MODES = List.of("on", "off", "toggle");
    private static final List<String> CELL_ACTIONS = List.of("ecke1", "ecke2", "spawn", "löschen");
    private static final List<String> JUDGE_SUBCOMMANDS = List.of("jail", "wanted");
    private static final List<String> JAIL_TIMES = List.of("1min", "10min", "30min", "1h", "24h", "72h");
    private static final List<String> JAIL_TIMES_ADMIN = List.of("1min", "10min", "30min", "1h", "24h", "72h", "unbegrenzt");
    // the words for a jail without end (admins only)
    private static final List<String> FOREVER_WORDS = List.of("unbegrenzt", "unendlich", "ewig", "perma");
    private static final int REASON_MIN = 3;
    private static final int REASON_MAX = 60;

    @Override
    public boolean onCommand(@NotNull CommandSender sender,
                             @NotNull Command command,
                             @NotNull String label,
                             @NotNull String[] args) {

        // admins can be punished like anyone, and let themselves out (also the admins of the list who are no op)
        if (sender instanceof Player self && args.length > 0 && args[0].equalsIgnoreCase("frei")
                && PermissionsUtil.isPlayerAdmin(self)) {
            Tasks.sync(() -> handleFree(self));
            return true;
        }

        // the judge (not an admin): only jail and a warrant, only in office (CommandBlockListener lets the command through)
        if (!PermissionsUtil.isSenderAdmin(sender) && sender instanceof Player judge && Judge.isJudge(judge)) {
            if (args.length == 0) sendJudgeHelp(judge, label);
            else Tasks.sync(() -> handleJudge(judge, label, args));
            return true;
        }

        if (!PermissionsUtil.isSenderAdmin(sender)) {
            sender.sendMessage(PREFIX + "§cDafür hast du keine Berechtigung.");
            return true;
        }

        if (args.length == 0) {
            sendHelp(sender, label);
            return true;
        }

        // next tick, so the answers still follow the usage line Bukkit sends for 'return false';
        // only the JailHandler calls (database writes) run async
        Tasks.sync(() -> {
            switch (args[0].toLowerCase()) {
                case "jail" -> handleJail(sender, label, args);
                case "unjail" -> handleUnjail(sender, label, args);
                case "wanted" -> handleWanted(sender, label, args);
                case "testgesucht" -> handleWantedTest(sender, label, args);
                case "zelle" -> handleCell(sender, label, args);
                case "zellen" -> handleCells(sender, label);
                case "tafel" -> handleBoard(sender, label, args);
                default -> sendHelp(sender, label);
            }
        });
        return false;
    }

    // /bestrafung jail <Spieler> <Dauer|unbegrenzt> <Grund...>
    private void handleJail(CommandSender sender, String label, String[] args) {
        if (args.length < 4) {
            sender.sendMessage(PREFIX + "§fNutze: §e/" + label + " jail <Spieler> <Dauer> <Grund...> §7(z. B. §f10min§7, §f1h30m§7, §funbegrenzt§7; eine Zahl allein sind Stunden)");
            return;
        }

        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            sender.sendMessage(PREFIX + "§cSpieler nicht gefunden oder nicht online.");
            return;
        }

        long typed = FOREVER_WORDS.contains(args[2].toLowerCase(java.util.Locale.ROOT)) ? JailHandler.FOREVER_MINUTES : jailMinutes(args[2]);
        if (typed < 0) {
            sender.sendMessage(PREFIX + "§cUngültige Dauer: §f" + args[2] + " §7(z. B. §f10min§7, §f2h§7, §f1h30m§7, §funbegrenzt§7; eine Zahl allein sind Stunden)");
            return;
        }
        if (typed < JailHandler.MIN_JAIL_MINUTES) {
            sender.sendMessage(PREFIX + "§cDie Haft dauert mindestens §f" + JailHandler.MIN_JAIL_MINUTES + " Minute§c.");
            return;
        }
        // no upper end: the largest time one can type (999999h) still fits the minutes
        int minutes = (int) Math.min(typed, JailHandler.FOREVER_MINUTES);

        String reason = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
        if (!JailCells.anyReady()) {
            sender.sendMessage(PREFIX + "§cEs gibt noch keine fertige Zelle §7(/" + label + " zelle)§c, " + target.getName() + " bleibt an Ort und Stelle.");
        }

        Tasks.async(() -> {
            JailHandler.jailPlayer(target, minutes, reason);
            Tasks.sync(() -> sender.sendMessage(PREFIX + "§a" + target.getName() + (minutes == JailHandler.FOREVER_MINUTES
                    ? " §fwurde §eauf unbestimmte Zeit§f inhaftiert (bis zum §e/" + label + " unjail§f). Grund: §7"
                    : " §fwurde für §e" + JailHandler.sentence(minutes) + "§f inhaftiert. Grund: §7") + reason));
        });
    }

    /* the judge's way: JudgeWarrants has the limits and the log */

    private void handleJudge(Player judge, String label, String[] args) {
        if (!judge.isOnline()) return;
        if (!Judge.isJudge(judge)) {
            judge.sendMessage(PREFIX + "§cDafür hast du keine Berechtigung.");
            return;
        }
        if (!Judge.isActive(judge)) {
            judge.sendMessage(PREFIX + "§fDas geht nur im Richteramt. §7(Antreten mit §f/richter§7)");
            return;
        }
        switch (args[0].toLowerCase(java.util.Locale.ROOT)) {
            case "jail" -> handleJudgeJail(judge, label, args);
            case "wanted" -> handleJudgeWanted(judge, label, args);
            default -> sendJudgeHelp(judge, label);
        }
    }

    // /bestrafung jail <Spieler> <Dauer> <Grund...> as the judge
    private void handleJudgeJail(Player judge, String label, String[] args) {
        if (args.length < 4) {
            judge.sendMessage(PREFIX + "§fNutze: §e/" + label + " jail <Spieler> <Dauer> <Grund...> §7(z. B. §f10min§7, §f1h30m§7; eine Zahl allein sind Stunden)");
            return;
        }
        Player target = judgeTarget(judge, args[1]);
        if (target == null) return;
        long minutes = jailMinutes(args[2]);
        if (minutes < JailHandler.MIN_JAIL_MINUTES || minutes > JudgeWarrants.JAIL_MAX_HOURS * 60L) {
            judge.sendMessage(PREFIX + "§cDie Dauer: §f" + JailHandler.MIN_JAIL_MINUTES + " Minute bis " + JudgeWarrants.JAIL_MAX_HOURS
                    + " Stunden§c. §7(z. B. §f10min§7, §f2h§7, §f1h30m§7; eine Zahl allein sind Stunden)");
            return;
        }
        String reason = judgeReason(judge, args, 3);
        if (reason == null) return;
        PlayerCacheObject pco = CacheHandler.getInstance().getPlayerInCache(target);
        if (pco.isJail()) {
            judge.sendMessage(PREFIX + "§c" + target.getName() + " sitzt schon im Gefängnis.");
            return;
        }
        // a short jail would end a warrant, as a pardon: who is wanted goes in for the whole sentence of a catch
        if (pco.isWanted() && minutes < JudgeWarrants.JAIL_MAX_HOURS * 60L) {
            judge.sendMessage(PREFIX + "§c" + target.getName() + " wird gesucht: dann nur für die vollen §f" + JudgeWarrants.JAIL_MAX_HOURS
                    + " Stunden§c. §7(Eine kurze Haft wäre ein Freispruch von der Fahndung.)");
            return;
        }
        if (!JailCells.anyReady()) {
            judge.sendMessage(PREFIX + "§cEs gibt noch keine fertige Zelle. §7(Die richten die Admins ein.)");
            return;
        }
        String team = CacheHandler.getInstance().getPlayerInCache(judge).getTeamID();
        int sentence = (int) minutes;
        Tasks.async(() -> {
            JailHandler.jailPlayer(target, sentence, "Richter " + judge.getName() + ": " + reason);
            JudgeWarrants.jailed(judge, team, target, sentence, reason);
            MainThread.run(() -> judge.sendMessage(PREFIX + "§a" + target.getName() + " §fsitzt jetzt §e" + JailHandler.sentence(sentence)
                    + "§f im Gefängnis. §7Grund: " + reason));
        });
    }

    // /bestrafung wanted <Spieler> [on] <Grund...> as the judge: until caught, the state pays the bounty
    private void handleJudgeWanted(Player judge, String label, String[] args) {
        int from = args.length > 2 && args[2].equalsIgnoreCase("on") ? 3 : 2;
        if (args.length > 2 && (args[2].equalsIgnoreCase("off") || args[2].equalsIgnoreCase("toggle"))) {
            judge.sendMessage(PREFIX + "§cEine Fahndung beenden können nur die Admins.");
            return;
        }
        if (args.length <= from) {
            judge.sendMessage(PREFIX + "§fNutze: §e/" + label + " wanted <Spieler> <Grund...>");
            return;
        }
        Player target = judgeTarget(judge, args[1]);
        if (target == null) return;
        String reason = judgeReason(judge, args, from);
        if (reason == null) return;
        PlayerCacheObject pco = CacheHandler.getInstance().getPlayerInCache(target);
        if (pco.isJail()) {
            judge.sendMessage(PREFIX + "§c" + target.getName() + " sitzt im Gefängnis.");
            return;
        }
        if (pco.isWanted()) {
            judge.sendMessage(PREFIX + "§c" + target.getName() + " wird schon gesucht.");
            return;
        }
        String team = CacheHandler.getInstance().getPlayerInCache(judge).getTeamID();
        Tasks.async(() -> {
            JudgeWarrants.Result result;
            try {
                result = JudgeWarrants.want(judge, team, target, reason);
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().error("Judge warrant of {} on {} failed", judge.getName(), target.getName(), e);
                result = null;
            }
            JudgeWarrants.Result done = result;
            MainThread.run(() -> judge.sendMessage(PREFIX + (done == null ? "§cDas ging gerade nicht, versuch es gleich noch einmal." : switch (done.outcome()) {
                case OK -> "§aFahndung gestartet: §e" + target.getName() + " §fwird bis zur Festnahme gesucht. §7(Heute "
                        + done.usedToday() + " von " + JudgeWarrants.WANTED_PER_DAY + "; das Kopfgeld zahlt der Staat, ab "
                        + JudgeWarrants.WAIT_SECONDS / 60 + " Minuten Flucht, nie an dich oder dein Team.)";
                case LIMIT -> "§cDu hast schon " + JudgeWarrants.WANTED_PER_DAY + " Fahndungen in 24 Stunden gestartet. §7(Höchstens "
                        + JudgeWarrants.WANTED_PER_DAY + ".)";
                case REPEAT -> "§cGegen " + target.getName() + " lief in den letzten " + JudgeWarrants.REPEAT_DAYS
                        + " Tagen schon eine Fahndung des Richters.";
                case BUSY -> "§c" + target.getName() + " wird gerade schon gesucht oder sitzt im Gefängnis.";
            })));
        });
    }

    // online, a person, not the judge; admins too (they can let themselves out with /bestrafung frei)
    private static @Nullable Player judgeTarget(Player judge, String name) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null || Bots.isBot(target)) {
            judge.sendMessage(PREFIX + "§cSpieler nicht gefunden oder nicht online.");
            return null;
        }
        if (target.equals(judge)) {
            judge.sendMessage(PREFIX + "§cGegen dich selbst geht das nicht.");
            return null;
        }
        return target;
    }

    private static @Nullable String judgeReason(Player judge, String[] args, int from) {
        String reason = String.join(" ", Arrays.copyOfRange(args, from, args.length)).trim();
        if (reason.length() < REASON_MIN || reason.length() > REASON_MAX) {
            judge.sendMessage(PREFIX + "§cDer Grund braucht " + REASON_MIN + " bis " + REASON_MAX + " Zeichen.");
            return null;
        }
        return reason;
    }

    // /bestrafung frei: an admin out of jail and warrant (sent by the admin, for themself)
    private void handleFree(Player admin) {
        if (!admin.isOnline()) return;
        PlayerCacheObject pco = CacheHandler.getInstance().getPlayerInCache(admin);
        boolean jailed = pco.isJail();
        boolean wanted = pco.isWanted();
        if (!jailed && !wanted) {
            admin.sendMessage(PREFIX + "§7Du sitzt nicht im Gefängnis und wirst nicht gesucht.");
            return;
        }
        Tasks.async(() -> {
            if (jailed) JailHandler.releasePlayer(admin);
            if (wanted) {
                // as /bestrafung wanted off: the debts behind the warrant cap no later bounty, pledges go back
                JailHandler.clearWanted(admin);
                Loans.warrantServed(admin.getUniqueId());
            }
            xyz.jupp.minecraft.utils.Logger.console("Admin " + admin.getName() + " hat sich befreit (" + (jailed ? "Haft" : "")
                    + (jailed && wanted ? ", " : "") + (wanted ? "Fahndung" : "") + ").");
            Tasks.sync(() -> admin.sendMessage(PREFIX + "§aDu hast dich befreit. §7(" + (jailed ? "Haft" : "")
                    + (jailed && wanted ? " und " : "") + (wanted ? "Fahndung" : "") + " beendet)"));
        });
    }

    /**
     * The jail time typed in minutes: a number alone are hours (as always), else a time like "10min", "2h", "1h30m"
     * (RebootCommand's units, seconds cut down to whole minutes, so 59s stays under a minute); -1 if it is neither.
     */
    static long jailMinutes(@NotNull String typed) {
        if (typed.matches("\\d{1,6}")) return Long.parseLong(typed) * 60;
        long seconds = RebootCommand.parseSeconds(typed);
        return seconds < 0 ? -1 : seconds / 60;
    }

    private static void sendJudgeHelp(CommandSender sender, String label) {
        sender.sendMessage("§8§m------------§r §9Richter §8§m------------");
        sender.sendMessage("§e/" + label + " jail <Spieler> <Dauer> <Grund...> §7- ins Gefängnis, " + JailHandler.MIN_JAIL_MINUTES
                + " Minute bis " + JudgeWarrants.JAIL_MAX_HOURS + " Stunden (z. B. §f10min§7, §f2h§7)");
        sender.sendMessage("§e/" + label + " wanted <Spieler> <Grund...> §7- Fahndung bis zur Festnahme, kostenlos (höchstens "
                + JudgeWarrants.WANTED_PER_DAY + " am Tag)");
        sender.sendMessage("§7Nur im Richteramt (§f/richter§7), nicht gegen dich selbst.");
        sender.sendMessage("§8§m--------------------------------------");
    }

    // /bestrafung unjail <Spieler>
    private void handleUnjail(CommandSender sender, String label, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(PREFIX + "§fNutze: §e/" + label + " unjail <Spieler>");
            return;
        }

        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            sender.sendMessage(PREFIX + "§cSpieler nicht gefunden oder nicht online.");
            return;
        }

        Tasks.async(() -> {
            JailHandler.releasePlayer(target);
            Tasks.sync(() -> sender.sendMessage(PREFIX + "§a" + target.getName() + " §fwurde aus dem Gefängnis entlassen."));
        });
    }

    // /bestrafung testgesucht <Spieler> [Tage]: test mode, wanted as if the warrant had run that long already (no broadcast)
    private void handleWantedTest(CommandSender sender, String label, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(PREFIX + "§fNutze: §e/" + label + " testgesucht <Spieler> [Tage] §7(ohne Tage: " + Deputies.HUNT_AFTER_DAYS + ")");
            return;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            sender.sendMessage(PREFIX + "§cSpieler nicht gefunden oder nicht online.");
            return;
        }
        int days = Deputies.HUNT_AFTER_DAYS;
        if (args.length >= 3) {
            try {
                days = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                days = -1;
            }
            if (days < 0 || days > 365) {
                sender.sendMessage(PREFIX + "§cUngültige Tage: §f" + args[2] + " §7(0 bis 365)");
                return;
            }
        }
        if (!JailHandler.markWantedForTest(target, days)) {
            sender.sendMessage(PREFIX + "§c" + target.getName() + " sitzt im Gefängnis. §7Erst §e/" + label + " unjail " + target.getName());
            return;
        }
        sender.sendMessage(PREFIX + "§a" + target.getName() + " §fist jetzt §4§lGESUCHT §7(Test, bis gefasst)§f, als liefe die Fahndung schon seit §e"
                + days + " Tag" + (days == 1 ? "" : "en") + "§f. §7Beenden: §e/" + label + " wanted " + target.getName() + " off");
    }

    // /bestrafung wanted <Spieler> <on|off|toggle>
    private void handleWanted(CommandSender sender, String label, String[] args) {
        if (args.length < 3) {
            sender.sendMessage(PREFIX + "§fNutze: §e/" + label + " wanted <Spieler> <on|off|toggle>");
            return;
        }

        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            sender.sendMessage(PREFIX + "§cSpieler nicht gefunden oder nicht online.");
            return;
        }

        String mode = args[2].toLowerCase();
        boolean newState;

        switch (mode) {
            case "on" -> newState = true;
            case "off" -> newState = false;
            case "toggle" -> newState = !JailHandler.isPlayerWanted(target);
            default -> {
                sender.sendMessage(PREFIX + "§cUnbekannter Modus: §f" + mode + " §7(§fon|off|toggle§7)");
                return;
            }
        }

        Tasks.async(() -> {
            if (newState) {
                JailHandler.setPlayerWanted(target, true);
                Tasks.sync(() -> {
                    JailHandler.playerWantedBroadcast(target, "Manuelle Fahndung");
                    sender.sendMessage(PREFIX + "§a" + target.getName() + " §fist nun §4§lGESUCHT§f.");
                });
            } else {
                // a prisoner keeps the sentence, only the wanted mark goes
                JailHandler.clearWanted(target);
                // the debts behind the dropped warrant cap no later bounty, as after a jail
                Loans.warrantServed(target.getUniqueId());
                Tasks.sync(() -> sender.sendMessage(PREFIX + "§a" + target.getName() + " §fist nicht länger §4§lGESUCHT§f."));
            }
        });
    }


    // /bestrafung zelle <Name> <ecke1|ecke2|spawn|löschen>: a cell is ready once both corners and the spawn are set
    private void handleCell(CommandSender sender, String label, String[] args) {
        if (args.length < 3) {
            sender.sendMessage(PREFIX + "§fNutze: §e/" + label + " zelle <Name> <ecke1|ecke2|spawn|löschen>");
            sender.sendMessage(PREFIX + "§7Ecken: stell dich in zwei gegenüberliegende Ecken des Innenraums (zwei Blöcke");
            sender.sendMessage(PREFIX + "§7über der oberen Ecke zählen noch dazu, Springen ist keine Flucht). Spawn: deine Position.");
            return;
        }
        String name = args[1];
        String action = args[2].toLowerCase();
        if (action.equals("löschen") || action.equals("loeschen")) {
            Tasks.supplyAsync(() -> JailCells.delete(name), removal -> sender.sendMessage(PREFIX + switch (removal) {
                case OK -> "§fDie Zelle §e" + name + " §fist gelöscht.";
                case UNKNOWN -> "§cDie Zelle §f" + name + " §cgibt es nicht.";
                case OCCUPIED -> "§cIn der Zelle §f" + name + " §csitzt noch jemand.";
            }));
            return;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage(PREFIX + "§cZellen setzt man im Spiel, an der eigenen Position.");
            return;
        }
        if (!JailCells.NAME.matcher(name).matches()) {
            sender.sendMessage(PREFIX + "§cDer Name braucht 1 bis 16 Zeichen: Buchstaben, Zahlen, _ oder -.");
            return;
        }
        Location here = player.getLocation();
        Runnable change = switch (action) {
            case "ecke1" -> () -> JailCells.setCorner(name, 1, here);
            case "ecke2" -> () -> JailCells.setCorner(name, 2, here);
            case "spawn" -> () -> JailCells.setSpawn(name, here);
            default -> null;
        };
        if (change == null) {
            sender.sendMessage(PREFIX + "§cUnbekannt: §f" + action + " §7(ecke1, ecke2, spawn oder löschen)");
            return;
        }
        Tasks.supplyAsync(() -> {
            change.run();
            return JailCells.byName(name);
        }, cell -> {
            if (cell == null) return;
            sender.sendMessage(PREFIX + "§fZelle §e" + cell.name() + "§f: §a" + action + " gesetzt§f. " + cellStatus(cell));
        });
    }

    // /bestrafung zellen
    private void handleCells(CommandSender sender, String label) {
        Tasks.supplyAsync(JailCells::occupancy, counts -> {
            List<JailCells.Cell> cells = JailCells.all();
            if (cells.isEmpty()) {
                sender.sendMessage(PREFIX + "§7Es gibt noch keine Zellen. §fAnlegen mit §e/" + label + " zelle <Name> ecke1|ecke2|spawn");
                return;
            }
            sender.sendMessage(PREFIX + "§fZellen §7(neue Häftlinge kommen in die leerste)§8:");
            for (JailCells.Cell cell : cells) {
                sender.sendMessage("§8» §e" + cell.name() + " §7" + cell.world() + " " + cellStatus(cell)
                        + " §8· §f" + counts.getOrDefault(cell.id(), 0) + " §7Häftlinge");
            }
        });
    }

    // /bestrafung tafel [<Platz> [entfernen]]: a place of the wanted board, set while looking at its head or its sign
    private void handleBoard(CommandSender sender, String label, String[] args) {
        WantedBoard.BOARD.command(sender, "/" + label + " tafel", Arrays.copyOfRange(args, 1, args.length));
    }

    private static String cellStatus(JailCells.Cell cell) {
        if (cell.ready()) return "§a(fertig)";
        List<String> missing = new ArrayList<>();
        if (cell.corner1() == null) missing.add("ecke1");
        if (cell.corner2() == null) missing.add("ecke2");
        if (cell.spawn() == null) missing.add("spawn");
        if (missing.isEmpty()) return "§c(der Spawn liegt nicht in der Zelle)";
        return "§7(fehlt: " + String.join(", ", missing) + ")";
    }

    private void sendHelp(CommandSender sender, String label) {
        sender.sendMessage("§8§m------------§r §6Bestrafung §8§m------------");
        sender.sendMessage("§e/" + label + " jail <Spieler> <Dauer> <Grund...> §7- Spieler inhaftieren, ab " + JailHandler.MIN_JAIL_MINUTES
                + " Minute, ohne Obergrenze (z. B. §f10min§7, §f2h§7, §funbegrenzt§7; eine Zahl allein sind Stunden)");
        sender.sendMessage("§e/" + label + " unjail <Spieler> §7- Spieler freilassen");
        sender.sendMessage("§e/" + label + " frei §7- dich selbst aus Gefängnis und Fahndung befreien");
        sender.sendMessage("§e/" + label + " wanted <Spieler> <on|off|toggle> §7- Wanted-Status setzen");
        sender.sendMessage("§e/" + label + " testgesucht <Spieler> [Tage] §7- Test: gesucht, als liefe die Fahndung schon "
                + Deputies.HUNT_AFTER_DAYS + " (oder <Tage>) Tage");
        sender.sendMessage("§e/" + label + " zelle <Name> <ecke1|ecke2|spawn|löschen> §7- Zelle einrichten");
        sender.sendMessage("§e/" + label + " zellen §7- alle Zellen mit Häftlingen");
        sender.sendMessage("§e/" + label + " tafel [<Platz> [entfernen]] §7- Gesucht-Tafel einrichten");
        sender.sendMessage("§8§m--------------------------------------");
    }


    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender,
                                                @NotNull Command command,
                                                @NotNull String alias,
                                                @NotNull String[] args) {
        // admins only: the cells and the commands are nobody else's business; the judge sees the two powers
        if (sender instanceof Player player && !PermissionsUtil.isPlayerAdmin(player)) {
            if (!Judge.isJudge(player)) return List.of();
            if (args.length == 1) return startingWith(JUDGE_SUBCOMMANDS, args[0]);
            if (args.length == 2 && JUDGE_SUBCOMMANDS.contains(args[0].toLowerCase(java.util.Locale.ROOT))) {
                List<String> names = new ArrayList<>();
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p != player && !Bots.isBot(p)
                            && p.getName().toLowerCase().startsWith(args[1].toLowerCase())) names.add(p.getName());
                }
                return names;
            }
            if (args.length == 3 && args[0].equalsIgnoreCase("jail")) return startingWith(JAIL_TIMES, args[2]);
            return List.of();
        }

        if (args.length == 1) {
            return startingWith(SUBCOMMANDS, args[0]);
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("zelle")) {
            return startingWith(JailCells.all().stream().map(JailCells.Cell::name).toList(), args[1]);
        }

        if (args.length == 3 && args[0].equalsIgnoreCase("zelle")) {
            return startingWith(CELL_ACTIONS, args[2]);
        }

        if (args[0].equalsIgnoreCase("tafel")) {
            return new ArrayList<>(HeadBoard.complete(Arrays.copyOfRange(args, 1, args.length)));
        }

        if (args.length == 2 && !args[0].equalsIgnoreCase("zellen")) {
            List<String> completions = new ArrayList<>();
            String current = args[1].toLowerCase();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase().startsWith(current)) {
                    completions.add(p.getName());
                }
            }
            return completions;
        }

        if (args.length == 3 && args[0].equalsIgnoreCase("wanted")) {
            return startingWith(WANTED_MODES, args[2]);
        }

        if (args.length == 3 && args[0].equalsIgnoreCase("jail")) {
            return startingWith(JAIL_TIMES_ADMIN, args[2]);
        }

        return new ArrayList<>();
    }

    private static List<String> startingWith(List<String> options, String input) {
        List<String> completions = new ArrayList<>();
        String current = input.toLowerCase();
        for (String option : options) {
            if (option.startsWith(current)) {
                completions.add(option);
            }
        }
        return completions;
    }
}
