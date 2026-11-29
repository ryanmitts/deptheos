package com.deptheos.app.settings

import android.content.ActivityNotFoundException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.deptheos.app.BuildConfig
import com.deptheos.app.R
import com.deptheos.app.engine.Blocking
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.ErrorMessage

/** The repository's files, bundled as assets by the app's build (`licenses` in android/app/build.gradle.kts). */
internal const val LICENSE_FILE = "LICENSE.md"
internal const val NOTICES_FILE = "THIRD_PARTY_NOTICES.txt"

/** About Deptheos: version, license, third-party notices and source. */
@Composable
internal fun AboutPage(model: AppModel, navigation: SettingsNavigation) {
    val links = LocalUriHandler.current
    val noBrowser = stringResource(R.string.about_no_browser)
    // With no browser to open it, the link says so instead of ending the app.
    fun open(uri: String) {
        try {
            links.openUri(uri)
        } catch (e: ActivityNotFoundException) {
            model.error = ErrorMessage(null, noBrowser)
        } catch (e: IllegalArgumentException) {
            model.error = ErrorMessage(null, noBrowser)
        }
    }
    SettingsColumn {
        ValueRow(
            stringResource(R.string.about_version),
            stringResource(R.string.about_version_value, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString()),
        )
        SectionFooter(stringResource(R.string.about_license_footer))
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        ListItem(
            headlineContent = { Text(stringResource(R.string.about_license)) },
            modifier = Modifier.clickable { navigation.push(SettingsPage.LICENSE) },
        )
        ListItem(
            headlineContent = { Text(stringResource(R.string.about_notices)) },
            modifier = Modifier.clickable { navigation.push(SettingsPage.NOTICES) },
        )
        ListItem(
            headlineContent = { Text(stringResource(R.string.about_source)) },
            modifier = Modifier.clickable { open("https://github.com/ryanmitts/deptheos") },
        )
        ListItem(
            headlineContent = { Text(stringResource(R.string.about_privacy)) },
            modifier = Modifier.clickable { open("https://deptheos.com/privacy/") },
        )
    }
}

/**
 * A bundled text file, a line per row: the notices run to about a
 * megabyte, which one Text can't lay out smoothly.
 */
@Composable
internal fun BundledText(file: String) {
    val context = LocalContext.current
    val missing = stringResource(R.string.about_missing, file)
    val lines by produceState<List<String>?>(null, file) {
        value = Blocking.run {
            try {
                context.assets.open(file).bufferedReader().use { it.readLines() }
            } catch (e: java.io.IOException) {
                listOf(missing)
            }
        }
    }
    val shown = lines
    if (shown == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp)) {
        itemsIndexed(shown) { _, line ->
            Text(
                line,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
            )
        }
    }
}
