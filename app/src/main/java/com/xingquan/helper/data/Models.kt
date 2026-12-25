package com.xingquan.helper.data

/**
 * 单个兑换码的执行结果分类。
 * 只做最粗的区分：成功 / 未成功（详情里原样记录弹窗文案）/ 触发验证 / 执行异常 / 没有提示。
 * 具体的“为什么没成功”（已过期、已达上限、已被使用…）不再拆类别，直接记兑换后弹出来的原文。
 */
enum class Status(val label: String) {
    SUCCESS("兑换成功"),
    FAIL("未成功"),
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
