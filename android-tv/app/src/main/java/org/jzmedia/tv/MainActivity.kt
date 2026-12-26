package org.jzmedia.tv

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import org.jzmedia.tv.ui.generated.DesignTokens
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme
import org.jzmedia.tv.ui.TvApp
import org.jzmedia.tv.ui.TvTypography

/** Debug milestones only. Never use titles, resource URLs or connection identifiers as stages. */
internal fun startupMark(stage: String) {
    if (BuildConfig.DEBUG) {
        val elapsed = if (android.os.Build.VERSION.SDK_INT >= 24)
            SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
        else SystemClock.elapsedRealtime()
        android.util.Log.d("JzStartup", "$elapsed $stage")
    }
}

class MainActivity : ComponentActivity() {
    private val lastInteraction = mutableLongStateOf(SystemClock.elapsedRealtime())

    override fun onUserInteraction() {
        super.onUserInteraction()
        lastInteraction.longValue = SystemClock.elapsedRealtime()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        startupMark("create")
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                typography = TvTypography,
                colorScheme = darkColorScheme(
                    primary = DesignTokens.Accent,
                    onPrimary = DesignTokens.TextStrong,
                    background = DesignTokens.Background,
                    onBackground = DesignTokens.Text,
                    surface = DesignTokens.SurfaceRaised,
                    onSurface = DesignTokens.Text,
                ),
            ) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
                    TvApp(onExit = ::finish, lastInteraction = lastInteraction)
                }
            }
        }
    }
}
