package com.pointrecall.demo

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DemoControllerTest {
    private val bank = Bank(TestPostgres.fresh("demo"))
    private val demo = DemoController(Shoppers(bank.db, bank.wallets), bank.db)

    /** 1과 2는 맞게 받았고, 3, 4, 5는 잘못 받았고, 6은 명단에 없다. */
    @Test
    fun `받은 돈이 어떻게 됐는지 한 사람에 숫자 하나로 적는다`() {
        bank.people((1L..6).toList(), own = 10_000)
        val payout = bank.paid(*(1L..5).map { it to 10_000L }.toTypedArray())
        assertThat(demo.people(payout)).isEqualTo("111110")

        for (wallet in listOf(2L, 4L, 5L)) bank.wallets.pay("pay-$wallet", wallet, 4_000)
        assertThat(demo.people(payout)).isEqualTo("121220")

        bank.corrected(payout, 1L to 10_000, 2L to 10_000, 3L to 0, 4L to 0, 5L to 0)
        assertThat(demo.people(payout)).describedAs("고친 명단을 적용했고 아직 되찾기 전").isEqualTo("123550")

        bank.settle(payout)
        bank.wallets.repay("repay-5", 5, payout, 4_000)
        assertThat(demo.people(payout)).isEqualTo("124540")
    }
}
