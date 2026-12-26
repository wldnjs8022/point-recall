package com.pointrecall.wallet

import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** 이용자가 부르는 API. 돈을 움직이는 요청에는 이용자가 정한 번호(Idempotency-Key)를 붙인다. 답을 못 받았으면 같은 번호로 다시 보내면 된다. */
@RestController
@RequestMapping("/api")
class WalletController(private val wallets: Wallets, private val reader: WalletReader) {

    data class Payment(val amount: Long)
    data class Transfer(val to: Long, val amount: Long)
    data class Repayment(val payout: Long, val amount: Long)

    @GetMapping("/wallets/{wallet}")
    fun show(@PathVariable wallet: Long): WalletView = reader.read(wallet)

    @PostMapping("/wallets/{wallet}/payments")
    @ResponseStatus(HttpStatus.CREATED)
    fun pay(@RequestHeader(KEY) key: String, @PathVariable wallet: Long, @RequestBody body: Payment): Request =
        wallets.pay(checked(key), wallet, body.amount)

    @PostMapping("/payments/{payment}/cancel")
    @ResponseStatus(HttpStatus.CREATED)
    fun cancel(@RequestHeader(KEY) key: String, @PathVariable payment: String): Request = wallets.cancel(checked(key), payment)

    @PostMapping("/wallets/{wallet}/transfers")
    @ResponseStatus(HttpStatus.CREATED)
    fun send(@RequestHeader(KEY) key: String, @PathVariable wallet: Long, @RequestBody body: Transfer): Request =
        wallets.send(checked(key), wallet, body.to, body.amount)

    @PostMapping("/wallets/{wallet}/repayments")
    @ResponseStatus(HttpStatus.CREATED)
    fun repay(@RequestHeader(KEY) key: String, @PathVariable wallet: Long, @RequestBody body: Repayment): Request =
        wallets.repay(checked(key), wallet, body.payout, body.amount)

    /** 결제를 취소할 때 그 번호가 주소에 들어간다. 그래서 주소에 그대로 쓸 수 있는 글자만 받는다. */
    private fun checked(key: String): String =
        if (FORM.matches(key)) key else throw Rejected(Reason.BAD_REQUEST, "요청 번호는 영문, 숫자, - . _ 로 100자까지입니다")

    private companion object {
        const val KEY = "Idempotency-Key"
        val FORM = Regex("[A-Za-z0-9._-]{1,100}")
    }
}
