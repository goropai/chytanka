package io.github.goropai.chytanka.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.pow

/** Рівні швидкості автопрокрутки: кожен наступний на п'яту частину швидший, від 2 до 64 dp за секунду. */
object AutoScroll {
    val levels = 1..20
    fun speed(level: Int) = 2f * 1.2f.pow(level.coerceIn(levels) - 1)
}

/** Панель автопрокрутки. Під час руху ховається сама; торкання тексту зупиняє рух і показує її знову. */
@Composable
fun AutoScrollBar(running: Boolean, level: Int, modifier: Modifier = Modifier, setLevel: (Int) -> Unit, toggle: () -> Unit, close: () -> Unit) {
    var shown by remember { mutableStateOf(true) }
    LaunchedEffect(running, level) { shown = true; if (running) { delay(3500); shown = false } }
    AnimatedVisibility(shown, modifier, enter = fadeIn(), exit = fadeOut()) {
        Surface(Modifier.padding(12.dp), RoundedCornerShape(20.dp), tonalElevation = 4.dp, shadowElevation = 6.dp) {
            Row(Modifier.fillMaxWidth().padding(8.dp, 6.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.Default.Close, "Завершити автопрокрутку") }
                IconButton({ setLevel(level - 1) }, enabled = level > AutoScroll.levels.first) { Icon(Icons.Default.Remove, "Повільніше") }
                Text("Швидкість $level", Modifier.widthIn(min = 96.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                IconButton({ setLevel(level + 1) }, enabled = level < AutoScroll.levels.last) { Icon(Icons.Default.Add, "Швидше") }
                FilledIconButton(toggle) { Icon(if (running) Icons.Default.Pause else Icons.Default.PlayArrow, if (running) "Пауза" else "Продовжити") }
            }
        }
    }
}
