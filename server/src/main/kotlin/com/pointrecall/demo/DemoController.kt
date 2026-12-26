package com.pointrecall.demo

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@ConditionalOnBooleanProperty("recall.demo")
class DemoController(private val shoppers: Shoppers) {

    @GetMapping("/api/demo/deeds")
    fun deeds(): List<Shoppers.Deed> = shoppers.recent()
}
