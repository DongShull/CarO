package org.caro.receiver.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.caro.receiver.platform.log.SessionCredentials

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectionDocuments() {
    val context = LocalContext.current
    var message by remember { mutableStateOf<String?>(null) }
    GroupRow(spacing = 8.dp) {
        RowHeader(
            title = "连接资料",
            help = "HiCar 发布包自带 CarO 身份，无需手动选择。需要临时替换时可选择 caro-identity.json。CarPlay 需同时提供证书 certificate.p7b 和私钥 identity.pk8。手动选择的文件只保留在本次运行内存中，每次连接时校验。",
            summary = "手动选择仅本次运行有效，请从可信介质选择文件",
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("HiCar · caro-identity.json", "CarPlay · certificate.p7b", "CarPlay · identity.pk8").forEachIndexed { index, label ->
                val picker = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    if (uri != null) {
                        runCatching {
                            fun readDocument() = (context.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()).use {
                                org.caro.receiver.identity.IdentityJson.readLimited(it)
                            }
                            when (index) {
                                0 -> org.caro.receiver.IdentityLoader.select(::readDocument)
                                1 -> SessionCredentials.certificate = readDocument().also { require(it.isNotEmpty()) }
                                else -> SessionCredentials.mfiKey = readDocument().also { require(it.isNotEmpty()) }
                            }
                            message = "$label 已读取，连接时校验"
                            if (index == 0) (context as? android.app.Activity)?.recreate()
                        }.onFailure { message = "$label 读取失败，请检查文件和读取权限" }
                    }
                }
                ActionButton(text = label, kind = ActionKind.NORMAL, onClick = {
                    runCatching { picker.launch(arrayOf("*/*")) }.onFailure { message = "系统没有可用的文档选择器" }
                })
            }
        }
        message?.let { RowDescription(it, Modifier.fillMaxWidth()) }
    }
}
