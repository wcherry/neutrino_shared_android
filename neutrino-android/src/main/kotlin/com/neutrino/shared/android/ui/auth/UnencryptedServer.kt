package com.neutrino.shared.android.ui.auth

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.neutrino.shared.android.LocalNeutrinoAccount
import com.neutrino.shared.core.api.ServerConnection

/** Asks before an unencrypted server is used. */
@Composable
internal fun UnencryptedServerDialog(connection: ServerConnection, onAccept: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(connection.warningTitle) },
        text = { Text(connection.warning) },
        confirmButton = { TextButton(onClick = onAccept) { Text("Use anyway", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * The same warning for someone who was signed in before the apps asked. Each app puts it over its
 * signed-in screens; it shows until it is answered, once.
 */
@Composable
fun UnencryptedServerNotice() {
    val settings = LocalNeutrinoAccount.current.settings
    val connection = settings.connection
    var showing by remember(connection) { mutableStateOf(settings.needsConsent(connection)) }
    if (!showing) return
    AlertDialog(
        onDismissRequest = {},
        title = { Text(connection.warningTitle) },
        text = { Text("${connection.warning} To stop using this server, sign out in Settings.") },
        confirmButton = {
            TextButton(onClick = { settings.acceptUnencrypted(connection); showing = false }) { Text("Keep using it") }
        },
    )
}
