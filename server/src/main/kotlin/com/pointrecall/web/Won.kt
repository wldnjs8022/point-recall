package com.pointrecall.web

/** 사람에게 보이는 글에 쓰는 금액. 12,000원 */
fun Long.won(): String = "%,d원".format(this)
