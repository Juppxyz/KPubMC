package xyz.jupp.minecraft.database;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Table bank_log: the account bookings Basil shows in the statement (cash, transfers, fixed deposits, vault), always
 * written in the transaction of the booking itself. Trades and taxes come from their own tables.
 */
public final class BankLog {

    private BankLog() {}

    public static final String DEPOSIT = "DEPOSIT";
    public static final String WITHDRAW = "WITHDRAW";
    public static final String TRANSFER_OUT = "TRANSFER_OUT";
    public static final String TRANSFER_IN = "TRANSFER_IN";
    public static final String TERM_START = "TERM_START";
    public static final String TERM_PAYOUT = "TERM_PAYOUT";
    public static final String TERM_CANCEL = "TERM_CANCEL";
    public static final String VAULT_FEE = "VAULT_FEE";
    public static final String LOAN_TAKE = "LOAN_TAKE";
    public static final String LOAN_REPAY = "LOAN_REPAY";
    public static final String LOAN_DEFAULT = "LOAN_DEFAULT";
    public static final String LOAN_APOLOGY = "LOAN_APOLOGY";
    public static final String BOND_BUY = "BOND_BUY";
    public static final String BOND_REPAY = "BOND_REPAY";
    public static final String TEAM_DEPOSIT = "TEAM_DEPOSIT";
    public static final String TEAM_WITHDRAW = "TEAM_WITHDRAW";
    // note: the name of the wanted player
    public static final String BOUNTY = "BOUNTY";
    // money put on a wanted player's head, and back when nobody caught them; note: the wanted player's uuid
    public static final String PLEDGE = "PLEDGE";
    public static final String PLEDGE_REFUND = "PLEDGE_REFUND";
    // the reward for the season's first Ender Dragon; note: "Schaden 34 %" or "Trostpreis"
    public static final String DRAGON_REWARD = "DRAGON_REWARD";
    // a purchase at a villager's counter in the spawn town, and its refund; note: the shop's key
    public static final String TOWN_BUY = "TOWN_BUY";
    public static final String TOWN_REFUND = "TOWN_REFUND";

    /**
     * SQL for the part of the account an open loan locks (borrowed amount plus its full interest): it may be spent,
     * transferred and withdrawn (owner's decision, 2026-09-29), only not put into a fixed deposit or bonds.
     * One parameter: the player.
     */
    // money of the account bound to Basil (one ? for the player): an open loan with its full interest, the unpaid
    // debt of a defaulted one (locked = principal + full interest, paid = what was taken). It cannot go into deposits,
    // bonds, cash, chest shops, Hondo, the emergency sale, the team treasury or bounties; the shop and fees stay open.
    public static final String LOAN_LOCK = "(SELECT COALESCE(SUM(CASE WHEN state = 'OPEN' THEN locked ELSE GREATEST(0, locked - paid) END), 0) "
            + "FROM bank_loans WHERE player_uuid = ? AND state IN ('OPEN', 'DEFAULTED'))";

    /** amount: change of the account, negative for money that left it. */
    public static void add(@NotNull Connection connection, @NotNull UUID player, @NotNull String kind, long amount,
                           @Nullable String note) throws SQLException {
        Database.update(connection, "INSERT INTO bank_log (player_uuid, kind, amount, note) VALUES (?, ?, ?, ?)",
                player, kind, amount, note);
    }

}
