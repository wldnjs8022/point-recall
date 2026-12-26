package com.pointrecall.lab

import com.pointrecall.Bank
import java.util.concurrent.ConcurrentHashMap
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * 지급을 멈추는 여러 방법. 돈을 움직이는 코드는 모두 이 서버의 것이고, 멈춤을 보는 SQL만 [edits]로 바꾼다.
 *
 * @property table 이 방법에 더 있어야 하는 칸이나 테이블
 * @property stop 멈추고 답한다. 돌아오면 "멈췄다"고 말한 것이다
 * @property resume 다시 풀기. 한 번만 재는 방법에는 없다
 */
enum class StopWay(
    val title: String,
    val table: String = "",
    private val edits: Map<String, String> = emptyMap(),
    val resume: Bank.(Long) -> Unit = { release(it) },
    val stop: Bank.(Long) -> Unit,
) {
    NOTHING("멈추지 않음", stop = {}),

    /** 지급 작업만 멈춘다. 멈추는 일은 [BatchPayout]이 한다. */
    SPRING_BATCH("Spring Batch의 stop()으로 지급만 멈추기", edits = mapOf(NOT_HELD to ""), stop = { error("BatchPayout이 멈춘다") }),

    FLAG("표시하고 바로 답하기", stop = { mark(it) }),

    /**
     * 지급부터 멈추고, 돈을 준 봉투에 한 문장으로 적는다. 취소한 돈이 돌아올 수 있으니 다 써서 빈 봉투에도 적는다. 멈추기 전에 주기 시작한 돈이
     * 있을 수 있어, 그것이 끝나기를 기다렸다가 한 번 더 적는다.
     */
    EVERY_ENVELOPE(
        "봉투마다 적기(한꺼번에)", FROZEN, FROZEN_EDITS,
        stop = { payout ->
            mark(payout)
            twice {
                patiently { db.sql("UPDATE envelope SET frozen = true WHERE payout = ? AND given > 0 AND NOT frozen").param(payout).update() }
            }
        },
    ),

    /** 500개씩 나눠 적는다. 남을 오래 세우지 않지만 다 적을 때까지는 "멈췄다"고 말할 수 없다. */
    BY_500(
        "봉투마다 적기(500개씩)", FROZEN, FROZEN_EDITS,
        stop = { payout ->
            mark(payout)
            twice {
                var last = 0L
                while (true) {
                    val marked = patiently {
                        db.sql(
                            """
                            UPDATE envelope SET frozen = true WHERE id IN (
                                SELECT id FROM envelope WHERE payout = ? AND wallet > ? AND given > 0 AND NOT frozen
                                ORDER BY wallet LIMIT 500 FOR NO KEY UPDATE
                            ) RETURNING wallet
                            """
                        ).params(payout, last).query { row, _ -> row.getLong("wallet") }.list()
                    }
                    last = marked.maxOrNull() ?: break
                }
            }
        },
    ),

    SHARE_LOCK(
        "지급 줄을 함께 잠그기(FOR SHARE)",
        """
        CREATE TABLE gate AS SELECT id AS payout, false AS shut FROM payout;
        ALTER TABLE gate ADD PRIMARY KEY (payout);
        CREATE FUNCTION is_open(bigint) RETURNS boolean LANGUAGE plpgsql AS $$
        BEGIN
            RETURN (SELECT NOT shut FROM (SELECT shut FROM gate WHERE payout = $1 FOR SHARE) locked);
        END $$;
        """,
        ASK_IS_OPEN,
        stop = { payout -> patiently { db.sql("UPDATE gate SET shut = true WHERE payout = ?").param(payout).update() } },
        resume = { payout -> patiently { db.sql("UPDATE gate SET shut = false WHERE payout = ?").param(payout).update() } },
    ),

    /** 돈을 움직이는 쪽은 지급 번호를 함께(shared) 잠그고, 멈추는 쪽은 혼자(exclusive) 잠근 다음에 적는다. */
    ADVISORY(
        "권고 잠금을 얻은 다음에 적기",
        """
        CREATE FUNCTION is_open(bigint) RETURNS boolean LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM pg_advisory_xact_lock_shared($1);
            RETURN NOT EXISTS (SELECT 1 FROM hold WHERE payout = $1 AND released_at IS NULL);
        END $$;
        """,
        ASK_IS_OPEN,
        stop = { payout ->
            patiently {
                db.sql("SELECT pg_advisory_xact_lock(?)").param(payout).query { _, _ -> }.list()
                mark(payout)
            }
        },
    ),

    /** 거꾸로 멈춤부터 적고, 하던 일이 끝나기를 권고 잠금으로 기다린다. 새로 온 결제는 적힌 것을 보거나, 잠금을 바로 얻지 못하면 멈춘 것으로 친다. */
    MARK_THEN_ADVISORY(
        "적은 다음에 권고 잠금으로 기다리기",
        """
        CREATE FUNCTION is_open(bigint) RETURNS boolean LANGUAGE plpgsql AS $$
        BEGIN
            IF EXISTS (SELECT 1 FROM hold WHERE payout = $1 AND released_at IS NULL) THEN RETURN false; END IF;
            IF NOT pg_try_advisory_xact_lock_shared($1) THEN RETURN false; END IF;
            RETURN NOT EXISTS (SELECT 1 FROM hold WHERE payout = $1 AND released_at IS NULL);
        END $$;
        """,
        ASK_IS_OPEN,
        stop = { payout ->
            mark(payout)
            patiently { db.sql("SELECT pg_advisory_xact_lock(?)").param(payout).query { _, _ -> }.list() }
        },
    ),

    /** 이 서버가 처음에 하던 방법. 적은 다음에 번호 하나를 받고, 그보다 앞선 트랜잭션이 PostgreSQL 전체에서 모두 끝나기를 기다린다. */
    TRANSACTION_NUMBER(
        "적은 다음에 앞선 트랜잭션을 모두 기다리기(pg_snapshot_xmin)",
        edits = mapOf(
            "SELECT id FROM wallet" to "SELECT id, pg_current_xact_id() FROM wallet",
            "SELECT w.id FROM envelope e" to "SELECT w.id, pg_current_xact_id() FROM envelope e",
        ),
        stop = { payout ->
            mark(payout)
            awaitEarlier()
        },
    ),

    THIS_SERVER(
        "적은 다음에 지갑을 잠근 트랜잭션만 기다리기(이 서버)",
        stop = { check(holds.place(it, "실험", "실험").quietAt != null) { "멈췄다고 답하지 못했다" } },
    );

    private val met: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun rewrite(sql: String): String = edits.entries.fold(sql) { now, (from, to) ->
        if (from in now) now.replace(from, to).also { met += from } else now
    }

    /** 바꿀 SQL을 모두 만났나. 서버의 SQL이 달라지면 방법이 바뀌지 않은 채로 잴 수 있다. */
    fun assertRewritten() = check(met.size == edits.size) { "$title: 바꾸지 못한 SQL이 있다" }
}

/** 결제가 멈춘 봉투를 거르는 조건(Ledger.usable). */
const val NOT_HELD = "AND NOT EXISTS (SELECT 1 FROM hold h WHERE h.payout = e.payout AND h.released_at IS NULL)"
private const val HELD = "SELECT EXISTS (SELECT 1 FROM hold WHERE payout = ? AND released_at IS NULL)"

/** 봉투마다 멈췄다고 적어 둘 칸. 결제는 봉투를 잠그고 읽어서, 적는 중이면 끝나기를 기다렸다가 다른 봉투를 연다. */
private const val FROZEN = "ALTER TABLE envelope ADD COLUMN frozen boolean NOT NULL DEFAULT false"
private val FROZEN_EDITS = mapOf(
    NOT_HELD to "AND NOT e.frozen",
    "ORDER BY e.payout IS NULL, e.id" to "ORDER BY e.payout IS NULL, e.id FOR NO KEY UPDATE OF e",
    "WHERE e.id = c.id" to "WHERE e.id = c.id AND NOT e.frozen",
)

/** 잠그고 나서 그다음 문장에서 보게 하려고 함수(is_open)로 묶었다. */
private val ASK_IS_OPEN = mapOf(NOT_HELD to "AND (e.payout IS NULL OR is_open(e.payout))", HELD to "SELECT NOT is_open(?)")

private fun Bank.mark(payout: Long) {
    db.sql("INSERT INTO hold (payout, reason, placed_by) VALUES (?, '실험', '실험')").param(payout).update()
}

/** 먼저 번호를 받은 트랜잭션이 PostgreSQL 전체에서 모두 끝나기를 기다린다. */
private fun Bank.awaitEarlier() {
    val number = db.sql("SELECT pg_current_xact_id()::text").query(String::class.java).single()
    while (!db.sql("SELECT pg_snapshot_xmin(pg_current_snapshot()) >= ?::xid8").param(number).query(Boolean::class.java).single()) Thread.sleep(2)
}

private fun Bank.twice(write: () -> Unit) {
    write()
    awaitEarlier()
    write()
}

/** 제한 시간 없이 한 트랜잭션으로 한다. 교착으로 밀려나면 다시 한다. */
private fun <T : Any> Bank.patiently(work: () -> T): T {
    while (true) {
        try {
            return TransactionTemplate(DataSourceTransactionManager(dataSource)).execute {
                db.sql("SET LOCAL transaction_timeout = 0").update()
                db.sql("SET LOCAL lock_timeout = 0").update()
                work()
            }
        } catch (_: PessimisticLockingFailureException) {
        }
    }
}
