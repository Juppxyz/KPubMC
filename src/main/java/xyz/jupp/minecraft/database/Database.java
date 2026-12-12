package xyz.jupp.minecraft.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.jetbrains.annotations.Nullable;
import org.postgresql.ds.PGSimpleDataSource;
import xyz.jupp.minecraft.config.ConfigManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/**
 * PostgreSQL connection pool plus small JDBC helpers. Every method is blocking: call it off the main thread.
 * SQL errors are rethrown as {@link DatabaseException}.
 */
public final class Database {

    public static final String URL_ENV = "KPUB_DATABASE_URL";
    public static final String URL_CONFIG_KEY = "databaseUrl";

    // idempotent, runs on every start; money and points can never become negative
    /** The tables the schema creates (the season reset must know every one of them). */
    static List<String> tables() {
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("CREATE TABLE IF NOT EXISTS (\\w+)");
        List<String> tables = new ArrayList<>();
        for (String sql : SCHEMA) {
            java.util.regex.Matcher matcher = pattern.matcher(sql);
            while (matcher.find()) tables.add(matcher.group(1));
        }
        return tables;
    }

    private static final List<String> SCHEMA = List.of(
            """
            CREATE TABLE IF NOT EXISTS players (
                uuid         UUID PRIMARY KEY,
                money        INTEGER NOT NULL DEFAULT 250 CHECK (money >= 0),
                team_id      TEXT,
                team_invites BOOLEAN NOT NULL DEFAULT FALSE,
                jail         BOOLEAN NOT NULL DEFAULT FALSE,
                jail_end     BIGINT  NOT NULL DEFAULT 0,
                is_wanted    BOOLEAN NOT NULL DEFAULT FALSE,
                created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            """
            CREATE TABLE IF NOT EXISTS teams (
                team_id         TEXT PRIMARY KEY,
                name            TEXT NOT NULL,
                color           TEXT,
                owner_uuid      UUID NOT NULL REFERENCES players (uuid),
                points          INTEGER NOT NULL DEFAULT 0 CHECK (points >= 0),
                level           INTEGER NOT NULL DEFAULT 1,
                zone_pvp        BOOLEAN NOT NULL DEFAULT TRUE,
                zone_mob_damage BOOLEAN NOT NULL DEFAULT TRUE,
                zone_interact   BOOLEAN NOT NULL DEFAULT TRUE,
                created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            """
            CREATE TABLE IF NOT EXISTS team_members (
                team_id  TEXT NOT NULL REFERENCES teams (team_id) ON DELETE CASCADE,
                uuid     UUID NOT NULL REFERENCES players (uuid),
                role     TEXT NOT NULL CHECK (role IN ('owner', 'vice', 'member')),
                nickname TEXT NOT NULL,
                PRIMARY KEY (team_id, uuid)
            )""",
            """
            CREATE TABLE IF NOT EXISTS chunks (
                world   TEXT    NOT NULL,
                x       INTEGER NOT NULL,
                z       INTEGER NOT NULL,
                team_id TEXT    NOT NULL REFERENCES teams (team_id) ON DELETE CASCADE,
                PRIMARY KEY (world, x, z)
            )""",
            """
            CREATE TABLE IF NOT EXISTS warps (
                uuid  UUID PRIMARY KEY REFERENCES players (uuid) ON DELETE CASCADE,
                world TEXT NOT NULL,
                x     DOUBLE PRECISION NOT NULL,
                y     DOUBLE PRECISION NOT NULL,
                z     DOUBLE PRECISION NOT NULL
            )""",
            """
            CREATE TABLE IF NOT EXISTS command_log (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid UUID NOT NULL,
                player_name TEXT NOT NULL,
                command     TEXT NOT NULL,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS command_log_player_idx ON command_log (player_uuid, created_at)",
            // economy: catalog with the current demand, daily offers, trades and the state treasury
            """
            CREATE TABLE IF NOT EXISTS market_items (
                material        TEXT PRIMARY KEY,
                category        TEXT NOT NULL,
                display_name    TEXT,
                description     TEXT,
                amount          INTEGER NOT NULL DEFAULT 1 CHECK (amount BETWEEN 1 AND 64),
                base_price      INTEGER NOT NULL CHECK (base_price > 0),
                min_price       INTEGER CHECK (min_price > 0),
                max_price       INTEGER CHECK (max_price > 0),
                elasticity      DOUBLE PRECISION NOT NULL DEFAULT 0.015 CHECK (elasticity >= 0),
                sell_ratio      DOUBLE PRECISION NOT NULL DEFAULT 0.5 CHECK (sell_ratio >= 0 AND sell_ratio <= 0.9),
                buyable         BOOLEAN NOT NULL DEFAULT TRUE,
                sellable        BOOLEAN NOT NULL DEFAULT FALSE,
                core            BOOLEAN NOT NULL DEFAULT TRUE,
                rotation_weight INTEGER NOT NULL DEFAULT 1 CHECK (rotation_weight >= 0),
                enabled         BOOLEAN NOT NULL DEFAULT TRUE,
                demand          DOUBLE PRECISION NOT NULL DEFAULT 0,
                updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            """
            CREATE TABLE IF NOT EXISTS market_rotation (
                day      DATE    NOT NULL,
                slot     INTEGER NOT NULL,
                material TEXT    NOT NULL REFERENCES market_items (material) ON DELETE CASCADE,
                PRIMARY KEY (day, slot)
            )""",
            """
            CREATE TABLE IF NOT EXISTS market_transactions (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid UUID    NOT NULL,
                material    TEXT    NOT NULL,
                kind        TEXT    NOT NULL CHECK (kind IN ('BUY', 'SELL')),
                quantity    INTEGER NOT NULL,
                net         INTEGER NOT NULL,
                tax         INTEGER NOT NULL DEFAULT 0,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS market_transactions_material_idx ON market_transactions (material, created_at)",
            """
            CREATE TABLE IF NOT EXISTS treasury_ledger (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                source      TEXT   NOT NULL,
                amount      BIGINT NOT NULL,
                player_uuid UUID,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS treasury_ledger_created_idx ON treasury_ledger (created_at)",
            // tax classes, activity for the economy measurement, daily snapshots and the price adjustment log
            "ALTER TABLE market_items ADD COLUMN IF NOT EXISTS tax_class TEXT",
            "ALTER TABLE players ADD COLUMN IF NOT EXISTS last_seen TIMESTAMPTZ",
            """
            CREATE TABLE IF NOT EXISTS economy_snapshots (
                day            DATE PRIMARY KEY,
                money_supply   BIGINT  NOT NULL,
                active_players INTEGER NOT NULL,
                treasury       BIGINT  NOT NULL,
                trade_volume   BIGINT  NOT NULL,
                factor         DOUBLE PRECISION NOT NULL,
                note           TEXT    NOT NULL,
                ai_summary     TEXT,
                created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            """
            CREATE TABLE IF NOT EXISTS market_adjustments (
                id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                day        DATE NOT NULL,
                material   TEXT NOT NULL,
                field      TEXT NOT NULL,
                old_value  TEXT,
                new_value  TEXT,
                reason     TEXT NOT NULL,
                source     TEXT NOT NULL,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE TABLE IF NOT EXISTS market_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
            // effects and services ("Effekte & Dienste" tab), priced like the goods
            """
            CREATE TABLE IF NOT EXISTS market_services (
                key              TEXT PRIMARY KEY,
                kind             TEXT    NOT NULL CHECK (kind IN ('EFFECT', 'REPAIR', 'WEATHER', 'DAY')),
                display_name     TEXT    NOT NULL,
                icon             TEXT    NOT NULL,
                base_price       INTEGER NOT NULL CHECK (base_price > 0),
                elasticity       DOUBLE PRECISION NOT NULL DEFAULT 0.05 CHECK (elasticity >= 0),
                tax_class        TEXT    NOT NULL DEFAULT 'STANDARD',
                effect           TEXT,
                amplifier        INTEGER NOT NULL DEFAULT 0,
                duration_seconds INTEGER NOT NULL DEFAULT 0,
                max_seconds      INTEGER NOT NULL DEFAULT 0,
                sort             INTEGER NOT NULL DEFAULT 0,
                enabled          BOOLEAN NOT NULL DEFAULT TRUE,
                demand           DOUBLE PRECISION NOT NULL DEFAULT 0
            )""",
            // Nomad: team contracts, the open redemption list, hot items of the day and the weekly race
            """
            CREATE TABLE IF NOT EXISTS nomad_contracts (
                id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                slot       INTEGER NOT NULL,
                material   TEXT    NOT NULL,
                required   INTEGER NOT NULL CHECK (required > 0),
                reward     INTEGER NOT NULL CHECK (reward > 0),
                ends_at    TIMESTAMPTZ NOT NULL,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS nomad_contracts_ends_idx ON nomad_contracts (ends_at)",
            """
            CREATE TABLE IF NOT EXISTS nomad_progress (
                contract_id BIGINT  NOT NULL REFERENCES nomad_contracts (id) ON DELETE CASCADE,
                team_id     TEXT    NOT NULL REFERENCES teams (team_id) ON DELETE CASCADE,
                delivered   INTEGER NOT NULL DEFAULT 0,
                completed   BOOLEAN NOT NULL DEFAULT FALSE,
                PRIMARY KEY (contract_id, team_id)
            )""",
            """
            CREATE TABLE IF NOT EXISTS nomad_redeemables (
                material TEXT PRIMARY KEY,
                points   INTEGER NOT NULL CHECK (points > 0),
                enabled  BOOLEAN NOT NULL DEFAULT TRUE
            )""",
            "CREATE TABLE IF NOT EXISTS nomad_hot (day DATE NOT NULL, material TEXT NOT NULL, PRIMARY KEY (day, material))",
            """
            CREATE TABLE IF NOT EXISTS nomad_deliveries (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                team_id     TEXT    NOT NULL,
                player_uuid UUID,
                kind        TEXT    NOT NULL CHECK (kind IN ('CONTRACT', 'REDEEM', 'RACE')),
                material    TEXT,
                quantity    INTEGER NOT NULL DEFAULT 0,
                points      INTEGER NOT NULL,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS nomad_deliveries_created_idx ON nomad_deliveries (created_at)",
            "CREATE TABLE IF NOT EXISTS nomad_race_payouts (week TEXT PRIMARY KEY, paid_at TIMESTAMPTZ NOT NULL DEFAULT now())",
            // Hondo: friendship per player, every trade with him and the friendship offers already bought
            """
            CREATE TABLE IF NOT EXISTS hondo_friends (
                player_uuid   UUID PRIMARY KEY,
                points        DOUBLE PRECISION NOT NULL DEFAULT 0 CHECK (points >= 0),
                trades        INTEGER NOT NULL DEFAULT 0,
                volume        BIGINT  NOT NULL DEFAULT 0,
                last_trade_at TIMESTAMPTZ
            )""",
            """
            CREATE TABLE IF NOT EXISTS hondo_trades (
                id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid    UUID    NOT NULL,
                kind           TEXT    NOT NULL CHECK (kind IN ('BUY', 'EXCHANGE', 'OFFER')),
                material       TEXT    NOT NULL,
                quantity       INTEGER NOT NULL,
                given_material TEXT,
                given_quantity INTEGER NOT NULL DEFAULT 0,
                value          INTEGER NOT NULL,
                points         DOUBLE PRECISION NOT NULL,
                created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS hondo_trades_player_idx ON hondo_trades (player_uuid, created_at)",
            "CREATE INDEX IF NOT EXISTS hondo_trades_created_idx ON hondo_trades (created_at)",
            """
            CREATE TABLE IF NOT EXISTS hondo_claims (
                player_uuid UUID    NOT NULL,
                level       INTEGER NOT NULL,
                claimed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
                PRIMARY KEY (player_uuid, level)
            )""",
            """
            CREATE TABLE IF NOT EXISTS hondo_pending (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid UUID    NOT NULL,
                material    TEXT    NOT NULL,
                quantity    INTEGER NOT NULL CHECK (quantity > 0),
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS hondo_pending_player_idx ON hondo_pending (player_uuid)",
            // Hondo's exchanges are logged as trades but move no money (the statement skips them)
            "ALTER TABLE market_transactions ADD COLUMN IF NOT EXISTS moves_money BOOLEAN NOT NULL DEFAULT TRUE",
            // Basil's bank: statement bookings, fixed deposits and the vaults
            """
            CREATE TABLE IF NOT EXISTS bank_log (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid UUID   NOT NULL,
                kind        TEXT   NOT NULL,
                amount      BIGINT NOT NULL,
                note        TEXT,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS bank_log_player_idx ON bank_log (player_uuid, created_at)",
            """
            CREATE TABLE IF NOT EXISTS bank_deposits (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid UUID    NOT NULL,
                amount      INTEGER NOT NULL CHECK (amount > 0),
                rate        DOUBLE PRECISION NOT NULL,
                starts_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
                ends_at     TIMESTAMPTZ NOT NULL,
                paid_out    BOOLEAN NOT NULL DEFAULT FALSE,
                early       BOOLEAN NOT NULL DEFAULT FALSE,
                interest    INTEGER NOT NULL DEFAULT 0,
                closed_at   TIMESTAMPTZ
            )""",
            "CREATE INDEX IF NOT EXISTS bank_deposits_open_idx ON bank_deposits (player_uuid) WHERE NOT paid_out",
            // the deposited amount lies in the treasury (deposits from before were booked in by Bank.load)
            "ALTER TABLE bank_deposits ADD COLUMN IF NOT EXISTS in_treasury BOOLEAN NOT NULL DEFAULT FALSE",
            """
            CREATE TABLE IF NOT EXISTS bank_loans (
                id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid    UUID    NOT NULL,
                principal      INTEGER NOT NULL CHECK (principal > 0),
                rate           DOUBLE PRECISION NOT NULL,
                treasury_share DOUBLE PRECISION NOT NULL,
                locked         INTEGER NOT NULL,
                state          TEXT    NOT NULL CHECK (state IN ('OPEN', 'REPAID', 'DEFAULTED', 'SETTLED')),
                paid           BIGINT  NOT NULL DEFAULT 0,
                taken_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
                due_at         TIMESTAMPTZ NOT NULL,
                closed_at      TIMESTAMPTZ
            )""",
            "CREATE UNIQUE INDEX IF NOT EXISTS bank_loans_active_idx ON bank_loans (player_uuid) WHERE state IN ('OPEN', 'DEFAULTED')",
            "CREATE INDEX IF NOT EXISTS bank_loans_due_idx ON bank_loans (due_at) WHERE state = 'OPEN'",
            // the state's emergency: bonds, the items of the emergency sale per day and who bought what
            """
            CREATE TABLE IF NOT EXISTS state_bonds (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid UUID    NOT NULL,
                amount      INTEGER NOT NULL CHECK (amount > 0),
                payout      INTEGER NOT NULL,
                bought_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
                repaid      BOOLEAN NOT NULL DEFAULT FALSE,
                repaid_at   TIMESTAMPTZ
            )""",
            "CREATE INDEX IF NOT EXISTS state_bonds_open_idx ON state_bonds (bought_at) WHERE NOT repaid",
            "CREATE TABLE IF NOT EXISTS emergency_sale (day DATE NOT NULL, material TEXT NOT NULL, PRIMARY KEY (day, material))",
            "CREATE TABLE IF NOT EXISTS emergency_purchases (day DATE NOT NULL, player_uuid UUID NOT NULL, material TEXT NOT NULL, PRIMARY KEY (day, player_uuid, material))",
            "ALTER TABLE market_items ADD COLUMN IF NOT EXISTS emergency_sale BOOLEAN NOT NULL DEFAULT FALSE",
            // Basil's statement reads a player's trades and death/nether taxes
            "CREATE INDEX IF NOT EXISTS market_transactions_player_idx ON market_transactions (player_uuid, created_at)",

            """
            CREATE TABLE IF NOT EXISTS bank_vaults (
                player_uuid UUID  PRIMARY KEY,
                items       BYTEA NOT NULL,
                updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            // teams: the shared treasury with its ledger, the team warp; the team menu reads chunks and Nomad points per team
            "ALTER TABLE teams ADD COLUMN IF NOT EXISTS treasury BIGINT NOT NULL DEFAULT 0 CHECK (treasury >= 0)",
            """
            CREATE TABLE IF NOT EXISTS team_ledger (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                team_id     TEXT   NOT NULL REFERENCES teams (team_id) ON DELETE CASCADE,
                player_uuid UUID,
                kind        TEXT   NOT NULL,
                amount      BIGINT NOT NULL,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS team_ledger_team_idx ON team_ledger (team_id, created_at)",
            """
            CREATE TABLE IF NOT EXISTS team_warps (
                team_id TEXT PRIMARY KEY REFERENCES teams (team_id) ON DELETE CASCADE,
                world   TEXT NOT NULL,
                x       DOUBLE PRECISION NOT NULL,
                y       DOUBLE PRECISION NOT NULL,
                z       DOUBLE PRECISION NOT NULL
            )""",
            "CREATE INDEX IF NOT EXISTS chunks_team_idx ON chunks (team_id)",
            "CREATE INDEX IF NOT EXISTS nomad_deliveries_team_idx ON nomad_deliveries (team_id, player_uuid)",
            // partnerships and wars between teams, one row per pair; the open partnership requests and peace offers
            """
            CREATE TABLE IF NOT EXISTS team_relations (
                team_a      TEXT NOT NULL REFERENCES teams (team_id) ON DELETE CASCADE,
                team_b      TEXT NOT NULL REFERENCES teams (team_id) ON DELETE CASCADE,
                kind        TEXT NOT NULL CHECK (kind IN ('PARTNER', 'WAR')),
                declared_by TEXT,
                since       TIMESTAMPTZ NOT NULL DEFAULT now(),
                last_kill   TIMESTAMPTZ NOT NULL DEFAULT now(),
                PRIMARY KEY (team_a, team_b),
                CHECK (team_a < team_b COLLATE "C")
            )""",
            """
            CREATE TABLE IF NOT EXISTS team_requests (
                from_team  TEXT NOT NULL REFERENCES teams (team_id) ON DELETE CASCADE,
                to_team    TEXT NOT NULL REFERENCES teams (team_id) ON DELETE CASCADE,
                kind       TEXT NOT NULL CHECK (kind IN ('PARTNER', 'PEACE')),
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                PRIMARY KEY (from_team, to_team, kind)
            )""",
            // teams: a second team warp (number 2), the area alarm switch
            "ALTER TABLE team_warps ADD COLUMN IF NOT EXISTS number INTEGER NOT NULL DEFAULT 1",
            """
            DO $$ BEGIN
                IF (SELECT array_length(conkey, 1) FROM pg_constraint WHERE conrelid = 'team_warps'::regclass AND contype = 'p') = 1 THEN
                    ALTER TABLE team_warps DROP CONSTRAINT team_warps_pkey;
                    ALTER TABLE team_warps ADD CONSTRAINT team_warps_pkey PRIMARY KEY (team_id, number);
                END IF;
            END $$""",
            "ALTER TABLE teams ADD COLUMN IF NOT EXISTS zone_alarm BOOLEAN NOT NULL DEFAULT TRUE",
            // purchases per player and item within an hour, in bundles (null: the category's default)
            "ALTER TABLE market_items ADD COLUMN IF NOT EXISTS hourly_limit INTEGER CHECK (hourly_limit > 0)",
            // goods from automatic farms: each sold bundle lowers the demand this many times more (MarketItem.sellDecay)
            "ALTER TABLE market_items ADD COLUMN IF NOT EXISTS sell_decay DOUBLE PRECISION NOT NULL DEFAULT 1 CHECK (sell_decay >= 1 AND sell_decay <= 5)",
            // when a member joined: the vice longest in the team takes over when the boss leaves
            "ALTER TABLE team_members ADD COLUMN IF NOT EXISTS joined_at TIMESTAMPTZ NOT NULL DEFAULT now()",
            // the Bauamt: building templates (blocks as text lines) and every copy that was reported, paid or found broken
            """
            CREATE TABLE IF NOT EXISTS bauamt_templates (
                id         INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                name       TEXT    NOT NULL UNIQUE,
                reward     INTEGER NOT NULL CHECK (reward > 0),
                enabled    BOOLEAN NOT NULL DEFAULT TRUE,
                world      TEXT    NOT NULL,
                origin_x   INTEGER NOT NULL,
                origin_y   INTEGER NOT NULL,
                origin_z   INTEGER NOT NULL,
                size_x     INTEGER NOT NULL,
                size_y     INTEGER NOT NULL,
                size_z     INTEGER NOT NULL,
                blocks     TEXT    NOT NULL,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            """
            CREATE TABLE IF NOT EXISTS bauamt_builds (
                id          BIGINT  GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                template_id INTEGER NOT NULL REFERENCES bauamt_templates (id) ON DELETE CASCADE,
                player_uuid UUID    NOT NULL,
                player_name TEXT    NOT NULL,
                world       TEXT    NOT NULL,
                x           INTEGER NOT NULL,
                y           INTEGER NOT NULL,
                z           INTEGER NOT NULL,
                size_x      INTEGER NOT NULL,
                size_y      INTEGER NOT NULL,
                size_z      INTEGER NOT NULL,
                rotation    TEXT    NOT NULL,
                mirrored    BOOLEAN NOT NULL DEFAULT FALSE,
                state       TEXT    NOT NULL CHECK (state IN ('PENDING', 'INTACT', 'DAMAGED', 'GONE')),
                reward      INTEGER NOT NULL DEFAULT 0,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
                paid_at     TIMESTAMPTZ,
                damaged_at  TIMESTAMPTZ,
                checked_at  TIMESTAMPTZ
            )""",
            "CREATE INDEX IF NOT EXISTS bauamt_builds_player_idx ON bauamt_builds (player_uuid, paid_at)",
            "CREATE INDEX IF NOT EXISTS bauamt_builds_state_idx ON bauamt_builds (state)",
            // the orders players take at the Bauamt (one per copy; build_id once the copy was reported) and the damage bills
            """
            CREATE TABLE IF NOT EXISTS bauamt_orders (
                id          BIGINT  GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                player_uuid UUID    NOT NULL,
                template_id INTEGER NOT NULL REFERENCES bauamt_templates (id) ON DELETE CASCADE,
                taken_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
                build_id    BIGINT REFERENCES bauamt_builds (id) ON DELETE SET NULL
            )""",
            "CREATE INDEX IF NOT EXISTS bauamt_orders_open_idx ON bauamt_orders (player_uuid, template_id) WHERE build_id IS NULL",
            """
            CREATE TABLE IF NOT EXISTS bauamt_damage (
                id          BIGINT  GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                build_id    BIGINT  NOT NULL REFERENCES bauamt_builds (id) ON DELETE CASCADE,
                player_uuid UUID    NOT NULL,
                player_name TEXT    NOT NULL,
                blocks      INTEGER NOT NULL DEFAULT 0,
                amount      INTEGER NOT NULL,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
                due_at      TIMESTAMPTZ NOT NULL,
                paid_at     TIMESTAMPTZ,
                wanted_at   TIMESTAMPTZ
            )""",
            "CREATE INDEX IF NOT EXISTS bauamt_damage_open_idx ON bauamt_damage (player_uuid) WHERE paid_at IS NULL",
            // a player alone: a team of one under a title (Teams.Title), null for a real team
            "ALTER TABLE teams ADD COLUMN IF NOT EXISTS title TEXT CHECK (title IN ('soeldner', 'haendler', 'vagabund'))",
            // jail cells (an area between two block corners and a spawn, set by admins), the cell of each prisoner and
            // whether a bounty hunter caught them (no escape until the sentence is over)
            """
            CREATE TABLE IF NOT EXISTS jail_cells (
                id          INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                name        TEXT    NOT NULL UNIQUE,
                world       TEXT    NOT NULL,
                x1          INTEGER,
                y1          INTEGER,
                z1          INTEGER,
                x2          INTEGER,
                y2          INTEGER,
                z2          INTEGER,
                spawn_x     DOUBLE PRECISION,
                spawn_y     DOUBLE PRECISION,
                spawn_z     DOUBLE PRECISION,
                spawn_yaw   REAL,
                spawn_pitch REAL
            )""",
            "ALTER TABLE players ADD COLUMN IF NOT EXISTS jail_cell INTEGER REFERENCES jail_cells (id) ON DELETE SET NULL",
            "ALTER TABLE players ADD COLUMN IF NOT EXISTS caught BOOLEAN NOT NULL DEFAULT FALSE",
            // a wanted player killed by a hunter: the head drops, whoever brings it to the Sheriff gets the bounty once
            """
            CREATE TABLE IF NOT EXISTS bounties (
                id          UUID    PRIMARY KEY,
                wanted_uuid UUID    NOT NULL,
                wanted_name TEXT    NOT NULL,
                wanted_team TEXT,
                hunter_uuid UUID    NOT NULL,
                amount      INTEGER NOT NULL CHECK (amount >= 0),
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
                claimed_by  UUID,
                claimed_at  TIMESTAMPTZ
            )""",
            // places of the map, set by admins with /ort: the spawn point (one row) and the spawn areas and arenas, each
            // between two block corners (null while an admin is still setting it up)
            """
            CREATE TABLE IF NOT EXISTS map_spawn (
                id    BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
                world TEXT             NOT NULL,
                x     DOUBLE PRECISION NOT NULL,
                y     DOUBLE PRECISION NOT NULL,
                z     DOUBLE PRECISION NOT NULL,
                yaw   REAL             NOT NULL,
                pitch REAL             NOT NULL
            )""",
            """
            CREATE TABLE IF NOT EXISTS map_areas (
                id    INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                kind  TEXT    NOT NULL CHECK (kind IN ('spawn', 'arena', 'build', 'board')),
                name  TEXT    NOT NULL,
                world TEXT    NOT NULL,
                x1    INTEGER,
                y1    INTEGER,
                z1    INTEGER,
                x2    INTEGER,
                y2    INTEGER,
                z2    INTEGER,
                UNIQUE (kind, name)
            )""",
            // build zones and opinion boards inside a spawn area (kinds 'build', 'board'): older tables lack them
            """
            DO $$ BEGIN
                IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'map_areas_kind_check'
                               AND pg_get_constraintdef(oid) LIKE '%board%') THEN
                    ALTER TABLE map_areas DROP CONSTRAINT IF EXISTS map_areas_kind_check;
                    ALTER TABLE map_areas ADD CONSTRAINT map_areas_kind_check CHECK (kind IN ('spawn', 'arena', 'build', 'board'));
                END IF;
            END $$""",
            // polls on signs (/umfrage): the sign's position, the question; one vote per player, changeable. A player's
            // poll (owner_uuid) runs until expires_at, an admin's (no owner) until removed. A removed poll stays with its
            // votes for the admins' list; only one poll per sign and one per player at a time
            """
            CREATE TABLE IF NOT EXISTS opinion_polls (
                id         INTEGER     GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                world      TEXT        NOT NULL,
                x          INTEGER     NOT NULL,
                y          INTEGER     NOT NULL,
                z          INTEGER     NOT NULL,
                question   TEXT        NOT NULL,
                started_by TEXT        NOT NULL,
                started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                ended_at   TIMESTAMPTZ,
                owner_uuid UUID,
                expires_at TIMESTAMPTZ,
                removed_at TIMESTAMPTZ
            )""",
            // older tables: no player polls, removed polls were deleted (one poll per sign for ever)
            """
            ALTER TABLE opinion_polls ADD COLUMN IF NOT EXISTS owner_uuid UUID,
                ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ, ADD COLUMN IF NOT EXISTS removed_at TIMESTAMPTZ""",
            "ALTER TABLE opinion_polls DROP CONSTRAINT IF EXISTS opinion_polls_world_x_y_z_key",
            "CREATE UNIQUE INDEX IF NOT EXISTS opinion_polls_on_sign ON opinion_polls (world, x, y, z) WHERE removed_at IS NULL",
            "CREATE UNIQUE INDEX IF NOT EXISTS opinion_polls_one_per_player ON opinion_polls (owner_uuid) WHERE removed_at IS NULL",
            """
            CREATE TABLE IF NOT EXISTS opinion_votes (
                poll_id     INTEGER     NOT NULL REFERENCES opinion_polls (id) ON DELETE CASCADE,
                player_uuid UUID        NOT NULL,
                yes         BOOLEAN     NOT NULL,
                voted_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
                PRIMARY KEY (poll_id, player_uuid)
            )""",
            // the "Gesucht" board: per place the head block and the sign whose line gets the name
            """
            CREATE TABLE IF NOT EXISTS wanted_board (
                spot      INTEGER PRIMARY KEY CHECK (spot BETWEEN 1 AND 3),
                world     TEXT    NOT NULL,
                x         INTEGER NOT NULL,
                y         INTEGER NOT NULL,
                z         INTEGER NOT NULL,
                sign_x    INTEGER NOT NULL,
                sign_y    INTEGER NOT NULL,
                sign_z    INTEGER NOT NULL,
                sign_line INTEGER NOT NULL DEFAULT 1 CHECK (sign_line BETWEEN 0 AND 3)
            )""",
            // a debt caps the bounty of the one warrant it started: an overdue bill or a defaulted loan whose warrant
            // was served (the player went to jail) no longer caps later ones
            "ALTER TABLE bauamt_damage ADD COLUMN IF NOT EXISTS served_at TIMESTAMPTZ",
            "ALTER TABLE bank_loans ADD COLUMN IF NOT EXISTS caught BOOLEAN NOT NULL DEFAULT FALSE",
            // the treasury lends the money (older loans were created money; their repayment is not booked as a return)
            "ALTER TABLE bank_loans ADD COLUMN IF NOT EXISTS funded BOOLEAN NOT NULL DEFAULT FALSE",
            // a bill whose warrant another reason joined (black market, an admin): paying it no longer ends that warrant
            "ALTER TABLE bauamt_damage ADD COLUMN IF NOT EXISTS warrant_shared BOOLEAN NOT NULL DEFAULT FALSE",
            // the AI review: a note for the admins next to the players' market report
            "ALTER TABLE economy_snapshots ADD COLUMN IF NOT EXISTS ai_admin TEXT",
            // what the treasury had lent out at the measurement: lent money is still the state's (Economy, "the treasury shrank")
            "ALTER TABLE economy_snapshots ADD COLUMN IF NOT EXISTS lent_out BIGINT",
            // the players' chest shop sales (trade between players, for the economy statistics)
            """
            CREATE TABLE IF NOT EXISTS chest_shop_sales (
                id          BIGINT  GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                seller_uuid UUID    NOT NULL,
                buyer_uuid  UUID    NOT NULL,
                material    TEXT    NOT NULL,
                quantity    INTEGER NOT NULL,
                price       INTEGER NOT NULL,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS chest_shop_sales_created_idx ON chest_shop_sales (created_at)",
            // per player: the fees on the statement, the state income that sizes a loan
            // the statement's taxes and fees: the predicate is the very IN list of Bank.statement, or the index is not used
            "CREATE INDEX IF NOT EXISTS treasury_ledger_player_statement_idx ON treasury_ledger (player_uuid, created_at) "
                    + "WHERE source IN ('DEATH_TAX', 'NETHER_TAX', 'FEES')",
            "DROP INDEX IF EXISTS treasury_ledger_player_fee_idx",
            "DROP INDEX IF EXISTS treasury_ledger_player_tax_idx",
            "CREATE INDEX IF NOT EXISTS treasury_ledger_player_income_idx ON treasury_ledger (player_uuid, created_at) "
                    + "WHERE source IN ('BUILDING_GRANT', 'INTEREST', 'BOUNTY')",
            // the time a wanted player spent online on the run (the state's bounty grows with it)
            "ALTER TABLE players ADD COLUMN IF NOT EXISTS wanted_seconds INTEGER NOT NULL DEFAULT 0",
            // when the running warrant started (the sheriff's deputies come after Deputies.HUNT_AFTER_DAYS); a warrant
            // from before the column counts from the first start with it
            "ALTER TABLE players ADD COLUMN IF NOT EXISTS wanted_since TIMESTAMPTZ",
            "UPDATE players SET wanted_since = now() WHERE is_wanted AND NOT jail AND wanted_since IS NULL",
            // money players put on a wanted player's head: held until a hunter brings the head, back if the warrant ends
            """
            CREATE TABLE IF NOT EXISTS bounty_pledges (
                id           BIGINT  GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                wanted_uuid  UUID    NOT NULL,
                sponsor_uuid UUID    NOT NULL,
                amount       INTEGER NOT NULL CHECK (amount > 0),
                created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
                bounty_id    UUID,
                paid_at      TIMESTAMPTZ,
                refunded_at  TIMESTAMPTZ
            )""",
            "CREATE INDEX IF NOT EXISTS bounty_pledges_open_idx ON bounty_pledges (wanted_uuid) WHERE paid_at IS NULL AND refunded_at IS NULL",
            // a contract: money on someone who is not wanted (Bounties.pledgeContract), with the sponsor's reason; its
            // head pays only the players' money, no team points
            "ALTER TABLE bounty_pledges ADD COLUMN IF NOT EXISTS reason TEXT",
            "ALTER TABLE bounty_pledges ADD COLUMN IF NOT EXISTS contract BOOLEAN NOT NULL DEFAULT FALSE",
            "ALTER TABLE bounties ADD COLUMN IF NOT EXISTS contract BOOLEAN NOT NULL DEFAULT FALSE",
            // the random item: one draw per player and day
            "CREATE TABLE IF NOT EXISTS random_draws (day DATE NOT NULL, player_uuid UUID NOT NULL, PRIMARY KEY (day, player_uuid))",
            // what every holder had at a measurement, so the growth compares the same holders on both days
            """
            CREATE TABLE IF NOT EXISTS economy_wealth (
                day    DATE   NOT NULL,
                holder TEXT   NOT NULL,
                amount BIGINT NOT NULL,
                PRIMARY KEY (day, holder)
            )""",
            // the casino's own till (Casino, the API for the casino plugin): one row with the balance, and every booking
            """
            CREATE TABLE IF NOT EXISTS casino_till (
                id      INTEGER PRIMARY KEY CHECK (id = 1),
                balance BIGINT  NOT NULL CHECK (balance >= 0)
            )""",
            """
            CREATE TABLE IF NOT EXISTS casino_ledger (
                id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                kind        TEXT   NOT NULL,
                amount      BIGINT NOT NULL,
                player_uuid UUID,
                game        TEXT,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            // the daily payout limit sums one player's last 24 hours
            "CREATE INDEX IF NOT EXISTS casino_ledger_player_idx ON casino_ledger (player_uuid, created_at)",
            // deaths this season outside the arena (the death board); the last one decides a tie
            "ALTER TABLE players ADD COLUMN IF NOT EXISTS deaths INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE players ADD COLUMN IF NOT EXISTS last_death TIMESTAMPTZ",
            // the death board: per place the head block and the sign whose line gets the name (the deaths under it)
            """
            CREATE TABLE IF NOT EXISTS death_board (
                spot      INTEGER PRIMARY KEY CHECK (spot BETWEEN 1 AND 3),
                world     TEXT    NOT NULL,
                x         INTEGER NOT NULL,
                y         INTEGER NOT NULL,
                z         INTEGER NOT NULL,
                sign_x    INTEGER NOT NULL,
                sign_y    INTEGER NOT NULL,
                sign_z    INTEGER NOT NULL,
                sign_line INTEGER NOT NULL DEFAULT 1 CHECK (sign_line BETWEEN 0 AND 3)
            )""",
            // the town shops: bundles sold per day, shop and offer, for all players together and per player
            """
            CREATE TABLE IF NOT EXISTS town_stock (
                day   DATE    NOT NULL,
                shop  TEXT    NOT NULL,
                offer TEXT    NOT NULL,
                sold  INTEGER NOT NULL DEFAULT 0 CHECK (sold >= 0),
                PRIMARY KEY (day, shop, offer)
            )""",
            """
            CREATE TABLE IF NOT EXISTS town_purchases (
                day         DATE    NOT NULL,
                shop        TEXT    NOT NULL,
                offer       TEXT    NOT NULL,
                player_uuid UUID    NOT NULL,
                quantity    INTEGER NOT NULL DEFAULT 0 CHECK (quantity >= 0),
                spent       BIGINT  NOT NULL DEFAULT 0,
                PRIMARY KEY (day, shop, offer, player_uuid)
            )""",
            // what a villager of the town remembers about a player (town/TalkMemory), and what the smalltalk model cost per month
            """
            CREATE TABLE IF NOT EXISTS town_memory (
                player_uuid UUID    NOT NULL,
                npc         TEXT    NOT NULL,
                talks       INTEGER NOT NULL DEFAULT 0,
                first_talk  TIMESTAMPTZ NOT NULL DEFAULT now(),
                last_talk   TIMESTAMPTZ NOT NULL DEFAULT now(),
                notes       TEXT    NOT NULL DEFAULT '',
                history     TEXT    NOT NULL DEFAULT '',
                hints       TEXT    NOT NULL DEFAULT '',
                PRIMARY KEY (player_uuid, npc)
            )""",
            """
            CREATE TABLE IF NOT EXISTS town_ai_usage (
                month         TEXT   NOT NULL,
                provider      TEXT   NOT NULL,
                requests      BIGINT NOT NULL DEFAULT 0,
                failures      BIGINT NOT NULL DEFAULT 0,
                input_tokens  BIGINT NOT NULL DEFAULT 0,
                cached_tokens BIGINT NOT NULL DEFAULT 0,
                output_tokens BIGINT NOT NULL DEFAULT 0,
                micro_usd     BIGINT NOT NULL DEFAULT 0,
                PRIMARY KEY (month, provider)
            )""",
            // what the judge did with /bestrafung (JudgeWarrants): the log, and what the limits and the bounty rules read
            """
            CREATE TABLE IF NOT EXISTS judge_actions (
                id          BIGSERIAL PRIMARY KEY,
                judge_uuid  UUID    NOT NULL,
                judge_name  TEXT    NOT NULL,
                judge_team  TEXT,
                action      TEXT    NOT NULL CHECK (action IN ('JAIL', 'WANTED')),
                target_uuid UUID    NOT NULL,
                target_name TEXT    NOT NULL,
                hours       INTEGER,
                reason      TEXT    NOT NULL,
                created_ms  BIGINT  NOT NULL,
                created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            )""",
            "CREATE INDEX IF NOT EXISTS judge_actions_target ON judge_actions (target_uuid, created_ms)",
            // jail times of the judge in minutes (a jail starts at one minute), hours only in older rows
            "ALTER TABLE judge_actions ADD COLUMN IF NOT EXISTS minutes INTEGER",
            // a head without team points: a warrant of the judge caught too early or by the judge's own circle
            "ALTER TABLE bounties ADD COLUMN IF NOT EXISTS no_points BOOLEAN NOT NULL DEFAULT FALSE",
            // the admins' news, one text per day (news/News); posted_ms: when it last counted as news for the join hint.
            // Not part of a season reset
            """
            CREATE TABLE IF NOT EXISTS news (
                day        DATE        PRIMARY KEY,
                text       TEXT        NOT NULL,
                author     TEXT        NOT NULL,
                posted_ms  BIGINT      NOT NULL,
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )"""
    );

    private static volatile HikariDataSource dataSource;

    private Database() {}

    private static final int SOCKET_TIMEOUT_SECONDS = 60;
    private static final int STATEMENT_TIMEOUT_MILLIS = 30_000;
    private static final int LOCK_TIMEOUT_MILLIS = 10_000;


    /* lifecycle: connect() in onEnable after the config was loaded, close() in onDisable */

    public static synchronized void connect() {
        if (dataSource != null) return;

        PGSimpleDataSource postgres = new PGSimpleDataSource();
        String url = resolveUrl();
        postgres.setURL(url);
        // a stalled database or a half-open connection must not hang a worker (or the server stop) forever:
        // statements and lock waits give up, a dead socket is noticed; values in the URL win
        String lowerUrl = url.toLowerCase(java.util.Locale.ROOT);
        if (!lowerUrl.contains("sockettimeout=")) postgres.setSocketTimeout(SOCKET_TIMEOUT_SECONDS);
        if (!lowerUrl.contains("tcpkeepalive=")) postgres.setTcpKeepAlive(true);
        if (!lowerUrl.contains("options=")) {
            postgres.setOptions("-c statement_timeout=" + STATEMENT_TIMEOUT_MILLIS + " -c lock_timeout=" + LOCK_TIMEOUT_MILLIS);
        }

        HikariConfig config = new HikariConfig();
        config.setPoolName("KPubMC");
        config.setDataSource(postgres);
        config.setMaximumPoolSize(10);
        config.setMinimumIdle(2);
        config.setConnectionTimeout(5_000);
        config.setValidationTimeout(3_000);
        config.setKeepaliveTime(60_000);

        HikariDataSource pool;
        try {
            pool = new HikariDataSource(config);
        } catch (RuntimeException e) {
            throw new IllegalStateException("PostgreSQL nicht erreichbar oder Anmeldung fehlgeschlagen (" + URL_ENV
                    + " / " + URL_CONFIG_KEY + " prüfen): " + e.getMessage(), e);
        }

        try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
            // a new index on a big table may take longer than a normal statement: no server limits and no client socket
            // timeout for the schema; the connection goes back with the defaults (Hikari resets the network timeout too)
            connection.setNetworkTimeout(Runnable::run, 0);
            statement.execute("SET statement_timeout = 0");
            statement.execute("SET lock_timeout = 0");
            for (String sql : SCHEMA) statement.execute(sql);
            statement.execute("RESET statement_timeout");
            statement.execute("RESET lock_timeout");
            connection.setNetworkTimeout(Runnable::run, SOCKET_TIMEOUT_SECONDS * 1000);
        } catch (SQLException e) {
            pool.close();
            throw new IllegalStateException("Datenbankschema konnte nicht angelegt werden: " + e.getMessage(), e);
        }
        dataSource = pool;
    }

    public static synchronized void close() {
        if (dataSource == null) return;
        dataSource.close();
        dataSource = null;
    }

    private static String resolveUrl() {
        String fromEnvironment = System.getenv(URL_ENV);
        if (fromEnvironment != null && !fromEnvironment.isBlank()) return fromEnvironment.trim();

        String fromConfig = ConfigManager.getManager().getDatabaseUrl();
        if (fromConfig != null && !fromConfig.isBlank()) return fromConfig.trim();

        throw new IllegalStateException("Keine Datenbank konfiguriert: Umgebungsvariable " + URL_ENV
                + " setzen oder \"" + URL_CONFIG_KEY + "\" in plugins/kpub/config.json eintragen,"
                + " z. B. jdbc:postgresql://localhost:5432/kpubmc?user=kpubmc&password=...");
    }


    /* JDBC helpers */

    @FunctionalInterface
    public interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    public interface RowMapper<T> {
        T map(ResultSet row) throws SQLException;
    }

    public static <T> T withConnection(SqlWork<T> work) {
        HikariDataSource pool = dataSource;
        if (pool == null) throw new DatabaseException("Database is not connected", null);
        try (Connection connection = pool.getConnection()) {
            return work.run(connection);
        } catch (SQLException e) {
            throw new DatabaseException(e.getMessage(), e);
        }
    }

    /** Runs the work in one transaction: committed if it returns, rolled back if it throws. */
    public static <T> T inTransaction(SqlWork<T> work) {
        return withConnection(connection -> {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        });
    }

    public static int update(String sql, Object... params) {
        return withConnection(connection -> update(connection, sql, params));
    }

    public static int update(Connection connection, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, params)) {
            return statement.executeUpdate();
        }
    }

    public static <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
        return withConnection(connection -> query(connection, sql, mapper, params));
    }

    public static <T> List<T> query(Connection connection, String sql, RowMapper<T> mapper, Object... params) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, params); ResultSet rows = statement.executeQuery()) {
            List<T> result = new ArrayList<>();
            while (rows.next()) result.add(mapper.map(rows));
            return result;
        }
    }

    public static <T> @Nullable T queryOne(String sql, RowMapper<T> mapper, Object... params) {
        return withConnection(connection -> queryOne(connection, sql, mapper, params));
    }

    public static <T> @Nullable T queryOne(Connection connection, String sql, RowMapper<T> mapper, Object... params) throws SQLException {
        List<T> rows = query(connection, sql, mapper, params);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... params) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        for (int i = 0; i < params.length; i++) {
            if (params[i] == null) {
                statement.setNull(i + 1, Types.NULL);
            } else {
                statement.setObject(i + 1, params[i]);
            }
        }
        return statement;
    }

}
