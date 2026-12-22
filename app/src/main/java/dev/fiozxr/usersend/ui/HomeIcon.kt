package dev.fiozxr.usersend.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.fiozxr.usersend.R
import kotlinx.coroutines.delay

/**
 * The animated blue paper-plane icon on the home (Receive) page. Frames are
 * extracted from the reference GIF so the animation matches it exactly.
 */
@Composable
fun AnimatedHomeIcon(
    modifier: Modifier = Modifier,
    animated: Boolean = true,
) {
    val context = LocalContext.current
    val frames = remember {
        FRAME_RES.map { id ->
            BitmapFactory.decodeResource(context.resources, id).asImageBitmap()
        }
    }
    var index by remember { mutableIntStateOf(0) }

    LaunchedEffect(animated) {
        if (!animated) {
            index = 0
            return@LaunchedEffect
        }
        while (true) {
            frames.indices.forEach { i ->
                index = i
                delay(FRAME_MS[i].toLong())
            }
        }
    }

    Image(
        bitmap = frames[index.coerceIn(frames.indices)],
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = modifier.semantics { contentDescription = "UserSend icon" },
    )
}

private val FRAME_MS = intArrayOf(30, 40, 30, 30, 40, 30, 30, 40, 30, 30, 40, 30, 30, 40, 30, 30, 40)

private val FRAME_RES = intArrayOf(
    R.drawable.ic_home_anim_00,
    R.drawable.ic_home_anim_01,
    R.drawable.ic_home_anim_02,
    R.drawable.ic_home_anim_03,
    R.drawable.ic_home_anim_04,
    R.drawable.ic_home_anim_05,
    R.drawable.ic_home_anim_06,
    R.drawable.ic_home_anim_07,
    R.drawable.ic_home_anim_08,
    R.drawable.ic_home_anim_09,
    R.drawable.ic_home_anim_10,
    R.drawable.ic_home_anim_11,
    R.drawable.ic_home_anim_12,
    R.drawable.ic_home_anim_13,
    R.drawable.ic_home_anim_14,
    R.drawable.ic_home_anim_15,
    R.drawable.ic_home_anim_16,
)
