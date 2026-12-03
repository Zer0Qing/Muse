package io.zer0.muse.data.prompttemplate

private val builtInField = Regex("""(?<![\\\{])\{([\p{L}][\p{L}\p{N}_ -]{0,39})\}(?!\})""")
private val customField = Regex("""(?<![\\\{])\{[?？]([\p{L}][\p{L}\p{N}_ -]{0,39})\}(?!\})""")
private val legacyBuiltInIds = setOf(
    "bi_write_email", "bi_write_article", "bi_translate_zh_en", "bi_translate_en_zh",
    "bi_summarize", "bi_summarize_meeting", "bi_code_review", "bi_code_explain",
    "bi_code_refactor", "bi_learn_concept", "bi_learn_quiz", "bi_creative_story",
    "bi_creative_brainstorm",
)

internal class PromptTemplateDraft(template: PromptTemplate) {
    private val content = template.content
    private val pattern = if (template.id in legacyBuiltInIds) builtInField else customField

    val fields: List<String> = pattern.findAll(content)
        .map { it.groupValues[1].trimEnd() }
        .distinct()
        .toList()

    fun render(values: Map<String, String>): String = pattern.replace(content) { field ->
        values[field.groupValues[1].trimEnd()]?.takeIf { it.isNotBlank() } ?: field.value
    }
}
