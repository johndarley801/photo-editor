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
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

class PairingViewModel(private val filesDir: File) : LightViewModel<Unit>() {

    val userCode = MutableStateFlow<String?>(null)
    val verificationUrl = MutableStateFlow<String?>(null)
    val status = MutableStateFlow<String?>(null)
    val done = MutableStateFlow(false)
    private var job: Job? = null

    fun start() {
        if (job != null || done.value) return
        if (!DriveUpload.isConfigured) {
            status.value = "Google Drive upload isn't set up on this tool yet."
            return
        }
        job = viewModelScope.launch {
            try {
                val http = OkHttpClient()
                val auth = withContext(Dispatchers.IO) { DriveUpload.requestDeviceCode(http) }
                userCode.value = auth.userCode
                verificationUrl.value = auth.verificationUrl
                status.value = "Waiting for approval..."
                val deadline = System.currentTimeMillis() + auth.expiresInSec * 1000
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val tokens = withContext(Dispatchers.IO) {
                            DriveUpload.pollForToken(http, auth.deviceCode)
                        }
                        val refresh = tokens.refreshToken
                            ?: throw java.io.IOException("Google did not return a refresh token")
                        withContext(Dispatchers.IO) {
                            File(filesDir, TOKEN_FILE).writeText(refresh)
                        }
                        done.value = true
                        status.value = "Connected. Go back and tap SEND."
                        return@launch
                    } catch (p: DriveUpload.Pending) {
                        delay(auth.intervalSec * 1000)
                    }
                }
                status.value = "Timed out. Go back and try again."
            } catch (e: Exception) {
                status.value = "Couldn't connect: " + (e.message ?: "unknown problem")
            }
        }
    }

    companion object {
        const val TOKEN_FILE = "google-drive-token"
    }
}

/** One-time Google sign-in for Drive upload, using Google's device flow:
 *  the phone shows a short code, John approves it in any browser. */
class PairingScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, PairingViewModel>(sealedActivity) {

    override val viewModelClass: Class<PairingViewModel>
        get() = PairingViewModel::class.java

    override fun createViewModel() = PairingViewModel(lightContext.filesDir)

    override fun willShow() {
        viewModel.start()
    }

    @Composable
    override fun Content() {
        val userCode by viewModel.userCode.collectAsState()
        val verificationUrl by viewModel.verificationUrl.collectAsState()
        val status by viewModel.status.collectAsState()
        val done by viewModel.done.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background)
                    .padding(horizontal = 1f.gridUnitsAsDp()),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = { goBack() },
                    ),
                    center = LightTopBarCenter.Text("Connect Drive"),
                )

                // Scrollable: nothing below the fold is ever unreachable, on any
                // screen size (the un-wrapped code used to push content off-screen).
                LightScrollView(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                if (done) {
                    LightText(
                        text = "Google Drive is connected. Go back and tap SEND to copy your saved edit to the '${DriveUpload.FOLDER_NAME}' folder.",
                        variant = LightTextVariant.Copy,
                    )
                } else if (userCode != null) {
                    LightText(
                        text = "On any phone or computer, open:",
                        variant = LightTextVariant.Copy,
                    )
                    LightText(
                        text = (verificationUrl ?: "https://www.google.com/device").removePrefix("https://www."),
                        variant = LightTextVariant.Copy,
                    )
                    LightText(
                        text = "and type this code:",
                        variant = LightTextVariant.Copy,
                        modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
                    )
                    // Google device codes are hyphen-chunked (e.g. ABCD-EFGH-IJKL).
                    // One chunk per line keeps Title size readable on narrow screens;
                    // an un-split code wraps mid-chunk across huge ragged lines.
                    Column(modifier = Modifier.padding(vertical = 1f.gridUnitsAsDp())) {
                        (userCode ?: "").split("-").filter { it.isNotEmpty() }.forEach { chunk ->
                            LightText(
                                text = chunk,
                                variant = LightTextVariant.Title,
                            )
                        }
                    }
                    LightText(
                        text = "Sent photos land in a '${DriveUpload.FOLDER_NAME}' folder in your own Google Drive. Nothing else in your Drive is touched.",
                        variant = LightTextVariant.Detail,
                        lighten = true,
                    )
                } else {
                    LightText(
                        text = status ?: "Starting...",
                        variant = LightTextVariant.Copy,
                    )
                }

                status?.takeIf { userCode != null || done }?.let {
                    LightText(
                        text = it,
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
                    )
                }
                }
            }
        }
    }
}
