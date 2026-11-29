package com.deptheos.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel

/** What the last stack left out, in the engine's words, over the photo until tapped or the next stack. */
@Composable
fun StackNotice(model: AppModel, modifier: Modifier = Modifier) {
    val notice = model.notice ?: return
    val hide = stringResource(R.string.notice_hide)
    Surface(
        modifier
            .padding(horizontal = 16.dp)
            .widthIn(max = 420.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .clickable(onClickLabel = hide) { model.notice = null },
        shape = RoundedCornerShape(16.dp),
        color = Color.Black.copy(alpha = 0.7f),
    ) {
        Text(
            notice,
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodySmall,
            color = Color.White,
            textAlign = TextAlign.Center,
        )
    }
}
