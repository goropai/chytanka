package io.github.goropai.chytanka.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp

/**
 * Нижній аркуш, що не дістає до рядка стану. Інакше верхній відступ змінюється, щойно аркуш потягнути,
 * це зсуває його назад, і він тремтить під пальцем.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(close: () -> Unit, full: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val height = LocalConfiguration.current.screenHeightDp
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(full), contentWindowInsets = { WindowInsets.navigationBars }) { Column(Modifier.heightIn(max = minOf(height * 86 / 100, height - 110).dp), content = content) }
}
