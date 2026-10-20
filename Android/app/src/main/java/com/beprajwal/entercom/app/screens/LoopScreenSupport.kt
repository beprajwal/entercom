package com.beprajwal.entercom.app.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.app.loop.KeyDraft
import com.beprajwal.entercom.core.Text
import com.beprajwal.entercom.loop.LoopModelError
import com.beprajwal.entercom.loop.TemplateId
import com.beprajwal.entercom.ui.*

/** 44dp visual header plate in the approved 64dp glove target. */
@Composable
fun LoopHeader(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(12.dp), verticalAlignment=Alignment.CenterVertically) {
        HeaderPlate(onBack, Modifier.heightIn(min=64.dp).testTag("loop-back"), contentDescription="Back") { RadioText("BACK", maxLines=1) }
        Column(Modifier.weight(1f), verticalArrangement=Arrangement.spacedBy(2.dp)) {
            RadioText(title, style=FieldRadioType.title, color=FieldRadio.colors.ink, minScale=0.6f)
            if (subtitle != null) RadioText(subtitle, style=FieldRadioType.subtitle, color=FieldRadio.colors.inkMuted, minScale=0.6f)
        }
        trailing?.invoke(this)
    }
}

@Composable
fun TemplatePicker(selected: TemplateId, onSelected: (TemplateId) -> Unit, modifier: Modifier = Modifier) {
    val samples = mapOf(TemplateId.RIDE to "STOPPING · HAZARD · LEFT", TemplateId.TREK to "WAIT UP · HELP · WATER",
        TemplateId.HOME to "DINNER · HELP · DOOR", TemplateId.CUSTOM to "YOUR OWN SIX KEYS")
    Column(modifier.fillMaxWidth().selectableGroup(), verticalArrangement=Arrangement.spacedBy(10.dp)) {
        for (row in TemplateId.entries.chunked(2)) Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            for (id in row) PlateButton(onClick={onSelected(id)}, variant=if (selected==id) PlateVariant.Primary else PlateVariant.Neutral,
                minHeight=72.dp, modifier=Modifier.weight(1f).testTag("template-${id.name}").semantics { this.selected = selected==id }) {
                Column(Modifier.padding(horizontal=6.dp, vertical=6.dp), horizontalAlignment=Alignment.CenterHorizontally, verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    RadioText(id.displayName, minScale=0.6f)
                    RadioText(samples.getValue(id), style=FieldRadioType.machine(10), textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}

@Composable
fun KeyEditorFields(draft: KeyDraft, onDraftChange: (KeyDraft) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement=Arrangement.spacedBy(10.dp)) {
        draft.labels.forEachIndexed { index, label ->
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp), verticalAlignment=Alignment.CenterVertically) {
                val urgent = draft.urgent==index
                PlateButton(onClick={onDraftChange(draft.withUrgent(index))}, variant=if (urgent) PlateVariant.Urgent else PlateVariant.Neutral,
                    contentDescription=if(urgent) "Key ${index+1}, urgent" else "Make key ${index+1} urgent",
                    modifier=Modifier.width(84.dp).testTag("key-urgent-$index")) {
                    RadioText(if(urgent) "URGENT" else "KEY ${index+1}", style=FieldRadioType.operator(11,true,1f), minScale=0.5f)
                }
                LCDField(label, {onDraftChange(draft.withLabel(index,it))}, Modifier.weight(1f).testTag("key-label-$index"),
                    placeholder="LABEL", label="Key ${index+1} label", isError=when(val invalid=draft.validation) {
                        is LoopModelError.LabelLength -> invalid.index==index
                        is LoopModelError.DuplicateLabel -> invalid.index==index
                        else -> false
                    })
                RadioText("${Text.utf8Size(label)}/16", Modifier.width(44.dp), style=FieldRadioType.machine(12), color=FieldRadio.colors.inkMuted, minScale=0.5f)
            }
        }
        draft.validation?.let { invalid ->
            val message = when(invalid) {
                is LoopModelError.LabelLength -> "KEY ${invalid.index+1} NEEDS A LABEL · UP TO 16 BYTES"
                is LoopModelError.DuplicateLabel -> "KEY ${invalid.index+1} REPEATS ANOTHER KEY · EACH KEY NEEDS ITS OWN LABEL"
                is LoopModelError.UrgentCount -> "CHOOSE ONE URGENT KEY"
                else -> "SIX DIFFERENT KEYS · ONE URGENT"
            }
            LCDReadout(message, modifier=Modifier.testTag("draft-error"))
        }
    }
}
