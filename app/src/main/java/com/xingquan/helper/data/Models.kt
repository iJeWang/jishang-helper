package com.xingquan.helper.data

/**
 * 单个兑换码的执行结果分类：
 * 兑换成功（无障碍读到成功界面） / 兑换失败（5 秒内未读到成功界面） / 触发验证 / 执行异常。
 * 成功时详情只记录成功页里的券名（不含优惠金额/过期时间，券详情页无障碍读不到）。
 */
enum class Status(val label: String) {
    SUCCESS("兑换成功"),
    FAIL("兑换失败"),
    RISK("触发验证"),
    ERROR("执行异常"),
    UNKNOWN("没有提示")
}

data class RedeemResult(
    val code: String,
    val status: Status,
    val detail: String = ""
)

/** 持久化的“每个兑换码最近一次结果”，用于在 App 的兑换码列表右侧逐条显示 */
data class CodeResult(
    val code: String,
    val status: Status,
    val detail: String = "",
    val time: Long = 0L
)
