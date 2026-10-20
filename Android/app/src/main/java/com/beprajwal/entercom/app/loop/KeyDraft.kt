package com.beprajwal.entercom.app.loop

import com.beprajwal.entercom.core.Text
import com.beprajwal.entercom.loop.LoopModelError
import com.beprajwal.entercom.loop.LoopModelException
import com.beprajwal.entercom.loop.LoopTemplate
import com.beprajwal.entercom.loop.PresetKey
import com.beprajwal.entercom.loop.TemplateId

/** Six editable keys, with one urgent index; existing model validation is the authority. */
class KeyDraft(labels: List<String> = DEFAULT_LABELS, val urgent: Int = 1) {
    private val values = labels.toList()
    val labels: List<String> get() = values.toList()
    val validation: LoopModelError? get() = try { build(); null } catch (invalid: LoopModelException) { invalid.error }
    val template: LoopTemplate? get() = try { build() } catch (_: LoopModelException) { null }

    fun withLabel(index: Int, text: String): KeyDraft {
        require(index in values.indices)
        val fitted = Text.trimmed(Text.uppercased(text), PresetKey.MAX_LABEL_BYTES)
        return KeyDraft(values.mapIndexed { i, label -> if (i == index) fitted else label }, urgent)
    }
    fun withUrgent(index: Int): KeyDraft = KeyDraft(values, index)
    private fun build(): LoopTemplate {
        val keys = values.mapIndexed { index, label -> PresetKey(Text.uppercased(label.trim(Text::isWhitespace)), index == urgent) }
        val id = LoopTemplate.builtIns.firstOrNull { it.keys == keys }?.id ?: TemplateId.CUSTOM
        return LoopTemplate(id, keys)
    }
    override fun equals(other: Any?): Boolean = other is KeyDraft && values == other.values && urgent == other.urgent
    override fun hashCode(): Int = 31 * values.hashCode() + urgent

    companion object {
        private val DEFAULT_LABELS = listOf("OK", "HELP", "WAIT", "ON MY WAY", "WHERE ARE YOU?", "DONE")
        fun from(template: LoopTemplate): KeyDraft = KeyDraft(template.keys.map { it.label }, template.keys.indexOfFirst { it.urgent })
    }
}
