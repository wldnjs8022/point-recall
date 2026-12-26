package com.pointrecall.payout

import com.pointrecall.payout.Payouts.Companion.MOST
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
        val (title, by) = written(body.title) to written(body.by)
        if (body.people <= 0 || body.perSecond <= 0 || body.total !in 1..MOST || body.each !in 1..MOST) {
            throw Rejected(Reason.BAD_REQUEST, "사람 수와 빠르기는 1 이상, 금액은 1원부터 1조 원까지입니다")
        }
        return reader.read(payouts.create(title, Plan(body.people, body.total, body.each), body.perSecond, by))
    }

    @GetMapping("/{payout}")
    fun show(@PathVariable payout: Long): PayoutView = reader.read(payout)

    /** 한 줄에 "지갑,금액"을 적은 CSV를 올린다. 적용할 수 있는지, 적용하면 누구에게 무슨 일이 생기는지를 돌려준다. */
    @PostMapping("/{payout}/rosters", consumes = ["text/csv"])
    @ResponseStatus(HttpStatus.CREATED)
    fun upload(@PathVariable payout: Long, @RequestParam by: String, @RequestBody csv: String): Checked =
        payouts.check(payout, payouts.upload(payout, lines(csv), written(by)))

    @GetMapping("/{payout}/rosters/{no}")
    fun check(@PathVariable payout: Long, @PathVariable no: Int): Checked = payouts.check(payout, no)

    @PostMapping("/{payout}/rosters/{no}/apply")
    fun apply(@PathVariable payout: Long, @PathVariable no: Int, @RequestBody body: Approval): PayoutView {
        payouts.apply(payout, no, written(body.by), body.holds, body.knowsOverlap)
        return reader.read(payout)
    }

    @PostMapping("/{payout}/sample")
    fun sample(@PathVariable payout: Long): List<Line> = payouts.sample(payout)

    /** 멈춘 것까지 확인했으면 200, 새로 나가는 돈은 막았지만 하던 일이 아직 남았으면 202로 답한다. */
    @PostMapping("/{payout}/holds")
    fun hold(@PathVariable payout: Long, @RequestBody body: Stop): ResponseEntity<Hold> {
        val hold = holds.place(payout, written(body.reason), written(body.by))
        return ResponseEntity.status(if (hold.quietAt == null) HttpStatus.ACCEPTED else HttpStatus.OK).body(hold)
    }

    @PostMapping("/{payout}/release")
    fun release(@PathVariable payout: Long, @RequestBody body: Release): PayoutView {
        payouts.release(payout, body.holds, written(body.by))
        return reader.read(payout)
    }

    @PostMapping("/{payout}/people/{wallet}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun correct(@PathVariable payout: Long, @PathVariable wallet: Long, @RequestBody body: Correction) {
        payouts.correct(payout, wallet, body.due, written(body.reason), written(body.by))
    }

    @GetMapping("/{payout}/owing", produces = ["text/csv"])
    fun owing(@PathVariable payout: Long): String = reader.owing(payout).joinToString("") { "${it.wallet},${it.amount}\n" }

    /**
     * 누가 왜 했는지는 나중에 되짚어 볼 것이라 비워 두지 못하게 한다. 줄바꿈이나 DB에 넣을 수 없는 글자는 빈칸으로 바꾼다. 까닭을 두 줄로 적었다고
     * 멈춤을 거절하지는 않는다.
     */
    private fun written(text: String): String = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        .ifEmpty { throw Rejected(Reason.BAD_REQUEST, "제목, 이름, 까닭은 비워 둘 수 없습니다") }

    /** 엑셀이 저장한 CSV는 눈에 보이지 않는 글자(BOM)로 시작한다. */
    private fun lines(csv: String): List<Line> =
        csv.removePrefix("\uFEFF").lineSequence().withIndex().filter { it.value.isNotBlank() }.map { (index, text) ->
            val cells = text.split(',').map { it.trim().toLongOrNull() }
            val (wallet, amount) = if (cells.size == 2) cells else listOf(null, null)
            if (wallet == null || amount == null || amount !in 0..MOST) {
                throw Rejected(Reason.BAD_REQUEST, "${index + 1}번째 줄을 읽을 수 없습니다. '지갑,금액'이고 금액은 1조 원까지여야 합니다: ${text.take(40)}")
            }
            Line(wallet, amount)
        }.toList()
}
