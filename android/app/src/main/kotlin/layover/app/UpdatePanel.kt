package layover.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Offers a newer version of the app and shows how its download gets on. */
@Composable
fun UpdatePanel(release: Release, progress: Float?, problem: String?, onUpdate: () -> Unit) = Panel {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("ZaBu ${release.version} is out", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            FilledTonalButton(onClick = onUpdate, enabled = progress == null) { Text(if (progress == null) "Update" else "Downloading") }
        }
        if (progress != null) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
        if (problem != null) Text(problem, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
        if (release.notes.isNotEmpty()) Text(release.notes, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 6, overflow = TextOverflow.Ellipsis)
    }
}
