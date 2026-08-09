package dev.phantom.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.phantom.platform.BlePermissions
import dev.phantom.profile.AdvertiseModeChoice

private const val AUTO_MODE = "from profile"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Scaffold { insets ->
                    PhantomScreen(Modifier.padding(insets))
                }
            }
        }
    }
}

@Composable
private fun PhantomScreen(modifier: Modifier = Modifier) {
    val vm: PhantomViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { vm.refreshPermissions() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text("Phantom", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            "a BLE peripheral defined by a committed profile",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(16.dp))

        state.capabilityFailure?.let { reason ->
            Banner(
                text = reason,
                background = MaterialTheme.colorScheme.errorContainer,
                foreground = MaterialTheme.colorScheme.onErrorContainer,
            )
        }

        if (state.notificationsFlowing) {
            Banner(
                text = "Stack accepted ${state.notificationsAccepted} notification(s) for a subscribed " +
                    "central. That only says the local stack took the payload — confirm the bytes on the " +
                    "second phone, not here.",
                background = Color(0xFF1B5E20),
                foreground = Color.White,
            )
        }

        Spacer(Modifier.height(12.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Column(Modifier.padding(12.dp)) {
                StatRow("advertising as", state.advertisedName ?: "—")
                StatRow("connected centrals", state.connected.toString())
                StatRow("subscribed", state.subscribers.toString())
                StatRow("notifications accepted", state.notificationsAccepted.toString())
            }
        }

        Spacer(Modifier.height(12.dp))

        Picker("profile", state.fixtures, state.selectedFixture, state.running) { vm.selectFixture(it) }

        // Android offers three coarse modes rather than an interval, so overriding what a profile's
        // intervalMs resolved to is the only way to measure the gap against a real stack.
        Picker(
            label = "advertise mode",
            options = listOf(AUTO_MODE) + AdvertiseModeChoice.entries.map { it.token },
            selected = state.modeOverride?.token ?: AUTO_MODE,
            disabled = state.running,
        ) { token ->
            vm.selectMode(AdvertiseModeChoice.entries.firstOrNull { it.token == token })
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!state.permissionsGranted) {
                Button(onClick = { permissionLauncher.launch(BlePermissions.required.toTypedArray()) }) {
                    Text("Grant Bluetooth permissions")
                }
            } else if (state.running) {
                Button(onClick = vm::stop) { Text("Stop") }
            } else {
                Button(onClick = vm::start) { Text("Start advertising") }
            }
        }

        EventLog(state.log, Modifier.fillMaxSize())
    }
}

@Composable
private fun Picker(
    label: String,
    options: List<String>,
    selected: String?,
    disabled: Boolean,
    onSelect: (String) -> Unit,
) {
    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        items(options) { option ->
            FilterChip(
                selected = option == selected,
                onClick = { onSelect(option) },
                enabled = !disabled,
                label = { Text(option.removeSuffix(".json"), fontSize = 12.sp) },
            )
        }
    }
}

@Composable
private fun Banner(text: String, background: Color, foreground: Color) {
    Text(
        text = text,
        color = foreground,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(background)
            .padding(12.dp),
    )
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun EventLog(log: List<PhantomViewModel.LogLine>, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()

    LaunchedEffect(log.size) {
        if (log.isNotEmpty()) listState.animateScrollToItem(log.lastIndex)
    }

    LazyColumn(
        state = listState,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(8.dp),
    ) {
        items(log) { line ->
            Text(
                text = "%7d  %s".format(line.sinceStartMs, line.text),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
