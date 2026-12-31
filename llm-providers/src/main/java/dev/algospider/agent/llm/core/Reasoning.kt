package dev.algospider.agent.llm.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class ReasoningLevel(val budgetTokens: Int, val effort: String) {
    @SerialName("off") OFF(0, "none"),
    @SerialName("auto") AUTO(-1, "auto"),
    @SerialName("low") LOW(1_500, "low"),
    @SerialName("medium") MEDIUM(4_096, "medium"),
    @SerialName("high") HIGH(12_000, "high"),
    @SerialName("xhigh") XHIGH(16_000, "xhigh");

    val isEnabled: Boolean
        get() = this != OFF

    companion object {
        fun fromBudgetTokens(budgetTokens: Int?): ReasoningLevel {
            return entries.minByOrNull { kotlin.math.abs(it.budgetTokens - (budgetTokens ?: AUTO.budgetTokens)) }
                ?: AUTO
        }
    }
}
