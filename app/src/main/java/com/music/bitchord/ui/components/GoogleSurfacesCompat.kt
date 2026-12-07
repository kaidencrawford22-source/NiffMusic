package com.music.bitchord.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * The Google quick theme's helpers, which Cloud Sync's screens were written
 * against. NiffMusic does not have that theme, so the surface is always
 * "none" and the callers fall back to their own fill.
 */
@Composable
fun googleTheme(): Boolean = false

/** The Google theme's control fill, or null in any other theme. */
@Composable
fun googleSurfaceHigh(): Color? = null
