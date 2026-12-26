package com.pointrecall.payout

import java.time.OffsetDateTime

/** 사람이 명단과 따로 손으로 적는 계획. 몇 명에게, 모두 얼마를, 한 사람에게 많아야 얼마를 주나. */
data class Plan(val people: Int, val total: Long, val each: Long)

/** @property sampledAt 처음 열 명에게 준 때. 비어 있으면 아직 아무도 받지 않았다 */
data class Payout(
    val id: Long,
    val title: String,
    val plan: Plan,
    val createdBy: String,
    val createdAt: OffsetDateTime,
    val sampledAt: OffsetDateTime?,
)

/** 명단의 한 줄. */
data class Line(val wallet: Long, val amount: Long)

data class Roster(
    val no: Int,
    val uploadedBy: String,
    val uploadedAt: OffsetDateTime,
    val approvedBy: String?,
    val appliedAt: OffsetDateTime?,
)

/** 명단을 적용할 수 없는 까닭. */
data class Problem(val kind: Kind, val message: String) {
    enum class Kind {
        PEOPLE, TOTAL, EACH, NO_WALLET, MISSING,

        /** 같은 사람들에게 같은 금액이 며칠 안에 이미 나갔다. 승인하는 사람이 알고 있다고 하면 지나간다 */
        OVERLAP,
    }
}

/**
 * 명단을 적용하면 생길 일. 사람 수와 금액이다.
 *
 * @property takeBack 되찾을 사람
 * @property give 더 받을 사람. 되찾았던 돈을 돌려받는 사람도 센다
 * @property refund 갚았던 돈을 돌려받을 사람
 * @property owing 적용하고 나면 갚을 돈이 있는 사람. 전부터 있던 사람도 센다
 * @property same 봉투가 그대로인 사람. 멈춤만 풀린다
 */
data class Preview(val takeBack: Part, val give: Part, val refund: Part, val owing: Part, val same: Int) {
    data class Part(val people: Int, val amount: Long)
}

/** 올린 명단을 살펴본 것. [problems]가 비어 있어야 적용할 수 있다. */
data class Checked(val no: Int, val problems: List<Problem>, val preview: Preview)
