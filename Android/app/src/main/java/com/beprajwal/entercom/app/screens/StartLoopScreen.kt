package com.beprajwal.entercom.app.screens

import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.beprajwal.entercom.app.loop.KeyDraft
import com.beprajwal.entercom.core.Text
import com.beprajwal.entercom.loop.*
import com.beprajwal.entercom.ui.*

@Composable
fun StartLoopScreen(name: String, choice: TemplateId, draft: KeyDraft, onNameChange: (String) -> Unit,
    onTemplateChange: (TemplateId) -> Unit, onDraftChange: (KeyDraft) -> Unit, onStart: (String, LoopTemplate) -> Unit,
    onBack: () -> Unit, modifier: Modifier = Modifier, error: String? = null,
) {
    val fittedName = LoopConfig.fittingName(Text.uppercased(name.trim(Text::isWhitespace)))
    val template = draft.template
    val valid = fittedName.isNotEmpty() && template != null
    ScreenScaffold(modifier, header={LoopHeader("START A LOOP", onBack)}, actions={
        PlateButton("START", {if(valid) onStart(fittedName, requireNotNull(template))}, Modifier.testTag("start-submit"), variant=PlateVariant.Primary, enabled=valid)
        PlateButton("BACK", onBack, Modifier.testTag("start-back"))
    }) {
        RadioText("LOOP NAME", Modifier.fillMaxWidth(), style=FieldRadioType.section, color=FieldRadio.colors.ink, minScale=0.6f)
        LCDField(name, {onNameChange(LoopConfig.fittingName(Text.uppercased(it)))}, Modifier.testTag("loop-name"), placeholder="SUNDAY RIDE", label="Loop name")
        RadioText("WHAT'S IT FOR?", Modifier.fillMaxWidth(), style=FieldRadioType.section, color=FieldRadio.colors.ink, minScale=0.6f)
        TemplatePicker(choice,onTemplateChange)
        RadioText("KEYS FOR THIS LOOP", Modifier.fillMaxWidth(), style=FieldRadioType.section, color=FieldRadio.colors.ink, minScale=0.6f)
        if(choice==TemplateId.CUSTOM) KeyEditorFields(draft,onDraftChange)
        else if(template!=null) KeyPreviewGrid(template.keys.map {KeyLabel(it.label,it.urgent)})
        if(error!=null) LCDReadout(error, modifier=Modifier.testTag("start-error"))
    }
}
