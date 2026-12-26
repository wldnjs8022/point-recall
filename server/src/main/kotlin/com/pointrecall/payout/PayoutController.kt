package com.pointrecall.payout

import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** 지급을 맡은 사람이 부르는 API. 로그인은 만들지 않았다. 누구인지는 요청에 적힌 이름(by)을 그대로 믿는다. */
@RestController
@RequestMapping("/api/payouts")
class PayoutController(private val payouts: Payouts, private val holds: Holds, private val reader: PayoutReader) {

    data class NewPayout(val title: String, val people: Int, val total: Long, val each: Long, val perSecond: Int, val by: String)
    data class Checked(val no: Int, val problems: List<Problem>, val preview: Preview)

    /** @property holds 화면에서 본 멈춤. 이것만 푼다 */
    data class Approval(val by: String, val holds: Set<Long> = emptySet(), val knowsOverlap: Boolean = false)
    data class Stop(val reason: String, val by: String)
    data class Release(val by: String, val holds: Set<Long>)
    data class Correction(val due: Long, val reason: String, val by: String)

    @GetMapping
    fun titles(): Map<Long, String> = reader.titles()

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestBody body: NewPayout): PayoutView {
        if (body.people <= 0 || body.total <= 0 || body.each <= 0 || body.perSecond <= 0) {
            throw Rejected(Reason.BAD_REQUEST, "사람 수, 금액, 빠르기는 1보다 작을 수 없습니다")
        }
        return reader.read(payouts.create(body.title, Plan(body.people, body.total, body.each), body.perSecond, body.by))
    }

    @GetMapping("/{payout}")
    fun show(@PathVariable payout: Long): PayoutView = reader.read(payout)

    /** 한 줄에 "지갑,금액"을 적은 CSV를 올린다. 적용할 수 있는지, 적용하면 누구에게 무슨 일이 생기는지를 돌려준다. */
    @PostMapping("/{payout}/rosters", consumes = ["text/csv"])
    @ResponseStatus(HttpStatus.CREATED)
    fun upload(@PathVariable payout: Long, @RequestParam by: String, @RequestBody csv: String): Checked =
        check(payout, payouts.upload(payout, lines(csv), by))

    @GetMapping("/{payout}/rosters/{no}")
    fun check(@PathVariable payout: Long, @PathVariable no: Int) = Checked(no, payouts.problems(payout, no), payouts.preview(payout, no))

    @PostMapping("/{payout}/rosters/{no}/apply")
    fun apply(@PathVariable payout: Long, @PathVariable no: Int, @RequestBody body: Approval): PayoutView {
        payouts.apply(payout, no, body.by, body.holds, body.knowsOverlap)
        return reader.read(payout)
    }

    /** 처음 열 명에게만 주고, 그 열 명을 돌려준다. */
    @PostMapping("/{payout}/sample")
    fun sample(@PathVariable payout: Long): List<Line> = payouts.sample(payout).map { Line(it.wallet, it.due) }

    /** 멈춘 것까지 확인했으면 200, 새로 나가는 돈은 막았지만 하던 일이 아직 남았으면 202로 답한다. */
    @PostMapping("/{payout}/holds")
    fun hold(@PathVariable payout: Long, @RequestBody body: Stop): ResponseEntity<Hold> {
        val hold = holds.place(payout, body.reason, body.by)
        return ResponseEntity.status(if (hold.quietAt == null) HttpStatus.ACCEPTED else HttpStatus.OK).body(hold)
    }

    @PostMapping("/{payout}/release")
    fun release(@PathVariable payout: Long, @RequestBody body: Release): PayoutView {
        payouts.release(payout, body.holds, body.by)
        return reader.read(payout)
    }

    @PostMapping("/{payout}/people/{wallet}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun correct(@PathVariable payout: Long, @PathVariable wallet: Long, @RequestBody body: Correction) =
        payouts.correct(payout, wallet, body.due, body.reason, body.by)

    @GetMapping("/{payout}/owing", produces = ["text/csv"])
    fun owing(@PathVariable payout: Long): String = reader.owing(payout).joinToString("") { "${it.wallet},${it.amount}\n" }

    private fun lines(csv: String): List<Line> =
        csv.lineSequence().withIndex().filter { it.value.isNotBlank() }.map { (index, text) ->
            val cells = text.split(',').map { it.trim().toLongOrNull() }
            val (wallet, amount) = if (cells.size == 2) cells else listOf(null, null)
            if (wallet == null || amount == null || amount !in 0..MOST) {
                throw Rejected(Reason.BAD_REQUEST, "${index + 1}번째 줄을 읽을 수 없습니다. '지갑,금액'이어야 합니다: ${text.take(40)}")
            }
            Line(wallet, amount)
        }.toList()

    private companion object {
        /** 한 줄에 적을 수 있는 가장 큰 금액. 모두 더해도 넘치지 않게 한다. */
        const val MOST = 1_000_000_000_000
    }
}
