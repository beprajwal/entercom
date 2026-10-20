package com.beprajwal.entercom.app.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.beprajwal.entercom.app.loop.KeyDraft
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.LoopTemplate
import com.beprajwal.entercom.loop.TemplateId
import com.beprajwal.entercom.ui.*

@Composable
fun KeyEditorScreen(loop: Loop, draft: KeyDraft, choice: TemplateId, onDraftChange: (KeyDraft) -> Unit,
    onTemplateChange: (TemplateId) -> Unit, onSave: (LoopTemplate) -> Unit, onCancel: () -> Unit, error: String? = null) {
    ScreenScaffold(header = { LoopHeader("EDIT KEYS", onCancel, subtitle = loop.name) }, actions = {
        PlateButton("SAVE", { draft.template?.let(onSave) }, Modifier.testTag("save-keys"), PlateVariant.Primary, enabled = draft.template != null)
        PlateButton("CANCEL", onCancel, Modifier.testTag("cancel-keys"))
    }) {
        SectionLabel("TEMPLATE")
        TemplatePicker(choice, onTemplateChange)
        RadioText("KEYS · TAP ONE TO MAKE IT URGENT", style = FieldRadioType.section, maxLines = Int.MAX_VALUE)
        KeyEditorFields(draft, onDraftChange)
        error?.let { LoopReadout(it) }
    }
}
