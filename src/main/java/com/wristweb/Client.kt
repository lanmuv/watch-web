package com.wristweb

import android.content.Context
import android.content.pm.PackageManager

/**
 * 允许使用网页内核的应用，包名和签名证书都要对上。
 * 它们的签名不同，signature 权限用不了（knownSigner 要 Android 12），所以由服务自己核对。
 */
internal enum class Client(
    private val packageName: String,
    private val certificate: String,
    /** 网址来自不可信的地方，只许访问公网，见 [com.wristweb.kernel.Profile] */
    val guarded: Boolean,
) {
    /** 腕上阅读：书源由用户自己安装，要用到局域网和应用自带的网页服务 */
    READER("io.legado.app.watch.release", "d3129869b4fbf18d8d4c5041c37cd0c5e997d32e6b67815541abe017145a0bc1", guarded = false),

    /** 腕上AI：网址来自模型和网页内容 */
    ASSISTANT("com.wristai", "a32707a8e078b1f00628e77faccb5a79196bc22aafc6892d459e91afd65223fb", guarded = true);

    companion object {
        /** [uid] 必须来自 Binder，不能用对方自己报的 */
        fun of(context: Context, uid: Int): Client? {
            val pm = context.packageManager
            val packages = pm.getPackagesForUid(uid).orEmpty()
            return entries.firstOrNull {
                it.packageName in packages &&
                    pm.hasSigningCertificate(it.packageName, it.certificate.hexToByteArray(), PackageManager.CERT_INPUT_SHA256)
            }
        }
    }
}
