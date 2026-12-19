package app.marvis.gateway.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.marvis.gateway.R

/** Marvis 品牌图标：黑马 + 红围巾。 */
@Composable
fun MarvisLogo(modifier: Modifier = Modifier, size: Dp = 40.dp) {
    Image(
        painter = painterResource(R.drawable.marvis_logo),
        contentDescription = "Marvis",
        modifier = modifier.size(size),
    )
}
