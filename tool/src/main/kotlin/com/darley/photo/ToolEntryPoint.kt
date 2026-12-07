package com.darley.photo

import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.shared.LightServerData
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.ClientToolManifest
import com.thelightphone.toolmanager.FileBrowserSpec
import kotlinx.coroutines.flow.StateFlow

@EntryPoint
object ToolEntryPoint : LightEntryPoint {
    override suspend fun onToolCreate(serverData: StateFlow<LightServerData?>) {
        // No server account, no push, no background work: the editor runs only when opened.
    }

    override fun getToolManagerManifest(): ClientToolManifest {
        return ClientToolManifest(
            title = "Photo Editor",
            roots = listOf(
                ClientLeafNode(
                    FileBrowserSpec(
                        label = "Edited photos",
                        path = "edits",
                        headerText = "Edited copies saved by Photo Editor. Download them to your computer from here. Originals are never changed.",
                    ),
                    canBeBackedUp = true,
                ),
            ),
        )
    }
}
