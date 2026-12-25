package com.hongzhong.shizukubridge

import android.os.IBinder

/**
 * 客户端与 DhizukuKeepAliveUserService 之间的私有 Binder 协议。
 * 避免与 Dhizuku 内部使用的 FIRST_CALL_TRANSACTION + 1/+2 冲突。
 */
object DhizukuKeepAliveProtocol {
    const val DESCRIPTOR = "com.hongzhong.shizukubridge.IDhizukuKeepAlive"
    val TRANSACTION_APPLY: Int = IBinder.FIRST_CALL_TRANSACTION + 100
    val TRANSACTION_RELEASE: Int = IBinder.FIRST_CALL_TRANSACTION + 101
}
