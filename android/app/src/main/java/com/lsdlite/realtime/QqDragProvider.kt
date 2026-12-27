package com.lsdlite.realtime

import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.content.FileProvider
import java.io.FileNotFoundException

/** 单独限制拖放目标，不改变系统剪贴板和「分享图片」原有的接收范围。 */
class QqDragProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" || (Binder.getCallingUid() != Process.myUid() && callingPackage != WechatPaste.QQ)) {
            throw FileNotFoundException("仅允许 QQ 读取拖入的图片")
        }
        return super.openFile(uri, mode) ?: throw FileNotFoundException("图片已失效")
    }
}
