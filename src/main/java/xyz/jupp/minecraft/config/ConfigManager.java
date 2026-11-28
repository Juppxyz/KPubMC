package xyz.jupp.minecraft.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.economy.TaxBracket;
import xyz.jupp.minecraft.economy.TaxClass;
import xyz.jupp.minecraft.utils.Logger;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class ConfigManager {
    private ConfigManager() {}

    private static JsonObject config;
    private final Path configPath = Paths.get("").toAbsolutePath().resolve("plugins/kpub/config.json");

    // config settings (read from async tasks, therefore volatile)
    private static volatile String serverMOTD = "";
    // base rates per tax class (the economy factor scales them); immutable map, replaced as a whole on reload
    private static volatile Map<TaxClass, Double> taxClassRates = defaultTaxClassRates(null);
    private static volatile float deathTax = 0.0f;
    private static volatile String databaseUrl = "";
    // market
    private static volatile int dailyOfferCount = 7;
    private static volatile double dailyDiscount = 0.15;
    private static volatile double demandHalfLifeHours = 6.0;
    // economy automatic and AI review
    private static volatile double economyFactorMin = 0.7;
    private static volatile double economyFactorMax = 1.3;
    private static volatile double economyTargetGrowth = 0.02;
    private static volatile int treasuryTargetPerPlayer = 20_000;
    // the treasury's money at the start of a season (booked once when the ledger is empty), 0: none
    private static volatile int treasuryStartCapital = 25_000;
    // the casino till's money at the start of a season (Casino, booked once when the till is empty), 0: none
    private static volatile int casinoStartCapital = 100_000;
    // the most cash one player may take out of the casino till in 24 hours, net (wins minus bets), 0: no limit
    private static volatile int casinoDailyPayoutLimit = 5_000;
    // taxes on cash at Basil (withdrawing, paying in), times the daily tax factor
    private static volatile double cashWithdrawTax = 0.10;
    private static volatile double cashDepositTax = 0.05;
    private static volatile boolean aiReview = true;
    private static volatile String openAiModel = "gpt-5-mini";
    private static volatile String openAiApiKey = "";
    // the villagers' smalltalk (town/TownAi): off without a key; provider "anthropic" or "openai"
    private static volatile boolean npcAi = true;
    private static volatile String npcAiProvider = "anthropic";
    private static volatile String anthropicApiKey = "";
    private static volatile String anthropicModel = "claude-haiku-5-5";
    private static volatile String npcOpenAiModel = "gpt-6-luna";
    private static volatile String npcOpenAiReasoning = "none";
    // another endpoint than the provider's own (a proxy, a test server), empty: the provider's
    private static volatile String npcAiBaseUrl = "";
    // the most the smalltalk may cost in a month (euros, counted one to one from dollars); then fixed lines only
    private static volatile double npcAiMonthlyBudget = 40.0;
    // dollars per million tokens of the chosen model (Claude Haiku 5.5 and gpt-6-luna: 0.10 in, 0.50 out)
    private static volatile double npcAiPriceInput = 0.10;
    private static volatile double npcAiPriceOutput = 0.50;
    // answers of the model one player gets per day, then fixed lines
    private static volatile int npcAiPerPlayerDaily = 60;
    // the villagers of the town turn their head to a player standing in front of them
    private static volatile boolean npcLookAt = true;
    private static volatile LocalDateTime endUnlock = null;
    private static volatile LocalDateTime netherUnlock = null;
    // progressive nether transfer tax, sorted by 'from'; immutable list, replaced as a whole on reload
    // (small enough that moving money away first is not worth the effort: up to 1.000 free, then 5 %, from 20.000 10 %)
    private static final List<TaxBracket> DEFAULT_NETHER_BRACKETS = List.of(
            new TaxBracket(0, 0.0), new TaxBracket(1_000, 0.05), new TaxBracket(20_000, 0.10));
    private static volatile List<TaxBracket> netherTransferTaxBrackets = DEFAULT_NETHER_BRACKETS;
    private static volatile DntLootRules dntLootRules = DntLootRules.DEFAULT;

    // singleton pattern
    private static final ConfigManager instance = new ConfigManager();
    public static ConfigManager getManager() {
        return instance;
    }

    public boolean loadConfig() {
        Logger.console("load config ..");
        if (Files.exists(configPath)) {
            JsonObject loadedConfig = readConfigFile();
            if (loadedConfig == null) {
                Logger.console("failed parsing config");
                return false;
            }
            config = loadedConfig;

            serverMOTD = getServerMOTD();
            Bukkit.getServer().setMotd(serverMOTD);

            taxClassRates = parseTaxClasses(config.get("taxClasses"), optNumber(config, "tradeTax"));
            deathTax = (float) optDouble(config, "deathTax", 0.0);
            databaseUrl = optString(config, "databaseUrl", "");
            dailyOfferCount = Math.max(0, optInt(config, "dailyOffers", 7));
            dailyDiscount = Math.min(0.9, Math.max(0.0, optDouble(config, "dailyDiscount", 0.15)));
            demandHalfLifeHours = Math.max(0.1, optDouble(config, "demandHalfLifeHours", 6.0));
            economyFactorMin = Math.max(0.1, optDouble(config, "economyFactorMin", 0.7));
            economyFactorMax = Math.max(economyFactorMin, optDouble(config, "economyFactorMax", 1.3));
            economyTargetGrowth = optDouble(config, "economyTargetGrowth", 0.02);
            treasuryTargetPerPlayer = Math.max(0, optInt(config, "treasuryTargetPerPlayer", 20_000));
            treasuryStartCapital = Math.max(0, optInt(config, "treasuryStartCapital", 25_000));
            casinoStartCapital = Math.max(0, optInt(config, "casinoStartCapital", 100_000));
            casinoDailyPayoutLimit = Math.max(0, optInt(config, "casinoDailyPayoutLimit", 5_000));
            cashWithdrawTax = Math.max(0, Math.min(0.5, optDouble(config, "cashWithdrawTax", 0.10)));
            cashDepositTax = Math.max(0, Math.min(0.5, optDouble(config, "cashDepositTax", 0.05)));
            aiReview = !"false".equalsIgnoreCase(optString(config, "aiReview", "true"));
            openAiModel = optString(config, "openAiModel", "gpt-5-mini");
            openAiApiKey = optString(config, "openAiApiKey", "").trim();
            npcAi = !"false".equalsIgnoreCase(optString(config, "npcAi", "true"));
            npcAiProvider = optString(config, "npcAiProvider", "anthropic").trim().toLowerCase(Locale.ROOT);
            anthropicApiKey = optString(config, "anthropicApiKey", "").trim();
            anthropicModel = optString(config, "anthropicModel", "claude-haiku-5-5").trim();
            npcOpenAiModel = optString(config, "npcOpenAiModel", "gpt-6-luna").trim();
            npcOpenAiReasoning = optString(config, "npcOpenAiReasoning", "none").trim();
            npcAiBaseUrl = optString(config, "npcAiBaseUrl", "").trim();
            npcAiMonthlyBudget = Math.max(0, optDouble(config, "npcAiMonthlyBudget", 40.0));
            npcAiPriceInput = Math.max(0, optDouble(config, "npcAiPriceInput", 0.10));
            npcAiPriceOutput = Math.max(0, optDouble(config, "npcAiPriceOutput", 0.50));
            npcAiPerPlayerDaily = Math.max(0, optInt(config, "npcAiPerPlayerDaily", 60));
            npcLookAt = !"false".equalsIgnoreCase(optString(config, "npcLookAt", "true"));
            endUnlock = parseDateTime(optString(config, "endUnlock", ""), "endUnlock");
            netherUnlock = parseDateTime(optString(config, "netherUnlock", ""), "netherUnlock");
            netherTransferTaxBrackets = parseBrackets(config.get("netherTransferTaxBrackets"));
            dntLootRules = parseDntLoot(config.get("dntLoot"));

            Logger.console("loaded config successfully");
            return true;
        }
        Logger.console("failed loading config");
        return false;
    }

    public void updateConfig() {
        Logger.console("update config..");
        loadConfig();
        Logger.console("updated config.");
    }

    private JsonObject readConfigFile() {
        try {
            // line breaks are dropped like the former line-by-line reader did
            String content = new String(Files.readAllBytes(configPath), StandardCharsets.UTF_8)
                    .replace("\r", "")
                    .replace("\n", "");
            JsonElement element = JsonParser.parseString(content);
            if (element.isJsonObject()) {
                return element.getAsJsonObject();
            }
            Main.getInstance().getSLF4JLogger().error("{} does not contain a JSON object", configPath);
        } catch (IOException | JsonParseException e) {
            Main.getInstance().getSLF4JLogger().error("Could not read {}", configPath, e);
        }
        return null;
    }

    // Once set, the MOTD is kept until the next restart (a reload does not change it).
    public String getServerMOTD() {
        if (serverMOTD.isEmpty() && config != null) {
            serverMOTD = optString(config, "serverMOTD", "").replace("&", "§");
        }
        return serverMOTD;
    }

    public double getTaxClassRate(TaxClass taxClass) { return taxClassRates.get(taxClass); }
    public float getDeathTax() { return deathTax; }
    public String getDatabaseUrl() { return databaseUrl; }
    public int getDailyOfferCount() { return dailyOfferCount; }
    public double getDailyDiscount() { return dailyDiscount; }
    public double getDemandHalfLifeHours() { return demandHalfLifeHours; }
    public List<TaxBracket> getNetherTransferTaxBrackets() { return netherTransferTaxBrackets; }
    public double getEconomyFactorMin() { return economyFactorMin; }
    public double getEconomyFactorMax() { return economyFactorMax; }
    public double getEconomyTargetGrowth() { return economyTargetGrowth; }
    public int getTreasuryTargetPerPlayer() { return treasuryTargetPerPlayer; }
    public int getTreasuryStartCapital() { return treasuryStartCapital; }
    public int getCasinoStartCapital() { return casinoStartCapital; }
    public int getCasinoDailyPayoutLimit() { return casinoDailyPayoutLimit; }
    public double getCashWithdrawTax() { return cashWithdrawTax; }
    public double getCashDepositTax() { return cashDepositTax; }
    public boolean isAiReview() { return aiReview; }
    public String getOpenAiModel() { return openAiModel; }
    public String getOpenAiApiKey() { return openAiApiKey; }
    public boolean isNpcAi() { return npcAi; }
    public String getNpcAiProvider() { return npcAiProvider; }
    public String getAnthropicApiKey() { return anthropicApiKey; }
    public String getAnthropicModel() { return anthropicModel; }
    public String getNpcOpenAiModel() { return npcOpenAiModel; }
    public String getNpcOpenAiReasoning() { return npcOpenAiReasoning; }
    public String getNpcAiBaseUrl() { return npcAiBaseUrl; }
    public double getNpcAiMonthlyBudget() { return npcAiMonthlyBudget; }
    public double getNpcAiPriceInput() { return npcAiPriceInput; }
    public double getNpcAiPriceOutput() { return npcAiPriceOutput; }
    public int getNpcAiPerPlayerDaily() { return npcAiPerPlayerDaily; }
    public boolean isNpcLookAt() { return npcLookAt; }
    public LocalDateTime getEndUnlock() { return endUnlock; }
    public LocalDateTime getNetherUnlock() { return netherUnlock; }
    public DntLootRules getDntLootRules() { return dntLootRules; }

    // "2026-10-10T16:00" or "2026-10-10"; empty or invalid -> null
    private static LocalDateTime parseDateTime(String value, String key) {
        if (value == null || value.isBlank()) return null;
        try {
            return value.contains("T") ? LocalDateTime.parse(value.trim()) : LocalDate.parse(value.trim()).atStartOfDay();
        } catch (DateTimeParseException e) {
            Main.getInstance().getSLF4JLogger().warn("Invalid {} '{}', that dimension stays open", key, value);
            return null;
        }
    }

    // {"BASIC": 0.10, "STANDARD": 0.20, "LUXURY": 0.35}; missing classes keep their default,
    // an old flat "tradeTax" becomes the standard rate
    private static Map<TaxClass, Double> parseTaxClasses(JsonElement element, Number legacyTradeTax) {
        Map<TaxClass, Double> rates = defaultTaxClassRates(legacyTradeTax);
        if (element != null && element.isJsonObject()) {
            for (TaxClass taxClass : TaxClass.values()) {
                double rate = optDouble(element.getAsJsonObject(), taxClass.name(), -1);
                if (rate >= 0 && rate <= 0.9) rates.put(taxClass, rate);
            }
        }
        return Map.copyOf(rates);
    }

    private static Map<TaxClass, Double> defaultTaxClassRates(Number legacyTradeTax) {
        Map<TaxClass, Double> rates = new EnumMap<>(TaxClass.class);
        for (TaxClass taxClass : TaxClass.values()) rates.put(taxClass, taxClass.defaultRate());
        if (legacyTradeTax != null) rates.put(TaxClass.STANDARD, legacyTradeTax.doubleValue());
        return rates;
    }

    // [{"from": 0, "rate": 0.0}, {"from": 500, "rate": 0.5}, ...]; missing or broken -> the default brackets
    private static List<TaxBracket> parseBrackets(JsonElement element) {
        if (element == null || !element.isJsonArray()) return DEFAULT_NETHER_BRACKETS;
        List<TaxBracket> brackets = new ArrayList<>();
        for (JsonElement entry : element.getAsJsonArray()) {
            if (!entry.isJsonObject()) continue;
            JsonObject bracket = entry.getAsJsonObject();
            double rate = optDouble(bracket, "rate", -1);
            int from = optInt(bracket, "from", -1);
            if (from < 0 || rate < 0 || rate > 1) {
                Main.getInstance().getSLF4JLogger().warn("Skipping invalid nether tax bracket {}", entry);
                continue;
            }
            brackets.add(new TaxBracket(from, rate));
        }
        if (brackets.isEmpty()) return DEFAULT_NETHER_BRACKETS;
        brackets.sort(Comparator.comparingInt(TaxBracket::from));
        return List.copyOf(brackets);
    }

    // {"enabled": true, "namespaces": ["nova_structures"], "maxPerChest": {"DIAMOND": 2, ...}, "enchantedKeepChance": 0.5};
    // missing keys keep their default, a given "maxPerChest" replaces the default caps completely
    private static DntLootRules parseDntLoot(JsonElement element) {
        DntLootRules defaults = DntLootRules.DEFAULT;
        if (element == null || !element.isJsonObject()) return defaults;
        JsonObject object = element.getAsJsonObject();

        boolean enabled = !"false".equalsIgnoreCase(optString(object, "enabled", "true"));
        double keepChance = Math.min(1.0, Math.max(0.0, optDouble(object, "enchantedKeepChance", defaults.enchantedKeepChance())));

        Set<String> namespaces = defaults.namespaces();
        JsonElement namespaceElement = object.get("namespaces");
        if (namespaceElement != null && namespaceElement.isJsonArray()) {
            Set<String> parsed = new HashSet<>();
            for (JsonElement entry : namespaceElement.getAsJsonArray()) {
                if (entry.isJsonPrimitive()) parsed.add(entry.getAsString().trim().toLowerCase(Locale.ROOT));
            }
            namespaces = Set.copyOf(parsed);
        }

        Map<Material, Integer> caps = defaults.maxPerChest();
        JsonElement capElement = object.get("maxPerChest");
        if (capElement != null && capElement.isJsonObject()) {
            JsonObject capObject = capElement.getAsJsonObject();
            Map<Material, Integer> parsed = new EnumMap<>(Material.class);
            for (String key : capObject.keySet()) {
                Material material = Material.matchMaterial(key);
                int cap = optInt(capObject, key, -1);
                if (material == null || cap < 0) {
                    Main.getInstance().getSLF4JLogger().warn("Skipping invalid dntLoot cap {}: {}", key, capObject.get(key));
                    continue;
                }
                parsed.put(material, cap);
            }
            caps = Map.copyOf(parsed);
        }
        return new DntLootRules(enabled, namespaces, caps, keepChance);
    }


    // lenient accessors with the same semantics as the former org.json opt* methods

    private static Number optNumber(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive()) return null;
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (primitive.isNumber()) return primitive.getAsNumber();
        if (primitive.isString()) {
            try {
                return new BigDecimal(primitive.getAsString().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static double optDouble(JsonObject object, String key, double defaultValue) {
        Number number = optNumber(object, key);
        return number == null ? defaultValue : number.doubleValue();
    }

    private static int optInt(JsonObject object, String key, int defaultValue) {
        Number number = optNumber(object, key);
        return number == null ? defaultValue : number.intValue();
    }

    private static String optString(JsonObject object, String key, String defaultValue) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) return defaultValue;
        return element.isJsonPrimitive() ? element.getAsString() : element.toString();
    }
}
