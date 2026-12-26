package com.pointrecall.wallet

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
        wallets.pay(key, wallet, body.amount)

    @PostMapping("/payments/{payment}/cancel")
    @ResponseStatus(HttpStatus.CREATED)
    fun cancel(@RequestHeader(KEY) key: String, @PathVariable payment: String): Request = wallets.cancel(key, payment)

    @PostMapping("/wallets/{wallet}/transfers")
    @ResponseStatus(HttpStatus.CREATED)
    fun send(@RequestHeader(KEY) key: String, @PathVariable wallet: Long, @RequestBody body: Transfer): Request =
        wallets.send(key, wallet, body.to, body.amount)

    @PostMapping("/wallets/{wallet}/repayments")
    @ResponseStatus(HttpStatus.CREATED)
    fun repay(@RequestHeader(KEY) key: String, @PathVariable wallet: Long, @RequestBody body: Repayment): Request =
        wallets.repay(key, wallet, body.payout, body.amount)

    private companion object {
        const val KEY = "Idempotency-Key"
    }
}
