package com.neutrino.shared.android.ui

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.VerbatimTtsAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withAnnotation

/** `maxLines` for a name in a list: [lines], or as many as it takes once the text is large and a line holds only a few letters. */
@Composable
fun linesUnlessLarge(lines: Int = 1): Int = if (LocalDensity.current.fontScale >= 1.5f) Int.MAX_VALUE else lines

/** A code that TalkBack reads out character by character. As a word it can't be copied down or compared. */
@OptIn(ExperimentalTextApi::class)
fun spelledOut(code: String): AnnotatedString = buildAnnotatedString { withAnnotation(VerbatimTtsAnnotation(code)) { append(code) } }

/**
 * Whether TalkBack, Voice Access, Switch Access or the like is on. Only for what is drawn and would need
 * hundreds of elements for them that nobody else has a use for.
 */
@Composable
fun isAccessibilityOn(): Boolean {
    val manager = LocalContext.current.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
    var on by remember { mutableStateOf(manager.isEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.AccessibilityStateChangeListener { on = it }
        manager.addAccessibilityStateChangeListener(listener)
        on = manager.isEnabled
        onDispose { manager.removeAccessibilityStateChangeListener(listener) }
    }
    return on
}
