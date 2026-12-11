package app.dmgram.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** How long the line waits for the page to report ready once the WebView itself has finished loading. */
private const val AFTER_LOAD_MS = 5_000L

/**
 * A 2 dp line in the text color, like a quiet browser progress bar. Warm tabs never show it.
 *
 * WebView progress reaches 100 well before Instagram has drawn anything useful, so the line stays (indeterminate)
 * until the page reports ready, for at most [AFTER_LOAD_MS] after the load finished.
 */
@Composable
fun LoadingOverlay(progress: Int, ready: Boolean) {
    val loaded = progress >= 100
    var gaveUp by remember { mutableStateOf(false) }
    LaunchedEffect(loaded, ready) {
        gaveUp = false
        if (loaded && !ready) {
            delay(AFTER_LOAD_MS)
            gaveUp = true
        }
    }
    val loading = !ready && !gaveUp
    AnimatedVisibility(visible = loading, enter = fadeIn(), exit = fadeOut()) {
        val color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f)
        val modifier = Modifier.fillMaxWidth().height(2.dp)
        if (progress <= 0 || loaded) {
            LinearProgressIndicator(
                modifier = modifier,
                color = color,
                trackColor = Color.Transparent,
                strokeCap = StrokeCap.Butt,
                gapSize = 0.dp,
            )
        } else {
            LinearProgressIndicator(
                progress = { progress.coerceIn(0, 100) / 100f },
                modifier = modifier,
                color = color,
                trackColor = Color.Transparent,
                strokeCap = StrokeCap.Butt,
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
        }
    }
}
