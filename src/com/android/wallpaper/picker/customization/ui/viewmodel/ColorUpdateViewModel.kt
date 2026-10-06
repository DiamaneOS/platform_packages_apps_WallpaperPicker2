/*
 * Copyright (C) 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.wallpaper.picker.customization.ui.viewmodel

import android.annotation.ColorInt
import android.app.UiModeManager
import android.content.Context
import android.content.theming.ThemeStyle
import com.android.customization.picker.mode.data.repository.DarkModeStateRepository
import com.android.systemui.dynamiccolors.R.color as DColors
import com.android.systemui.monet.ColorScheme
import com.android.wallpaper.R
import com.android.wallpaper.system.UiModeManagerWrapper
import com.google.ux.material.libmonet.dynamiccolor.DynamicColor
import com.google.ux.material.libmonet.dynamiccolor.ColorSpec.SpecVersion
import com.google.ux.material.libmonet.dynamiccolor.DynamicScheme
import com.google.ux.material.libmonet.dynamiccolor.MaterialDynamicColors
import dagger.hilt.android.ActivityRetainedLifecycle
import dagger.hilt.android.lifecycle.RetainedLifecycle
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ActivityRetainedScoped
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@ActivityRetainedScoped
class ColorUpdateViewModel
@Inject
constructor(
    @ApplicationContext private val context: Context,
    activityRetainedLifecycle: ActivityRetainedLifecycle,
    private val darkModeStateRepository: DarkModeStateRepository,
    uiModeManager: UiModeManagerWrapper,
) {
    private val coroutineScope = RetainedLifecycleCoroutineScope(activityRetainedLifecycle)

    private val isPreviewEnabled = MutableStateFlow(false)

    /**
     * Flow that emits an event whenever the system colors are updated. This flow has a replay of 1,
     * so it will emit the last event to new subscribers.
     */
    private val _systemColorsUpdated: MutableSharedFlow<Unit> =
        MutableSharedFlow<Unit>(replay = 1).also { it.tryEmit(Unit) }
    val systemColorsUpdated = _systemColorsUpdated.asSharedFlow()

    /**
     * Flow that emits an event whenever the system colors are updated. This flow does not have a
     * replay, so it will not emit the last event to new subscribers.
     */
    private val _systemColorsUpdatedNoReplay: MutableSharedFlow<Unit> = MutableSharedFlow()
    val systemColorsUpdatedNoReplay = _systemColorsUpdatedNoReplay.asSharedFlow()

    private val previewingIsDarkMode: MutableStateFlow<Boolean?> = MutableStateFlow(null)
    private val systemIsDarkMode = darkModeStateRepository.isDarkMode
    val isDarkMode =
        combine(previewingIsDarkMode, systemIsDarkMode, isPreviewEnabled) {
                previewingIsDarkMode,
                systemIsDarkMode,
                isPreviewEnabled ->
                if (previewingIsDarkMode != null && isPreviewEnabled) previewingIsDarkMode
                else systemIsDarkMode
            }
            .distinctUntilChanged()

    /**
     * The system's colour contrast, as UiModeManager reports it (0 standard, 0.5 medium, 1 high).
     * DiamaneOS: SystemUI builds the colours it applies at this contrast, so the colour previews
     * are built at it too, and rebuilt when it changes.
     */
    val contrast: StateFlow<Float> =
        callbackFlow {
                val listener = UiModeManager.ContrastChangeListener { trySend(it) }
                uiModeManager.addContrastChangeListener(context.mainExecutor, listener)
                // The listener only reports changes.
                uiModeManager.getContrast()?.let { trySend(it) }
                awaitClose { uiModeManager.removeContrastChangeListener(listener) }
            }
            .stateIn(coroutineScope, SharingStarted.Eagerly, uiModeManager.getContrast() ?: 0f)

    private val previewingColors: MutableStateFlow<PreviewingColors?> = MutableStateFlow(null)
    private val previewingColorScheme: StateFlow<DynamicScheme?> =
        combine(previewingColors, contrast) { previewingColors, contrast ->
                previewingColors?.let {
                    ColorScheme(
                            it.colorSeeds,
                            it.isDarkMode,
                            it.style,
                            contrast.toDouble(),
                            SpecVersion.SPEC_2026,
                            DynamicScheme.DEFAULT_PLATFORM,
                        )
                        .materialScheme
                }
            }
            .stateIn(coroutineScope, SharingStarted.Eagerly, null)

    /**
     * DiamaneOS: the colours being previewed, or null when none are. The preview of the system's
     * Paper wallpaper shows them (WallpaperPreviewBinder), as applying them would.
     */
    val previewingWallpaperColors: StateFlow<PreviewingColors?> =
        combine(previewingColors, isPreviewEnabled) { previewing, isEnabled ->
                previewing?.takeIf { isEnabled }
            }
            .stateIn(coroutineScope, SharingStarted.Eagerly, null)

    private val colors: MutableList<Color> = mutableListOf()

    private inner class Color(private val colorResId: Int, dynamicColor: DynamicColor?) {
        private val color = MutableStateFlow(context.getColor(colorResId))
        val colorFlow =
            combine(color, previewingColorScheme, isPreviewEnabled) {
                systemColor,
                previewScheme,
                isEnabled ->
                if (previewScheme != null && isEnabled && dynamicColor != null) {
                    previewScheme.getArgb(dynamicColor)
                } else systemColor
            }

        fun update() {
            color.value = context.getColor(colorResId)
        }
    }

    private fun createColorFlow(colorResId: Int, dynamicColor: DynamicColor?): Flow<Int> {
        val color = Color(colorResId, dynamicColor)
        colors.add(color)
        return color.colorFlow
    }

    val colorPrimary =
        createColorFlow(DColors.materialColorPrimary, MaterialDynamicColors().primary())
    val colorPrimaryContainer =
        createColorFlow(
            DColors.materialColorPrimaryContainer,
            MaterialDynamicColors().primaryContainer(),
        )
    val colorPrimaryFixedDim =
        createColorFlow(
            DColors.materialColorPrimaryFixedDim,
            MaterialDynamicColors().primaryFixedDim(),
        )
    val colorOnPrimary =
        createColorFlow(DColors.materialColorOnPrimary, MaterialDynamicColors().onPrimary())
    val colorOnPrimaryContainer =
        createColorFlow(
            DColors.materialColorOnPrimaryContainer,
            MaterialDynamicColors().onPrimaryContainer(),
        )
    val colorOnPrimaryFixed =
        createColorFlow(
            DColors.materialColorOnPrimaryFixed,
            MaterialDynamicColors().onPrimaryFixed(),
        )
    val colorOnPrimaryFixedVariant =
        createColorFlow(
            DColors.materialColorOnPrimaryFixedVariant,
            MaterialDynamicColors().onPrimaryFixedVariant(),
        )
    val colorSecondary =
        createColorFlow(DColors.materialColorSecondary, MaterialDynamicColors().secondary())
    val colorOnSecondary =
        createColorFlow(DColors.materialColorOnSecondary, MaterialDynamicColors().onSecondary())
    val colorSecondaryContainer =
        createColorFlow(
            DColors.materialColorSecondaryContainer,
            MaterialDynamicColors().secondaryContainer(),
        )
    val colorOnSecondaryContainer =
        createColorFlow(
            DColors.materialColorOnSecondaryContainer,
            MaterialDynamicColors().onSecondaryContainer(),
        )
    val colorSurfaceContainer =
        createColorFlow(
            DColors.materialColorSurfaceContainer,
            MaterialDynamicColors().surfaceContainer(),
        )
    val colorOnSurface =
        createColorFlow(DColors.materialColorOnSurface, MaterialDynamicColors().onSurface())
    val colorOnSurfaceVariant =
        createColorFlow(
            DColors.materialColorOnSurfaceVariant,
            MaterialDynamicColors().onSurfaceVariant(),
        )
    val colorSurfaceContainerHigh =
        createColorFlow(
            DColors.materialColorSurfaceContainerHigh,
            MaterialDynamicColors().surfaceContainerHigh(),
        )
    val colorSurfaceContainerHighest =
        createColorFlow(
            DColors.materialColorSurfaceContainerHighest,
            MaterialDynamicColors().surfaceContainerHighest(),
        )
    val colorSurfaceBright =
        createColorFlow(DColors.materialColorSurfaceBright, MaterialDynamicColors().surfaceBright())
    val colorOutline =
        createColorFlow(DColors.materialColorOutline, MaterialDynamicColors().outline())

    // Custom day/night color pairing
    val floatingToolbarBackground =
        createColorFlow(
            R.color.floating_toolbar_background,
            if (!context.resources.configuration.isNightModeActive) {
                MaterialDynamicColors().surfaceBright()
            } else {
                MaterialDynamicColors().surfaceContainerHigh()
            },
        )

    // Custom colors
    val themedIconColor = createColorFlow(R.color.themed_icon_color, null)
    val themedIconBackgroundColor = createColorFlow(R.color.themed_icon_background_color, null)

    fun previewColors(@ColorInt colorSeed: Int, @ThemeStyle.Type style: Int, isDarkMode: Boolean) {
        previewingColors.value = PreviewingColors(listOf(colorSeed), style, isDarkMode)
        previewingIsDarkMode.value = isDarkMode
    }

    fun previewColors(
        @ColorInt colorSeeds: List<Int>,
        @ThemeStyle.Type style: Int,
        isDarkMode: Boolean,
    ) {
        if (colorSeeds.isEmpty()) return
        previewingColors.value = PreviewingColors(colorSeeds, style, isDarkMode)
        previewingIsDarkMode.value = isDarkMode
    }

    fun resetPreview() {
        previewingColors.value = null
        previewingIsDarkMode.value = null
    }

    fun setPreviewEnabled(isEnabled: Boolean) {
        isPreviewEnabled.value = isEnabled
    }

    fun updateColors() {
        // Launch a coroutine scope and use emit rather than tryEmit to make sure the update always
        // emits successfully.
        coroutineScope.launch {
            _systemColorsUpdated.emit(Unit)
            _systemColorsUpdatedNoReplay.emit(Unit)
        }
        colors.forEach { it.update() }
    }

    fun updateDarkModeAndColors() {
        darkModeStateRepository.refreshIsDarkMode()
        // Colors always need an update when dark mode is updated
        updateColors()
    }

    data class PreviewingColors(
        @ColorInt val colorSeeds: List<Int>,
        @ThemeStyle.Type val style: Int,
        val isDarkMode: Boolean,
    ) {
        init {
            require(colorSeeds.isNotEmpty())
        }

        @get:ColorInt
        val colorSeed: Int
            get() = colorSeeds.first()
    }

    class RetainedLifecycleCoroutineScope(val lifecycle: RetainedLifecycle) :
        CoroutineScope, RetainedLifecycle.OnClearedListener {

        override val coroutineContext: CoroutineContext =
            SupervisorJob() + Dispatchers.Main.immediate

        init {
            lifecycle.addOnClearedListener(this)
        }

        override fun onCleared() {
            coroutineContext.cancel()
        }
    }

    companion object {
        const val COLOR_ANIMATION_DURATION_MILLIS = 500L
    }
}
