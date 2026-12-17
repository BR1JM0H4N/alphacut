@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.alphacut.ui

import android.text.format.DateUtils
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.alphacut.AppViewModel
import app.alphacut.R
import app.alphacut.fmtSize
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: AppViewModel, snack: SnackbarHostState, onPick: () -> Unit, onGrant: () -> Unit) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = { LargeTopAppBar(title = { Text("AlphaCut") }, scrollBehavior = scroll) },
        snackbarHost = { SnackbarHost(snack) }
    ) { pad ->
        LazyColumn(
            modifier = Modifier.padding(pad),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item { Hero(onPick) }
            if (!vm.hasAccess) item { AccessCard(onGrant) }
            item { PrivacyRow() }
            if (vm.recent.isNotEmpty()) {
                item { Text("Recent exports", style = MaterialTheme.typography.titleMedium) }
                items(vm.recent, key = { it.path }) { f ->
                    RecentRow(f, onOpen = { vm.view(f) }, onDelete = { vm.askDelete(f) })
                }
            }
        }
    }
}

@Composable
private fun Hero(onPick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Card(
        shape = RoundedCornerShape(32.dp),
        colors = CardDefaults.cardColors(containerColor = cs.primaryContainer),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier
                .background(Brush.linearGradient(listOf(cs.primaryContainer, cs.tertiaryContainer)))
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Box(
                Modifier
                    .size(88.dp)
                    .background(Brush.linearGradient(listOf(cs.primary, cs.tertiary)), RoundedCornerShape(28.dp)),
                contentAlignment = Alignment.Center
            ) {
                Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = Modifier.size(88.dp))
            }
            Text("Cut people out of any video", style = MaterialTheme.typography.headlineSmall, color = cs.onPrimaryContainer)
            Text(
                "Make a matte, a green screen, or a packed alpha video. Refine the edges live before you export.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onPrimaryContainer
            )
            Button(onClick = onPick) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Choose video")
            }
        }
    }
}

@Composable
private fun AccessCard(onGrant: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Card(colors = CardDefaults.cardColors(containerColor = cs.errorContainer), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Default.Warning, contentDescription = null, tint = cs.onErrorContainer)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("File access needed", style = MaterialTheme.typography.titleSmall, color = cs.onErrorContainer)
                Text(
                    "To save exports to Movies/AlphaCut, allow \"All files access\".",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onErrorContainer
                )
            }
            Button(onClick = onGrant) { Text("Allow") }
        }
    }
}

@Composable
private fun PrivacyRow() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Text(
            "100% offline. AlphaCut has no internet permission, so your videos never leave your phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun RecentRow(f: File, onOpen: () -> Unit, onDelete: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)
    ) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(f.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val ago = DateUtils.getRelativeTimeSpanString(f.lastModified()).toString()
                Text(
                    "${fmtSize(f.length())} · $ago",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = "Delete") }
        }
    }
}
