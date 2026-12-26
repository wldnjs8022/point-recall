package com.pointrecall.ledger

/** 원장의 한 줄. [src]에서 [dst]로 [amount]만큼 움직인다. 지갑 밖(회사, 가게)이면 비어 있다. */
data class Move(val kind: Kind, val src: Long?, val dst: Long?, val amount: Long) {

    enum class Kind(internal val atSrc: Change?, internal val atDst: Change?) {
        /** 처음부터 갖고 있던 제 돈 */
        OPEN(null, Change(given = 1)),

        /** 지급 */
        GIVE(null, Change(given = 1)),

        /** 되찾기 */
        TAKE(Change(taken = 1), null),

        /** 되찾았던 돈을 돌려주기 */
        GIVE_BACK(null, Change(taken = -1)),

        /** 결제 */
        PAY(Change(gone = 1), null),

        /** 결제 취소. 꺼냈던 봉투로 돌아온다 */
        CANCEL(null, Change(gone = -1)),

        /** 송금. 받는 쪽은 새 봉투다 */
        SEND(Change(gone = 1), Change(given = 1)),

        /** 갚기. 갚을 돈이 있는 봉투로 간다 */
        REPAY(Change(gone = 1), Change(repaid = 1)),

        /** 갚은 돈 가운데 넘친 것을 제 돈으로 돌려주기. 받는 쪽은 새 봉투다 */
        REFUND(Change(repaid = -1), Change(given = 1)),
    }

    /** 1원이 움직일 때 봉투의 숫자가 얼마나 바뀌나. */
    internal data class Change(val given: Long = 0, val taken: Long = 0, val gone: Long = 0, val repaid: Long = 0) {
        operator fun times(amount: Long) = Change(given * amount, taken * amount, gone * amount, repaid * amount)

        operator fun plus(other: Change) =
            Change(given + other.given, taken + other.taken, gone + other.gone, repaid + other.repaid)
    }
}
