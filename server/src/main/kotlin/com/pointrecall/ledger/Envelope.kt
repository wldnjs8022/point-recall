package com.pointrecall.ledger

import kotlin.math.max
import kotlin.math.min

/**
 * 지갑 속의 봉투 하나. 지갑에 돈이 들어올 때마다 하나씩 생긴다.
 *
 * [remaining], [keep], [debt]의 식은 테이블의 생성 열에도 있다(V1__schema.sql). 둘이 같은지는 EnvelopeTableTest가 본다.
 *
 * @property payout 이 돈을 준 지급. 없으면 제 돈(충전했거나 남이 보내 준 돈)이다
 * @property due 맞는 돈. 지금 명단에 적힌 금액
 * @property given 준 돈
 * @property taken 되찾은 돈
 * @property gone 나간 돈. 쓰거나 보낸 돈에서 취소로 돌아온 돈을 뺀 것
 * @property repaid 갚은 돈
 */
data class Envelope(
    val id: Long,
    val wallet: Long,
    val payout: Long?,
    val due: Long,
    val given: Long = 0,
    val taken: Long = 0,
    val gone: Long = 0,
    val repaid: Long = 0,
) {
    /** 남은 돈 */
    val remaining get() = given - taken - gone

    /** 남아 있어야 할 돈 */
    val keep get() = max(due - gone, 0)

    /** 맞는 돈보다 더 쓴 돈 */
    val debt get() = max(gone - due, 0)

    /** 갚을 돈 */
    val owed get() = max(debt - repaid, 0)

    /** 멈추지 않았을 때 쓸 수 있는 돈. 명단을 고친 뒤 아직 맞추지 못한 봉투에서 더 받은 돈이 새지 않게 한다. */
    val spendable get() = min(remaining, keep)

    val settled get() = remaining == keep && repaid <= debt

    /**
     * 이 봉투를 맞추려면 돈을 어떻게 움직여야 하나. 처음 지급도, 되찾기도, 잘못 되찾은 돈을 돌려주기도 이 함수 하나다.
     * 앞서 무엇을 했는지 보지 않고 다섯 숫자만 보므로 몇 번을 해도, 어떤 순서로 해도 답이 같다.
     */
    fun settlement(): Settlement {
        val short = keep - remaining
        val giveBack = min(max(short, 0), taken)
        return Settlement(
            give = max(short, 0) - giveBack,
            giveBack = giveBack,
            take = max(-short, 0),
            refund = max(repaid - debt, 0),
        )
    }
}

/**
 * @property give 새로 줄 돈
 * @property giveBack 되찾았던 돈 가운데 돌려줄 돈
 * @property take 되찾을 돈
 * @property refund 갚은 돈 가운데 넘치는 돈. 제 돈으로 돌려준다
 */
data class Settlement(val give: Long, val giveBack: Long, val take: Long, val refund: Long)

/** 앞의 봉투부터 차례로 [amount]만큼 꺼낸다. 모자라면 null이다. */
fun List<Envelope>.draw(amount: Long): List<Pair<Envelope, Long>>? {
    var left = amount
    val drawn = mutableListOf<Pair<Envelope, Long>>()
    for (envelope in this) {
        if (left == 0L) break
        val part = min(left, envelope.spendable)
        if (part > 0) drawn += envelope to part
        left -= part
    }
    return drawn.takeIf { left == 0L }
}
