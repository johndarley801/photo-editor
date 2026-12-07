package com.darley.photo

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightFileShare
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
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

class SavedEditsViewModel(
    private val fileShare: LightFileShare,
) : LightViewModel<Unit>() {
    val files = kotlinx.coroutines.flow.MutableStateFlow<List<LightFileShare.LightFile>>(emptyList())
    val note = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val selected = kotlinx.coroutines.flow.MutableStateFlow<LightFileShare.LightFile?>(null)
    val status = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        refresh()
    }

    fun refresh() {
        val list = fileShare.list("edits")
            .filter { it.isFile && it.name.endsWith(".jpg") }
            .sortedByDescending { it.name }
        files.value = list
        note.value = if (list.isEmpty()) {
            "No saved edits yet. Edit a photo and tap SAVE - every version lands here, and in Photo Editor in the Tool Manager."
        } else {
            null
        }
    }

    suspend fun decode(name: String, maxEdge: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        fileShare.readStream("edits/$name") { PhotoCodec.decode(it.readBytes(), maxEdge) }
            ?.asImageBitmap()
    }

    fun select(f: LightFileShare.LightFile?) {
        selected.value = f
        status.value = null
    }

    fun deleteSelected() {
        val f = selected.value ?: return
        fileShare.delete("edits/${f.name}")
        selected.value = null
        refresh()
    }

}

class SavedEditsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, SavedEditsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SavedEditsViewModel>
        get() = SavedEditsViewModel::class.java

    override fun createViewModel() = SavedEditsViewModel(lightContext.fileShare)

    @Composable
    override fun Content() {
        val sel by viewModel.selected.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()
        LightTheme(colors = themeColors) {
            val current = sel
            if (current != null) Viewer(current) else Grid()
        }
    }

    @Composable
    private fun Grid() {
        val files by viewModel.files.collectAsState()
        val note by viewModel.note.collectAsState()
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
                center = LightTopBarCenter.Text("Saved edits"),
                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
            )
            note?.let {
                LightText(
                    text = it,
                    variant = LightTextVariant.Detail,
                    lighten = true,
                    modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 0.5f.gridUnitsAsDp()),
            ) {
                items(files, key = { it.name }) { item ->
                    val thumb by produceState<ImageBitmap?>(initialValue = null, item.name) {
                        value = viewModel.decode(item.name, 512)
                    }
                    Box(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .padding(1f.gridUnitsAsDp() / 4)
                            .lightClickable { viewModel.select(item) },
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

    @Composable
    private fun Viewer(item: LightFileShare.LightFile) {
        val status by viewModel.status.collectAsState()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(LightThemeTokens.colors.background),
        ) {
            LightTopBar(
                leftButton = LightBarButton.LightIcon(
                    icon = LightIcons.BACK,
                    onClick = { viewModel.select(null) },
                ),
                center = LightTopBarCenter.Text("Saved edit"),
                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
            )
            val full by produceState<ImageBitmap?>(initialValue = null, item.name) {
                value = viewModel.decode(item.name, 1080)
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                full?.let {
                    Image(
                        bitmap = it,
                        contentDescription = item.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            status?.let {
                LightText(
                    text = it,
                    variant = LightTextVariant.Detail,
                    lighten = true,
                    modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                )
            }
            LightText(
                text = "Get this file from Photo Editor in the Tool Manager on your computer.",
                variant = LightTextVariant.Detail,
                lighten = true,
                modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
            )
            Row(modifier = Modifier.padding(1f.gridUnitsAsDp())) {
                LightText(
                    text = "DELETE",
                    variant = LightTextVariant.Copy,
                    modifier = Modifier.lightClickable { viewModel.deleteSelected() },
                )
            }
        }
    }
}
