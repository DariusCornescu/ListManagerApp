package com.darius.listmanager.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.darius.listmanager.R
import com.darius.listmanager.network.GoogleLinkDTO
import com.darius.listmanager.ui.components.AppPrimaryButton
import com.darius.listmanager.ui.components.AppSecondaryButton
import com.darius.listmanager.ui.components.AppTextField
import com.darius.listmanager.ui.components.BannerTone
import com.darius.listmanager.ui.components.SheetBody
import com.darius.listmanager.ui.components.StatusBanner

@Composable
internal fun GoogleButton(text: String, onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp),
    ) {
        Image(painterResource(R.drawable.ic_google_g), contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
    }
}

/** Asks for the password that lets Google be connected to an account. */
@Composable
internal fun GooglePasswordContent(
    title: String,
    message: String,
    busy: Boolean,
    error: String?,
    onConfirm: (password: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    fun submit() {
        if (password.isNotBlank() && !busy) onConfirm(password)
    }

    SheetBody(Modifier.verticalScroll(rememberScrollState())) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.ExtraBold)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (error != null) StatusBanner(error, tone = BannerTone.Error)
            AppTextField(
                value = password,
                onValueChange = { password = it },
                label = "Parolă",
                enabled = !busy,
                isPassword = true,
                keyboardType = KeyboardType.Password,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                AppPrimaryButton(
                    text = "Conectează",
                    onClick = { submit() },
                    enabled = password.isNotBlank(),
                    loading = busy,
                )
                // The server may already be connecting the account; leaving now would not undo it.
                AppSecondaryButton("Anulează", onDismiss, enabled = !busy)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooglePasswordSheet(
    title: String,
    message: String,
    busy: Boolean,
    error: String?,
    onConfirm: (password: String) -> Unit,
    onDismiss: () -> Unit,
) {
    // Read inside the sheet state, which is created once and outlives each value of [busy].
    val waiting by rememberUpdatedState(busy)
    ModalBottomSheet(
        onDismissRequest = { if (!waiting) onDismiss() },
        sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            // Swipe, back and a tap outside must not close it while the answer is on its way.
            confirmValueChange = { it != SheetValue.Hidden || !waiting },
        ),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        GooglePasswordContent(title, message, busy, error, onConfirm, onDismiss)
    }
}

/** The "Cont Google" card on the account screen. */
@Composable
internal fun GoogleAccountSection(
    link: GoogleLinkDTO,
    busy: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    AccountHeading("Cont Google")
    Surface(color = scheme.surface, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Column(
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(16.dp),
        ) {
            if (link.linked) {
                Column {
                    Text("Conectat", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    Text(link.email ?: "-", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
                if (link.has_password) {
                    AppSecondaryButton("Deconectează Google", onDisconnect, enabled = !busy)
                } else {
                    Text(
                        "Ca să poți deconecta Google, setează întâi o parolă din „Editează profilul”.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            } else {
                Text(
                    "Conectează contul tău Google ca să intri fără parolă.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                GoogleButton("Conectează Google", onConnect, enabled = !busy)
            }
        }
    }
}
