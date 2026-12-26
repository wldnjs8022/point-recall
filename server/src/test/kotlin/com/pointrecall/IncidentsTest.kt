package com.pointrecall

import com.pointrecall.payout.Line
import com.pointrecall.payout.Plan
import com.pointrecall.payout.Problem.Kind
import com.pointrecall.web.Rejected
import java.io.File
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * 실제로 있었던 사고를 기사에 나온 숫자로 넣어 보고, 어디에서 걸리는지를 build/incidents.csv에 남긴다. 기사에 없어서 여기서 정한 것은 표의 마지막
 * 칸에 적는다. 금액은 모두 원으로 바꿔 넣는다. 명단에 단위가 없어서, 숫자는 같고 단위만 틀리면 걸리지 않는다.
 */
class IncidentsTest {

    @Test
    fun `삼성증권 2018, 1주에 1,000원을 줄 것을 1,000주로 넣었다`() {
        val people = 2_018
        refused(
            "삼성증권 2018", "1주에 1,000원 대신 1,000주", Plan(people, 2_810_000_000, 2_810_000_000),
            wrong = share(people, 2_810_000_000 * 39_800), Kind.TOTAL, Kind.EACH,
            assumed = "계획한 28억 1,000만 원은 나간 주식 수에서 셈했다. 주식은 사고 전날 종가인 한 주 39,800원으로 바꿔 넣었다. 모두 같은 금액을 받는다",
        )
    }

    @Test
    fun `빗썸 2026, 62만 원 대신 비트코인 62만 개를 넣었다`() {
        refused(
            "빗썸 2026", "모두 62만 원 대신 비트코인 62만 개", Plan(249, 620_000, 50_000),
            wrong = share(249, 620_000 * 98_000_000L), Kind.TOTAL, Kind.EACH,
            assumed = "비트코인을 하나에 9,800만 원으로 바꿔 넣었다. 모두 같은 금액을 받는다",
        )
    }

    @Test
    fun `페이코 2024, 결제액의 일부만 줄 것을 전부 넣었다`() {
        refused(
            "페이코 2024", "결제액의 1.5% 대신 전부(1억 원쯤)", Plan(1_000, 1_500_000, 1_500),
            wrong = share(1_000, 100_000_000), Kind.TOTAL, Kind.EACH,
            assumed = "1,000명이 10만 원씩 결제했다",
        )
    }

    @Test
    fun `케이뱅크 2026, 같은 환급금을 두 번 넣었다`() {
        val lines = List(31_748) { Line(it + 1L, 100_000) } + Line(31_749, 89_000)
        val plan = Plan(lines.size, 3_174_889_000, 100_000)
        val bank = bank("incident_twice", lines.size)
        val first = bank.payouts.create("7월 환급금", plan, 1_000_000, "담당")
        bank.payouts.apply(first, bank.payouts.upload(first, lines, "담당"), "승인")

        val again = bank.payouts.create("7월 환급금", plan, 1_000_000, "담당")
        val no = bank.payouts.upload(again, lines, "담당")
        assertThat(bank.payouts.problems(again, no).map { it.kind }).containsExactly(Kind.OVERLAP)
        assertThrows<Rejected> { bank.payouts.apply(again, no, "승인") }
        record("케이뱅크 2026", "같은 환급금 31억 7,488만 9천 원을 두 번", "시작 전, 7일 안의 지급과 겹침", "0", "31,749명. 거의 다 10만 원씩")
    }

    @Test
    fun `소상공인 손실보상금 2021~2023, 계산이 틀렸다`() {
        val people = 57_583
        val lines = share(people, 53_020_000_000)
        val bank = bank("incident_formula", people)
        // 계획도 명단도 똑같이 틀린 계산으로 뽑았다. 견줘 봐야 같다.
        val payout = bank.payouts.create("보상금", Plan(people, 53_020_000_000, lines.maxOf { it.amount }), 1_000_000, "담당")
        val no = bank.payouts.upload(payout, lines, "담당")
        assertThat(bank.payouts.problems(payout, no)).isEmpty()
        bank.payouts.apply(payout, no, "승인")
        bank.auditor.audit()
        assertThat(bank.payouts.sample(payout)).hasSize(10)
        assertThat(bank.holds.active(payout)).describedAs("태어날 때 걸린 '시작 전'뿐이다").hasSize(1)
        record("소상공인 손실보상금 2021~2023", "계산이 틀려 5만 7,583곳에 530억 2,000만 원", "못 잡는다. 사람이 알아채고 멈춰야 한다", "사람이 멈출 때까지 나간 돈", "계획도 똑같이 틀린 계산으로 뽑았다. 모두 같은 금액을 받는다")
    }

    /** [plan]대로 줄 것을 [wrong]으로 올렸다. 시작하지 못하고 한 푼도 나가지 않는다. */
    private fun refused(name: String, what: String, plan: Plan, wrong: List<Line>, vararg kinds: Kind, assumed: String) {
        val bank = bank("incident_${names++}", plan.people)
        val payout = bank.payouts.create(name, plan, 1_000_000, "담당")
        val no = bank.payouts.upload(payout, wrong, "담당")
        val problems = bank.payouts.problems(payout, no)
        assertThat(problems.map { it.kind }).containsExactly(*kinds)
        assertThrows<Rejected> { bank.payouts.apply(payout, no, "승인") }
        assertThat(bank.db.sql("SELECT count(*) FROM transfer WHERE kind = 'GIVE'").query(Int::class.java).single()).isZero()
        record(name, what, "시작 전, 계획과 다름. ${problems.first().message}", "0", assumed)
    }

    /** [total]을 [people]명에게 고르게 나눈다. 남는 것은 첫 사람에게 준다. */
    private fun share(people: Int, total: Long): List<Line> =
        List(people) { Line(it + 1L, total / people + if (it == 0) total % people else 0) }

    private fun bank(name: String, people: Int) = Bank(TestPostgres.fresh(name)).apply { people((1L..people).toList(), 0) }

    private companion object {
        var names = 0
        val rows = mutableListOf<List<String>>()

        fun record(vararg cells: String) {
            rows += cells.toList()
        }

        @AfterAll
        @JvmStatic
        fun write() = File("build/incidents.csv").writeText(
            (listOf(listOf("사고", "넣은 것", "걸린 곳", "나간 돈(원)", "기사에 없어 정한 것")) + rows.sortedBy { it.first() })
                .joinToString("") { row -> row.joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" } + "\n" }
        )
    }
}
