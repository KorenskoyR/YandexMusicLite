package com.korenskoy.yandexmusic.presentation.main.components

import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.download.PathCheck
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogDefaults
import com.korenskoy.yandexmusic.presentation.hifi.MetalPillButton

/**
 * Where the system's folder window is missing (some head units): the flash drive's path typed by hand. The app
 * tries to write there and says how it went; a usable path is taken at once. [noDrive] — the system shows the
 * app no drive at all: said first, in amber.
 */
@Composable
internal fun StoragePathRow(
    check: PathCheck?,
    noDrive: Boolean,
    onCheck: (String) -> Unit,
    candidates: List<String> = emptyList(),
    lastError: String? = null,
    onClearError: () -> Unit = {}
) {
    var open by rememberSaveable { mutableStateOf(false) }
    var path by rememberSaveable { mutableStateOf("") }
    // The answer belongs to the path it was given for: typing on hides it
    var checkedFor by rememberSaveable { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    // The system lets the app read and write a drive by its path only with the storage permission: asked for here,
    // once, instead of the commands over adb the Monjaro's owners had to type
    var storageDenied by rememberSaveable { mutableStateOf(false) }
    val askStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        storageDenied = granted.values.any { !it }
        checkedFor = path
        onCheck(path)
    }
    val askAllFiles = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (path.isNotBlank()) {
            checkedFor = path
            onCheck(path)
        }
    }
    val submit = {
        if (path.isNotBlank()) {
            val missing = StoragePermission.missing(context)
            if (missing.isNotEmpty()) {
                askStorage.launch(missing.toTypedArray())
            } else {
                storageDenied = false
                checkedFor = path
                onCheck(path)
            }
        }
    }
    val palette = HiFi.palette
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 14.dp)) {
        if (!lastError.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.danger.copy(alpha = 0.14f))
                    .border(1.dp, palette.danger.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                    .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = palette.danger, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(lastError, color = palette.textPrimary, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.weight(1f))
                IconButton(onClick = onClearError) {
                    Icon(Icons.Rounded.Close, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        if (noDrive) {
            Text(
                stringResource(R.string.settings_storage_no_drive),
                color = palette.warning, fontSize = 13.sp, lineHeight = 18.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.warning.copy(alpha = 0.12f))
                    .border(1.dp, palette.warning.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            )
            Spacer(Modifier.height(10.dp))
        }
        if (!open) {
            GlassPillButton(stringResource(R.string.settings_storage_path), onClick = { open = true }, icon = Icons.Rounded.Edit, height = 44.dp)
            return@Column
        }
        Text(stringResource(R.string.settings_storage_path_title), color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (candidates.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.settings_storage_candidates), color = palette.textSecondary, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                candidates.forEach { candidate ->
                    val selected = path == candidate
                    Text(
                        text = candidate,
                        color = if (selected) palette.textPrimary else palette.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) palette.textPrimary.copy(alpha = 0.14f) else palette.ground.copy(alpha = 0.4f))
                            .border(
                                1.dp,
                                if (selected) palette.textPrimary.copy(alpha = 0.45f) else palette.hairline,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable {
                                path = candidate
                                submit()
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val field: @Composable (Modifier) -> Unit = { modifier ->
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it.take(MAX_PATH) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    placeholder = { Text(stringResource(R.string.settings_storage_path_hint)) },
                    colors = HiFiDialogDefaults.textFieldColors(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = modifier
                )
            }
            val button: @Composable (Modifier) -> Unit = { modifier ->
                MetalPillButton(stringResource(R.string.settings_storage_path_check), onClick = submit, modifier = modifier, height = 52.dp, enabled = path.isNotBlank())
            }
            // A narrow sheet: the button under the field, so neither is squeezed
            if (maxWidth >= 340.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    field(Modifier.weight(1f))
                    Spacer(Modifier.width(10.dp))
                    button(Modifier.width(132.dp))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    field(Modifier.fillMaxWidth())
                    button(Modifier.fillMaxWidth())
                }
            }
        }
        val shown = check.takeIf { checkedFor != null && checkedFor == path }
        if (shown != null) {
            val ok = shown is PathCheck.Ok
            Row(
                Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    if (ok) Icons.Rounded.Check else Icons.Rounded.ErrorOutline, contentDescription = null,
                    tint = if (ok) palette.success else palette.warning, modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    when (shown) {
                        is PathCheck.Ok -> stringResource(R.string.settings_storage_path_ok, formatSize(shown.freeBytes))
                        PathCheck.NotFound -> stringResource(R.string.settings_storage_path_not_found)
                        PathCheck.ReadOnly -> stringResource(R.string.settings_storage_path_readonly)
                        PathCheck.NoSpace -> stringResource(R.string.settings_storage_path_no_space)
                        PathCheck.PermissionNeeded -> stringResource(R.string.settings_storage_path_no_permission)
                        PathCheck.NotWritable -> stringResource(
                            if (storageDenied) R.string.settings_storage_path_no_permission else R.string.settings_storage_path_not_writable
                        )
                    },
                    color = if (ok) palette.success else palette.warning, fontSize = 14.sp, lineHeight = 19.sp
                )
            }
            val needsPermission = shown == PathCheck.PermissionNeeded || (shown == PathCheck.NotWritable && storageDenied)
            if (needsPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !StoragePermission.canManageAllFiles()) {
                Spacer(Modifier.height(10.dp))
                GlassPillButton(
                    text = stringResource(R.string.settings_storage_grant_all_files),
                    onClick = {
                        runCatching { askAllFiles.launch(StoragePermission.allFilesAccessIntent(context)) }
                            .onFailure { err -> Log.w("StoragePathRow", "All-files settings unavailable", err) }
                    },
                    height = 40.dp
                )
            }
        }
    }
}

private const val MAX_PATH = 200
