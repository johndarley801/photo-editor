package com.darley.photo

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightMedia
import com.thelightphone.sdk.shared.getOrNull
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.callRemoteServiceMethod
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PickerViewModel(private val media: LightMedia) : LightViewModel<Unit>() {
    val images = kotlinx.coroutines.flow.MutableStateFlow<List<LightMedia.Item.Image>>(emptyList())
    val note = kotlinx.coroutines.flow.MutableStateFlow<String?>("Loading photos...")

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val perm = callRemoteServiceMethod(
                LightServiceMethod.GetPermission,
                LightServiceMethod.GetPermission.Request("android.permission.READ_MEDIA_IMAGES"),
            )
            val result = perm.getOrNull()?.permissionResult
            if (result == LightServiceMethod.GetPermission.Result.Denied ||
                result == LightServiceMethod.GetPermission.Result.BlockedByServer
            ) {
                note.value = "Photo access is off. Allow it when LightOS asks, then retry."
                return@launch
            }
            val library = withContext(Dispatchers.IO) { media.loadImages(300) }
            images.value = library.items
            note.value = if (library.items.isEmpty()) {
                "No photos found. If LightOS asked for photo access, allow it and retry."
            } else {
                null
            }
        }
    }
}

class PickerScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, PickerViewModel>(sealedActivity) {

    override val viewModelClass: Class<PickerViewModel>
        get() = PickerViewModel::class.java

    override fun createViewModel() = PickerViewModel(lightContext.media)

    @Composable
    override fun Content() {
        val images by viewModel.images.collectAsState()
        val note by viewModel.note.collectAsState()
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
                        onClick = { goBack() },
                    ),
                    center = LightTopBarCenter.Text("Pick a photo"),
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )
                note?.let {
                    LightText(
                        text = it,
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                    )
                    LightText(
                        text = "RETRY",
                        variant = LightTextVariant.Copy,
                        modifier = Modifier
                            .lightClickable { viewModel.refresh() }
                            .padding(1f.gridUnitsAsDp()),
                    )
                }
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 0.5f.gridUnitsAsDp()),
                ) {
                    items(images, key = { it.id }) { item ->
                        val thumb by produceState<ImageBitmap?>(initialValue = null, item.id) {
                            value = lightContext.media.decodeImage(item)
                        }
                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .padding(1f.gridUnitsAsDp() / 4)
                                .lightClickable {
                                    navigateTo(screenFactory = { sa -> EditorScreen(sa, item.id) })
                                },
                        ) {
                            thumb?.let {
                                Image(
                                    bitmap = it,
                                    contentDescription = item.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
