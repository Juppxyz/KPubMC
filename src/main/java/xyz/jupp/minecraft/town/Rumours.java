package xyz.jupp.minecraft.town;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.economy.Taxes;
import xyz.jupp.minecraft.inventory.MainThread;
import xyz.jupp.minecraft.utils.BlackMarketHandler;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Fritzi's Extrablatt, an Easter egg: for a few Schilling the newspaper girl tells one rumour. Most are true and come
 * from the server's own data (a team that was just founded, who has many points, who is rich, who is wanted, whether
 * Morpheus is in town). Some are lies: the very same sentence about someone for whom it is not true ("sie darf auch
 * mal lügen", the owner). And some are plain gossip about the town. She never says which it was.
 * <p>
 * No language model: the sentences are fixed ({@code town/rumors.json}), only the names are filled in. The fee goes
 * to the treasury like every other fee. The facts are read on a worker and kept for a few minutes; nothing here
 * waits on the main thread.
 */
public final class Rumours {

    private Rumours() {}

    public static final int PRICE = 10;
    /** The resident who sells it. */
    public static final String SELLER = "fritzi";

    private static final double RANGE = 8;
    private static final long GAP_MILLIS = 3_000;
    private static final long FACTS_MILLIS = 5 * 60_000L;
    // of a hundred Extrablätter: gossip; and of the others: lies
    private static final int GOSSIP_PERCENT = 15;
    private static final int LIE_PERCENT = 33;
    // who was not seen for this long is no news any more
    private static final int ACTIVE_DAYS = 14;
    // what counts as news, so that "ziemlich viel" means something
    private static final long NEW_TEAM_MILLIS = 3 * 86_400_000L;
    private static final long NEW_PLAYER_MILLIS = 2 * 86_400_000L;
    private static final long OLD_PLAYER_MILLIS = 14 * 86_400_000L;
    private static final int RICH_FROM = 1_000;
    private static final int DEATHS_FROM = 3;
    private static final int BIG_TEAM_FROM = 3;
    // five chunks' worth of team points
    private static final int POINTS_FROM = 1_000;
    // not the same story again within this many
    private static final int REMEMBERED = 6;

    private enum Sort { TRUE, LIE, GOSSIP }

    private record Team(String id, String name, int points, int members, long created) {}

    private record Person(UUID uuid, int money, int deaths, boolean wanted, long created) {}

    private record Facts(long read, List<Team> teams, List<Person> people) {}

    /** One thing she could tell: the sentences of {@code kind} about {@code subject} (a team's name, or a player). */
    private record Story(String kind, @Nullable String team, @Nullable UUID person, Sort sort) {

        String key() {
            return kind + "/" + (team != null ? team : person);
        }
    }

    private record Told(String text, String key, Sort sort) {}

    /** One player at her stand: flags are the main thread's, the stories are read on a worker. */
    private static final class Buyer {
        final Deque<String> recent = new ConcurrentLinkedDeque<>();
        boolean busy;
        long next;
    }

    private static final Map<UUID, Buyer> BUYERS = new ConcurrentHashMap<>();
    private static volatile @Nullable Facts facts;

    /** On quit. */
    public static void forget(@NotNull UUID player) {
        BUYERS.remove(player);
    }


    /* buying (main thread) */

    /** {@code /extrablatt}: the player buys one rumour, if they stand at Fritzi's. The answer arrives a moment later. */
    public static void buy(@NotNull Player player) {
        Resident seller = Resident.byId(SELLER);
        Villager villager = seller == null ? null : TownNpcs.find(seller);
        if (villager == null || villager.getWorld() != player.getWorld()
                || villager.getLocation().distanceSquared(player.getLocation()) > RANGE * RANGE) {
            player.sendMessage(Main.getChatPrefix() + "§fEin Extrablatt gibt es nur bei Fritzi in der Stadt. §7Stell dich zu ihr.");
            return;
        }
        UUID uuid = player.getUniqueId();
        Buyer buyer = BUYERS.computeIfAbsent(uuid, key -> new Buyer());
        if (buyer.busy || System.currentTimeMillis() < buyer.next) return;
        buyer.busy = true;
        Set<UUID> hidden = hidden();
        boolean morpheus = BlackMarketHandler.isOpen();
        String team = teamOf(player);
        try {
            Tasks.async(() -> {
                Sale sale = sell(uuid, team, buyer.recent, hidden, morpheus);
                boolean scheduled = MainThread.run(() -> {
                    buyer.busy = false;
                    buyer.next = System.currentTimeMillis() + GAP_MILLIS;
                    Player online = Bukkit.getPlayer(uuid);
                    if (online != null) {
                        hand(online, seller, sale);
                    } else if (sale.paid()) {
                        // gone before she could tell it: nothing was sold
                        Tasks.asyncOrNow(() -> refund(uuid));
                    }
                });
                // the server stops before she could tell it: the fee back (this worker still runs, the database is open)
                if (!scheduled && sale.paid()) refund(uuid);
            });
        } catch (RuntimeException e) {
            // the plugin is stopping: no worker any more
            buyer.busy = false;
        }
    }

    // the buyer's own team is no news to them: they know its numbers, a lie about it would give itself away (main thread)
    private static @Nullable String teamOf(Player player) {
        return CacheHandler.getInstance().getPlayerInCache(player).getTeamID();
    }

    // admins are no news: their accounts and deaths are tests (main thread: the operator list is the server's)
    private static Set<UUID> hidden() {
        Set<UUID> hidden = new HashSet<>();
        for (OfflinePlayer operator : Bukkit.getOperators()) hidden.add(operator.getUniqueId());
        return hidden;
    }

    private static void hand(Player player, Resident seller, Sale sale) {
        Component line = Talk.line(seller, sale.text());
        if (sale.paid()) {
            line = line.append(Component.text(" [noch eins · " + PRICE + " Schilling]", NamedTextColor.GOLD)
                    .clickEvent(ClickEvent.runCommand("/extrablatt"))
                    .hoverEvent(HoverEvent.showText(Component.text("Noch ein Extrablatt kaufen. Woher Fritzi das alles hat, bleibt ihr Geheimnis."))));
        }
        player.sendMessage(line);
        Talk.sound(player, seller, sale.paid() ? Sound.ENTITY_VILLAGER_YES : Sound.ENTITY_VILLAGER_NO);
    }

    /** The button under her words (Talk.deliver). */
    static Component button() {
        return Component.text(" [Extrablatt · " + PRICE + " Schilling]", NamedTextColor.GOLD)
                .clickEvent(ClickEvent.runCommand("/extrablatt"))
                .hoverEvent(HoverEvent.showText(Component.text("Fritzi flüstert dir zu, was ihr zu Ohren gekommen ist, für " + PRICE + " Schilling vom Konto. Von wem sie es hat, behält sie für sich.")));
    }


    /* selling (worker thread) */

    private record Sale(String text, boolean paid) {}

    private static Sale sell(UUID buyer, @Nullable String team, Deque<String> recent, Set<UUID> hidden, boolean morpheus) {
        TownTexts.Rumours texts = TownTexts.rumours();
        try {
            if (!Taxes.payFee(buyer, PRICE)) return new Sale(any(texts.broke(), "Zehn Schilling auf dem Konto, sonst gibt es kein Extrablatt."), false);
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().warn("Extrablatt: the fee of {} could not be booked: {}", buyer, e.toString());
            return new Sale("Warte, mir sind die Blätter runtergefallen. Komm gleich noch mal.", false);
        }
        try {
            Told told = tell(buyer, team, recent, hidden, morpheus, texts);
            if (told != null) {
                recent.addLast(told.key());
                while (recent.size() > REMEMBERED) recent.pollFirst();
                return new Sale(told.text(), true);
            }
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().warn("Extrablatt for {} failed: {}", buyer, e.toString());
        }
        // nothing to tell: the money goes back
        refund(buyer);
        return new Sale(any(texts.nothing(), "Heute weiß ich nichts Neues. Hier, dein Geld zurück."), false);
    }

    private static void refund(UUID buyer) {
        try {
            Taxes.refundFee(buyer, PRICE);
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().warn("Extrablatt: {} Schilling of {} could not be given back: {}", PRICE, buyer, e.toString());
        }
    }

    // one rumour: gossip now and then, otherwise news, true or not; whatever is not to be had falls back to the next
    private static @Nullable Told tell(UUID buyer, @Nullable String team, Collection<String> recent, Set<UUID> hidden, boolean morpheus,
                                       TownTexts.Rumours texts) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        Told told = null;
        if (random.nextInt(100) >= GOSSIP_PERCENT) {
            Facts known = facts();
            boolean lie = random.nextInt(100) < LIE_PERCENT;
            told = news(lie ? Sort.LIE : Sort.TRUE, known, buyer, team, recent, hidden, morpheus, texts);
            // a lie with nothing to tell may become the truth, but the truth never becomes a lie: on a young server with
            // hardly anything true to tell she would otherwise lie in almost every Extrablatt (gossip instead)
            if (told == null && lie) told = news(Sort.TRUE, known, buyer, team, recent, hidden, morpheus, texts);
        }
        if (told == null) told = gossip(recent, texts);
        if (told == null) {
            // only gossip she told a moment ago is left: better again than nothing
            told = gossip(List.of(), texts);
        }
        return told;
    }

    private static @Nullable Told gossip(Collection<String> recent, TownTexts.Rumours texts) {
        List<String> lines = new ArrayList<>();
        for (String line : Talk.present(texts.gossip())) {
            if (!recent.contains("gossip/" + line)) lines.add(line);
        }
        if (lines.isEmpty()) return null;
        String line = lines.get(ThreadLocalRandom.current().nextInt(lines.size()));
        return new Told(line, "gossip/" + line, Sort.GOSSIP);
    }

    // a piece of news of that sort: first a kind that has something to tell, then one of its subjects
    private static @Nullable Told news(Sort sort, Facts known, UUID buyer, @Nullable String team, Collection<String> recent, Set<UUID> hidden,
                                       boolean morpheus, TownTexts.Rumours texts) {
        Map<String, List<Story>> byKind = new java.util.LinkedHashMap<>();
        for (Story story : stories(sort, known, buyer, team, hidden, morpheus, texts)) {
            if (recent.contains(story.key()) || texts.kinds().getOrDefault(story.kind(), List.of()).isEmpty()) continue;
            byKind.computeIfAbsent(story.kind(), kind -> new ArrayList<>()).add(story);
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        List<String> kinds = new ArrayList<>(byKind.keySet());
        // a player whose name the server does not know is no story: try the next one, a few times
        for (int tries = 0; tries < 6 && !kinds.isEmpty(); tries++) {
            String kind = kinds.get(random.nextInt(kinds.size()));
            List<Story> candidates = byKind.get(kind);
            Story story = candidates.remove(random.nextInt(candidates.size()));
            if (candidates.isEmpty()) kinds.remove(kind);
            String subject = story.team();
            if (story.kind().equals("wanted") && !stillWanted(story.person())) continue;
            if (story.person() != null) {
                subject = Bukkit.getOfflinePlayer(story.person()).getName();
                if (subject == null) continue;
            }
            List<String> sentences = texts.kinds().get(kind);
            String sentence = sentences.get(random.nextInt(sentences.size()));
            String text = sentence.replace("{team}", subject == null ? "" : subject).replace("{player}", subject == null ? "" : subject)
                    .replace("{when}", xyz.jupp.minecraft.end.EndOpening.whenWords());
            if (text.contains("{where}")) {
                String where = xyz.jupp.minecraft.end.DragonEgg.rumour(sort == Sort.LIE);
                if (where == null) continue;
                text = text.replace("{where}", where);
            }
            return new Told(Talk.clean(text, 240), story.key(), sort);
        }
        return null;
    }

    // blocking: whether the player is wanted right now (the facts are read every few minutes; a lie would send hunters)
    private static boolean stillWanted(UUID player) {
        Boolean wanted = Database.queryOne("SELECT is_wanted AND NOT jail AND (jail_end = 0 OR jail_end > ?) FROM players WHERE uuid = ?",
                row -> row.getBoolean(1), System.currentTimeMillis(), player);
        return wanted != null && wanted;
    }

    // everything of that sort she could tell right now (without the buyer themself, their team and the admins)
    private static List<Story> stories(Sort sort, Facts known, UUID buyer, @Nullable String own, Set<UUID> hidden, boolean morpheus,
                                       TownTexts.Rumours texts) {
        boolean truth = sort == Sort.TRUE;
        long now = System.currentTimeMillis();
        List<Story> stories = new ArrayList<>();

        // Morpheus: where he really is, or the opposite. Whether she lies about him is settled once per buyer and hour, not
        // per purchase: otherwise one buyer hears "he has wares" and "he has nothing" seconds apart
        long mixed = (buyer.getMostSignificantBits() ^ buyer.getLeastSignificantBits()) + (now / 3_600_000L) * 0x9E3779B97F4A7C15L;
        mixed = (mixed ^ (mixed >>> 33)) * 0xff51afd7ed558ccdL;
        boolean liesAboutMorpheus = Math.floorMod(mixed ^ (mixed >>> 33), 100L) < LIE_PERCENT;
        if (liesAboutMorpheus != truth) stories.add(new Story(morpheus == truth ? "morpheus_here" : "morpheus_away", "", null, sort));
        // the End opens soon: only ever the truth, a wrong time would send people to a locked portal; the reward is only
        // named while it is offered (the admins' switch can hold it back)
        if (truth && xyz.jupp.minecraft.end.EndOpening.soon()) {
            stories.add(new Story(xyz.jupp.minecraft.end.DragonReward.offered() ? "end_soon_reward" : "end_soon", "", null, sort));
        }
        // the dragon egg: roughly where it is, between the noon news; a lie puts it somewhere else
        if (xyz.jupp.minecraft.end.DragonEgg.rumour(false) != null) stories.add(new Story("egg_where", "", null, sort));

        List<Team> teams = known.teams();
        Set<String> names = new HashSet<>();
        for (Team team : teams) names.add(team.name().toLowerCase(java.util.Locale.ROOT));
        if (truth) {
            for (Team team : teams) {
                if (now - team.created() < NEW_TEAM_MILLIS && !team.id().equals(own)) stories.add(new Story("team_new", team.name(), null, sort));
            }
        } else {
            // a team nobody ever founded
            for (String invented : texts.inventedTeams()) {
                if (!names.contains(invented.toLowerCase(java.util.Locale.ROOT))) stories.add(new Story("team_new", invented, null, sort));
            }
        }
        /*
         * "More than most" has to be true when it is told as the truth and false when it is a lie, also with few
         * teams or players and with ties: the truth is one of the first few, above a floor and strictly above the one
         * in the middle of the list; a lie is from the lower half and below the floor. Who is in between is no story.
         */
        List<Team> byPoints = teams.stream().sorted(Comparator.comparingInt(Team::points).reversed()).toList();
        for (int i = 0; i < byPoints.size(); i++) {
            Team team = byPoints.get(i);
            boolean top = i < 3 && team.points() >= POINTS_FROM && team.points() > byPoints.get(byPoints.size() / 2).points();
            boolean low = i >= Math.max(3, byPoints.size() / 2) && team.points() < POINTS_FROM;
            if ((truth ? top : low) && !team.id().equals(own)) stories.add(new Story("team_points", team.name(), null, sort));
        }
        List<Team> bySize = teams.stream().sorted(Comparator.comparingInt(Team::members).reversed()).toList();
        for (int i = 0; i < bySize.size(); i++) {
            Team team = bySize.get(i);
            boolean top = i < 2 && team.members() >= BIG_TEAM_FROM && team.members() > bySize.get(bySize.size() / 2).members();
            boolean low = i >= Math.max(2, bySize.size() / 2) && team.members() < BIG_TEAM_FROM;
            if ((truth ? top : low) && !team.id().equals(own)) stories.add(new Story("team_big", team.name(), null, sort));
        }

        List<Person> people = new ArrayList<>();
        for (Person person : known.people()) {
            if (!person.uuid().equals(buyer) && !hidden.contains(person.uuid()) && !PermissionsUtil.isAdmin(person.uuid())) people.add(person);
        }
        List<Person> byMoney = people.stream().sorted(Comparator.comparingInt(Person::money).reversed()).toList();
        for (int i = 0; i < byMoney.size(); i++) {
            Person person = byMoney.get(i);
            boolean top = i < 3 && person.money() >= RICH_FROM && person.money() > byMoney.get(byMoney.size() / 2).money();
            boolean low = i >= Math.max(5, byMoney.size() / 2) && person.money() < RICH_FROM;
            if (truth ? top : low) stories.add(new Story("rich", null, person.uuid(), sort));
        }
        List<Person> byDeaths = people.stream().sorted(Comparator.comparingInt(Person::deaths).reversed()).toList();
        for (int i = 0; i < byDeaths.size(); i++) {
            Person person = byDeaths.get(i);
            boolean top = i < 3 && person.deaths() >= DEATHS_FROM && person.deaths() > byDeaths.get(byDeaths.size() / 2).deaths();
            boolean low = i >= Math.max(5, byDeaths.size() / 2) && person.deaths() < DEATHS_FROM;
            if (truth ? top : low) stories.add(new Story("deaths", null, person.uuid(), sort));
        }
        // "new here" is only news next to people who are not: the truth is someone who came more than two days after the one
        // in the middle of the list (in a season's first days everybody is new, the players table starts empty)
        long[] joined = people.stream().mapToLong(Person::created).sorted().toArray();
        long middle = joined.length == 0 ? now : joined[joined.length / 2];
        for (Person person : people) {
            // who is wanted is only told when it is true: a lie would send hunters after someone who has done nothing
            if (truth && person.wanted()) stories.add(new Story("wanted", null, person.uuid(), sort));
            long here = now - person.created();
            boolean fresh = here < NEW_PLAYER_MILLIS && person.created() - middle > NEW_PLAYER_MILLIS;
            if (truth ? fresh : here > OLD_PLAYER_MILLIS) stories.add(new Story("newcomer", null, person.uuid(), sort));
        }
        return stories;
    }

    // the server's facts, read anew every few minutes (blocking)
    private static Facts facts() {
        Facts known = facts;
        long now = System.currentTimeMillis();
        if (known != null && now - known.read() < FACTS_MILLIS) return known;
        // teams of one under a title (Söldner, Händler, Vagabund) are no teams to talk about
        List<Team> teams = Database.query("""
                SELECT t.team_id, t.name, t.points, (SELECT COUNT(*) FROM team_members m WHERE m.team_id = t.team_id), t.created_at
                FROM teams t WHERE t.title IS NULL""",
                row -> new Team(row.getString(1), row.getString(2), row.getInt(3), row.getInt(4), row.getTimestamp(5).getTime()));
        List<Person> people = Database.query("""
                SELECT uuid, money, deaths, is_wanted AND NOT jail AND (jail_end = 0 OR jail_end > ?), created_at
                FROM players WHERE last_seen >= now() - make_interval(days => ?) ORDER BY last_seen DESC LIMIT 300""",
                row -> new Person(row.getObject(1, UUID.class), row.getInt(2), row.getInt(3), row.getBoolean(4), row.getTimestamp(5).getTime()),
                now, ACTIVE_DAYS);
        known = new Facts(now, List.copyOf(teams), List.copyOf(people));
        facts = known;
        return known;
    }

    private static String any(List<String> lines, String fallback) {
        return lines.isEmpty() ? fallback : lines.get(ThreadLocalRandom.current().nextInt(lines.size()));
    }


    /* for the admins */

    /** {@code /dorf extrablatt}: a few rumours as she would tell them now, with what they are. Costs nothing. */
    public static void preview(@NotNull CommandSender sender, int count) {
        Set<UUID> hidden = hidden();
        boolean morpheus = BlackMarketHandler.isOpen();
        UUID self = sender instanceof Player player ? player.getUniqueId() : new UUID(0, 0);
        String team = sender instanceof Player player ? teamOf(player) : null;
        Tasks.async(() -> {
            List<String> report = new ArrayList<>();
            List<String> told = new ArrayList<>();
            try {
                TownTexts.Rumours texts = TownTexts.rumours();
                for (int i = 0; i < count; i++) {
                    Told one = tell(self, team, told, hidden, morpheus, texts);
                    if (one == null) break;
                    told.add(one.key());
                    report.add((one.sort() == Sort.TRUE ? "§a(wahr) " : one.sort() == Sort.LIE ? "§c(gelogen) " : "§7(Klatsch) ") + "§f" + one.text());
                }
                Facts known = facts;
                report.add("§7Grundlage: " + (known == null ? 0 : known.teams().size()) + " Teams, " + (known == null ? 0 : known.people().size())
                        + " Spieler der letzten " + ACTIVE_DAYS + " Tage; Morpheus " + (morpheus ? "ist da" : "ist nicht da") + ".");
                if (report.size() == 1) report.addFirst("§7Sie hätte gerade nichts zu erzählen.");
            } catch (RuntimeException e) {
                report.add("§cDas ging nicht: " + e);
            }
            MainThread.run(() -> report.forEach(line -> sender.sendMessage(Main.getChatPrefix() + line)));
        });
    }

}
