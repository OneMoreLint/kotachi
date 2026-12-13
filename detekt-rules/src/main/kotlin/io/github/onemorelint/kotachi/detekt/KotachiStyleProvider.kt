package io.github.onemorelint.kotachi.detekt

import dev.detekt.api.RuleName
import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider

/** Rule set `kotachi-style`, configured in `config/detekt/detekt.yml`. */
class KotachiStyleProvider : RuleSetProvider {
    override val ruleSetId = RuleSetId("kotachi-style")

    override fun instance(): RuleSet = RuleSet(
        ruleSetId,
        mapOf(
            RuleName("IfStatementBraces") to ::IfStatementBraces,
            RuleName("LineLength") to ::LineLength,
        ),
    )
}
