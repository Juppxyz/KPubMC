package xyz.jupp.minecraft;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitWorker;
import xyz.jupp.minecraft.utils.PlayerSaves;
import xyz.jupp.minecraft.team.TeamAreaEffects;
import xyz.jupp.minecraft.team.Relations;
import xyz.jupp.minecraft.team.TeamViewListener;
import xyz.jupp.minecraft.team.TeamWarps;
import xyz.jupp.minecraft.building.Bauamt;
import xyz.jupp.minecraft.building.BauamtListener;
import xyz.jupp.minecraft.building.BauplanListener;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.cache.ChunkCache;
import xyz.jupp.minecraft.cache.WarpCache;
import xyz.jupp.minecraft.commands.*;
import xyz.jupp.minecraft.config.ConfigManager;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.database.SeasonReset;
import xyz.jupp.minecraft.economy.AdminSettings;
import xyz.jupp.minecraft.economy.Bank;
import xyz.jupp.minecraft.economy.Cash;
import xyz.jupp.minecraft.economy.Casino;
import xyz.jupp.minecraft.economy.EconomyApi;
import xyz.jupp.minecraft.economy.Bankruptcy;
import xyz.jupp.minecraft.inventory.MainThread;
import xyz.jupp.minecraft.perf.PerfCommand;
import xyz.jupp.minecraft.perf.PerfSession;
import xyz.jupp.minecraft.inventory.WarpView;
import xyz.jupp.minecraft.economy.Economy;
import xyz.jupp.minecraft.economy.Hondo;
import xyz.jupp.minecraft.economy.Market;
import xyz.jupp.minecraft.economy.Nomad;
import xyz.jupp.minecraft.economy.Services;
import xyz.jupp.minecraft.economy.ShopViewListener;
import xyz.jupp.minecraft.economy.Treasury;
import xyz.jupp.minecraft.economy.Vault;
import xyz.jupp.minecraft.jail.Bounties;
import xyz.jupp.minecraft.jail.BountyHeadListener;
import xyz.jupp.minecraft.jail.Deputies;
import xyz.jupp.minecraft.jail.JailCells;
import xyz.jupp.minecraft.jail.PrisonListener;
import xyz.jupp.minecraft.jail.WantedBoard;
import xyz.jupp.minecraft.listener.*;
import xyz.jupp.minecraft.town.Shops;
import xyz.jupp.minecraft.town.TownAi;
import xyz.jupp.minecraft.town.TownListener;
import xyz.jupp.minecraft.town.TownNpcs;
import xyz.jupp.minecraft.town.TownRepository;
import xyz.jupp.minecraft.town.TownTexts;
import xyz.jupp.minecraft.utils.*;

public final class Main extends JavaPlugin {

    private final static String chatPrefix = "§8[§6KlotzscherPub§8] §f";
    private final static String shopVillagerName = "§a§lHändler";
    private final static String financeVillagerFredName = "§5§lBasil";
    private final static String jewelerVillagerName = "§b§lHondo";
    private final static String blackMarketDealerVillagerName = "§8§lMorpheus";
    private final static String teamPointsDealerVillagerName = "§6§lNomad";
    private final static String bauamtVillagerName = "§e§lBauamt";
    private final static String sheriffVillagerName = "§9§lSheriff";

    private final static String currencyName = "Schilling";
    private final static String teamName = "§aTeam";

    private final static String inJailPrefix = "§c§lJ §8| ";
    private final static String isWantedPrefix = "§c§lW §8| ";

    private final static int teamLevelMultiple = 2500;

    // for static Access
    private static Main instance;
    // the dragon egg's listener is also /ei
    private static final xyz.jupp.minecraft.end.DragonEgg DRAGON_EGG = new xyz.jupp.minecraft.end.DragonEgg();
    // /nachrichten is also its window's and the join's listener; made in onEnable (its key needs the plugin)
    private xyz.jupp.minecraft.news.News news;

    // aliases are declared in plugin.yml
    private void registerCommands() {
        Logger.console("register commands..");
        this.getCommand("money").setExecutor(new MoneyCommand());
        this.getCommand("config").setExecutor(new ConfigCommand());
        this.getCommand("help").setExecutor(new HelpCommand());
        this.getCommand("slimechunk").setExecutor(new SlimeChunkCommand());
        PingCommand ping = new PingCommand();
        this.getCommand("ping").setExecutor(ping);
        this.getCommand("ping").setTabCompleter(ping);
        this.getCommand("invites").setExecutor(new InvitesCommand());
        this.getCommand("team").setExecutor(new TeamCommand());
        this.getCommand("ranking").setExecutor(new RankingCommand());
        HoverTextCommand hover = new HoverTextCommand();
        this.getCommand("hover").setExecutor(hover);
        this.getCommand("hover").setTabCompleter(hover);
        DeathBoardCommand deathBoard = new DeathBoardCommand();
        this.getCommand("todestafel").setExecutor(deathBoard);
        this.getCommand("todestafel").setTabCompleter(deathBoard);
        PollCommand poll = new PollCommand();
        this.getCommand("umfrage").setExecutor(poll);
        this.getCommand("umfrage").setTabCompleter(poll);
        this.getCommand("head").setExecutor(new PlayerHeadsCommand());
        this.getCommand("warp").setExecutor(new WarpCommand());
        ItemCommand itemCommand = new ItemCommand();
        this.getCommand("customItem").setExecutor(itemCommand);
        this.getCommand("customItem").setTabCompleter(itemCommand);
        this.getCommand("donate").setExecutor(new DonateCommand());
        this.getCommand("spawn").setExecutor(new SpawnCommand());
        this.getCommand("rules").setExecutor(new RulesCommand());
        this.getCommand("spec").setExecutor(new SpecCommand());
        this.getCommand("enderchest").setExecutor(new EnderchestCommand());
        InvseeCommand invsee = new InvseeCommand();
        this.getCommand("inventar").setExecutor(invsee);
        this.getCommand("inventar").setTabCompleter(invsee);
        this.getCommand("createshop").setExecutor(new CreateShopCommand());
        this.getCommand("createbankier").setExecutor(new CreateBankierCommand());
        this.getCommand("createjuweler").setExecutor(new CreateJewelerCommand());
        this.getCommand("createdealer").setExecutor(new CreateBlackMarketDealerCommand());
        this.getCommand("createtpdealer").setExecutor(new CreateTPDealerCommand());
        this.getCommand("dummy").setExecutor(new CreateDummyEntityCommand());
        this.getCommand("bestrafung").setExecutor(new JailCommand());
        this.getCommand("wanted").setExecutor(new WantedCommand());
        this.getCommand("removechunk").setExecutor(new RemoveChunkCommand());
        this.getCommand("staatskasse").setExecutor(new TreasuryCommand());
        this.getCommand("wirtschaft").setExecutor(new EconomyCommand());
        SeasonResetCommand seasonReset = new SeasonResetCommand();
        this.getCommand("saisonreset").setExecutor(seasonReset);
        this.getCommand("saisonreset").setTabCompleter(seasonReset);
        this.getCommand("shopadmin").setExecutor(new ShopAdminCommand());
        this.getCommand("bauamt").setExecutor(new BauamtCommand());
        this.getCommand("createbauamt").setExecutor(new CreateBauamtCommand());
        this.getCommand("createsheriff").setExecutor(new CreateSheriffCommand());
        this.getCommand("ort").setExecutor(new PlacesCommand());
        this.getCommand("mvtp").setExecutor(new WorldTeleportCommand());
        this.getCommand("mvload").setExecutor(new WorldLoadCommand());
        this.getCommand("tabtps").setExecutor(new TabTpsCommand()); // TEMPORARY debug
        PerfCommand perf = new PerfCommand();
        this.getCommand("leistung").setExecutor(perf);
        this.getCommand("leistung").setTabCompleter(perf);
        RebootCommand reboot = new RebootCommand();
        this.getCommand("reboot").setExecutor(reboot);
        this.getCommand("reboot").setTabCompleter(reboot);
        TownCommand town = new TownCommand();
        this.getCommand("dorf").setExecutor(town);
        this.getCommand("dorf").setTabCompleter(town);
        this.getCommand("sag").setExecutor(new SayCommand());
        this.getCommand("extrablatt").setExecutor(new RumourCommand());
        this.getCommand("ei").setExecutor(DRAGON_EGG);
        this.getCommand("ausgeben").setExecutor(new TreatCommand());
        JudgeCommand judge = new JudgeCommand();
        this.getCommand("richter").setExecutor(judge);
        this.getCommand("richter").setTabCompleter(judge);
        news = new xyz.jupp.minecraft.news.News();
        this.getCommand("nachrichten").setExecutor(news);
        this.getCommand("nachrichten").setTabCompleter(news);
    }

    private void registerListener() {
        Logger.console("register listener..");
        Bukkit.getPluginManager().registerEvents(new MoneyInventoryListener(), this);
        Bukkit.getPluginManager().registerEvents(new xyz.jupp.minecraft.inventory.InvseeView.Guard(), this);
        Bukkit.getPluginManager().registerEvents(new JoinQuitListener(), this);
        Bukkit.getPluginManager().registerEvents(new SpecSilenceListener(), this);
        Bukkit.getPluginManager().registerEvents(new ChatListener(), this);
        Bukkit.getPluginManager().registerEvents(new CommandBlockListener(), this);
        Bukkit.getPluginManager().registerEvents(new TeamViewListener(), this);
        Bukkit.getPluginManager().registerEvents(new NetherTransferListener(), this);
        Bukkit.getPluginManager().registerEvents(new DeathListener(), this);
        Bukkit.getPluginManager().registerEvents(new ShopListener(), this);
        Bukkit.getPluginManager().registerEvents(new ShopViewListener(), this);
        Bukkit.getPluginManager().registerEvents(new CreateLocalShopListener(), this);
        Bukkit.getPluginManager().registerEvents(new MobLimiterListener(), this);
        Bukkit.getPluginManager().registerEvents(new PlayerMovementListener(), this);
        Bukkit.getPluginManager().registerEvents(new TeamExpListener(), this);
        Bukkit.getPluginManager().registerEvents(new CustomToolsListener(), this);
        Bukkit.getPluginManager().registerEvents(new FenceLeashListener(), this);
        Bukkit.getPluginManager().registerEvents(new xyz.jupp.minecraft.end.DragonFight(), this);
        Bukkit.getPluginManager().registerEvents(DRAGON_EGG, this);
        Bukkit.getPluginManager().registerEvents(news, this);
        Bukkit.getPluginManager().registerEvents(new SpawnListener(), this);
        Bukkit.getPluginManager().registerEvents(new OpinionBoardListener(), this);
        Bukkit.getPluginManager().registerEvents(new xyz.jupp.minecraft.guide.Guide(), this);
        Bukkit.getPluginManager().registerEvents(new TeamAreaListener(), this);
        Bukkit.getPluginManager().registerEvents(new ClaimGuardListener(), this);
        Bukkit.getPluginManager().registerEvents(new AntiBugListener(), this);
        Bukkit.getPluginManager().registerEvents(new CashGuardListener(), this);
        Bukkit.getPluginManager().registerEvents(new CombatListener(), this);
        Bukkit.getPluginManager().registerEvents(new JoinProtection(), this);
        Bukkit.getPluginManager().registerEvents(new DntLootListener(), this);
        Bukkit.getPluginManager().registerEvents(new BauamtListener(), this);
        Bukkit.getPluginManager().registerEvents(new BauplanListener(), this);
        Bukkit.getPluginManager().registerEvents(new BountyHeadListener(), this);
        Bukkit.getPluginManager().registerEvents(new PrisonListener(), this);
        Bukkit.getPluginManager().registerEvents(new Deputies(), this);
        Bukkit.getPluginManager().registerEvents(new ChatPrompt(), this);
        Bukkit.getPluginManager().registerEvents(new xyz.jupp.minecraft.jail.JudgeListener(), this);
        Bukkit.getPluginManager().registerEvents(new TownListener(), this);
        Bukkit.getPluginManager().registerEvents(new xyz.jupp.minecraft.items.LightBlocks(), this);

        // afk
        Bukkit.getPluginManager().registerEvents(new AfkListener(), this);
    }

    private void registerTasks() {
        Logger.console("register tasks..");
        new PlayerUpdaterTask().startTask();
        Market.startTasks();
        Bank.startTasks();
        Relations.startTask();
        TeamAreaEffects.startTask();
        PlayerTracker.startTask();
        CombatLock.tickTask().runTaskTimer(this, 20L, 20L);
        Bauamt.startTask();
        PlayerSaves.start();
        WantedBoard.BOARD.startTask();
        DeathBoardCommand.BOARD.startTask();
        HoverSpin.start();
        xyz.jupp.minecraft.economy.OfferFrames.start();
        Deputies.startTask();
        TownNpcs.start();
        // the opening of the End and the dragon fight (stages, bar, save)
        xyz.jupp.minecraft.end.EndOpening.start();
        xyz.jupp.minecraft.end.DragonFight.start();
        xyz.jupp.minecraft.end.DragonEgg.start();
    }


    @Override
    public void onEnable() {
        instance = this;
        AfkHelper.tickKickTask().runTaskTimer(this, 20L, 20L);

        Logger.console("running kpub-system..");
        Logger.console("load config..");
        ConfigManager.getManager().loadConfig();
        Logger.console("connecting to database..");
        try {
            Database.connect();
        } catch (RuntimeException e) {
            getSLF4JLogger().error(e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        // a season reset marked with /saisonreset runs before anything is loaded
        String backup = SeasonReset.runIfPending();
        if (backup != null) Logger.console("season reset done, backup: " + backup);
        Cash.load();
        // the admins' economy switches (/wirtschaft), before anything that reads them
        AdminSettings.load();
        // the judge (named by the admins) and the judge's warrants, before anybody can join
        xyz.jupp.minecraft.jail.Judge.load();
        int judgeWarrants = xyz.jupp.minecraft.jail.JudgeWarrants.load();
        Logger.console("judge: " + (xyz.jupp.minecraft.jail.Judge.name() == null ? "none" : xyz.jupp.minecraft.jail.Judge.name())
                + ", " + judgeWarrants + " judge warrants");
        Logger.console("init warps..");
        int warps = WarpCache.getInstance().load();
        int claimedChunks = ChunkCache.getInstance().load();
        int teams = CacheHandler.getInstance().loadTeams();
        int teamWarps = TeamWarps.load();
        int relations = Relations.load();
        Logger.console("loaded " + teams + " teams, " + teamWarps + " team warps, " + relations + " team relations");
        Logger.console("loaded " + warps + " warps and " + claimedChunks + " claimed chunks");
        Logger.console("init market..");
        Bank.load();
        Treasury.load();
        Casino.load();
        // the season's first day (Hondo's netherite, early diamonds, the market report)
        SeasonReset.loadStart();
        Economy.load();
        Bankruptcy.loadState();
        Market.load();
        Services.load();
        Nomad.load();
        Hondo.load();
        Bankruptcy.load();
        Bauamt.load();
        // the season's first Ender Dragon: its reward and the fights from before a restart
        xyz.jupp.minecraft.end.DragonReward.load();
        xyz.jupp.minecraft.end.DragonFight.load();
        xyz.jupp.minecraft.end.DragonEgg.load();
        // the admins' news of the day (/nachrichten)
        xyz.jupp.minecraft.news.News.load();
        int mapAreas = Locations.load();
        Logger.console("loaded " + mapAreas + " ready spawn areas and arenas, " + Polls.load() + " polls");
        int jailCells = JailCells.load();
        int boardSpots = WantedBoard.BOARD.load();
        int deathSpots = DeathBoardCommand.BOARD.load();
        int contracts = Bounties.load();
        Logger.console("loaded " + jailCells + " ready jail cells, " + boardSpots + " wanted board spots, " + deathSpots
                + " death board spots, " + contracts + " open contracts");
        // the villagers of the town: their shops, what they say, what was sold today and what the smalltalk has cost
        Shops.load();
        Logger.console("loaded " + Shops.all().size() + " town shops, town texts: " + TownTexts.load());
        TownRepository.load();
        TownNpcs.load();
        TownAi.load();
        // Marit lost her tent and Henriette left the station (2026-11-30): their old lines must not hold them to it
        int forgot = xyz.jupp.minecraft.town.TalkMemory.forgetOwnLinesOnce("town_roles_2026_11_30", java.util.List.of("marit", "henriette"));
        if (forgot > 0) Logger.console("town: Marit and Henriette forgot their own earlier lines in " + forgot + " talks (changed roles)");
        Logger.console("loaded " + Market.all().size() + " market items, " + Market.dailyOffers().size() + " daily offers, "
                + Bauamt.templates().size() + " building templates, " + Bauamt.builds().size() + " builds");
        xyz.jupp.minecraft.items.LightBlocks.register();
        registerCommands();
        registerListener();
        registerTasks();
        Npcs.keepLoaded();

        JailHandler.startJailWatcherTask();
        // the API for other plugins (the casino), last: they get it from their own onEnable on
        EconomyApi.register(this);
    }

    // Running async workers (e.g. a money transfer between withdraw and credit) are not interrupted by Bukkit,
    // so the client is only closed once they are done (bounded, Paper itself waits 5 s for them after onDisable).
    @Override
    public void onDisable() {
        // the judge in office gets the own inventory back before the server saves the players
        xyz.jupp.minecraft.jail.Judge.shutdown();
        // a running performance measurement ends without a report (its recording is deleted)
        PerfSession.abort();
        // the restart timer's bar goes with the plugin, so do the End's countdown and the dragon's bar
        Reboot.shutdown();
        xyz.jupp.minecraft.end.EndOpening.shutdown();
        getServer().getScheduler().cancelTasks(this);
        // the deputies leave with KPubMC (PvpBot is still enabled: it loads first, so it is disabled after us)
        Deputies.shutdown();
        // the admins' marks of the town's spots are entities: they go with the plugin
        xyz.jupp.minecraft.town.SpotMarks.shutdown();
        // so are the building plan previews
        Bauamt.shutdown();
        TownAi.shutdown();
        awaitRunningWorkers(5_000L);
        MainThread.runPending();
        WarpView.refundPending();
        Vault.shutdown();
        // the dragon fights are written before the database closes
        xyz.jupp.minecraft.end.DragonFight.shutdown();
        xyz.jupp.minecraft.end.DragonEgg.shutdown();
        Database.close();
    }

    private void awaitRunningWorkers(long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (hasRunningWorkers() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private boolean hasRunningWorkers() {
        for (BukkitWorker worker : getServer().getScheduler().getActiveWorkers()) {
            if (worker.getOwner() == this && worker.getThread() != Thread.currentThread()) return true;
        }
        return false;
    }


    // Getter
    public static Main getInstance() {return instance;}

    public static int getTeamLevelMultiple() {return teamLevelMultiple;}

    public static String getTeamName() {return teamName;}
    public static String getChatPrefix() {return chatPrefix;}
    public static String getCurrencyName() {return currencyName;}
    public static String getShopVillagerName() {return shopVillagerName;}
    public static String getJewelerVillagerName() {return jewelerVillagerName;}
    public static String getFinanceVillagerFredName() {return financeVillagerFredName;}
    public static String getTeamPointsDealerVillagerName() {return teamPointsDealerVillagerName;}
    public static String getBlackMarketDealerVillagerName() {return blackMarketDealerVillagerName;}
    public static String getBauamtVillagerName() {return bauamtVillagerName;}
    public static String getSheriffVillagerName() {return sheriffVillagerName;}
    public static String getCurrencyName(int amount)  {return String.format("§a%d %s", amount, currencyName);}

    // Getter for jail
    public static String getInJailPrefix() {
        return inJailPrefix;
    }
    public static String getIsWantedPrefix() {
        return isWantedPrefix;
    }


}
