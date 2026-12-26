package com.onlinereader.source.rule

enum class RuleMode {
    DEFAULT,
    CSS,
    XPATH,
    JSON_PATH,
    REGEX,
}

enum class CombinatorOp {
    OR,
    AND,
    INTERLEAVE,
}

data class RegexReplacement(
    val pattern: String,
    val replacement: String = "",
    val replaceFirst: Boolean = false,
)

data class PutDirective(
    val key: String,
    val valueRule: String,
)

data class ParsedRule(
    val raw: String,
    val reverseList: Boolean = false,
    val stages: List<RuleStage>,
    val usesJs: Boolean,
)

sealed interface RuleStage {
    data class Expression(
        val expr: RuleExpr,
        val putDirectives: List<PutDirective> = emptyList(),
        val regexReplacement: RegexReplacement? = null,
    ) : RuleStage

    data class Js(
        val script: String,
    ) : RuleStage
}

sealed interface RuleExpr {
    data class Combined(
        val op: CombinatorOp,
        val operands: List<RuleExpr>,
    ) : RuleExpr

    data class Leaf(
        val mode: RuleMode,
        val pattern: String,
        val hasInlineTemplate: Boolean = false,
        val hasGetDirective: Boolean = false,
        val regexReplacement: RegexReplacement? = null,
        val putDirectives: List<PutDirective> = emptyList(),
    ) : RuleExpr
}
