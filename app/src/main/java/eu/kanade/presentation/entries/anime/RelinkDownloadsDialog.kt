package eu.kanade.presentation.entries.anime

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadRelinker
import eu.kanade.tachiyomi.ui.entries.anime.AnimeViewModel

@Composable
fun RelinkDownloadsDialog(
    state: AnimeViewModel.Dialog.RelinkDownloads,
    onDismissRequest: () -> Unit,
    onConfirm: (scanResult: AnimeDownloadRelinker.ScanResult, moveFiles: Boolean) -> Unit,
) {
    if (state.isScanning || state.isApplying) {
        AlertDialog(
            onDismissRequest = { /* Während Scan/Kopiervorgang nicht schließen */ },
            title = {
                Text(
                    text = if (state.isScanning) {
                        "Ordner wird gescannt…"
                    } else {
                        "Downloads werden zugeordnet…"
                    },
                )
            },
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 8.dp),
                ) {
                    CircularProgressIndicator()
                    Spacer(modifier = Modifier.width(16.dp))
                    Text(
                        text = if (state.isScanning) {
                            "Suche nach Episoden und Videodateien im ausgewählten Ordner."
                        } else {
                            "Dateien werden in den aktuellen Download-Ordner übernommen. Bitte App geöffnet lassen."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {},
        )
        return
    }

    val scanResult = state.scanResult ?: return
    var moveFiles by remember(scanResult.folderUri) { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text("Downloads zuordnen") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Ordner: ${scanResult.folderName}",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                if (scanResult.matched.isEmpty() && scanResult.unmatched.isEmpty()) {
                    Text(
                        text = "Keine Videodateien oder Episoden-Unterordner gefunden. Bitte wähle direkt den Ordner des jeweiligen Animes aus.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text(
                        text = buildString {
                            append("Neu zuzuordnen: ${scanResult.linkableCount}")
                            if (scanResult.alreadyDownloadedCount > 0) {
                                append(" • Bereits verknüpft: ${scanResult.alreadyDownloadedCount}")
                            }
                            if (scanResult.unmatched.isNotEmpty()) {
                                append(" • Nicht erkannt: ${scanResult.unmatched.size}")
                            }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )

                    HorizontalDivider()

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(scanResult.matched) { item ->
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = item.sourceFile.name.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = buildString {
                                        append("→ Ep. ${formatEpisodeNumber(item.episode.episodeNumber)}: ${item.episode.name}")
                                        if (item.alreadyDownloaded) append(" (bereits vorhanden)")
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (item.alreadyDownloaded) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (scanResult.unmatched.isNotEmpty()) {
                            item {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Nicht zugeordnet (${scanResult.unmatched.size}):",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            items(scanResult.unmatched) { file ->
                                Text(
                                    text = "• ${file.name.orEmpty()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    if (scanResult.linkableCount > 0) {
                        HorizontalDivider()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { moveFiles = !moveFiles },
                        ) {
                            Checkbox(
                                checked = moveFiles,
                                onCheckedChange = { moveFiles = it },
                            )
                            Text(
                                text = if (scanResult.isSameAnimeDir) {
                                    "Ordner direkt umbenennen (spart Speicher)"
                                } else {
                                    "Dateien verschieben statt kopieren"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text("Abbrechen")
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(scanResult, moveFiles) },
                enabled = scanResult.linkableCount > 0,
            ) {
                Text("Zuordnen (${scanResult.linkableCount})")
            }
        },
    )
}
