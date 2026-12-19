package io.github.abukarenko.androidradio

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun DirectoryDialog(stations: List<Station>, dismiss: () -> Unit, add: (Station) -> Unit) {
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var query by rememberSaveable { mutableStateOf("") }
    var field by rememberSaveable { mutableStateOf(DirectoryField.NAME) }
    var searching by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<DirectoryStation>>(emptyList()) }
    val savedAddresses = remember(stations) { stations.mapTo(HashSet()) { StationFile.key(it.url) } }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Поиск станций") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it.take(120) }, singleLine = true, enabled = !searching,
                    label = { Text(when (field) {
                        DirectoryField.NAME -> "Например, SomaFM"
                        DirectoryField.TAG -> "Например, jazz"
                        DirectoryField.COUNTRY -> "Например, KG"
                    }) }, modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    DirectoryField.entries.forEach { option ->
                        FilterChip(selected = field == option, onClick = { field = option },
                            enabled = !searching, label = { Text(option.label, maxLines = 1) })
                    }
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = query.isNotBlank() && !searching,
                    onClick = {
                        keyboard?.hide()
                        val submittedQuery = query
                        val submittedField = field
                        searching = true
                        message = null
                        results = emptyList()
                        scope.launch {
                            try {
                                results = StationDirectory.search(submittedQuery, submittedField)
                                if (results.isEmpty()) message = "Станции не найдены."
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                message = "Каталог недоступен. Проверь интернет и повтори поиск."
                            } finally {
                                searching = false
                            }
                        }
                    }
                ) { Text(if (searching) "Ищем…" else "Найти онлайн") }
                Text("Запрос отправляется в каталог Radio Browser.", style = MaterialTheme.typography.bodySmall)
                message?.let { Text(it) }
                if (results.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 250.dp)) {
                    items(results, key = { it.station.id }) { item ->
                        val saved = StationFile.key(item.station.url) in savedAddresses
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(item.station.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (item.details.isNotBlank()) Text(item.details,
                                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            TextButton(onClick = { add(item.station) }, enabled = !saved) {
                                Text(if (saved) "Есть" else "Добавить")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Готово") } }
    )
}
