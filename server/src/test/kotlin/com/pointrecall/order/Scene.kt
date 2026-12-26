package com.pointrecall.order

import com.pointrecall.Bank
import com.pointrecall.ledger.Ledger.Unsettled
import com.pointrecall.payout.Line

/**
 * 일이 겹치기 전의 상태 한 벌. 세 사람과 지급 하나로 되어 있고, 다른 벌과는 사람도 지급도 겹치지 않는다.
 *
 * @property late 더 받아야 하는데 아직 못 받은 사람
 * @property hold 걸려 있는 멈춤
 * @property next 멈추고 나서 적용할 명단의 번호
 */
class Scene(val n: Int, val me: Long, val friend: Long, val late: Long, val payout: Long, val hold: Long, val next: Int)

/** 어떤 상태에서 어떤 일들이 겹칠 수 있나. */
enum class Setting(val title: String, val prepare: Stage.() -> Unit, val works: List<Work>) {
    NOT_STARTED("시작 전", { notStarted() },
        listOf(Work.SAMPLE, Work.GIVE, Work.PAY, Work.HOLD, Work.RELEASE, Work.CORRECT, Work.HOLD_AND_APPLY)),
    FLOWING("주는 중", { flowing() },
        listOf(Work.PAY, Work.PAY_AGAIN, Work.SEND, Work.RECEIVE, Work.CANCEL, Work.GIVE, Work.HOLD, Work.CORRECT, Work.HOLD_AND_APPLY)),
    TAKING_BACK("되찾는 중", { takingBack() },
        listOf(Work.PAY, Work.SEND, Work.CANCEL, Work.REPAY, Work.GIVE, Work.TAKE, Work.HOLD, Work.CORRECT, Work.HOLD_AND_APPLY)),
    REPAID("갚은 뒤", { repaid() }, listOf(Work.PAY, Work.CANCEL, Work.GIVE, Work.TAKE, Work.HOLD, Work.CORRECT)),
    ON_HOLD("멈춰 있는 동안", { onHold() },
        listOf(Work.PAY, Work.CANCEL, Work.GIVE, Work.TAKE, Work.HOLD, Work.RELEASE, Work.APPLY, Work.CORRECT)),
}

/** 겹칠 일. [Bank]는 SQL마다 세우는 연결 위에 있고, [tag]는 같은 일끼리 겹칠 때 둘을 가른다. */
enum class Work(val title: String, val run: Bank.(Scene, tag: String) -> Unit) {
    PAY("결제", { scene, tag -> wallets.pay("결제-$tag", scene.me, 6_000) }),
    PAY_AGAIN("같은 번호로 결제", { scene, _ -> wallets.pay("같은 결제-${scene.n}", scene.me, 6_000) }),
    SEND("송금", { scene, tag -> wallets.send("송금-$tag", scene.me, scene.friend, 6_000) }),
    RECEIVE("송금 받기", { scene, tag -> wallets.send("받기-$tag", scene.friend, scene.me, 6_000) }),
    CANCEL("취소", { scene, tag -> wallets.cancel("취소-$tag", "산 것-${scene.n}") }),
    REPAY("갚기", { scene, tag -> wallets.repay("갚기-$tag", scene.me, scene.payout, 2_000) }),
    SAMPLE("처음 열 명에게 주기", { scene, _ -> payouts.sample(scene.payout) }),
    GIVE("주기", { scene, _ -> settler.step(scene.payout, Unsettled.SHORT) }),
    TAKE("되찾기", { scene, _ -> settler.step(scene.payout, Unsettled.OVER) }),
    HOLD("멈춤", { scene, _ -> holds.place(scene.payout, UNSEEN, "담당") }),
    CONFIRM("남은 멈춤 확인", { _, _ -> holds.confirmLeft() }),
    RELEASE("풀기", { scene, _ -> payouts.release(scene.payout, setOf(scene.hold), "승인") }),
    APPLY("명단 적용", { scene, _ -> payouts.apply(scene.payout, scene.next, "승인", setOf(scene.hold)) }),
    HOLD_AND_APPLY("멈추고 명단 적용", { scene, _ ->
        val hold = holds.place(scene.payout, "틀렸다", "담당")
        payouts.apply(scene.payout, scene.next, "승인", setOf(hold.id))
    }),
    CORRECT("한 사람 고치기", { scene, tag -> payouts.correct(scene.payout, scene.me, if (tag.endsWith("0")) 1_000 else 8_000, "문의", "상담") });

    /** 돈을 내는 사람 */
    val payer get() = if (this == RECEIVE) Stage.FRIEND else Stage.ME

    /** 그 사람의 지갑에서 나가는 돈 */
    val spends get() = when (this) {
        PAY, PAY_AGAIN, SEND, RECEIVE -> 6_000L
        REPAY -> 2_000L
        else -> 0L
    }

    companion object {
        /** [HOLD]가 거는 멈춤의 까닭. 다른 어떤 일도 이 멈춤을 보고 풀지 않는다. */
        const val UNSEEN = "아무도 못 본 멈춤"
    }
}

/** 처음 상태를 실제 코드로 만든다. */
class Stage(private val bank: Bank) {
    var payout = 0L
        private set
    var hold = 0L
        private set
    var next = 0
        private set

    /** 셋은 제 돈이 10,000원씩 있다. 저마다 10,000원씩 받을 지급이 승인됐지만 아직 아무도 받지 않았다. */
    fun notStarted() {
        bank.people(listOf(ME, FRIEND, LATE), 10_000)
        payout = bank.applied(ME to 10_000, FRIEND to 10_000, LATE to 10_000)
        hold = bank.holds.active(payout).single().id
        next = upload(mine = 1_000)
    }

    /** 셋에게 10,000원씩 주는 중이고, 나는 받은 돈에서 3,000원을 썼다. 늦은 사람은 아직 6,000원을 못 받았다. */
    fun flowing() {
        notStarted()
        bank.payouts.correct(payout, LATE, 4_000, "잘못 봤다", "담당")
        bank.payouts.sample(payout)
        bank.release(payout)
        bank.payouts.correct(payout, LATE, 10_000, "덜 줬다", "담당")
        bank.wallets.pay("산 것-0", ME, 3_000)
    }

    /** 고친 명단을 막 적용했다. 나에게서는 되찾아야 하고 늦은 사람에게는 더 줘야 한다. */
    fun takingBack() {
        flowing()
        place()
        bank.payouts.apply(payout, next, "승인", setOf(hold))
        next = upload(mine = 10_000)
    }

    /** 되찾았고 갚기도 했는데, 알고 보니 맞는 돈이 조금 더 많았다. 갚은 돈 일부를 돌려줘야 한다. */
    fun repaid() {
        takingBack()
        bank.settle(payout)
        bank.wallets.repay("갚은 것-0", ME, payout, 2_000)
        bank.payouts.correct(payout, ME, 2_000, "덜 봤다", "담당")
    }

    /** 멈춰 놓았다. 고친 명단은 올렸지만 아직 적용하지 않았다. */
    fun onHold() {
        flowing()
        place()
    }

    private fun place() {
        hold = bank.holds.place(payout, "틀렸다", "담당").id
    }

    private fun upload(mine: Long) = bank.payouts.upload(payout, listOf(Line(ME, mine), Line(FRIEND, 10_000), Line(LATE, 10_000)), "담당")

    companion object {
        const val ME = 1L
        const val FRIEND = 2L
        const val LATE = 3L

        /** 나와 친구가 어떤 상태에서든 적어도 이만큼은 갖고 있는 제 돈. 이 안에서 쓰는 것은 지급이 멈춰 있어도 거절당하면 안 된다. */
        const val OWN = 8_000L
    }
}

/**
 * 똑같은 처음 상태를 몇 벌이든 만든다. 첫 벌은 실제 코드로 만들고, 나머지는 번호만 [GAP]씩 밀어 베낀다. 순서가 수천 가지라 벌마다 실제 코드를
 * 돌리면 겹쳐 보는 시간보다 준비하는 시간이 길다.
 */
class Scenes(private val bank: Bank, setting: Setting) {
    private val original = Stage(bank).also(setting.prepare)
    private var copied = 0

    init {
        // 겹치는 동안 새로 생기는 줄이 베껴 둔 줄과 번호가 겹치지 않게 한다.
        for (table in listOf("payout", "hold", "envelope", "transfer", "correction")) {
            bank.db.sql("ALTER TABLE $table ALTER COLUMN id RESTART WITH 1000000000").update()
        }
    }

    /** [n]은 0부터 센다. */
    operator fun get(n: Int): Scene {
        val scene = n + 1
        if (scene > copied) copy(copied + 1, copied + CHUNK)
        val shift = scene * GAP
        return Scene(scene, Stage.ME + shift, Stage.FRIEND + shift, Stage.LATE + shift, original.payout + shift, original.hold + shift, original.next)
    }

    /** 첫 벌은 그대로 두고 [from]번째부터 [to]번째 벌을 만든다. */
    private fun copy(from: Int, to: Int) {
        for ((table, shifted) in SHIFTED) {
            val columns = bank.db.sql(
                "SELECT column_name FROM information_schema.columns WHERE table_name = ? AND is_generated = 'NEVER' ORDER BY ordinal_position"
            ).param(table).query { row, _ -> row.getString(1) }.list()
            val values = columns.map { column ->
                when {
                    column in shifted -> "$column + n * $GAP"
                    "$table.$column" in KEYS -> "regexp_replace($column, '0\$', n::text)"
                    else -> column
                }
            }
            bank.db.sql(
                """
                INSERT INTO $table (${columns.joinToString()}) OVERRIDING SYSTEM VALUE
                SELECT ${values.joinToString()} FROM $table, generate_series($from, $to) n WHERE ${shifted.first()} < $GAP
                """
            ).update()
        }
        copied = to
    }

    companion object {
        private const val GAP = 1_000L
        private const val CHUNK = 250
        private val SHIFTED = listOf(
            "wallet" to listOf("id"),
            "payout" to listOf("id"),
            "roster" to listOf("payout"),
            "roster_line" to listOf("payout", "wallet"),
            "correction" to listOf("id", "payout", "wallet"),
            "envelope" to listOf("id", "wallet", "payout"),
            "request" to listOf("wallet", "to_wallet", "payout"),
            "transfer" to listOf("id", "src", "dst"),
            "hold" to listOf("id", "payout"),
        )
        private val KEYS = setOf("request.key", "request.cancels", "transfer.request")

        /** 사람이나 지급의 번호로 몇 번째 벌인지 안다. */
        fun indexOf(id: Long): Int = (id / GAP).toInt() - 1
    }
}
