package com.beprajwal.entercom.app.loop

import com.beprajwal.entercom.core.Text
import com.beprajwal.entercom.loop.*
import org.junit.Assert.*
import org.junit.Test

class KeyDraftTest {
    @Test fun customDefaultsAreSixKeysWithHelpUrgent() {
        val draft = KeyDraft()
        assertEquals(listOf("OK", "HELP", "WAIT", "ON MY WAY", "WHERE ARE YOU?", "DONE"), draft.labels)
        assertEquals(1, draft.urgent); assertNull(draft.validation)
        assertEquals(TemplateId.CUSTOM, draft.template!!.id)
        assertEquals(listOf(false,true,false,false,false,false), draft.template!!.keys.map { it.urgent })
    }
    @Test fun editsUppercaseAndFitUtf8WithoutSplittingCharacters() {
        val edited = KeyDraft().withLabel(0, "é".repeat(20))
        assertEquals("É".repeat(8), edited.labels[0]); assertTrue(Text.utf8Size(edited.labels[0]) <= 16)
        val emoji = KeyDraft().withLabel(0, "👨‍👩‍👧‍👦")
        assertEquals("", emoji.labels[0])
        assertTrue(emoji.validation is LoopModelError.LabelLength)
    }
    @Test fun whitespaceIsTrimmedWhenBuildingAndBlankIsInvalid() {
        val labels = KeyDraft().labels.toMutableList().also { it[0] = "  ready  " }
        assertEquals("READY", KeyDraft(labels).template!!.keys.first().label)
        labels[0] = "   "
        assertEquals(LoopModelError.LabelLength(0), KeyDraft(labels).validation)
        assertNull(KeyDraft(labels).template)
    }
    @Test fun duplicateLabelsUseExistingModelValidation() {
        val labels = KeyDraft().labels.toMutableList().also { it[0] = "help" }
        assertEquals(LoopModelError.DuplicateLabel(1), KeyDraft(labels).validation)
        assertNull(KeyDraft(labels).template)
    }
    @Test fun wrongCountAndUrgentSelectionAreInvalid() {
        assertEquals(LoopModelError.WrongKeyCount(1), KeyDraft(listOf("OK")).validation)
        assertEquals(LoopModelError.UrgentCount(0), KeyDraft(urgent = -1).validation)
        assertEquals(LoopModelError.UrgentCount(0), KeyDraft(urgent = 6).validation)
    }
    @Test fun builtInKeysRecoverTheirTemplateIdAndChangedKeysBecomeCustom() {
        for (template in LoopTemplate.builtIns) {
            val draft = KeyDraft.from(template)
            assertEquals(template, draft.template)
            assertEquals(TemplateId.CUSTOM, draft.withLabel(0, "NEW").template!!.id)
        }
    }
    @Test fun selectingUrgentMovesTheSingleUrgentFlag() {
        val draft = KeyDraft().withUrgent(4)
        assertEquals(1, draft.template!!.keys.count { it.urgent })
        assertTrue(draft.template!!.keys[4].urgent)
    }
    @Test fun draftDoesNotMutateEarlierInputOrSnapshots() {
        val input = KeyDraft().labels.toMutableList()
        val before = KeyDraft(input); val after = before.withLabel(0, "READY")
        input[0] = "EXTERNAL"
        assertEquals("OK", before.labels[0]); assertEquals("READY", after.labels[0])
    }
}
