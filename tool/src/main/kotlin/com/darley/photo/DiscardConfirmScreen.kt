package com.darley.photo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp

/**
 * Guard shown when leaving the editor with unsaved changes. The editor's Back
 * arrow funnels through EditorViewModel.onBackPressed(), which pushes this
 * screen instead of leaving. Result: true = discard and leave, false = stay.
 * (The SDK's LightModal is a 2-second transient overlay, so a real screen is
 * the supported blocking-confirmation pattern.)
 */
class DiscardConfirmScreen(sealedActivity: SealedLightActivity) :
    SimpleLightScreen<Boolean>(sealedActivity) {

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = { goBack(false) },
                    ),
                    center = LightTopBarCenter.Text("Unsaved changes"),
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 1f.gridUnitsAsDp()),
                ) {
                    LightText(
                        text = "Leaving now throws away the edits you have not saved.",
                        variant = LightTextVariant.Copy,
                    )
                    LightText(
                        text = "To keep them, go back and tap SAVE first - every save is a new copy, the original stays untouched.",
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                    )
                }
                LightBottomBar(
                    items = listOf(
                        LightBarButton.Text(text = "KEEP EDITING", onClick = { goBack(false) }),
                        LightBarButton.Text(text = "DISCARD", onClick = { goBack(true) }),
                    ),
                )
            }
        }
    }
}
