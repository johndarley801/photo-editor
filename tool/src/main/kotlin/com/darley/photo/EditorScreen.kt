package com.darley.photo

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightFileShare
import com.thelightphone.sdk.LightMedia
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.lightClickable
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.File
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val NAMES = arrayOf("Exposure", "Temperature", "Tint", "Brilliance", "Contrast", "Saturation", "Straighten")
private val LO = floatArrayOf(-2f, -1f, -1f, -1f, -1f, -1f, -5f)
private val HI = floatArrayOf(2f, 1f, 1f, 1f, 1f, 1f, 5f)

class EditorViewModel(
    private val media: LightMedia,
    private val fileShare: LightFileShare,
    private val filesDir: java.io.File,
    private val imageId: Long,
) : LightViewModel<Unit>() {

    val rendered = kotlinx.coroutines.flow.MutableStateFlow<androidx.compose.ui.graphics.ImageBitmap?>(null)
    val params = kotlinx.coroutines.flow.MutableStateFlow(FloatArray(7))
    val cropOn = kotlinx.coroutines.flow.MutableStateFlow(false)
    val cropAmount = kotlinx.coroutines.flow.MutableStateFlow(0f) // 0..1; scale = 1 - 0.8*v (1x..5x zoom)
    val cropAspect = kotlinx.coroutines.flow.MutableStateFlow(0) // 0 = original, 1 = 4:5, 2 = 9:16
    val status = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val ready = kotlinx.coroutines.flow.MutableStateFlow(false)
    val discardPrompt = kotlinx.coroutines.flow.MutableStateFlow(false)

    private var bytes: ByteArray? = null
    private var preview: android.graphics.Bitmap? = null
    private var previewPx: IntArray = IntArray(0)
    private var pw = 0
    private var ph = 0
    private var cropFx = 0.5f
    private var cropFy = 0.5f
    private var savedKey: String? = null
    private var saving = false
    private var sending = false
    private var lastSavedJpeg: ByteArray? = null
    private var lastSavedName: String? = null
    private val renderMutex = Mutex()
    private var restoredOnce = false

    /**
     * Durable in-progress edit state, so a LightOS suspend or process death
     * does not lose unsaved work. One small JSON file in the tool's private
     * files directory, rewritten on every change; keyed to the photo so
     * another photo never inherits it. Never touches shared storage.
     */
    companion object {
        /** Queued-but-unprocessed persist requests, across all instances.
         *  Tests await this reaching zero for deterministic recovery checks. */
        val persistInFlight = java.util.concurrent.atomic.AtomicInteger(0)

        // One shared writer for every EditorViewModel instance, so ALL
        // state-file mutations (writes AND deletes) serialize in send order on
        // a single thread: an in-flight write always completes before a queued
        // delete runs, and a discard from one session can never clobber or be
        // clobbered by a later session's writes. The scope is process-lifetime
        // on purpose: a discard's delete must land even after its ViewModel is
        // cleared. UNLIMITED, not CONFLATED: a conflated trySend succeeds while
        // silently dropping the displaced item, which leaks the in-flight
        // count and can drop a delete. The payload is ~200 bytes, so writing
        // every queued state in order is cheap and keeps accounting exact.
        // A null text is a delete.
        /** One ordered state-file command: a write (text != null), a delete
         *  (text == null), or a flush marker (flush != null, no file op) that
         *  completes once every command ahead of it has been processed. */
        private class PersistCmd(val file: File, val text: String?,
                                 val flush: CompletableDeferred<Unit>? = null)

        private val persistChannel = Channel<PersistCmd>(Channel.UNLIMITED)
        private val persistScope = CoroutineScope(Dispatchers.IO)
        @Volatile private var persistJobStarted = false

        /** Test-only: invoked by the persist writer as it starts each queued
         *  item, letting tests hold a write mid-processing to interleave a
         *  discard deterministically. Must be nulled after each such test. */
        @Volatile var persistItemStartHook: (() -> Unit)? = null

        private fun ensurePersistJob() {
            if (persistJobStarted) return
            persistJobStarted = true
            persistScope.launch {
                for (cmd in persistChannel) {
                    try {
                        persistItemStartHook?.invoke()
                        when {
                            cmd.flush != null -> cmd.flush.complete(Unit)
                            cmd.text == null -> cmd.file.delete()
                            else -> cmd.file.writeText(cmd.text)
                        }
                    } catch (_: Exception) {
                        // persistence is best-effort; editing must never crash over it
                        try { cmd.flush?.complete(Unit) } catch (_: Exception) { }
                    }
                    persistInFlight.decrementAndGet()
                }
            }
        }

        private fun enqueuePersist(cmd: PersistCmd) {
            ensurePersistJob()
            if (persistChannel.trySend(cmd).isSuccess)
                persistInFlight.incrementAndGet()
        }
    }

    private val stateFile get() = File(filesDir, "editing_state.json")

    // Discard is checked here, at SEND time: a state queued before the user
    // discarded still lands (the delete comes after it in the same ordered
    // channel), and nothing new is queued afterwards.
    @Volatile private var discardRequested = false

    private fun persistState() {
        // never persist before this session restored (or ruled out) a previous
        // session's state: the un-restored zeros would overwrite it on disk
        if (!ready.value || bytes == null || discardRequested || !restoredOnce) return
        val text = try {
            buildJsonObject {
                put("imageId", imageId)
                putJsonArray("params") { params.value.forEach { add(it.toDouble()) } }
                put("cropAmount", cropAmount.value.toDouble())
                put("cropAspect", cropAspect.value)
                put("cropFx", cropFx.toDouble())
                put("cropFy", cropFy.toDouble())
            }.toString()
        } catch (_: Exception) { return }
        enqueuePersist(PersistCmd(stateFile, text))
    }

    /** Queues a state-file delete through the same ordered channel, so it
     *  lands after any in-flight write. Used when edits are committed by SAVE:
     *  reopening the original afterwards starts clean. */
    private fun clearPersistedStateAfterSave() {
        enqueuePersist(PersistCmd(stateFile, null))
    }

    /** Waits until every persist command queued so far, by any session, has
     *  been processed. Called once per editor load, before reading the state
     *  file, so restore observes the final on-disk state rather than racing
     *  the writer. Rare and bounded; safe to block on. */
    private fun flushPersistQueue() {
        if (!persistJobStarted) return
        val d = CompletableDeferred<Unit>()
        enqueuePersist(PersistCmd(stateFile, null, d))
        runBlocking { d.await() }
    }

    /** Restores a previous session's in-progress edits, once per ViewModel and
     *  only when the stored state belongs to this photo. A missing, stale or
     *  corrupt file simply means a clean start. */
    fun restorePendingEdits() {
        if (restoredOnce || !ready.value) return
        restoredOnce = true
        try {
            flushPersistQueue()
            if (!stateFile.exists()) return
            val o = Json.parseToJsonElement(stateFile.readText()).jsonObject
            if (o["imageId"]?.jsonPrimitive?.longOrNull != imageId) return
            val arr = o["params"]?.jsonArray
            if (arr != null && arr.size == 7) {
                params.value = FloatArray(7) { i -> arr[i].jsonPrimitive.float.coerceIn(LO[i], HI[i]) }
            }
            cropAmount.value = (o["cropAmount"]?.jsonPrimitive?.float ?: 0f).coerceIn(0f, 1f)
            cropAspect.value = (o["cropAspect"]?.jsonPrimitive?.int ?: 0).coerceIn(0, 2)
            cropFx = (o["cropFx"]?.jsonPrimitive?.float ?: 0.5f).coerceIn(0f, 1f)
            cropFy = (o["cropFy"]?.jsonPrimitive?.float ?: 0.5f).coerceIn(0f, 1f)
            render()
        } catch (_: Exception) {
            // corrupt state: start clean
        }
    }

    init {
        viewModelScope.launch {
            val item = withContext(Dispatchers.IO) {
                media.loadImages(500).items.firstOrNull { it.id == imageId }
            }
            if (item == null) {
                status.value = "Can't open photo"
                return@launch
            }
            val data = media.readItem(item) { it.readBytes() }
            if (data == null) {
                status.value = "Can't open photo"
                return@launch
            }
            try {
                bytes = data
                val p = withContext(Dispatchers.IO) { PhotoCodec.decode(data, 1100) }
                val (px, w, h) = PhotoCodec.toPixels(p)
                preview = p; previewPx = px; pw = w; ph = h
                ready.value = true
                render()
                restorePendingEdits()
            } catch (e: Exception) {
                status.value = "Can't open photo"
            }
        }
    }

    fun setParam(i: Int, v01: Float) {
        val p = params.value.copyOf()
        p[i] = LO[i] + (HI[i] - LO[i]) * v01.coerceIn(0f, 1f)
        params.value = p
        render()
    }

    fun setCropAmount(v01: Float) {
        cropAmount.value = v01.coerceIn(0f, 1f)
        render()
    }

    fun setCropOn(on: Boolean) {
        // DONE CROPPING keeps the chosen framing; only RESET ALL clears it.
        cropOn.value = on
        render()
    }

    fun setCropAspect(i: Int) {
        cropAspect.value = i.coerceIn(0, 2)
        render()
    }

    /** Widest view for the selected aspect; tone edits are untouched. */
    fun resetZoom() {
        cropAmount.value = 0f
        cropFx = 0.5f
        cropFy = 0.5f
        render()
    }

    /** Two-finger pinch: zoom > 1 zooms in, < 1 zooms back out, clamped 1x..5x. */
    fun pinchZoom(zoom: Float) {
        val ns = (cropScale() / zoom).coerceIn(0.2f, 1f)
        cropAmount.value = ((1f - ns) / 0.8f).coerceIn(0f, 1f)
        render()
    }

    fun reset() {
        params.value = FloatArray(7)
        cropOn.value = false
        cropAmount.value = 0f
        cropAspect.value = 0
        cropFx = 0.5f
        cropFy = 0.5f
        render()
    }

    /** Drag by screen pixels: the photo follows the finger, so the crop window moves the other way. */
    fun pan(dx: Float, dy: Float, viewW: Int, viewH: Int) {
        if (pw <= 0 || viewW <= 0 || viewH <= 0) return
        val scale = cropScale()
        val sf = maxOf(pw / viewW.toFloat(), ph / viewH.toFloat())
        val rangeX = pw * (1f - scale)
        val rangeY = ph * (1f - scale)
        if (rangeX > 0) cropFx -= dx * sf / rangeX
        if (rangeY > 0) cropFy -= dy * sf / rangeY
        cropFx = cropFx.coerceIn(0f, 1f)
        cropFy = cropFy.coerceIn(0f, 1f)
        render()
    }

    private fun cropScale() = 1f - cropAmount.value * 0.8f

    private fun aspectPair(): Pair<Int, Int> = when (cropAspect.value) {
        1 -> Pair(4, 5)
        2 -> Pair(9, 16)
        else -> Pair(0, 0)
    }

    /** True when the current adjustments differ from the untouched photo AND
     *  from the last saved copy (saving the current version clears this). */
    fun hasUnsavedChanges(): Boolean {
        val p = params.value
        val changed = p.any { it != 0f } || cropAmount.value != 0f || cropAspect.value != 0
        if (!changed) return false
        val key = p.contentToString() + cropScale() + "/" + cropFx + "/" + cropFy + "/" + cropAspect.value
        return key != savedKey
    }

    private var forceExit = false

    /** Consumes Back while unsaved changes exist; the screen watches
     *  [discardPrompt] and shows the discard guard. */
    override fun onBackPressed(): Boolean {
        if (forceExit || !hasUnsavedChanges()) return false
        discardPrompt.value = true
        return true
    }

    /** After the user confirmed DISCARD: let the next Back pass through. */
    fun exitWithoutSaving() {
        forceExit = true
        discardRequested = true
        // ordered after any queued write of this session; the shared writer
        // guarantees no write can resurrect the file afterwards
        enqueuePersist(PersistCmd(stateFile, null))
    }

    fun render() {
        if (!ready.value) return
        persistState()
        val p = params.value.copyOf()
        val cs = cropScale()
        val fx = cropFx
        val fy = cropFy
        val px = previewPx
        val w = pw
        val h = ph
        viewModelScope.launch {
            renderMutex.withLock {
                val asp = aspectPair()
                val r = withContext(Dispatchers.Default) { ImageOps.process(px, w, h, p, 0, cs, fx, fy, asp.first, asp.second) }
                rendered.value = PhotoCodec.fromPixels(r.px, r.w, r.h).asImageBitmap()
            }
        }
    }

    fun save() {
        if (saving) return
        val data = bytes ?: return
        val p = params.value.copyOf()
        val cs = cropScale()
        val fx = cropFx
        val fy = cropFy
        val key = p.contentToString() + cs + "/" + fx + "/" + fy + "/" + cropAspect.value
        if (key == savedKey) {
            status.value = "Already saved this version."
            return
        }
        saving = true
        status.value = "Saving..."
        viewModelScope.launch {
            try {
                val jpeg = withContext(Dispatchers.IO) {
                    val full = PhotoCodec.decode(data, 4096)
                    val (px, w, h) = PhotoCodec.toPixels(full)
                    val asp = aspectPair()
                    val r = ImageOps.process(px, w, h, p, 0, cs, fx, fy, asp.first, asp.second)
                    PhotoCodec.encodeJpeg(PhotoCodec.fromPixels(r.px, r.w, r.h))
                }
                val name = "edits/edit_${System.currentTimeMillis()}.jpg"
                withContext(Dispatchers.IO) { fileShare.writeStream(name) { it.write(jpeg) } }
                savedKey = key
                lastSavedJpeg = jpeg
                lastSavedName = name
                clearPersistedStateAfterSave()
                status.value = "Saved a new copy. The original is untouched. Tap SEND to copy it to Google Drive, or get it from Photo Editor in the Tool Manager."
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                status.value = "Couldn't save: " + (e.message ?: "unexpected error")
            }
            saving = false
        }
    }

    fun isPaired(): Boolean = File(filesDir, PairingViewModel.TOKEN_FILE).exists()

    fun hasSavedCopy(): Boolean = lastSavedJpeg != null

    fun sendToDrive() {
        if (sending) return
        val jpeg = lastSavedJpeg
        val name = lastSavedName
        if (jpeg == null || name == null) {
            status.value = "Save first, then send."
            return
        }
        if (!DriveUpload.isConfigured) {
            status.value = "Google Drive upload isn't set up on this tool yet."
            return
        }
        val tokenFile = File(filesDir, PairingViewModel.TOKEN_FILE)
        if (!tokenFile.exists()) {
            status.value = "Google Drive isn't connected yet."
            return
        }
        sending = true
        status.value = "Sending to Google Drive..."
        viewModelScope.launch {
            try {
                val fileName = name.substringAfterLast('/')
                withContext(Dispatchers.IO) {
                    val http = okhttp3.OkHttpClient()
                    val access = DriveUpload.refreshAccessToken(http, tokenFile.readText().trim()).accessToken
                    val folder = DriveUpload.findOrCreateFolder(http, access)
                    DriveUpload.uploadJpeg(http, access, folder, fileName, jpeg)
                }
                status.value = "Sent to Google Drive, in the '${DriveUpload.FOLDER_NAME}' folder."
            } catch (e: Exception) {
                if (e.message?.contains("invalid_grant") == true) {
                    tokenFile.delete()
                    status.value = "Google Drive connection expired. Tap SEND to reconnect."
                } else {
                    status.value = "Couldn't send: " + (e.message ?: "unknown problem")
                }
            }
            sending = false
        }
    }
}

/** One labelled slider row, drawn in the Light theme: quiet label, thin track, small thumb. */
@Composable
private fun ToneSlider(label: String, value01: Float, display: String, onChange: (Float) -> Unit) {
    val trackColor = LightThemeTokens.colors.content.copy(alpha = 0.35f)
    val thumbColor = LightThemeTokens.colors.content
    Column(modifier = Modifier.padding(vertical = 0.4f.gridUnitsAsDp())) {
        LightText(text = "$label  $display", variant = LightTextVariant.Detail, lighten = true)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
                .testTag("tone_slider_" + label)
                .pointerInput(Unit) {
                    detectTapGestures { pos -> onChange(pos.x / size.width) }
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, _ -> onChange(change.position.x / size.width) }
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val y = size.height / 2
                drawLine(trackColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 2f)
                drawCircle(thumbColor, radius = 9f, center = Offset(size.width * value01.coerceIn(0f, 1f), y))
            }
        }
    }
}

class EditorScreen(sealedActivity: SealedLightActivity, private val imageId: Long) :
    LightScreen<Unit, EditorViewModel>(sealedActivity) {

    override val viewModelClass: Class<EditorViewModel>
        get() = EditorViewModel::class.java

    override fun createViewModel() = EditorViewModel(lightContext.media, lightContext.fileShare, lightContext.filesDir, imageId)

    @Composable
    override fun Content() {
        val rendered by viewModel.rendered.collectAsState()
        val params by viewModel.params.collectAsState()
        val cropOn by viewModel.cropOn.collectAsState()
        val cropAmount by viewModel.cropAmount.collectAsState()
        val cropAspect by viewModel.cropAspect.collectAsState()
        val status by viewModel.status.collectAsState()
        val askDiscard by viewModel.discardPrompt.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()

        // Back with unsaved edits is consumed by the viewModel; show the
        // discard guard here, where navigation is available.
        LaunchedEffect(askDiscard) {
            if (askDiscard) {
                viewModel.discardPrompt.value = false
                navigateTo({ sa -> DiscardConfirmScreen(sa) }) { discard ->
                    if (discard) {
                        viewModel.exitWithoutSaving()
                        goBack()
                    }
                }
            }
        }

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
                    center = LightTopBarCenter.Text("Edit"),
                )

                Box(
                    modifier = Modifier
                        .weight(2.5f)
                        .fillMaxWidth()
                        .pointerInput(cropOn) {
                            if (cropOn) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    if (zoom != 1f) viewModel.pinchZoom(zoom)
                                    if (pan != Offset.Zero) viewModel.pan(pan.x, pan.y, size.width, size.height)
                                }
                            }
                        },
                ) {
                    rendered?.let {
                        Image(
                            bitmap = it,
                            contentDescription = "Editing preview",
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

                if (!cropOn) {
                    // Photo keeps most of the screen (photo:controls = 2.5:1);
                    // the seven adjustments scroll in the smaller strip below.
                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 1f.gridUnitsAsDp()),
                    ) {
                        for (i in 0..6) {
                            val v01 = (params[i] - LO[i]) / (HI[i] - LO[i])
                            ToneSlider(
                                label = NAMES[i],
                                value01 = v01,
                                display = String.format("%+.2f", params[i]),
                                onChange = { viewModel.setParam(i, it) },
                            )
                        }
                        // LightBottomBar allows at most 3 text items, so RESET
                        // lives here as a row instead of a fourth bottom button.
                        LightText(
                            text = "RESET ALL",
                            variant = LightTextVariant.Copy,
                            modifier = Modifier
                                .lightClickable { viewModel.reset() }
                                .padding(vertical = 0.75f.gridUnitsAsDp()),
                        )
                    }
                } else {
                    Column(modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp())) {
                        LightText(
                            text = "Pinch or slider to zoom, up to 5x. Drag to position.",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                        )
                        Row {
                            listOf("Original", "4:5", "9:16").forEachIndexed { i, label ->
                                LightText(
                                    text = label,
                                    variant = LightTextVariant.Copy,
                                    lighten = (cropAspect != i),
                                    modifier = Modifier
                                        .lightClickable { viewModel.setCropAspect(i) }
                                        .padding(vertical = 0.5f.gridUnitsAsDp())
                                        .padding(end = 1f.gridUnitsAsDp()),
                                )
                            }
                        }
                        ToneSlider(
                            label = "Zoom",
                            value01 = cropAmount,
                            display = String.format("%.1fx", 1f / (1f - cropAmount * 0.8f)),
                            onChange = { viewModel.setCropAmount(it) },
                        )
                        LightText(
                            text = "RESET ZOOM",
                            variant = LightTextVariant.Copy,
                            modifier = Modifier
                                .lightClickable { viewModel.resetZoom() }
                                .padding(vertical = 0.75f.gridUnitsAsDp()),
                        )
                    }
                }

                LightBottomBar(
                    items = if (cropOn) {
                        listOf(
                            LightBarButton.Text(text = "DONE CROPPING", onClick = { viewModel.setCropOn(false) }),
                        )
                    } else {
                        listOf(
                            LightBarButton.Text(text = "CROP", onClick = { viewModel.setCropOn(true) }),
                            LightBarButton.Text(text = "SAVE", onClick = { viewModel.save() }),
                            LightBarButton.Text(
                                text = "SEND",
                                onClick = {
                                    if (viewModel.isPaired() && viewModel.hasSavedCopy()) {
                                        viewModel.sendToDrive()
                                    } else if (viewModel.hasSavedCopy()) {
                                        navigateTo(screenFactory = { sa -> PairingScreen(sa) })
                                    } else {
                                        viewModel.save()
                                    }
                                },
                            ),
                        )
                    },
                )
            }
        }
    }
}
