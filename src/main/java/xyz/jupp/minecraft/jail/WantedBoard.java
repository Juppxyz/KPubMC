package xyz.jupp.minecraft.jail;

import org.bukkit.Bukkit;
import xyz.jupp.minecraft.utils.HeadBoard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * The "Gesucht" board, set by admins with /bestrafung tafel: the players with the highest bounty on their head (wanted
 * by the state, or not wanted with money of players on it, see Bounties.targets) hang there with their head and their
 * name (see HeadBoard).
 */
public final class WantedBoard {

    private WantedBoard() {}

    public static final HeadBoard BOARD = new HeadBoard("wanted_board", "Gesucht-Tafel",
            "die " + HeadBoard.SPOTS + " höchsten Kopfgelder", null, WantedBoard::mostWanted);

    private record Wanted(UUID uuid, String name, long bounty, boolean contract, long wantedEnd) {}

    // worker: highest bounty first (the state's and the players' money together); on a tie the wanted players before
    // those with only players' money on their head, wanted until caught first, then the longest remaining time
    private static List<HeadBoard.Entry> mostWanted() {
        List<Wanted> wanted = new ArrayList<>();
        for (Bounties.Target target : Bounties.targets(HeadBoard.SPOTS)) {
            String name = Bukkit.getOfflinePlayer(target.uuid()).getName();
            wanted.add(new Wanted(target.uuid(), name == null ? "Unbekannt" : name, target.total(), target.contract(), target.jailEnd()));
        }
        wanted.sort(Comparator.comparingLong(Wanted::bounty).reversed()
                .thenComparing(Wanted::contract)
                .thenComparing(entry -> entry.wantedEnd() != 0)
                .thenComparing(Comparator.comparingLong(Wanted::wantedEnd).reversed()));
        return wanted.stream().limit(HeadBoard.SPOTS).map(entry -> new HeadBoard.Entry(entry.uuid(), entry.name(), null)).toList();
    }

}
