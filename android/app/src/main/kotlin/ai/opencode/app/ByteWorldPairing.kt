package ai.opencode.app

import ai.opencode.core.R as CoreR
import ai.opencode.core.ui.OpenCodeErrorText
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeSheetHandle
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.OpenCodeIcon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * ByteWorld desktop pairing: paste the pairing link btweditor-opencode shows (or scan its QR
 * code). The link carries an OpenTunnel public address and a one-time code; confirming hands it
 * to the app's normal pairing flow, which redeems the code and connects to the desktop's OpenCode
 * server over that tunnel.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ByteWorldPairingSheet(
    onDismiss: () -> Unit,
    onScan: () -> Unit,
    onPair: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val emptyMessage = stringResource(R.string.bw_pair_empty)
    val submit = {
        if (text.isBlank()) {
            error = emptyMessage
        } else {
            val result = validatePairing(text)
            val link = result.getOrNull()
            if (link == null) {
                error = pairingProblem(result.exceptionOrNull()?.message.orEmpty())
            } else {
                error = null
                onPair(text)
            }
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.statusBarsPadding(),
        sheetState = sheetState,
        dragHandle = { OpenCodeSheetHandle() },
        shape = OpenCodeShape.sheetTop,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(Modifier.fillMaxWidth().heightIn(min = 40.dp), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.bw_pair_title),
                    style = OpenCodeTextStyles.headline,
                    color = OpenCodeTheme.colors.text,
                    modifier = Modifier.semantics { heading() },
                )
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.CenterStart)) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            }
            Text(
                stringResource(R.string.bw_pair_description),
                style = OpenCodeTextStyles.body,
                color = OpenCodeTheme.colors.secondaryText,
            )
            OpenCodeTextField(
                value = text,
                onValueChange = {
                    text = it
                    error = null
                },
                modifier = Modifier.fillMaxWidth(),
                label = stringResource(R.string.bw_pair_link_label),
                placeholder = stringResource(R.string.bw_pair_link_placeholder),
                isError = error != null,
                minLines = 2,
                maxLines = 4,
            )
            error?.let { OpenCodeErrorText(it) }
            OpenCodePrimaryButton(onClick = submit, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.bw_pair_connect))
            }
            OpenCodeSecondaryButton(onClick = onScan, modifier = Modifier.fillMaxWidth()) {
                OpenCodeIcon(SFSymbol.QrcodeViewfinder, contentDescription = null, size = 18.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.bw_pair_scan))
            }
        }
    }
}
