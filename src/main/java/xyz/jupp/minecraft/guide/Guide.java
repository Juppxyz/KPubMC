package xyz.jupp.minecraft.guide;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The rules and a short guide to the server as menu windows (Minecraft dialogs): /hilfe opens the guide, /regeln the
 * rules, each page has a way back. A button sends its page's key (kpubmc:guide/...) to the server, which shows that
 * page ({@link #onClick}); nothing is kept per player. The texts are plain on purpose: short sentences, no symbols.
 */
public final class Guide implements Listener {

    public static final String HELP = "hilfe";
    public static final String RULES = "regeln";
    private static final String COMMANDS = "befehle";
    private static final String KEY_PREFIX = "guide/";
    private static final String DISCORD_RULES = "https://discord.com/channels/628250514756468760/1312821207078273105/1312840351400333333";
    private static final int TEXT_WIDTH = 300;
    private static final int ICON_TEXT_WIDTH = 260;

    private record Page(String id, String button, String tooltip, Material icon, String text) {}

    private static final List<Page> RULE_PAGES = List.of(
            new Page("grundsatz", "Grundsatz", "Außerhalb von Teamgebieten ist alles erlaubt", Material.BOOK,
                    "Außerhalb geschützter Teamgebiete ist grundsätzlich alles erlaubt: plündern, abreißen, ausrauben. "
                            + "Immer im Rahmen des gesunden Menschenverstands.\n\n"
                            + "Was zu weit geht, entscheidet der Richter. Solange es keinen gibt, entscheiden die Admins. "
                            + "Ab Tag 3 kann ingame ein Richter gewählt werden, wenn die Mehrheit das will."),
            new Page("pvp", "PvP", "Überall erlaubt, nur kein Spawn-Camping", Material.IRON_SWORD,
                    "PvP ist überall erlaubt. Verboten ist nur Spawn-Camping: Spieler am Spawn abpassen und immer wieder töten.\n\n"
                            + "Wer im Kampf ausloggt, stirbt."),
            new Page("handel", "Handel", "Scamming ist erlaubt", Material.EMERALD,
                    "Scamming ist erlaubt. Wer ohne Absicherung handelt, trägt das Risiko. Admins erstatten nichts."),
            new Page("mods", "Mods", "Optik ja, Vorteile nein", Material.SPYGLASS,
                    "Erlaubt sind Mods für Optik und Performance (Sodium, Iris, Shader) und eine Minimap ohne Höhlenansicht "
                            + "und ohne Spieler- oder Mob-Radar.\n\n"
                            + "Verboten sind X-Ray (auch per Texture Pack), Killaura, Fly, Freecam, Auto-Clicker, Baritone und alles "
                            + "andere mit unfairem Vorteil. Dafür gibt es sofort einen Saisonbann."),
            new Page("farmen", "Farmen", "Erlaubt, aber den AFK-Kick nicht umgehen", Material.WHEAT,
                    "Farmen und Redstone sind erlaubt. Den AFK-Kick nach 30 Minuten zu umgehen ist verboten.\n\n"
                            + "Laggt eine Farm, finden wir ingame gemeinsam eine Lösung."),
            new Page("accounts", "Accounts", "Höchstens 2 pro Person", Material.PLAYER_HEAD,
                    "Höchstens 2 Accounts pro Person. Auch hier gilt: den AFK-Kick nicht umgehen."),
            new Page("bugs", "Bugs", "Melden ist Pflicht", Material.SPIDER_EYE,
                    "Bugs und Dupes müssen gemeldet werden. Wer sie ausnutzt, wird je nach Schwere bestraft."),
            new Page("chat", "Chat", "Trashtalk ja, Hetze nein", Material.OAK_SIGN,
                    "Trashtalk ist okay. Verboten sind Rassismus, Diskriminierung und alles Menschenverachtende, Drohungen "
                            + "außerhalb des Spiels, Doxxing, Werbung und Spam."),
            new Page("strafen", "Strafen", "Ingame, Bann nur im Extremfall", Material.IRON_BARS,
                    "Normalerweise wird ingame bestraft: erst eine Verwarnung, dann Gefängnis oder Steckbrief.\n\n"
                            + "Einen Bann, auf Zeit oder für die ganze Saison, gibt es nur bei extremem Ausnutzen von Bugs, bei "
                            + "extrem unethischem Verhalten gegen die Menschenwürde und bei unerlaubten Client-Mods. Für die "
                            + "gibt es sofort einen Saisonbann."));

    private static final List<Page> TOPIC_PAGES = List.of(
            new Page("teams", "Teams und Gebiete", "Gründen, Chunks sichern, Partner und Krieg", Material.WHITE_BANNER,
                    "Mit §e/team §fgründest du ein Team oder verwaltest deins. Ein Team sichert Chunks als Gebiet, das kostet "
                            + "Teampunkte. Im Gebiet legt ihr fest, ob PvP, Mobgriefing und Zugriff für Fremde erlaubt sind.\n\n"
                            + "Mit jedem Level schaltet das Team mehr frei, zum Beispiel einen Teamwarp oder Eile im eigenen Gebiet. "
                            + "Teampunkte gibt es unter anderem für Aufträge beim Nomaden und für Kopfgeld.\n\n"
                            + "Teams können Partner werden oder sich den Krieg erklären. Im Krieg ist PvP zwischen beiden überall an."),
            new Page("geld", "Geld und Bank", "Schilling, Bank, Händler, Staatskasse", Material.PAPER,
                    "Bezahlt wird mit Schilling, als Geldscheine zu 10, 100 und 1.000. Scheine sind echte Items: du kannst "
                            + "sie verlieren, und andere können sie dir abnehmen.\n\n"
                            + "Sicher liegt dein Geld bei Basil auf der Bank. Dort gibt es auch Festgeld mit Zinsen. §e/geld "
                            + "§föffnet dein Geldmenü.\n\n"
                            + "Bei den Händlern kaufst und verkaufst du Items. Steuern gehen in die Staatskasse, ihren Stand "
                            + "zeigt §e/kasse§f. Mit einer neuen Saison sind alte Scheine nichts mehr wert."),
            new Page("bauamt", "Bauamt", "Geld für Bauten nach Vorlage", Material.BRICKS,
                    "Das Bauamt bezahlt dich für Bauten nach seinen Vorlagen. Beim Bauamt nimmst du einen Auftrag an, baust "
                            + "die Vorlage irgendwo nach und holst dir dort dein Geld ab.\n\n"
                            + "Bezahlte Bauten gehören dem Staat. Wer sie beschädigt, muss dafür zahlen, sonst wird er gesucht."),
            new Page("sheriff", "Sheriff und Kopfgeld", "Gesuchte jagen, Köpfe abgeben", Material.SKELETON_SKULL,
                    "Wer Strafen oder Schulden nicht zahlt, wird gesucht. §e/wanted §fzeigt alle Gesuchten.\n\n"
                            + "Tötest du einen Gesuchten, lässt er seinen Kopf fallen. Bring ihn zum Sheriff, dann bekommst du das "
                            + "Kopfgeld und dein Team Punkte. Beim Sheriff kannst du auch selbst Geld auf einen Kopf setzen.\n\n"
                            + "Wer erwischt wird, sitzt im Gefängnis. Wer lange gesucht wird, den jagen am Spawn die Hilfssheriffs."),
            new Page("spawn", "Spawn", "Geschützt, PvP an, Meinungstafel", Material.COMPASS,
                    "§e/spawn §fbringt dich zum Spawn, §e/warp §fzeigt alle Warps. Am Spawn kann niemand bauen oder abbauen, "
                            + "PvP ist aber an.\n\n"
                            + "An der Meinungstafel darf jeder 2 Schilder aufhängen. Mit §e/umfrage §fstartest du dort deine eigene "
                            + "Ja/Nein-Umfrage. Sie läuft 3 Tage, abgestimmt wird mit Rechtsklick (Ja) und Linksklick (Nein)."),
            new Page("stadt", "Stadt und Bewohner", "Läden und Gespräche", Material.BELL,
                    "In der Stadt wohnen Bürger mit eigenen Läden. Ein Rechtsklick öffnet den Laden, Schleichen und Rechtsklick "
                            + "spricht sie an. Antworten kannst du mit §e/sag <Text>§f.\n\n"
                            + "Die Bewohner merken sich, was du ihnen erzählst. Wer oft mit ihnen redet, hört ab und zu einen Tipp."),
            new Page("kampf", "Kampf und AFK", "Kampfsperre, AFK-Kick, Arena", Material.SHIELD,
                    "Nach einem Treffer bist du kurz im Kampf: kein Teleport, keine Enderchest, und wer jetzt ausloggt, stirbt.\n\n"
                            + "Wer 30 Minuten nichts tut, wird gekickt. In der Arena behältst du beim Tod deine Items."),
            new Page("casino", "Casino", "Spielen mit Jetons", Material.GOLD_NUGGET,
                    "Im Casino spielst du mit Jetons. Die tauschst du am Wechsler gegen Schilling und wieder zurück."),
            new Page("licht", "Lichtblöcke", "Unsichtbares Licht craften und abbauen", Material.LIGHT,
                    "Lichtblöcke leuchten so hell wie Glowstone, sind aber unsichtbar. Acht Glasscheiben rund um eine "
                            + "Fackel ergeben 16 Stück, das Rezept steht im Rezeptbuch.\n\n"
                            + "Ihren Umriss siehst du nur, wenn du selbst einen Lichtblock in der Hand hältst. Dann baust du sie "
                            + "mit Linksklick ab und bekommst sie zurück.\n\n"
                            + "Wo du keine Blöcke abbauen darfst, zum Beispiel am Spawn, geht das auch mit Lichtblöcken nicht."));

    private static final Map<String, Dialog> cache = new ConcurrentHashMap<>();


    /* opening */

    /** Shows a page: HELP, RULES or the id of a page (regel/..., thema/..., befehle). */
    public static void open(@NotNull Player player, @NotNull String page) {
        Dialog dialog = page.equals(COMMANDS) ? commands(PermissionsUtil.isPlayerAdmin(player)) : cache.computeIfAbsent(page, Guide::build);
        if (dialog != null) player.showDialog(dialog);
    }

    // a button's page, in the game (not while the player is still logging in)
    @EventHandler
    public void onClick(PlayerCustomClickEvent event) {
        Key key = event.getIdentifier();
        if (!key.namespace().equals("kpubmc") || !key.value().startsWith(KEY_PREFIX)) return;
        if (!(event.getCommonConnection() instanceof PlayerGameConnection game)) return;
        Player player = game.getPlayer();
        String page = key.value().substring(KEY_PREFIX.length());
        if (Bukkit.isPrimaryThread()) open(player, page);
        else Tasks.sync(() -> open(player, page));
    }


    /* the pages */

    private static Dialog build(String page) {
        if (page.equals(HELP)) return help();
        if (page.equals(RULES)) return rules();
        for (Page rule : RULE_PAGES) if (page.equals("regel/" + rule.id())) return text(rule, RULES);
        for (Page topic : TOPIC_PAGES) if (page.equals("thema/" + topic.id())) return text(topic, HELP);
        return null;
    }

    private static Dialog help() {
        List<ActionButton> buttons = new ArrayList<>();
        buttons.add(go("Regeln", "Was erlaubt ist und was nicht", 150, RULES));
        buttons.add(go("Befehle", "Alle Befehle auf einen Blick", 150, COMMANDS));
        for (Page topic : TOPIC_PAGES) buttons.add(go(topic.button(), topic.tooltip(), 150, "thema/" + topic.id()));
        return dialog("Hilfe", List.of(message("Hier findest du die Regeln und das Wichtigste zum Server, kurz erklärt.")),
                DialogType.multiAction(buttons, close(), 2));
    }

    private static Dialog rules() {
        List<ActionButton> buttons = new ArrayList<>();
        for (Page rule : RULE_PAGES) buttons.add(go(rule.button(), rule.tooltip(), 100, "regel/" + rule.id()));
        buttons.add(go("Zurück", "Zur Hilfe", 100, HELP));
        buttons.add(ActionButton.builder(Text.of("Discord")).tooltip(Text.of("Das ganze Regelwerk im Discord")).width(100)
                .action(DialogAction.staticAction(ClickEvent.openUrl(DISCORD_RULES))).build());
        return dialog("Regeln", List.of(message("Fast alles wird ingame geregelt: mit Gefängnis, Steckbrief und Kopfgeld. "
                        + "Gebannt wird nur im Extremfall.\n\nFahr mit der Maus über ein Thema für die Kurzfassung.")),
                DialogType.multiAction(buttons, close(), 3));
    }

    private static Dialog text(Page page, String back) {
        DialogBody body = DialogBody.item(new ItemStack(page.icon())).showTooltip(false)
                .description(DialogBody.plainMessage(Text.section("§f" + page.text()), ICON_TEXT_WIDTH)).build();
        return dialog(page.button(), List.of(body),
                DialogType.confirmation(go("Zurück", null, 150, back), close()));
    }

    private static Dialog commands(boolean admin) {
        return cache.computeIfAbsent(admin ? COMMANDS + "/admin" : COMMANDS, key -> {
            StringBuilder text = new StringBuilder("""
                    §e/regeln §fdas Regelwerk
                    §e/hilfe §fdiese Hilfe
                    §e/nachrichten §fNeuigkeiten vom Server
                    §e/spawn §fzum Spawn
                    §e/warp §fdas Warp-Menü
                    §e/team §fdein Team
                    §e/einladungen §fdeine Team-Einladungen
                    §e@ <Nachricht> §fTeamchat
                    §e/geld §fdein Geldmenü
                    §e/kasse §fdie Staatskasse
                    §e/ranking §fdas Team-Ranking
                    §e/wanted §fdie Gesuchten
                    §e/umfrage §feine Umfrage an der Meinungstafel
                    §e/ei §fwo das Drachenei zuletzt war
                    §e/sag <Text> §fdem Bewohner antworten
                    §e/ec §fdeine Enderchest
                    §e/kopf <Spieler> §fden Kopf eines Spielers kaufen
                    §e/slimechunk §fist hier ein Slimechunk?
                    §e/ping [Spieler] §fdein Ping oder der eines Spielers
                    §e/spenden §ffreiwillig spenden""");
            if (admin) text.append("""


                    §cAdmin
                    §e/config §fConfig neu laden
                    §e/wirtschaft §fWirtschaft einstellen
                    §e/nachrichten §fTagesnachricht schreiben oder löschen
                    §e/dorf §fBewohner der Stadt
                    §e/ort §fSpawn, Spawnbereiche, Arena, Bauzonen, Meinungstafeln
                    §e/bauamt §fBauvorlagen
                    §e/bestrafung §fGefängnis und Fahndung
                    §e/richter §fRichter ernennen oder absetzen
                    §e/shopadmin §fKatalog und Preise
                    §e/umfrage liste §falle Umfragen mit Ergebnis
                    §e/spec §fUndercover
                    §e/inventar <Spieler> §fInventar und Endertruhe ansehen
                    §e/hover §fSchwebetext
                    §e/todestafel §fKöpfe der meisten Tode
                    §e/createshop, /createbankier, /createdealer, /createbauamt, /createsheriff §fNPCs aufstellen""");
            return dialog("Befehle", List.of(message(text.toString())),
                    DialogType.confirmation(go("Zurück", null, 150, HELP), close()));
        });
    }


    /* building blocks */

    private static Dialog dialog(String title, List<DialogBody> body, DialogType type) {
        return Dialog.create(factory -> factory.empty()
                .base(DialogBase.builder(Text.of(title)).canCloseWithEscape(true).body(body).build())
                .type(type));
    }

    private static DialogBody message(String text) {
        // section, not of: of() stops at the first line break
        return DialogBody.plainMessage(Text.section("§f" + text), TEXT_WIDTH);
    }

    private static ActionButton go(String label, String tooltip, int width, String page) {
        ActionButton.Builder button = ActionButton.builder(Text.of(label)).width(width)
                .action(DialogAction.customClick(Key.key("kpubmc", KEY_PREFIX + page), null));
        if (tooltip != null) button.tooltip(Text.of(tooltip));
        return button.build();
    }

    private static ActionButton close() {
        return ActionButton.builder(Text.of("Schließen")).width(100).build();
    }

}
