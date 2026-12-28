package io.github.zvensmoluya.tavernplayer.transfer

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.launch

@Composable
internal fun rememberShelfScanner(onError: (String) -> Unit, onScan: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // The transfer URL contains a short-lived secret. Never save it in the activity bundle.
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val url = pendingUrl
        pendingUrl = null
        when {
            !granted -> onError("需要本地网络权限才能连接 Tavern Shelf")
            url == null -> onError("请重新扫描 Tavern Shelf 二维码")
            else -> onScan(url)
        }
    }
    fun receive(url: String?) {
        when {
            url.isNullOrBlank() -> onError("二维码中没有可用的 Shelf 地址")
            Build.VERSION.SDK_INT >= 37 &&
                context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED -> {
                pendingUrl = url
                permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
            else -> onScan(url)
        }
    }
    return {
        runCatching {
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(context, options).startScan()
                .addOnSuccessListener { barcode -> scope.launch { receive(barcode.rawValue) } }
                .addOnFailureListener { error -> scope.launch { onError(error.message ?: "无法启动二维码扫描") } }
        }.onFailure { error -> onError(error.message ?: "无法启动二维码扫描") }
    }
}
