package com.mvrk.vrka

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class UpdateAllComponentsUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun renderFooter(
        widthDp: Int,
        fontScale: Float,
        componentMap: Map<String, ComponentStatus>,
        batchState: BatchOperationState,
        batchResult: ComponentBatchResult? = null,
        locale: Locale = Locale.ENGLISH,
        themeMode: ThemeMode = ThemeMode.DARK,
        amoled: Boolean = true,
    ): Context {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply {
            this.fontScale = fontScale
            setLocale(locale)
        }
        val localized = base.createConfigurationContext(config)
        val uiState = resolveUpdateAllUiState(componentMap, batchState, batchResult)
        val statusText = resolveComponentsFooterStatus(localized, uiState, componentMap)
        val layoutDirection = if (locale.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides localized,
                LocalResources provides localized.resources,
                LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                LocalLayoutDirection provides layoutDirection,
            ) {
                VrkaTheme(themeMode = themeMode, amoled = amoled, fontPreference = FontPreference.VRKA_FONT) {
                    Box(modifier = Modifier.width(widthDp.dp)) {
                        SettingsGroupCard {
                            row {
                                ComponentsFooterActionsRow(
                                    checkActionText = localized.getString(R.string.btn_check_all_updates),
                                    updateActionText = localized.getString(R.string.btn_update_all),
                                    checkEnabled = uiState.availability != UpdateAllUiAvailability.CHECKING &&
                                        uiState.availability != UpdateAllUiAvailability.UPDATING,
                                    updateEnabled = uiState.enabled,
                                    isChecking = uiState.availability == UpdateAllUiAvailability.CHECKING,
                                    isUpdating = uiState.availability == UpdateAllUiAvailability.UPDATING,
                                    footerStatus = statusText,
                                    onCheckAll = {},
                                    onUpdateAll = {},
                                )
                            }
                        }
                    }
                }
            }
        }
        return localized
    }

    @Test
    fun beforeCheckUpdateAllIsDisabledWithVisibleExplanation() {
        val ctx = renderFooter(
            widthDp = 360,
            fontScale = 1.0f,
            componentMap = mapOf(
                ComponentUpdateManager.ID_YTDLP to ComponentStatus(ComponentUpdateManager.ID_YTDLP, "yt-dlp", "2026.10.01"),
                ComponentUpdateManager.ID_UBLOCK to ComponentStatus(ComponentUpdateManager.ID_UBLOCK, "uBlock Origin", "1.74.0"),
            ),
            batchState = BatchOperationState.IDLE,
        )
        composeRule.onNodeWithText(ctx.getString(R.string.btn_check_all_updates)).assertIsEnabled().assertIsDisplayed()
        composeRule.onNodeWithText(ctx.getString(R.string.btn_update_all)).assertIsNotEnabled().assertIsDisplayed()
        composeRule.onNodeWithText(ctx.getString(R.string.update_all_need_check)).assertIsDisplayed()
    }

    @Test
    fun partialFailureAtLargeFontScaleAndRtlStacksCleanlyWithoutClipping() {
        val map = mapOf(
            ComponentUpdateManager.ID_YTDLP to ComponentStatus(
                id = ComponentUpdateManager.ID_YTDLP,
                name = "yt-dlp",
                installedVersion = "2026.11.23",
                latestVersion = "2026.11.23",
                checkState = ComponentCheckState.UP_TO_DATE,
                updateState = ComponentUpdateState.UPDATE_SUCCESS,
            ),
            ComponentUpdateManager.ID_UBLOCK to ComponentStatus(
                id = ComponentUpdateManager.ID_UBLOCK,
                name = "uBlock Origin",
                installedVersion = "1.73.0",
                latestVersion = "1.74.0",
                checkState = ComponentCheckState.UPDATE_AVAILABLE,
                updateState = ComponentUpdateState.UPDATE_FAILED,
            ),
        )
        val batchResult = ComponentBatchResult(
            attemptedIds = listOf(ComponentUpdateManager.ID_YTDLP, ComponentUpdateManager.ID_UBLOCK),
            updatedIds = listOf(ComponentUpdateManager.ID_YTDLP),
            failedIds = listOf(ComponentUpdateManager.ID_UBLOCK),
        )
        val ctx = renderFooter(
            widthDp = 300,
            fontScale = 1.3f,
            componentMap = map,
            batchState = BatchOperationState.FAILED,
            batchResult = batchResult,
            locale = Locale.forLanguageTag("ar"),
            themeMode = ThemeMode.LIGHT,
            amoled = false,
        )
        val checkLabel = ctx.getString(R.string.btn_check_all_updates)
        val updateLabel = ctx.getString(R.string.btn_update_all)
        composeRule.onNodeWithText(checkLabel).assertIsEnabled().assertIsDisplayed()
        composeRule.onNodeWithText(updateLabel).assertIsEnabled().assertIsDisplayed()

        val checkBounds = composeRule.onNodeWithText(checkLabel).getUnclippedBoundsInRoot()
        val updateBounds = composeRule.onNodeWithText(updateLabel).getUnclippedBoundsInRoot()
        assertTrue(updateBounds.right <= 300.dp)
        assertTrue(checkBounds.right <= 300.dp)
        assertTrue(
            "Stacked actions or side-by-side actions must not overlap",
            updateBounds.top >= checkBounds.bottom || updateBounds.left >= checkBounds.right || checkBounds.left >= updateBounds.right,
        )
    }
}
