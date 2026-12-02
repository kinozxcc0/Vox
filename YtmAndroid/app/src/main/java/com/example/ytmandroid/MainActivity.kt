package com.example.ytmandroid

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Color(0xFF101010))) {
                MusicHome()
            }
        }
    }
}

@Composable
private fun MusicHome() {
    val songs = listOf("City Lights", "Slow Drive", "Midnight Rain")
    var query by remember { mutableStateOf("") }
    var selectedSong by remember { mutableStateOf(songs.first()) }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .safeDrawingPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("ytm-rs", style = MaterialTheme.typography.headlineMedium)

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search songs") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(songs.filter { it.contains(query, ignoreCase = true) }) { song ->
                    Card(
                        onClick = { selectedSong = song },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(song, modifier = Modifier.padding(16.dp))
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Now playing", style = MaterialTheme.typography.labelMedium)
                    Text(selectedSong, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}